package com.hermesvoice

import android.app.Application
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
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
    val micLevel: Float = 0f,
    val error: String? = null,
    val canRetry: Boolean = false,
    val needsMicPermission: Boolean = false,
    val completedExchangeSeq: Int = 0,
)

class VoiceViewModel(application: Application) : AndroidViewModel(application) {
    val settingsStore = SettingsStore(application)
    private val hermesClient = HermesClient(settingsStore)
    private val voiceRecorder = VoiceRecorder()
    private val deviceActions = DeviceActions(application)

    private val _uiState = MutableStateFlow(
        UiState(
            isConfigured = settingsStore.isConfigured,
            statusText = idleStatus(settingsStore.isConfigured),
        )
    )
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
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

    fun newConversation() {
        cancelActiveWork()
        settingsStore.clearSession()
        lastPromptForRetry = null
        val configured = settingsStore.isConfigured
        _uiState.value = UiState(
            phase = VoicePhase.Idle,
            isConfigured = configured,
            statusText = if (configured) "New conversation" else STATUS_NOT_CONNECTED,
        )
    }

    fun onMicPermissionDenied() {
        _uiState.update {
            it.copy(
                phase = VoicePhase.Idle,
                statusText = "Microphone permission needed",
                needsMicPermission = true,
                micLevel = 0f,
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
                voiceRecorder.requestStopEarly()
            }
            VoicePhase.Speaking -> {
                stopPlayback()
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
        activeJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    phase = VoicePhase.Listening,
                    statusText = "Listening…",
                    error = null,
                    canRetry = false,
                    needsMicPermission = false,
                    micLevel = 0f,
                )
            }

            val result = voiceRecorder.record(onLevel = { level ->
                _uiState.update { cur ->
                    if (cur.phase == VoicePhase.Listening) cur.copy(micLevel = level) else cur
                }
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
                micLevel = 0f,
            )
        }
        val transcript = try {
            val wavBytes = withContext(Dispatchers.Default) {
                WavEncoder.encode(pcm, VoiceRecorder.SAMPLE_RATE)
            }
            hermesClient.transcribe(wavBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
                    parsed.actions.map { action -> deviceActions.execute(action, userUtterance) }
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
                micLevel = 0f,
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
                micLevel = 0f,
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
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }

        try {
            playAudioFile(tempFile)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Plays [file] to completion (or error/cancellation), then releases the player and deletes it. */
    private suspend fun playAudioFile(file: File) = suspendCancellableCoroutine<Unit> { cont ->
        val player = MediaPlayer()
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
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener { finishPlayback() }
            player.setOnErrorListener { _, _, _ ->
                finishPlayback()
                true
            }
            player.setOnPreparedListener { mp ->
                if (cont.isActive) {
                    mp.start()
                } else {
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
            if (cur.phase == VoicePhase.Listening) {
                cur.copy(
                    phase = VoicePhase.Idle,
                    statusText = idleStatus(cur.isConfigured),
                    micLevel = 0f,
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
