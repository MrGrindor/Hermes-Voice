package com.hermesvoice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

sealed class RecordingResult {
    data class Recorded(val pcm: ShortArray) : RecordingResult()
    data object NoSpeech : RecordingResult()
    data object Cancelled : RecordingResult()
    data class Error(val message: String) : RecordingResult()
}

/** Records one utterance from the phone microphone at [SAMPLE_RATE], ended by [VoiceEndpointer]. */
class VoiceRecorder(private val context: Context) {
    /**
     * [stop] ends the recording after the next read, keeping what was captured so far. Losing
     * audio focus (e.g. to a phone call) ends it as [RecordingResult.Cancelled].
     */
    suspend fun record(
        stop: StopToken,
        onLevel: (Float) -> Unit = {},
        onPcm: (ByteArray) -> Unit = {},
    ): RecordingResult = withContext(Dispatchers.IO) {
        micGate.hold(busy = { RecordingResult.Error("Microphone is still busy — try again") }) {
            if (stop.isRequested) return@hold RecordingResult.Cancelled
            val focus = FocusHold.forRecording(context)
            val focusLost = AtomicBoolean(false)
            try {
                focus.acquire(onLost = { focusLost.set(true) })
                capture(stop, focusLost, onLevel, onPcm)
            } finally {
                focus.release()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(
        stop: StopToken,
        focusLost: AtomicBoolean,
        onLevel: (Float) -> Unit,
        onPcm: (ByteArray) -> Unit,
    ): RecordingResult {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            return RecordingResult.Error("Microphone unavailable on this device")
        }

        val bufferSizeBytes = maxOf(minBuf, CHUNK_SAMPLES * 2 * 4)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes,
            )
        } catch (_: SecurityException) {
            return RecordingResult.Error("Microphone permission needed")
        } catch (_: Exception) {
            return RecordingResult.Error("Could not initialize microphone")
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return RecordingResult.Error("Could not start microphone")
        }

        val level = AdaptiveSpeechLevel()
        val endpointer = VoiceEndpointer(adaptiveLevel = level, silenceToStopMs = SILENCE_TO_STOP_MS)
        val assembler = PcmFrameAssembler(CHUNK_SAMPLES)
        val chunks = ArrayList<ShortArray>()
        var totalSamples = 0
        val readBuf = ShortArray(CHUNK_SAMPLES)

        fun flushRemainder() {
            val remainder = assembler.flush()
            if (remainder != null && remainder.isNotEmpty()) {
                chunks.add(remainder)
                totalSamples += remainder.size
                onPcm(encodePcm16Le(remainder))
            }
        }

        fun finishOnStopRequest(): RecordingResult {
            flushRemainder()
            return if (totalSamples > 0) {
                RecordingResult.Recorded(PcmTrim.flatten(chunks))
            } else {
                RecordingResult.NoSpeech
            }
        }

        fun CoroutineScope.readUntilDone(): RecordingResult {
            while (isActive) {
                val read = recorder.read(readBuf, 0, CHUNK_SAMPLES)
                if (focusLost.get()) return RecordingResult.Cancelled
                if (read < 0) {
                    return RecordingResult.Error("Microphone read failed ($read)")
                }
                if (read == 0) {
                    if (stop.isRequested) return finishOnStopRequest()
                    continue
                }

                val frames = assembler.append(readBuf, read)
                for (frame in frames) {
                    chunks.add(frame)
                    totalSamples += frame.size
                    onPcm(encodePcm16Le(frame))

                    onLevel(levelOf(frame))

                    if (stop.isRequested) {
                        return finishOnStopRequest()
                    }

                    when (endpointer.onFrame(frame)) {
                        VoiceEndpointer.Decision.CONTINUE -> Unit
                        VoiceEndpointer.Decision.DONE -> {
                            flushRemainder()
                            // DONE is only decided after speech was detected.
                            return RecordingResult.Recorded(
                                PcmTrim.flatten(
                                    PcmTrim.trimFrames(
                                        chunks,
                                        thresholdRms = level.releaseThresholdRms,
                                        speechDetectedIndex = endpointer.speechDetectedAtIndex,
                                        endedOnSilence = !endpointer.endedAtMaxDuration,
                                    ),
                                ),
                            )
                        }
                        VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT -> {
                            flushRemainder()
                            return RecordingResult.NoSpeech
                        }
                    }
                }

                if (stop.isRequested) {
                    return finishOnStopRequest()
                }
            }
            return RecordingResult.Cancelled
        }

        try {
            // Released only after this scope, so the stop on cancellation never meets a released
            // recorder.
            return coroutineScope {
                recorder.startRecording()
                // A cancelled turn must let go of the microphone even while read() is blocked.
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
            recorder.stopQuietly()
            recorder.release()
            onLevel(0f)
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz

        /** Shorter than the class default: the wait after the last word is felt on every turn. */
        internal const val SILENCE_TO_STOP_MS = 750L

        /**
         * Process-wide: the phone app, its [BargeInRecorder], the [WakeWordService] and the car screen's
         * fallback share the one microphone.
         */
        internal val micGate = MicGate()
        private const val LEVEL_FULL_SCALE_RMS = 5000.0 // RMS shown as a full mic-level bar

        /** The level bar's value (0..1) for [frame]. */
        internal fun levelOf(frame: ShortArray): Float =
            (VoiceEndpointer.computeRms(frame) / LEVEL_FULL_SCALE_RMS).toFloat().coerceIn(0f, 1f)

        /** Little-endian 16-bit PCM for a live STT stream. */
        internal fun encodePcm16Le(frame: ShortArray): ByteArray {
            val out = ByteArray(frame.size * 2)
            for (i in frame.indices) {
                val sample = frame[i].toInt()
                out[2 * i] = (sample and 0xFF).toByte()
                out[2 * i + 1] = ((sample shr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}

/** Ends a blocked read as well; safe to call repeatedly, but not after the release. */
internal fun AudioRecord.stopQuietly() {
    try {
        if (recordingState == AudioRecord.RECORDSTATE_RECORDING) stop()
    } catch (_: Exception) {
    }
}
