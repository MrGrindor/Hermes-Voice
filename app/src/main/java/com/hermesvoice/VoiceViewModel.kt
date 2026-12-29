package com.hermesvoice

import android.Manifest
import android.app.Application
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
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
    SongListening,
    Identifying,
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
    private val songRecorder = SongRecorder(application)
    private val bargeInRecorder = BargeInRecorder(application)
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

    /** Conversation mode must not listen again after the running turn; only used on the main thread. */
    private var conversationEnded = false

    /**
     * Voice barge-in; only used on the main thread. [bargeInJob] listens for speech over the reply.
     * It is a job of its own, not a child of the turn, because it outlives the turn it interrupts:
     * once speech is detected it becomes the [activeJob] (see [takeOverTurn]) and this is null.
     */
    private var bargeInJob: Job? = null

    /** The spoken turn whose reply is audible right now. */
    private var audibleTurn: Job? = null

    /** Listening failed during this turn's reply, so it is not tried again before the next one. */
    private var bargeInUnavailableFor: Job? = null
    private var cardVisible = false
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

    fun onCardShown() {
        cardVisible = true
        // Back (e.g. after a rotation) while the reply is still being spoken.
        audibleTurn?.let(::armBargeIn)
    }

    /** The microphone must neither stay open nor open again out of sight; a reply may finish. */
    fun onCardHidden() {
        cardVisible = false
        disarmBargeIn()
        endConversationLoop()
        if (_uiState.value.phase == VoicePhase.Listening || _uiState.value.phase == VoicePhase.SongListening) {
            cancelActiveWork()
        }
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
                // What was said so far is still answered, but nothing is listened to after it.
                endConversationLoop()
                stopToken.request()
            }
            VoicePhase.SongListening -> {
                // The clip ends here; what was captured is still identified.
                endConversationLoop()
                stopToken.request()
            }
            VoicePhase.Speaking, VoicePhase.Identifying -> {
                cancelActiveWork()
                startListening()
            }
            else -> {
                startListening()
            }
        }
    }

    /** The running turn goes on, but Conversation mode does not listen again after it. */
    fun endConversationLoop() {
        conversationEnded = true
    }

    fun startListening() {
        if (!settingsStore.isConfigured) {
            refreshConfiguration()
            return
        }
        cancelActiveWork()
        beginListening()
    }

    /** Song button: record a clip of the music playing and identify it on the gateway. */
    fun identifySongNow() {
        if (!settingsStore.isConfigured) {
            refreshConfiguration()
            return
        }
        cancelActiveWork()
        conversationEnded = false
        launchTurn { runSongId("What song is this?") }
    }

    /**
     * Starts a listening pass as the new [activeJob]. The caller has cancelled or finished the work
     * before it. [afterExchange] counts the exchange that led to this pass in the same state update,
     * so that no Idle shows in between.
     */
    private fun beginListening(afterExchange: Boolean = false) {
        val timing = TurnTiming(SystemClock::elapsedRealtime)
        val stop = StopToken()
        showListening(stop, afterExchange)
        launchTurn {
            val preparation = TurnPreparation(this, hermesClient)
            activePreparation = preparation
            val transcription = StreamingStt(viewModelScope, hermesClient::openTranscribeStream)
            try {
                transcription.start()
                // Waits (briefly) for a cancelled recording to let go of the microphone.
                val result = voiceRecorder.record(
                    stop,
                    onLevel = ::showMicLevel,
                    onPcm = transcription::feed,
                )
                answerRecording(result, timing, preparation, transcription)
            } finally {
                transcription.cancel()
                finishPreparation(preparation)
            }
        }
    }

    private fun showListening(stop: StopToken, afterExchange: Boolean = false) {
        stopToken = stop
        conversationEnded = false
        _micLevel.value = 0f
        _uiState.update {
            it.copy(
                phase = VoicePhase.Listening,
                statusText = "Listening…",
                error = null,
                canRetry = false,
                needsMicPermission = false,
                completedExchangeSeq = it.completedExchangeSeq + if (afterExchange) 1 else 0,
            )
        }
    }

    private fun showMicLevel(level: Float) {
        val phase = _uiState.value.phase
        if (phase == VoicePhase.Listening || phase == VoicePhase.SongListening) _micLevel.value = level
    }

    /** Returns whether to listen again, see [runAgentTurn]. */
    private suspend fun answerRecording(
        result: RecordingResult,
        timing: TurnTiming,
        preparation: TurnPreparation,
        transcription: StreamingStt? = null,
    ): Boolean {
        timing.mark(TurnMark.Recorded)
        return when (result) {
            is RecordingResult.NoSpeech -> {
                preparation.close()
                showIdle("Didn't hear anything")
                false
            }
            is RecordingResult.Cancelled -> {
                preparation.close()
                showIdle(STATUS_READY)
                false
            }
            is RecordingResult.Error -> {
                preparation.close()
                showError(result.message, canRetry = false)
                false
            }
            is RecordingResult.Recorded -> transcribeAndRespond(result.pcm, timing, preparation, transcription)
        }
    }

    private fun finishPreparation(preparation: TurnPreparation) {
        preparation.close()
        if (activePreparation === preparation) activePreparation = null
    }

    /** The reply of the spoken [turn] can be heard now, so the user may talk over it. */
    private fun onSpeechAudible(turn: Job) {
        // Posted from the playback thread: the turn may be over, or its speech paused, by now.
        if (!turn.isActive || _uiState.value.phase != VoicePhase.Speaking) return
        audibleTurn = turn
        armBargeIn(turn)
    }

    /** Does nothing when the audible reply is another turn's. */
    private fun onSpeechSilent(turn: Job) {
        if (audibleTurn !== turn) return
        audibleTurn = null
        disarmBargeIn()
    }

    /**
     * Starts listening for speech over the reply of [turn]; without the permission, or with
     * "Interrupt by talking" off in Settings, it just does not.
     */
    private fun armBargeIn(turn: Job) {
        if (!settingsStore.interruptByTalking) return
        if (bargeInJob?.isActive == true || bargeInUnavailableFor === turn) return
        if (!cardVisible || !turn.isActive) return
        if (!getApplication<Application>().hasPermission(Manifest.permission.RECORD_AUDIO)) return
        // Lazy: the job must be known before its body can run.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val listenAgain = listenForBargeIn(turn)
            // As in launchTurn: nothing may suspend from here on.
            if (listenAgain && isActive) beginListening(afterExchange = true)
        }
        bargeInJob = job
        job.start()
    }

    private fun disarmBargeIn() {
        bargeInJob?.cancel()
        bargeInJob = null
    }

    /**
     * Listens while the reply of [turn] is spoken. Speech over it ends that turn, and this job goes
     * on as the next one. Returns whether to listen again, see [runAgentTurn].
     */
    private suspend fun CoroutineScope.listenForBargeIn(turn: Job): Boolean {
        for (attempt in 0 until BARGE_IN_ARM_ATTEMPTS) {
            val stop = StopToken()
            var newTiming: TurnTiming? = null
            var newPreparation: TurnPreparation? = null
            try {
                val result = bargeInRecorder.listen(
                    stop,
                    onSpeechDetected = {
                        newTiming = TurnTiming(SystemClock::elapsedRealtime)
                        takeOverTurn(coroutineContext.job, stop)
                        newPreparation = TurnPreparation(this, hermesClient).also { activePreparation = it }
                    },
                    onLevel = ::showMicLevel,
                )
                val timing = newTiming
                val preparation = newPreparation
                if (timing != null && preparation != null) {
                    return answerRecording(result, timing, preparation)
                }
                // Not cancelled, yet nothing was detected: the microphone could not be used (e.g.
                // still busy for a moment). Retried briefly; a permanent failure stays off.
                val retry = result is RecordingResult.Error && attempt < BARGE_IN_ARM_ATTEMPTS - 1 &&
                    turn.isActive && audibleTurn === turn && _uiState.value.phase == VoicePhase.Speaking
                if (retry) {
                    delay(BARGE_IN_RETRY_MS)
                    continue
                }
                bargeInUnavailableFor = turn
                Log.i(LOG_TAG, "barge-in: unavailable")
                return false
            } finally {
                newPreparation?.let(::finishPreparation)
            }
        }
        return false
    }

    /**
     * Stops the speech and the turn it belongs to, like a mic tap, and makes [job], the barge-in
     * recording that is already running, the [activeJob]: from here on it is cancelled as such.
     */
    private fun takeOverTurn(job: Job, stop: StopToken) {
        bargeInJob = null // first, so that cancelActiveWork leaves the recording alone
        cancelActiveWork()
        activeJob = job
        showListening(stop)
    }

    /**
     * Runs [turn] as the [activeJob]. When it returns true, the next listening pass follows as a job
     * of its own: a sibling in [viewModelScope], not a child, started once the turn has released
     * everything. It skips [cancelActiveWork], which would cancel the job that is starting it.
     */
    private fun launchTurn(turn: suspend CoroutineScope.() -> Boolean) {
        activeJob = viewModelScope.launch {
            val listenAgain = turn()
            // Nothing may suspend from here on: a tap in between would be lost.
            if (listenAgain && isActive) beginListening(afterExchange = true)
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
        conversationEnded = false
        launchTurn {
            runAgentTurn(text, timing = if (spoken) TurnTiming(SystemClock::elapsedRealtime) else null)
        }
    }

    /** Returns whether to listen again, see [runAgentTurn]. */
    private suspend fun transcribeAndRespond(
        pcm: ShortArray,
        timing: TurnTiming,
        preparation: TurnPreparation,
        transcription: StreamingStt? = null,
    ): Boolean {
        _uiState.update {
            it.copy(
                phase = VoicePhase.Transcribing,
                statusText = "Transcribing…",
            )
        }
        val transcript = try {
            val streamed = transcription?.finish()
            if (streamed is TranscribeOutcome.Transcript) {
                streamed.text.also { timing.mark(TurnMark.Transcribed) }
            } else {
                val wavBytes = withContext(Dispatchers.Default) {
                    WavEncoder.encode(pcm, VoiceRecorder.SAMPLE_RATE)
                }
                hermesClient.transcribe(wavBytes).also { timing.mark(TurnMark.Transcribed) }
            }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            preparation.close()
            showError(e.message ?: "Transcription failed", canRetry = false)
            return false
        }
        if (transcript.isBlank()) {
            preparation.close()
            _uiState.update {
                it.copy(
                    phase = VoicePhase.Idle,
                    statusText = "Didn't catch that — try again",
                )
            }
            return false
        }
        if (settingsStore.continuousConversation && ConversationLoop.isEndPhrase(transcript)) {
            preparation.close()
            showIdle(STATUS_CONVERSATION_ENDED)
            return false
        }
        // "What song is this?" is answered by the app itself (record + gateway song ID), not by the agent.
        if (SongIdIntent.isSongRequest(transcript)) {
            preparation.close()
            return runSongId(transcript)
        }
        return runAgentTurn(transcript, timing, preparation)
    }

    /**
     * Records a clip of the music playing and asks the gateway's `songid` plugin what it is.
     * Never listens again afterwards (returns false); the result fills userText/replyText.
     */
    private suspend fun runSongId(userUtterance: String): Boolean {
        val listenStartedAt = SystemClock.elapsedRealtime()
        val stop = StopToken()
        stopToken = stop
        _micLevel.value = 0f
        _uiState.update {
            it.copy(
                phase = VoicePhase.SongListening,
                statusText = "Listening for music…",
                userText = userUtterance,
                partialReply = "",
                replyText = "",
                actionResults = emptyList(),
                error = null,
                canRetry = false,
                needsMicPermission = false,
            )
        }
        // Warm DNS/TCP/TLS for the identify request while the 12 s clip records (best effort; the
        // request itself still refreshes and retries on its own).
        viewModelScope.launch(Dispatchers.IO) {
            try {
                hermesClient.warmConnection()
            } catch (e: Exception) {
                rethrowIfCancelled(e)
            }
        }
        val result = songRecorder.record(stop, onLevel = ::showMicLevel)
        val listenMs = SystemClock.elapsedRealtime() - listenStartedAt
        if (result !is RecordingResult.Recorded) {
            when (result) {
                is RecordingResult.Cancelled -> showIdle("Cancelled")
                is RecordingResult.NoSpeech -> showIdle("That was too short — play the song and try again")
                is RecordingResult.Error -> showError(result.message, canRetry = false)
                is RecordingResult.Recorded -> Unit
            }
            return false
        }
        val pcm = result.pcm

        _uiState.update {
            it.copy(
                phase = VoicePhase.Identifying,
                statusText = "Identifying song…",
            )
        }
        val identifyStartedAt = SystemClock.elapsedRealtime()
        val wavBytes = withContext(Dispatchers.Default) {
            WavEncoder.encode(pcm, VoiceRecorder.SAMPLE_RATE)
        }
        val songId = try {
            hermesClient.identifySong(wavBytes)
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            Log.i(
                LOG_TAG,
                "song id: listen=${listenMs}ms identify=${SystemClock.elapsedRealtime() - identifyStartedAt}ms " +
                    "source=error bytes=${wavBytes.size}",
            )
            val message = (e as? HermesException)?.message ?: "Song recognition failed — try again"
            showError(message, canRetry = false)
            return false
        }
        val identifyMs = SystemClock.elapsedRealtime() - identifyStartedAt

        return when (songId) {
            is SongIdResult.NoMatch -> {
                Log.i(LOG_TAG, "song id: listen=${listenMs}ms identify=${identifyMs}ms source=none bytes=${wavBytes.size}")
                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Idle,
                        statusText = "Couldn't recognise that song — try again with the music playing",
                        replyText = "",
                    )
                }
                false
            }
            is SongIdResult.Match -> {
                val sourceWord = songId.source.takeIf { it == "shazam" || it == "genius" || it == "deezer" }
                    ?: "unknown"
                Log.i(
                    LOG_TAG,
                    "song id: listen=${listenMs}ms identify=${identifyMs}ms source=$sourceWord bytes=${wavBytes.size}",
                )
                val secondLine = when {
                    songId.album != null && songId.year != null -> "${songId.album} (${songId.year})"
                    songId.album != null -> songId.album
                    songId.year != null -> songId.year
                    else -> null
                }
                val display = if (secondLine == null) {
                    "${songId.title} — ${songId.artist}"
                } else {
                    "${songId.title} — ${songId.artist}\n$secondLine"
                }
                val spoken = buildString {
                    append("That's \"${songId.title}\" by ${songId.artist}")
                    if (songId.album != null) append(", from ${songId.album}")
                    append('.')
                }
                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Idle,
                        statusText = "Identified",
                        replyText = display,
                        error = null,
                        completedExchangeSeq = it.completedExchangeSeq + 1,
                    )
                }
                if (settingsStore.speakReplies) {
                    // Typed-turn helpers: one TTS clip, no stream and no barge-in; a failure is silent.
                    val speechFile = PendingSpeechFile()
                    try {
                        fetchTtsFileSafely(spoken, timing = null, target = speechFile)
                        val file = speechFile.take()
                        if (file != null) {
                            playTtsFileSafely(file, timing = null, turn = currentCoroutineContext().job)
                        }
                    } finally {
                        speechFile.discard()
                    }
                }
                // Playback showed Speaking while audible; settle back to the result.
                _uiState.update { it.copy(phase = VoicePhase.Idle, statusText = "Identified") }
                false
            }
        }
    }

    /**
     * [timing] belongs to a spoken turn; null when the text was typed. Returns true when Conversation
     * mode goes on: the caller must then start the next listening pass, which also counts this
     * exchange; the state is left as it was. Otherwise the final state is already shown.
     */
    private suspend fun runAgentTurn(
        userUtterance: String,
        timing: TurnTiming?,
        preparation: TurnPreparation? = null,
    ): Boolean {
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
        // The status to settle with, or null when the turn failed or was dropped.
        val completedStatus: String? = coroutineScope {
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
                            viewModelScope.launch { onSpeechAudible(turnJob) }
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
                            viewModelScope.launch { onSpeechSilent(turnJob) }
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
                            viewModelScope.launch { onSpeechSilent(turnJob) }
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
                            viewModelScope.launch { onSpeechAudible(turnJob) }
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
                // Screen context (Settings → Screen context): the text of the last screen that was
                // not our own UI, when the accessibility service is connected and it is fresh.
                val prompt = Prompts.build(
                    userUtterance,
                    ScreenContext.blockForPrompt(
                        SystemClock.elapsedRealtime(),
                        settingsStore.screenContext,
                        HermesScreenService.active,
                    ),
                )
                val prepared = preparation?.awaitAndTake()
                val guard = TurnGuard(settingsStore)
                // One incremental renderer per turn: each delta feeds only the new suffix of the reply.
                var replyStream = VisibleReplyStream()
                var seenReplyLength = 0
                val rawReply = hermesClient.runTurn(
                    promptText = prompt,
                    onDelta = { accumulated ->
                        if (accumulated.length < seenReplyLength) {
                            // The reply started over within this turn.
                            replyStream = VisibleReplyStream()
                            seenReplyLength = 0
                        }
                        replyStream.append(accumulated.substring(seenReplyLength))
                        seenReplyLength = accumulated.length
                        showPartialReply(replyStream.visible())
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
                    return@coroutineScope null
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
                    // A stop here (the job is still active) means audio focus went to another app.
                    speechInterrupted = streamResult == SpeakStreamResult.Interrupted ||
                        streamResult == SpeakStreamResult.Stopped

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
                        speechFile.take()?.let {
                            speechInterrupted = speechInterrupted || playTtsFileSafely(it, timing, turnJob)
                        }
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

                    speechFile.take()?.let {
                        speechInterrupted = speechInterrupted || playTtsFileSafely(it, timing, turnJob)
                    }
                }

                logTiming(timing)

                if (speechInterrupted) STATUS_SPEECH_INTERRUPTED else STATUS_READY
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
                null
            } finally {
                onSpeechSilent(turnJob)
                speechFile.discard()
                speakSession?.stop()
                synchronized(playerLock) {
                    if (activeSpeakStream === speakSession) {
                        activeSpeakStream = null
                    }
                }
            }
        }

        // Decided only now that the speech has let go of everything, so a Stop until here counts.
        val listenAgain = ConversationLoop.shouldContinueAfterTurn(
            enabled = settingsStore.continuousConversation,
            spoken = timing != null,
            // A reply cut off by another app (focus loss) must not reopen the microphone right away.
            completed = completedStatus != null && completedStatus != STATUS_SPEECH_INTERRUPTED,
            ended = conversationEnded,
            configured = settingsStore.isConfigured,
        )
        if (completedStatus != null && !listenAgain) {
            _uiState.update {
                it.copy(
                    phase = VoicePhase.Idle,
                    statusText = completedStatus,
                    completedExchangeSeq = it.completedExchangeSeq + 1,
                )
            }
        }
        return listenAgain
    }

    /** Streams the reply so far, hiding (possibly partial) hermes-device action blocks. */
    private fun showPartialReply(visible: String) {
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

    /**
     * Plays a fetched TTS file, entering Speaking only when playback actually starts. Returns true
     * when audio focus was lost mid-reply (another app took over), so it is not treated as complete.
     */
    private suspend fun playTtsFileSafely(file: File, timing: TurnTiming?, turn: Job): Boolean {
        try {
            return playAudioFile(file, onStarted = {
                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Speaking,
                        statusText = STATUS_SPEAKING,
                    )
                }
                timing?.mark(TurnMark.PlaybackStarted)
                logTiming(timing)
                if (timing != null) onSpeechAudible(turn) // typed turns have no barge-in
            })
        } catch (e: Exception) {
            try {
                file.delete()
            } catch (_: Exception) {
            }
            rethrowIfCancelled(e)
            return false
        } finally {
            onSpeechSilent(turn)
        }
    }

    /** Logs a spoken turn once: when its reply starts playing, else when the turn finishes. */
    private fun logTiming(timing: TurnTiming?) {
        timing?.reportOnce()?.let { Log.i(LOG_TAG, it) }
    }

    /**
     * Plays [file] to completion (or error/cancellation), then releases the player and deletes it.
     * Returns true when audio focus was lost mid-reply.
     */
    private suspend fun playAudioFile(
        file: File,
        onStarted: () -> Unit,
    ) = suspendCancellableCoroutine<Boolean> { cont ->
        val player = MediaPlayer()
        val focus = FocusHold.forSpeech(getApplication())
        var focusLost = false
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
                cont.resume(focusLost)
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
                        focus.acquire(onLost = {
                            focusLost = true
                            finishPlayback()
                        })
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
        audibleTurn = null
        disarmBargeIn()
        activePreparation?.close()
        activePreparation = null
        activeJob?.cancel()
        activeJob = null
        stopPlayback()
        _uiState.update { cur ->
            if (cur.phase == VoicePhase.Listening || cur.phase == VoicePhase.Speaking ||
                cur.phase == VoicePhase.SongListening || cur.phase == VoicePhase.Identifying
            ) {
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
        const val STATUS_CONVERSATION_ENDED = "Conversation ended"
        const val STATUS_SPEECH_INTERRUPTED = "Speech was interrupted"
        const val MAY_HAVE_RUN_NOTE = " · may already have been sent — tap the mic to ask again"
        const val BARGE_IN_ARM_ATTEMPTS = 3
        const val BARGE_IN_RETRY_MS = 200L

        fun idleStatus(configured: Boolean): String = if (configured) STATUS_READY else STATUS_NOT_CONNECTED
    }
}
