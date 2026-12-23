package com.hermesvoice.car

import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.car.app.CarContext
import androidx.core.content.ContextCompat
import com.hermesvoice.CarMicService
import com.hermesvoice.DeviceActionParser
import com.hermesvoice.DeviceActions
import com.hermesvoice.HermesClient
import com.hermesvoice.Prompts
import com.hermesvoice.R
import com.hermesvoice.RecordingResult
import com.hermesvoice.SettingsStore
import com.hermesvoice.StopToken
import com.hermesvoice.VoiceRecorder
import com.hermesvoice.WavEncoder
import com.hermesvoice.rethrowIfCancelled
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

enum class CarPhase { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

data class CarUiState(
    val phase: CarPhase = CarPhase.IDLE,
    val userText: String = "",
    val replyText: String = "",
    val actionText: String = "",
    val note: String = "",
    val hint: String = "",
    /** Live caption while SPEAKING: the part of [replyText] already spoken; "" otherwise. */
    val spokenText: String = "",
)

class CarVoiceController(context: CarContext) {
    private val carContext = context
    private val appContext = context.applicationContext
    private val settings = SettingsStore(appContext)
    private val client = HermesClient(settings)
    private val recorder = VoiceRecorder(appContext)
    private val deviceActions = DeviceActions(appContext)
    /** NOTE_CAR_MIC_SILENT: shown instead of [NOTE_NO_SPEECH] when the car-mic stream was silent. */
    private val noteCarMicSilent: String = appContext.getString(R.string.car_note_car_mic_silent)
    private val carMicRecorder: CarMicRecorder? by lazy {
        // CarAudioRecord is car API 5+. Take the car's own microphone when the host offers one;
        // only fall back to the phone microphone (and its foreground-service rule) when it doesn't.
        if (carContext.carAppApiLevel >= 5) CarMicRecorder(carContext, appContext) else null
    }
    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> Log.w(LOG_TAG, "car voice coroutine failed", e) }
    )

    var state: CarUiState = CarUiState(
        phase = CarPhase.IDLE,
        hint = if (!settings.isConfigured) HINT_NOT_CONNECTED else HINT_READY,
    )
        private set

    var onStateChanged: (() -> Unit)? = null

    private var activeJob: Job? = null

    /** Belongs to the recording that is (or is about to be) running; only used on the main thread. */
    private var stopToken = StopToken()
    private var previousJob: Job? = null
    private val playerLock = Any()
    private var activePlayer: MediaPlayer? = null
    private var activeFocus: AudioFocusRequest? = null
    private val audioManager: AudioManager? by lazy {
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var captionTicker: Runnable? = null

    fun onTalk() {
        when (state.phase) {
            CarPhase.LISTENING -> {
                stopToken.request()
            }
            CarPhase.THINKING -> Unit
            CarPhase.SPEAKING -> {
                cancelActiveJobAndPlayback()
                startListening()
            }
            CarPhase.IDLE, CarPhase.ERROR -> startListening()
        }
    }

    fun startListening() {
        if (!settings.isConfigured) {
            cancelActiveJobAndPlayback()
            updateState {
                it.copy(
                    phase = CarPhase.ERROR,
                    hint = HINT_NOT_CONNECTED,
                    note = "",
                )
            }
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            cancelActiveJobAndPlayback()
            updateState {
                it.copy(
                    phase = CarPhase.ERROR,
                    hint = HINT_MIC_NEEDED,
                    note = "",
                )
            }
            return
        }

        cancelActiveJobAndPlayback()
        val jobToJoin = previousJob
        previousJob = null
        val stop = StopToken()
        stopToken = stop

        updateState {
            it.copy(
                phase = CarPhase.LISTENING,
                replyText = "",
                actionText = "",
                note = "",
                hint = HINT_READY,
                spokenText = "",
            )
        }

        activeJob = scope.launch {
            // Wait only briefly for a cancelled turn to let go of the microphone; one still
            // being stopped on the server must not hold "Listening…" hostage.
            if (jobToJoin != null) {
                withTimeoutOrNull(JOIN_TIMEOUT_MS) { jobToJoin.join() }
            }
            try {
                // The car's own microphone first (CarAudioRecord): no phone microphone, no
                // foreground-service toggle. Only when the host has none does the phone
                // microphone come in - and Android only gives a background app sound from it
                // while the microphone foreground service is already running.
                val carOutcome = carMicRecorder?.record(stop)
                val silentStream = carOutcome is CarMicOutcome.Result && carOutcome.silentStream
                val result = if (carOutcome is CarMicOutcome.Result) {
                    carOutcome.result
                } else if (!CarMicService.active) {
                    updateState {
                        it.copy(
                            phase = CarPhase.ERROR,
                            hint = HINT_CAR_MIC_OFF,
                            note = "",
                        )
                    }
                    return@launch
                } else {
                    // Takes its own audio focus; the car recorder has given its focus back by now.
                    recorder.record(stop)
                }
                when (result) {
                    is RecordingResult.NoSpeech -> {
                        updateState {
                            it.copy(
                                phase = CarPhase.IDLE,
                                // A dead car-mic stream (e.g. the host fell back to a phone mic
                                // that records silence) says so instead of blaming the driver.
                                note = CarMicNotes.noSpeechNote(silentStream, NOTE_NO_SPEECH, noteCarMicSilent),
                            )
                        }
                    }
                    is RecordingResult.Cancelled -> {
                        updateState {
                            it.copy(
                                phase = CarPhase.IDLE,
                                note = "",
                            )
                        }
                    }
                    is RecordingResult.Error -> {
                        updateState {
                            it.copy(
                                phase = CarPhase.ERROR,
                                note = result.message,
                            )
                        }
                    }
                    is RecordingResult.Recorded -> {
                        updateState { it.copy(phase = CarPhase.THINKING) }
                        val wav = withContext(Dispatchers.Default) {
                            WavEncoder.encode(result.pcm, VoiceRecorder.SAMPLE_RATE)
                        }
                        val transcript = client.transcribe(wav)
                        if (transcript.isBlank()) {
                            updateState {
                                it.copy(
                                    phase = CarPhase.IDLE,
                                    note = NOTE_DIDNT_CATCH,
                                )
                            }
                        } else {
                            runAgentTurn(transcript.trim())
                        }
                    }
                }
            } catch (e: Exception) {
                rethrowIfCancelled(e)
                updateState {
                    it.copy(
                        phase = CarPhase.ERROR,
                        note = e.message ?: "Request failed",
                    )
                }
            }
        }
    }

    private suspend fun runAgentTurn(utterance: String) {
        updateState {
            it.copy(
                phase = CarPhase.THINKING,
                userText = utterance,
                replyText = "",
                actionText = "",
                note = "",
                spokenText = "",
            )
        }

        val rawReply = client.runTurn(Prompts.build(utterance))
        currentCoroutineContext().ensureActive()
        val parsed = DeviceActionParser.parse(rawReply)
        val results = if (parsed.actions.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                parsed.actions.map { deviceActions.execute(it, utterance) }
            }
        } else {
            emptyList()
        }
        val actionSummary = CarTexts.actionSummary(results)

        updateState {
            it.copy(
                replyText = parsed.text,
                actionText = actionSummary,
            )
        }

        if (parsed.text.isNotBlank()) {
            updateState { it.copy(phase = CarPhase.SPEAKING, spokenText = "") }
            playTtsSafely(parsed.text)
        }

        updateState { it.copy(phase = CarPhase.IDLE, spokenText = "") }
    }

    private suspend fun playTtsSafely(text: String) {
        val tempFile = try {
            val audio = client.speak(text)
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.IO) {
                val cacheDir = appContext.cacheDir
                cacheDir.listFiles { file -> file.name.startsWith(TTS_FILE_PREFIX) }
                    ?.forEach { it.delete() }
                val file = File(cacheDir, "$TTS_FILE_PREFIX${System.currentTimeMillis()}.${audio.extension}")
                file.writeBytes(audio.bytes)
                file
            }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            // The reply text stays on screen; say why it is silent. Never the reply text or tokens.
            Log.w(LOG_TAG, "car TTS fetch failed: ${describe(e)}")
            return
        }

        try {
            playAudioFile(tempFile, text)
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            // The text reply remains shown.
            Log.w(LOG_TAG, "car TTS playback failed: ${describe(e)}")
        }
    }

    /**
     * Plays [file] and keeps [CarUiState.spokenText] in step with playback. Runs on the main
     * thread, so the player callbacks and the caption ticker share the main looper.
     */
    private suspend fun playAudioFile(file: File, text: String) = suspendCancellableCoroutine<Unit> { cont ->
        val player = MediaPlayer()
        synchronized(playerLock) {
            activePlayer?.let { releaseQuietly(it) }
            activePlayer = player
        }

        fun releaseOwned() {
            stopCaptionTicker()
            val owned = synchronized(playerLock) {
                if (activePlayer === player) {
                    activePlayer = null
                    true
                } else {
                    false
                }
            }
            // A newer reply's player (and focus) is not ours to give back.
            if (owned) abandonPlaybackFocus()
            releaseQuietly(player)
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }

        fun finish() {
            releaseOwned()
            if (cont.isActive) {
                cont.resume(Unit)
            }
        }

        cont.invokeOnCancellation { releaseOwned() }

        try {
            player.setAudioAttributes(TTS_ATTRIBUTES)
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener {
                Log.i(LOG_TAG, "car TTS playback ended")
                finish()
            }
            player.setOnErrorListener { _, what, extra ->
                Log.w(LOG_TAG, "car TTS MediaPlayer error what=$what extra=$extra")
                finish()
                true
            }
            player.setOnPreparedListener { mp ->
                try {
                    if (cont.isActive) {
                        requestPlaybackFocus()
                        mp.start()
                        Log.i(LOG_TAG, "car TTS playback started (${mp.duration} ms)")
                        startCaptionTicker(mp, text)
                    } else {
                        finish()
                    }
                } catch (e: Exception) {
                    // The player was released or failed meanwhile: this runs on the main looper,
                    // where an exception would take the app down.
                    Log.w(LOG_TAG, "car TTS start failed: ${describe(e)}")
                    finish()
                }
            }
            player.prepareAsync()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "car TTS prepare failed: ${describe(e)}")
            finish()
        }
    }

    /**
     * Transient, may-duck focus for the reply: the car's music (captured from the phone by the
     * host) ducks while Hermes speaks. Given back by [abandonPlaybackFocus] on every exit path.
     */
    private fun requestPlaybackFocus() {
        val am = audioManager ?: return
        abandonPlaybackFocus()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(TTS_ATTRIBUTES)
            .build()
        val granted = try {
            am.requestAudioFocus(request)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "car TTS audio focus request failed: ${describe(e)}")
            return
        }
        // Held even when not granted (abandoning an ungranted request is harmless); the reply
        // still plays, just without ducking.
        synchronized(playerLock) { activeFocus = request }
        if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(LOG_TAG, "car TTS audio focus not granted ($granted); playing without ducking")
        }
    }

    private fun abandonPlaybackFocus() {
        val request = synchronized(playerLock) {
            val current = activeFocus
            activeFocus = null
            current
        } ?: return
        try {
            audioManager?.abandonAudioFocusRequest(request)
        } catch (_: Exception) {
        }
    }

    private fun startCaptionTicker(player: MediaPlayer, text: String) {
        stopCaptionTicker()
        val ticker = object : Runnable {
            override fun run() {
                if (captionTicker !== this) return
                val caption = try {
                    CarTexts.spokenPrefix(text, player.currentPosition, player.duration)
                } catch (_: IllegalStateException) {
                    return // player already released
                }
                if (state.phase == CarPhase.SPEAKING && caption != state.spokenText) {
                    updateState { it.copy(spokenText = caption) }
                }
                mainHandler.postDelayed(this, CAPTION_TICK_MS)
            }
        }
        captionTicker = ticker
        ticker.run()
    }

    private fun stopCaptionTicker() {
        captionTicker?.let { mainHandler.removeCallbacks(it) }
        captionTicker = null
    }

    fun newConversation() {
        cancelActive()
        settings.clearSession()
        updateState {
            it.copy(
                phase = CarPhase.IDLE,
                userText = "",
                replyText = "",
                actionText = "",
                spokenText = "",
                note = NOTE_NEW_CONVERSATION,
                hint = if (!settings.isConfigured) HINT_NOT_CONNECTED else HINT_READY,
            )
        }
    }

    fun cancelActive() {
        cancelActiveJobAndPlayback()
        updateState {
            it.copy(
                phase = CarPhase.IDLE,
                note = "",
                spokenText = "",
            )
        }
    }

    fun close() {
        onStateChanged = null
        cancelActive()
        scope.cancel()
    }

    private fun cancelActiveJobAndPlayback() {
        val current = activeJob
        if (current != null) {
            current.cancel()
            previousJob = current
            activeJob = null
        }
        stopPlayback()
    }

    private fun stopPlayback() {
        stopCaptionTicker()
        val toRelease = synchronized(playerLock) {
            val current = activePlayer
            activePlayer = null
            current
        }
        abandonPlaybackFocus()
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

    private fun updateState(transform: (CarUiState) -> CarUiState) {
        state = transform(state)
        notifyStateChanged()
    }

    private fun notifyStateChanged() {
        onStateChanged?.invoke()
    }

    companion object {
        private const val LOG_TAG = "HermesVoice"

        /**
         * The reply plays as media speech, not USAGE_ASSISTANT: Car App Library hosts without
         * root/Shizuku (AARE's screen-capture method, Gearslip) copy the phone's audio to the car
         * with playback capture matching only MEDIA/GAME/UNKNOWN usages, so assistant-usage audio
         * never reaches the car. See docs/SPEC-car.md, "Car audio routing".
         */
        private val TTS_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        /** Exception type and (server-side) message for the log, kept to one short line. */
        private fun describe(e: Throwable): String {
            val message = e.message?.replace('\n', ' ')?.take(160)
            return if (message.isNullOrBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $message"
        }
        private const val JOIN_TIMEOUT_MS = 400L
        private const val TTS_FILE_PREFIX = "cartts_"
        private const val CAPTION_TICK_MS = 250L
        const val HINT_NOT_CONNECTED =
            "Not connected — open Hermes Voice on your phone → Settings → Connect, then reopen Hermes."
        const val HINT_READY = "Tap Talk and ask Hermes."
        const val HINT_MIC_NEEDED =
            "Microphone permission needed — open Hermes Voice on your phone and allow the microphone."
        const val HINT_CAR_MIC_OFF =
            "Car mic is off — open Hermes Voice on your phone → Settings → turn on Car mic, then tap Talk."
        private const val NOTE_NO_SPEECH = "Didn't hear anything — tap Talk and try again."
        private const val NOTE_DIDNT_CATCH = "Didn't catch that — try again."
        private const val NOTE_NEW_CONVERSATION = "New conversation"
    }
}
