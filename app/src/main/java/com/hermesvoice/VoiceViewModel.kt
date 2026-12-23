package com.hermesvoice

import android.app.Application
import android.media.MediaPlayer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

    /** Belongs to the recording that is (or is about to be) running; only used on the main thread. */
    private var stopToken = StopToken()
    private var lastPromptForRetry: String? = null
    private val playerLock = Any()
    private var activePlayer: MediaPlayer? = null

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
        if (!settingsStore.isConfigured) {
            refreshConfiguration()
            return
        }
        cancelActiveWork()
        val stop = StopToken()
        stopToken = stop
        activeJob = viewModelScope.launch {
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
            when (result) {
                is RecordingResult.NoSpeech -> showIdle("Didn't hear anything")
                is RecordingResult.Cancelled -> showIdle(STATUS_READY)
                is RecordingResult.Error -> showError(result.message, canRetry = false)
                is RecordingResult.Recorded -> transcribeAndRespond(result.pcm)
            }
        }
    }

    fun submitText(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        if (!settingsStore.isConfigured) {
            refreshConfiguration()
            return
        }
        cancelActiveWork()
        activeJob = viewModelScope.launch {
            runAgentTurn(text)
        }
    }

    fun retry() {
        val last = lastPromptForRetry
        if (last != null) {
            submitText(last)
        } else {
            startListening()
        }
    }

    private suspend fun transcribeAndRespond(pcm: ShortArray) {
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
            hermesClient.transcribe(wavBytes)
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            showError(e.message ?: "Transcription failed", canRetry = false)
            return
        }
        if (transcript.isBlank()) {
            _uiState.update {
                it.copy(
                    phase = VoicePhase.Idle,
                    statusText = "Didn't catch that — try again",
                )
            }
            return
        }
        runAgentTurn(transcript)
    }

    private suspend fun runAgentTurn(userUtterance: String) {
        lastPromptForRetry = userUtterance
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

        try {
            val rawReply = hermesClient.runTurn(
                promptText = Prompts.build(userUtterance),
                onDelta = ::showPartialReply,
                onStatus = { status ->
                    _uiState.update { cur ->
                        if (cur.phase == VoicePhase.Thinking) cur.copy(statusText = status) else cur
                    }
                },
            )

            val parsed = DeviceActionParser.parse(rawReply)
            val actionChips = if (parsed.actions.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    // The user's own words gate destructive actions (see DeviceActionGuards).
                    parsed.actions.map { action -> deviceActions.execute(action, userUtterance).text }
                }
            } else {
                emptyList()
            }

            _uiState.update {
                it.copy(
                    partialReply = "",
                    replyText = parsed.text,
                    actionResults = actionChips,
                )
            }

            if (settingsStore.speakReplies && parsed.text.isNotBlank()) {
                _uiState.update {
                    it.copy(
                        phase = VoicePhase.Speaking,
                        statusText = "Speaking…",
                    )
                }
                speakReplySafely(parsed.text)
            }

            _uiState.update {
                it.copy(
                    phase = VoicePhase.Idle,
                    statusText = STATUS_READY,
                    completedExchangeSeq = it.completedExchangeSeq + 1,
                )
            }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            showError(e.message ?: "Request failed", canRetry = true)
        }
    }

    /** Streams the reply so far, hiding a (possibly partial) hermes-device action block. */
    private fun showPartialReply(accumulated: String) {
        val visible = accumulated.substringBefore("```hermes-device").trim()
        if (visible.isEmpty()) return
        _uiState.update { cur ->
            if (cur.phase == VoicePhase.Thinking) cur.copy(partialReply = visible) else cur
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

    /** Speaks [text] via server TTS; any failure silently falls back to the text on screen. */
    private suspend fun speakReplySafely(text: String) {
        val tempFile = try {
            val audio = hermesClient.speak(text)
            withContext(Dispatchers.IO) {
                val cacheDir = getApplication<Application>().cacheDir
                cacheDir.listFiles { file -> file.name.startsWith(TTS_FILE_PREFIX) }
                    ?.forEach { it.delete() }
                val file = File(cacheDir, "$TTS_FILE_PREFIX${System.currentTimeMillis()}.${audio.extension}")
                file.writeBytes(audio.bytes)
                file
            }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            return
        }

        try {
            playAudioFile(tempFile)
        } catch (e: Exception) {
            rethrowIfCancelled(e)
        }
    }

    /** Plays [file] to completion (or error/cancellation), then releases the player and deletes it. */
    private suspend fun playAudioFile(file: File) = suspendCancellableCoroutine<Unit> { cont ->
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
        val toRelease = synchronized(playerLock) {
            val current = activePlayer
            activePlayer = null
            current
        }
        toRelease?.let { releaseQuietly(it) }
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
        const val STATUS_READY = "Ready"
        const val STATUS_NOT_CONNECTED = "Not connected"
        const val TTS_FILE_PREFIX = "tts_"

        fun idleStatus(configured: Boolean): String = if (configured) STATUS_READY else STATUS_NOT_CONNECTED
    }
}
