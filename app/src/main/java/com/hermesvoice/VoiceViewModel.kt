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
            statusText = if (settingsStore.isConfigured) "Ready" else "Not connected",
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
            val clearExpiredError = configured &&
                cur.phase == VoicePhase.Error &&
                cur.error == HermesClient.SESSION_EXPIRED_MESSAGE
            val status = when {
                !configured -> "Not connected"
                clearExpiredError -> "Ready"
                cur.phase == VoicePhase.Idle && cur.statusText == "Not connected" -> "Ready"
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
            statusText = if (configured) "New conversation" else "Not connected",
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

            when (val result = voiceRecorder.record(onLevel = { level ->
                _uiState.update { cur ->
                    if (cur.phase == VoicePhase.Listening) cur.copy(micLevel = level) else cur
                }
            })) {
                is RecordingResult.NoSpeech -> {
                    _uiState.update {
                        it.copy(
                            phase = VoicePhase.Idle,
                            statusText = "Didn't hear anything",
                            micLevel = 0f,
                        )
                    }
                }
                is RecordingResult.Cancelled -> {
                    _uiState.update {
                        it.copy(
                            phase = VoicePhase.Idle,
                            statusText = "Ready",
                            micLevel = 0f,
                        )
                    }
                }
                is RecordingResult.Error -> {
                    _uiState.update {
                        it.copy(
                            phase = VoicePhase.Error,
                            statusText = "Error",
                            error = result.message,
                            canRetry = false,
                            micLevel = 0f,
                        )
                    }
                }
                is RecordingResult.Recorded -> {
                    _uiState.update {
                        it.copy(
                            phase = VoicePhase.Transcribing,
                            statusText = "Transcribing…",
                            micLevel = 0f,
                        )
                    }
                    try {
                        val wavBytes = withContext(Dispatchers.Default) {
                            WavEncoder.encode(result.pcm, VoiceRecorder.SAMPLE_RATE)
                        }
                        val transcript = hermesClient.transcribe(wavBytes)
                        if (transcript.isBlank()) {
                            _uiState.update {
                                it.copy(
                                    phase = VoicePhase.Idle,
                                    statusText = "Didn't catch that — try again",
                                )
                            }
                            return@launch
                        }
                        runAgentTurn(transcript)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update {
                            it.copy(
                                phase = VoicePhase.Error,
                                statusText = "Error",
                                error = e.message ?: "Transcription failed",
                                canRetry = false,
                            )
                        }
                    }
                }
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
            val prompt = Prompts.build(userUtterance)
            val rawReply = hermesClient.runTurn(
                promptText = prompt,
                onDelta = { accumulated ->
                    val visible = accumulated.substringBefore("```hermes-device").trim()
                    if (visible.isNotEmpty()) {
                        _uiState.update { cur ->
                            if (cur.phase == VoicePhase.Thinking) {
                                cur.copy(partialReply = visible)
                            } else {
                                cur
                            }
                        }
                    }
                },
                onStatus = { status ->
                    _uiState.update { cur ->
                        if (cur.phase == VoicePhase.Thinking) cur.copy(statusText = status) else cur
                    }
                },
            )

            val parsed = DeviceActionParser.parse(rawReply)
            val actionChips = if (parsed.actions.isNotEmpty()) {
                withContext(Dispatchers.IO) {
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
                    statusText = "Ready",
                    completedExchangeSeq = it.completedExchangeSeq + 1,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    phase = VoicePhase.Error,
                    statusText = "Error",
                    error = e.message ?: "Request failed",
                    canRetry = true,
                )
            }
        }
    }

    private suspend fun speakReplySafely(text: String) {
        val tempFile = try {
            val audio = hermesClient.speak(text)
            withContext(Dispatchers.IO) {
                val cacheDir = getApplication<Application>().cacheDir
                cacheDir.listFiles { file -> file.name.startsWith("tts_") }
                    ?.forEach { it.delete() }
                val file = File(cacheDir, "tts_${System.currentTimeMillis()}.${audio.extension}")
                file.writeBytes(audio.bytes)
                file
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall back to showing text silently on any TTS failure.
            return
        }

        try {
            playAudioFile(tempFile)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall back to showing text silently on playback failure.
        }
    }

    private suspend fun playAudioFile(file: File) = suspendCancellableCoroutine<Unit> { cont ->
        val player = MediaPlayer()
        synchronized(playerLock) {
            activePlayer?.let { releaseQuietly(it) }
            activePlayer = player
        }

        fun deleteTempFileQuietly() {
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }

        fun cleanupAndResume() {
            synchronized(playerLock) {
                if (activePlayer === player) {
                    activePlayer = null
                }
            }
            releaseQuietly(player)
            deleteTempFileQuietly()
            if (cont.isActive) {
                cont.resume(Unit)
            }
        }

        cont.invokeOnCancellation {
            synchronized(playerLock) {
                if (activePlayer === player) {
                    activePlayer = null
                }
            }
            releaseQuietly(player)
            deleteTempFileQuietly()
        }

        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener { cleanupAndResume() }
            player.setOnErrorListener { _, _, _ ->
                cleanupAndResume()
                true
            }
            player.setOnPreparedListener { mp ->
                if (cont.isActive) {
                    mp.start()
                } else {
                    cleanupAndResume()
                }
            }
            player.prepareAsync()
        } catch (_: Exception) {
            cleanupAndResume()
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
                    statusText = if (cur.isConfigured) "Ready" else "Not connected",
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
}
