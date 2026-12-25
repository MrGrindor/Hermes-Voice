package com.hermesvoice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Listens on the phone microphone while a reply is played, and records the utterance that talks
 * over it. Holds no audio focus while listening (the playback does); once speech is detected it
 * takes the recording focus, so another app taking over still ends the recording.
 */
internal class BargeInRecorder(private val context: Context) {
    /**
     * Runs until an utterance was recorded or the caller is cancelled, which lets go of the
     * microphone at once. [onSpeechDetected] is called on the main thread as soon as speech is
     * detected, while recording goes on; the caller then stops the playback. From then on [stop]
     * ends the recording, keeping what was captured, and [onLevel] gets the microphone level.
     *
     * An error without a preceding [onSpeechDetected] means that listening was not possible.
     */
    suspend fun listen(
        stop: StopToken,
        onSpeechDetected: () -> Unit,
        onLevel: (Float) -> Unit = {},
    ): RecordingResult = withContext(Dispatchers.IO) {
        VoiceRecorder.micGate.hold(busy = { RecordingResult.Error("Microphone is still busy — try again") }) {
            record(stop, onSpeechDetected, onLevel)
        }
    }

    private suspend fun record(
        stop: StopToken,
        onSpeechDetected: () -> Unit,
        onLevel: (Float) -> Unit,
    ): RecordingResult {
        val recorder = openMicrophone() ?: return RecordingResult.Error("Could not start microphone")
        val effects = ArrayList<AudioEffect>()
        val capture = BargeInCapture()
        val assembler = PcmFrameAssembler(VoiceRecorder.CHUNK_SAMPLES)
        val readBuf = ShortArray(VoiceRecorder.CHUNK_SAMPLES)
        // Only after the trigger: the playback's focus is released then, and a call must still
        // end the recording.
        val focus = FocusHold.forRecording(context)
        val focusLost = AtomicBoolean(false)
        var focusHeld = false

        fun finish(): RecordingResult {
            val pcm = capture.utterance(remainder = assembler.flush())
            return if (pcm.isEmpty()) RecordingResult.NoSpeech else RecordingResult.Recorded(pcm)
        }

        suspend fun CoroutineScope.readUntilDone(): RecordingResult {
            while (isActive) {
                val read = recorder.read(readBuf, 0, readBuf.size)
                if (focusLost.get()) return RecordingResult.Cancelled
                if (read < 0) return RecordingResult.Error("Microphone read failed ($read)")
                for (frame in assembler.append(readBuf, read)) {
                    val step = capture.onFrame(frame)
                    if (step == BargeInCapture.Step.TRIGGERED) {
                        // Audio that arrives meanwhile waits in the recorder's buffer.
                        withContext(Dispatchers.Main) { onSpeechDetected() }
                        if (!focusHeld) {
                            focusHeld = true
                            focus.acquire { focusLost.set(true) }
                        }
                    }
                    if (step != BargeInCapture.Step.WAITING) onLevel(VoiceRecorder.levelOf(frame))
                    if (step == BargeInCapture.Step.DONE) return finish()
                }
                if (stop.isRequested) return finish()
            }
            return RecordingResult.Cancelled
        }

        try {
            // Without the echo canceller the reply's own voice would trigger it: no barge-in then.
            if (!addEffect(effects) { AcousticEchoCanceler.create(recorder.audioSessionId) }) {
                return RecordingResult.Error("Echo canceller unavailable")
            }
            // Optional: only helps the detector.
            addEffect(effects) { NoiseSuppressor.create(recorder.audioSessionId) }
            // Released only after this scope, so the stop on cancellation never meets a released
            // recorder.
            return coroutineScope {
                recorder.startRecording()
                val watch = stopOnCancel(recorder::stopQuietly)
                try {
                    readUntilDone()
                } finally {
                    watch.cancel()
                }
            }
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            return RecordingResult.Error("Recording failed")
        } finally {
            focus.release()
            recorder.stopQuietly()
            effects.forEach(::releaseQuietly)
            recorder.release()
            onLevel(0f)
        }
    }

    /** The owner checks the permission; without it this fails like any other microphone error. */
    @SuppressLint("MissingPermission")
    private fun openMicrophone(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val recorder = try {
            AudioRecord(
                // The source that the platform's echo canceller works on.
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                VoiceRecorder.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, BUFFER_BYTES),
            )
        } catch (_: Exception) {
            return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }
        return recorder
    }

    /**
     * Adds the effect before enabling it, so that it is released even if that fails. Returns whether
     * it was created and enabled.
     */
    private fun addEffect(effects: MutableList<AudioEffect>, create: () -> AudioEffect?): Boolean {
        try {
            val effect = create() ?: return false
            effects.add(effect)
            effect.enabled = true
            return true
        } catch (_: Exception) {
            return false
        }
    }

    private fun releaseQuietly(effect: AudioEffect) {
        try {
            effect.release()
        } catch (_: Exception) {
        }
    }

    private companion object {
        /** 2 s, so that no word is lost while the main thread stops the playback. */
        const val BUFFER_BYTES = VoiceRecorder.SAMPLE_RATE * 2 * 2
    }
}
