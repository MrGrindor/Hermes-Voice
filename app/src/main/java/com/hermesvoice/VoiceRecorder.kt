package com.hermesvoice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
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
class VoiceRecorder {
    private val stopRequested = AtomicBoolean(false)

    /** Ends the current recording after the next read, keeping what was captured so far. */
    fun requestStopEarly() {
        stopRequested.set(true)
    }

    @SuppressLint("MissingPermission")
    suspend fun record(
        onLevel: (Float) -> Unit = {},
    ): RecordingResult = withContext(Dispatchers.IO) {
        stopRequested.set(false)

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            return@withContext RecordingResult.Error("Microphone unavailable on this device")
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
            return@withContext RecordingResult.Error("Microphone permission needed")
        } catch (e: Exception) {
            return@withContext RecordingResult.Error("Could not initialize microphone: ${e.message ?: "error"}")
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext RecordingResult.Error("Could not start microphone")
        }

        val endpointer = VoiceEndpointer(adaptiveLevel = AdaptiveSpeechLevel())
        val assembler = PcmFrameAssembler(CHUNK_SAMPLES)
        val chunks = ArrayList<ShortArray>()
        var totalSamples = 0
        val readBuf = ShortArray(CHUNK_SAMPLES)

        fun flushRemainder() {
            val remainder = assembler.flush()
            if (remainder != null && remainder.isNotEmpty()) {
                chunks.add(remainder)
                totalSamples += remainder.size
            }
        }

        fun finishOnStopRequest(): RecordingResult {
            flushRemainder()
            return if (totalSamples > 0) {
                RecordingResult.Recorded(flatten(chunks, totalSamples))
            } else {
                RecordingResult.NoSpeech
            }
        }

        try {
            recorder.startRecording()
            while (isActive) {
                val read = recorder.read(readBuf, 0, CHUNK_SAMPLES)
                if (read < 0) {
                    return@withContext RecordingResult.Error("Microphone read failed ($read)")
                }
                if (read == 0) continue

                val frames = assembler.append(readBuf, read)
                for (frame in frames) {
                    chunks.add(frame)
                    totalSamples += frame.size

                    val rms = VoiceEndpointer.computeRms(frame)
                    onLevel((rms / LEVEL_FULL_SCALE_RMS).toFloat().coerceIn(0f, 1f))

                    if (stopRequested.get()) {
                        return@withContext finishOnStopRequest()
                    }

                    when (endpointer.onFrame(frame)) {
                        VoiceEndpointer.Decision.CONTINUE -> Unit
                        VoiceEndpointer.Decision.DONE -> {
                            flushRemainder()
                            return@withContext RecordingResult.Recorded(flatten(chunks, totalSamples))
                        }
                        VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT -> {
                            flushRemainder()
                            return@withContext RecordingResult.NoSpeech
                        }
                    }
                }

                if (stopRequested.get()) {
                    return@withContext finishOnStopRequest()
                }
            }
            RecordingResult.Cancelled
        } catch (e: Exception) {
            RecordingResult.Error("Recording failed: ${e.message ?: "error"}")
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Exception) {
            }
            recorder.release()
            onLevel(0f)
        }
    }

    private fun flatten(chunks: List<ShortArray>, totalSamples: Int): ShortArray {
        val out = ShortArray(totalSamples)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz
        private const val LEVEL_FULL_SCALE_RMS = 5000.0 // RMS shown as a full mic-level bar
    }
}
