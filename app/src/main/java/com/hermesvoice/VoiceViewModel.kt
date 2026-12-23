package com.hermesvoice

import android.app.Application
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

enum class VoicePhase {
    Idle,
    Listening,
    Transcribing,
    Thinking,
    Speaking,
    Error,
}

data class UiState(
    val phase: VoicePhase = VoicePhase.Idle,
    val isConfigured: Boolean = false,
    val statusText: String = "Ready",
    val userText: String = "",
    val partialReply: String = "",
    val replyText: String = "",
    val actionResults: List<String> = emptyList(),
    val error: String? = null,
    val canRetry: Boolean = false,
    val needsMicPermission: Boolean = false,
    /** Counts successful exchanges; never goes back while the view model lives. */
    val completedExchangeSeq: Int = 0,
    /** [completedExchangeSeq] at the latest assistant launch or new conversation. */
    val assistLaunchSeq: Int = 0,
) {
    /** Only such an exchange may close the assistant window by itself, not one from before it opened. */
    val hasExchangeSinceAssistLaunch: Boolean get() = completedExchangeSeq > assistLaunchSeq

    fun atAssistLaunch(): UiState = copy(assistLaunchSeq = completedExchangeSeq)
}

class VoiceViewModel(application: Application) : AndroidViewModel(application) {
    val settingsStore = SettingsStore(application)
    private val hermesClient = HermesClient(settingsStore)
    private val voiceRecorder = VoiceRecorder(application)
    private val deviceActions = DeviceActions(application)

    private val _uiState = MutableStateFlow(
        UiState(
            isConfigured = settingsStore.isConfigured,
            statusText = idleStatus(settingsStore.isConfigured),
        )
    )
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** Apart from [uiState]: it changes ten times a second and only the level bar needs it. */
    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private var activeJob: Job? = null
    private var activePreparation: TurnPreparation? = null

    /** Belongs to the recording that is (or is about to be) running; only used on the main thread. */
    private var stopToken = StopToken()
    private var lastPromptForRetry: String? = null
    private var lastPromptSpoken = false
    private val playerLock = Any()
    private var activePlayer: MediaPlayer? = null
    private var activeSpeakStream: SpeakStreamSession? = null

    fun refreshConfiguration() {
        val configured = settingsStore.isConfigured
        _uiState.update { cur ->
            // Signing in again (in Settings) clears a stale "session expired" error.
            val clearExpiredError = configured &&
                cur.phase == VoicePhase.Error &&
                cur.error == HermesClient.SESSION_EXPIRED_MESSAGE
            val status = when {
                !configured -> STATUS_NOT_CONNECTED
                clearExpiredError -> STATUS_READY
                cur.phase == VoicePhase.Idle && cur.statusText == STATUS_NOT_CONNECTED -> STATUS_READY
                else -> cur.statusText
            }
            cur.copy(
                phase = if (clearExpiredError) VoicePhase.Idle else cur.phase,
                isConfigured = configured,
                statusText = status,
                error = if (clearExpiredError) null else cur.error,
                canRetry = if (clearExpiredError) false else cur.canRetry,
            )
        }
    }

    fun onAssistLaunch() {
        _uiState.update { it.atAssistLaunch() }
    }

    fun newConversation() {
        cancelActiveWork()
        settingsStore.clearSession()
        lastPromptForRetry = null
        val configured = settingsStore.isConfigured
        _uiState.update {
            UiState(
                phase = VoicePhase.Idle,
                isConfigured = configured,
                statusText = if (configured) "New conversation" else STATUS_NOT_CONNECTED,
                completedExchangeSeq = it.completedExchangeSeq,
            ).atAssistLaunch() // the cleared exchange must not close the window either
        }
    }

    fun onMicPermissionDenied() {
        _uiState.update {
            it.copy(
                phase = VoicePhase.Idle,
                statusText = "Microphone permission needed",
                needsMicPermission = true,
            )
        }
    }

    fun onMicPermissionGranted() {
        _uiState.update {
            it.copy(needsMicPermission = false)
        }
    }

    /** Mic button: stop early while listening, barge in while speaking, otherwise start. */
    fun onMicTapped() {
        when (_uiState.value.phase) {
            VoicePhase.Listening -> {
                stopToken.request()
            }
            VoicePhase.Speaking -> {
                cancelActiveWork()
                startListening()
            }
            else -> {
                startListening()
            }
        }
    }

    fun startListening() {
        val timing = TurnTiming(SystemClock::elapsedRealtime)
        if (!settingsStore.isConfigured) {
            refreshConfiguration()
            return
        }
        cancelActiveWork()
        val stop = StopToken()
        stopToken = stop
        activeJob = viewModelScope.launch {
            val preparation = TurnPreparation(this, hermesClient)
            activePreparation = preparation
            try {
                _micLevel.value = 0f
                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Listening,
                        statusText = "Listening…",
                        error = null,
                        canRetry = false,
                        needsMicPermission = false,
                    )
                }

                // Waits (briefly) for a cancelled recording to let go of the microphone.
                val result = voiceRecorder.record(stop, onLevel = { level ->
                    if (_uiState.value.phase == VoicePhase.Listening) _micLevel.value = level
                })
                timing.mark(TurnMark.Recorded)
                when (result) {
                    is RecordingResult.NoSpeech -> {
                        preparation.close()
                        showIdle("Didn't hear anything")
                    }
                    is RecordingResult.Cancelled -> {
                        preparation.close()
                        showIdle(STATUS_READY)
                    }
                    is RecordingResult.Error -> {
                        preparation.close()
                        showError(result.message, canRetry = false)
                    }
                    is RecordingResult.Recorded -> transcribeAndRespond(result.pcm, timing, preparation)
                }
            } finally {
                preparation.close()
                if (activePreparation === preparation) activePreparation = null
            }
        }
    }

    fun submitText(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        startTurn(text, spoken = false)
    }

    /** Only for a prompt that never reached the gateway ([UiState.canRetry]); it is sent as it was, spoken or typed. */
    fun retry() {
        // Also ignores a second tap: by then the first one may have submitted the prompt.
        if (!_uiState.value.canRetry) return
        val last = lastPromptForRetry
        if (last != null) {
            startTurn(last, spoken = lastPromptSpoken)
        } else {
            startListening()
        }
    }

    private fun startTurn(text: String, spoken: Boolean) {
        if (!settingsStore.isConfigured) {
            refreshConfiguration()
            return
        }
        cancelActiveWork()
        activeJob = viewModelScope.launch {
            runAgentTurn(text, timing = if (spoken) TurnTiming(SystemClock::elapsedRealtime) else null)
        }
    }

    private suspend fun transcribeAndRespond(
        pcm: ShortArray,
        timing: TurnTiming,
        preparation: TurnPreparation,
    ) {
        _uiState.update {
            it.copy(
                phase = VoicePhase.Transcribing,
                statusText = "Transcribing…",
            )
        }
        val transcript = try {
            val wavBytes = withContext(Dispatchers.Default) {
                WavEncoder.encode(pcm, VoiceRecorder.SAMPLE_RATE)
            }
            hermesClient.transcribe(wavBytes).also { timing.mark(TurnMark.Transcribed) }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            preparation.close()
            showError(e.message ?: "Transcription failed", canRetry = false)
            return
        }
        if (transcript.isBlank()) {
            preparation.close()
            _uiState.update {
                it.copy(
                    phase = VoicePhase.Idle,
                    statusText = "Didn't catch that — try again",
                )
            }
            return
        }
        runAgentTurn(transcript, timing, preparation)
    }

    /** [timing] belongs to a spoken turn; null when the text was typed. */
    private suspend fun runAgentTurn(
        userUtterance: String,
        timing: TurnTiming?,
        preparation: TurnPreparation? = null,
    ) {
        lastPromptForRetry = userUtterance
        lastPromptSpoken = timing != null
        _uiState.update {
            it.copy(
                phase = VoicePhase.Thinking,
                statusText = "Thinking…",
                userText = userUtterance,
                partialReply = "",
                replyText = "",
                actionResults = emptyList(),
                error = null,
                canRetry = false,
                needsMicPermission = false,
            )
        }

        val useSpeakStream = timing != null && settingsStore.speakReplies
        coroutineScope {
            val turnJob = currentCoroutineContext().job
            val speakSession = if (useSpeakStream) {
                SpeakStreamSession(
                    scope = this,
                    open = { hermesClient.openSpeakStream(getApplication()) },
                    onFirstFeed = { timing.mark(TurnMark.SpeakRequested) },
                    onStartFrame = { timing.mark(TurnMark.SpeechFetched) },
                    onStarted = {
                        if (turnJob.isActive) {
                            _uiState.update { cur ->
                                if (cur.phase == VoicePhase.Thinking || cur.phase == VoicePhase.Speaking) {
                                    cur.copy(
                                        phase = VoicePhase.Speaking,
                                        statusText = STATUS_SPEAKING,
                                    )
                                } else {
                                    cur
                                }
                            }
                            timing.mark(TurnMark.PlaybackStarted)
                        }
                    },
                    onFocusLost = {
                        if (turnJob.isActive) {
                            _uiState.update { cur ->
                                if (cur.phase == VoicePhase.Speaking) {
                                    cur.copy(
                                        phase = VoicePhase.Thinking,
                                        statusText = STATUS_PREPARING_SPEECH,
                                    )
                                } else {
                                    cur
                                }
                            }
                        }
                    },
                    // The reply so far was spoken; the assistant is still at it (e.g. a tool runs).
                    onAudioIdle = {
                        if (turnJob.isActive) {
                            _uiState.update { cur ->
                                if (cur.phase == VoicePhase.Speaking) {
                                    cur.copy(phase = VoicePhase.Thinking, statusText = STATUS_WORKING)
                                } else {
                                    cur
                                }
                            }
                        }
                    },
                    onAudioActive = {
                        if (turnJob.isActive) {
                            _uiState.update { cur ->
                                if (cur.phase == VoicePhase.Thinking) {
                                    cur.copy(phase = VoicePhase.Speaking, statusText = STATUS_SPEAKING)
                                } else {
                                    cur
                                }
                            }
                        }
                    },
                ).also { session ->
                    synchronized(playerLock) { activeSpeakStream = session }
                }
            } else {
                null
            }

            val speechFile = PendingSpeechFile()
            var replied = false
            try {
                timing?.mark(TurnMark.TurnRequested)
                val prompt = Prompts.build(userUtterance)
                val prepared = preparation?.awaitAndTake()
                val guard = TurnGuard(settingsStore)
                val rawReply = hermesClient.runTurn(
                    promptText = prompt,
                    onDelta = { accumulated ->
                        showPartialReply(accumulated)
                        speakSession?.onAccumulatedDelta(accumulated)
                    },
                    onStatus = { status ->
                        _uiState.update { cur ->
                            if (cur.phase == VoicePhase.Thinking) cur.copy(statusText = status) else cur
                        }
                    },
                    voiceTurn = timing != null,
                    onConnected = { timing?.mark(TurnMark.Connected) },
                    prepared = prepared,
                    onSessionSaved = guard::onSessionSaved,
                )
                replied = true
                timing?.mark(TurnMark.Replied)

                val drop = guard.check()
                if (drop != null) {
                    speakSession?.stop()
                    _uiState.update { it.copy(partialReply = "") }
                    when (drop) {
                        TurnDrop.SignedOut -> showError(drop.message, canRetry = false)
                        TurnDrop.NewConversation -> showIdle(drop.message)
                    }
                    return@coroutineScope
                }

                var speechInterrupted = false
                val parsed = DeviceActionParser.parse(rawReply)
                val shouldSpeak = settingsStore.speakReplies && parsed.text.isNotBlank()

                _uiState.update {
                    it.copy(
                        partialReply = "",
                        replyText = parsed.text,
                        statusText = if (shouldSpeak && it.phase != VoicePhase.Speaking) {
                            STATUS_PREPARING_SPEECH
                        } else {
                            it.statusText
                        },
                        actionResults = if (parsed.unreadableDeviceBlock && parsed.actions.isEmpty()) {
                            it.actionResults + DeviceActionParser.UNREADABLE_ACTION_NOTE
                        } else {
                            it.actionResults
                        },
                    )
                }

                if (speakSession != null && shouldSpeak && speakSession.hasActiveStream()) {
                    val streamResult = if (parsed.actions.isNotEmpty()) {
                        coroutineScope {
                            val actionsDeferred = async(Dispatchers.IO) {
                                // The user's own words gate destructive actions (see DeviceActionGuards).
                                deviceActions.executeAll(parsed.actions, userUtterance).map { it.text }
                            }
                            val streamDeferred = async {
                                speakSession.finishAndAwait(parsed.text)
                            }
                            val actionChips = actionsDeferred.await()
                            if (actionChips.isNotEmpty()) {
                                _uiState.update { it.copy(actionResults = actionChips) }
                            }
                            streamDeferred.await()
                        }
                    } else {
                        speakSession.finishAndAwait(parsed.text)
                    }

                    if (streamResult == SpeakStreamResult.Stopped) {
                        currentCoroutineContext().ensureActive()
                    }
                    // Part of the reply was heard, so it is not spoken again from the start.
                    speechInterrupted = streamResult == SpeakStreamResult.Interrupted

                    if (streamResult == SpeakStreamResult.Fallback) {
                        _uiState.update { cur ->
                            if (cur.phase == VoicePhase.Speaking) {
                                cur.copy(
                                    phase = VoicePhase.Thinking,
                                    statusText = STATUS_PREPARING_SPEECH,
                                )
                            } else {
                                cur
                            }
                        }
                        fetchTtsFileSafely(parsed.text, timing, speechFile)
                        speechFile.take()?.let { playTtsFileSafely(it, timing) }
                    }
                } else {
                    speakSession?.stop()
                    if (shouldSpeak) {
                        _uiState.update { cur ->
                            if (cur.phase == VoicePhase.Speaking) {
                                cur.copy(
                                    phase = VoicePhase.Thinking,
                                    statusText = STATUS_PREPARING_SPEECH,
                                )
                            } else {
                                cur
                            }
                        }
                    }
                    val actionChips = if (shouldSpeak && parsed.actions.isNotEmpty()) {
                        coroutineScope {
                            val actionsDeferred = async(Dispatchers.IO) {
                                // The user's own words gate destructive actions (see DeviceActionGuards).
                                deviceActions.executeAll(parsed.actions, userUtterance).map { it.text }
                            }
                            val ttsDeferred = async {
                                fetchTtsFileSafely(parsed.text, timing, speechFile)
                            }
                            actionsDeferred.await().also { ttsDeferred.await() }
                        }
                    } else {
                        val chips = if (parsed.actions.isNotEmpty()) {
                            withContext(Dispatchers.IO) {
                                // The user's own words gate destructive actions (see DeviceActionGuards).
                                deviceActions.executeAll(parsed.actions, userUtterance).map { it.text }
                            }
                        } else {
                            emptyList()
                        }
                        if (shouldSpeak) fetchTtsFileSafely(parsed.text, timing, speechFile)
                        chips
                    }

                    if (actionChips.isNotEmpty()) {
                        _uiState.update { it.copy(actionResults = actionChips) }
                    }

                    speechFile.take()?.let { playTtsFileSafely(it, timing) }
                }

                logTiming(timing)

                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Idle,
                        statusText = if (speechInterrupted) STATUS_SPEECH_INTERRUPTED else STATUS_READY,
                        completedExchangeSeq = it.completedExchangeSeq + 1,
                    )
                }
            } catch (e: Exception) {
                speakSession?.stop()
                rethrowIfCancelled(e)
                val message = e.message ?: "Request failed"
                when {
                    replied -> showError(message, canRetry = false)
                    // Anything but a failure known to precede the submit counts as possibly sent.
                    e is HermesException && !e.mayHaveRun -> showError(message, canRetry = true)
                    else -> showError(message + MAY_HAVE_RUN_NOTE, canRetry = false)
                }
            } finally {
                speechFile.discard()
                speakSession?.stop()
                synchronized(playerLock) {
                    if (activeSpeakStream === speakSession) {
                        activeSpeakStream = null
                    }
                }
            }
        }
    }

    /** Streams the reply so far, hiding (possibly partial) hermes-device action blocks. */
    private fun showPartialReply(accumulated: String) {
        val visible = DeviceActionParser.visibleReply(accumulated)
        if (visible.isEmpty()) return
        _uiState.update { cur ->
            if (cur.phase == VoicePhase.Thinking || cur.phase == VoicePhase.Speaking) {
                cur.copy(partialReply = visible)
            } else {
                cur
            }
        }
    }

    private fun showIdle(statusText: String) {
        _uiState.update {
            it.copy(
                phase = VoicePhase.Idle,
                statusText = statusText,
            )
        }
    }

    private fun showError(message: String, canRetry: Boolean) {
        _uiState.update {
            it.copy(
                phase = VoicePhase.Error,
                statusText = "Error",
                error = message,
                canRetry = canRetry,
            )
        }
    }

    /** Fetches TTS audio into [target]; on any failure that silently stays empty and the text shows. */
    private suspend fun fetchTtsFileSafely(text: String, timing: TurnTiming?, target: PendingSpeechFile) = try {
        timing?.mark(TurnMark.SpeakRequested)
        val audio = hermesClient.speak(text)
        timing?.mark(TurnMark.SpeechFetched)
        currentCoroutineContext().ensureActive()
        withContext(Dispatchers.IO) {
            target.write(getApplication<Application>().cacheDir, PHONE_SPEECH_PREFIX, audio)
        }
    } catch (e: Exception) {
        rethrowIfCancelled(e)
    }

    /** Plays a fetched TTS file, entering Speaking only when playback actually starts. */
    private suspend fun playTtsFileSafely(file: File, timing: TurnTiming?) {
        try {
            playAudioFile(file, onStarted = {
                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Speaking,
                        statusText = STATUS_SPEAKING,
                    )
                }
                timing?.mark(TurnMark.PlaybackStarted)
                logTiming(timing)
            })
        } catch (e: Exception) {
            try {
                file.delete()
            } catch (_: Exception) {
            }
            rethrowIfCancelled(e)
        }
    }

    /** Logs a spoken turn once: when its reply starts playing, else when the turn finishes. */
    private fun logTiming(timing: TurnTiming?) {
        timing?.reportOnce()?.let { Log.i(LOG_TAG, it) }
    }

    /** Plays [file] to completion (or error/cancellation), then releases the player and deletes it. */
    private suspend fun playAudioFile(
        file: File,
        onStarted: () -> Unit,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        val player = MediaPlayer()
        val focus = FocusHold.forSpeech(getApplication())
        synchronized(playerLock) {
            activePlayer?.let { releaseQuietly(it) }
            activePlayer = player
        }

        fun releaseAndDeleteFile() {
            synchronized(playerLock) {
                if (activePlayer === player) {
                    activePlayer = null
                }
            }
            focus.release()
            releaseQuietly(player)
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }

        fun finishPlayback() {
            releaseAndDeleteFile()
            if (cont.isActive) {
                cont.resume(Unit)
            }
        }

        cont.invokeOnCancellation { releaseAndDeleteFile() }

        try {
            player.setAudioAttributes(ASSISTANT_SPEECH)
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener { finishPlayback() }
            player.setOnErrorListener { _, _, _ ->
                finishPlayback()
                true
            }
            player.setOnPreparedListener { mp ->
                try {
                    if (cont.isActive) {
                        // Another app taking over (e.g. a call) ends the speech; the text stays.
                        focus.acquire(onLost = ::finishPlayback)
                        mp.start()
                        onStarted()
                    } else {
                        finishPlayback()
                    }
                } catch (_: Exception) {
                    // The player was released or failed meanwhile: this runs on the main looper,
                    // where an exception would take the app down.
                    finishPlayback()
                }
            }
            player.prepareAsync()
        } catch (_: Exception) {
            finishPlayback()
        }
    }

    fun cancelActiveWork() {
        activePreparation?.close()
        activePreparation = null
        activeJob?.cancel()
        activeJob = null
        stopPlayback()
        _uiState.update { cur ->
            if (cur.phase == VoicePhase.Listening || cur.phase == VoicePhase.Speaking) {
                cur.copy(
                    phase = VoicePhase.Idle,
                    statusText = idleStatus(cur.isConfigured),
                )
            } else {
                cur
            }
        }
    }

    private fun stopPlayback() {
        val (playerToRelease, streamToStop) = synchronized(playerLock) {
            val currentPlayer = activePlayer
            activePlayer = null
            val currentStream = activeSpeakStream
            activeSpeakStream = null
            currentPlayer to currentStream
        }
        playerToRelease?.let { releaseQuietly(it) }
        streamToStop?.stop()
    }

    private fun releaseQuietly(player: MediaPlayer) {
        try {
            if (player.isPlaying) {
                player.stop()
            }
        } catch (_: Exception) {
        }
        try {
            player.release()
        } catch (_: Exception) {
        }
    }

    override fun onCleared() {
        cancelActiveWork()
        super.onCleared()
    }

    private companion object {
        const val LOG_TAG = "HermesVoice"
        const val STATUS_READY = "Ready"
        const val STATUS_NOT_CONNECTED = "Not connected"
        const val STATUS_SPEAKING = "Speaking…"
        const val STATUS_WORKING = "Working…"
        const val STATUS_PREPARING_SPEECH = "Preparing speech…"
        const val STATUS_SPEECH_INTERRUPTED = "Speech was interrupted"
        const val MAY_HAVE_RUN_NOTE = " · may already have been sent — tap the mic to ask again"

        fun idleStatus(configured: Boolean): String = if (configured) STATUS_READY else STATUS_NOT_CONNECTED
    }
}
