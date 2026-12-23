package com.hermesvoice.car

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.car.app.CarContext
import androidx.car.app.media.CarAudioRecord
import androidx.core.content.ContextCompat
import com.hermesvoice.PcmFrameAssembler
import com.hermesvoice.RecordingResult
import com.hermesvoice.VoiceEndpointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/** What the car microphone attempt produced. [Unavailable] means "fall back to the phone mic". */
sealed class CarMicOutcome {
    data class Result(val result: RecordingResult) : CarMicOutcome()
    object Unavailable : CarMicOutcome()
}

/**
 * Records from the car's own microphone through the Car App Library (CarAudioRecord, car API 5+).
 *
 * A host that offers the car microphone (Gearslip does, after its openMicrophone support, and
 * Google's Android Auto does) pipes 16 kHz mono PCM to the app; no phone microphone and no
 * microphone foreground service is involved. When the host has no car microphone (or does not
 * implement openMicrophone) the very first read returns end-of-stream and [record] reports
 * [CarMicOutcome.Unavailable] at once, so the controller can fall back to the phone microphone.
 */
class CarMicRecorder(
    private val carContext: CarContext,
    private val appContext: Context,
) {
    private val stopRequested = AtomicBoolean(false)

    fun requestStopEarly() {
        stopRequested.set(true)
    }

    suspend fun record(onLevel: (Float) -> Unit = {}): CarMicOutcome = withContext<CarMicOutcome>(Dispatchers.IO) {
        stopRequested.set(false)

        val hasPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            return@withContext CarMicOutcome.Result(RecordingResult.Error("Microphone permission needed"))
        }

        val record = try {
            CarAudioRecord.create(carContext)
        } catch (_: Throwable) {
            return@withContext CarMicOutcome.Unavailable
        }

        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        audioManager?.requestAudioFocus(focusRequest)

        val endpointer = VoiceEndpointer()
        val assembler = PcmFrameAssembler(VoiceRecorderConstants.CHUNK_SAMPLES)
        val chunks = ArrayList<ShortArray>()
        var totalSamples = 0
        var anyBytes = false
        val readBuf = ByteArray(CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)
        var started = false

        fun flushRemainder() {
            val remainder = assembler.flush()
            if (remainder != null && remainder.isNotEmpty()) {
                chunks.add(remainder)
                totalSamples += remainder.size
            }
        }

        fun finishOnStop(): RecordingResult {
            flushRemainder()
            return if (totalSamples > 0) {
                RecordingResult.Recorded(flatten(chunks, totalSamples))
            } else {
                RecordingResult.NoSpeech
            }
        }

        try {
            record.startRecording()
            started = true
            while (coroutineContext.isActive) {
                val read = record.read(readBuf, 0, readBuf.size)
                if (read < 0) {
                    // No bytes at all: the host has no car microphone for us - use the phone's.
                    if (!anyBytes) return@withContext CarMicOutcome.Unavailable
                    return@withContext CarMicOutcome.Result(
                        if (stopRequested.get() || totalSamples > 0 && endpointer.speechDetected) {
                            finishOnStop()
                        } else {
                            RecordingResult.Cancelled
                        }
                    )
                }
                if (read == 0) continue
                anyBytes = true

                val shorts = ShortArray(read / 2)
                for (i in shorts.indices) {
                    val lo = readBuf[2 * i].toInt() and 0xFF
                    val hi = readBuf[2 * i + 1].toInt()
                    shorts[i] = ((hi shl 8) or lo).toShort()
                }

                val frames = assembler.append(shorts, shorts.size)
                for (frame in frames) {
                    chunks.add(frame)
                    totalSamples += frame.size

                    val rms = VoiceEndpointer.computeRms(frame)
                    onLevel((rms / 5000.0).toFloat().coerceIn(0f, 1f))

                    if (stopRequested.get()) return@withContext CarMicOutcome.Result(finishOnStop())

                    when (endpointer.onFrame(frame)) {
                        VoiceEndpointer.Decision.CONTINUE -> Unit
                        VoiceEndpointer.Decision.DONE -> {
                            flushRemainder()
                            return@withContext CarMicOutcome.Result(RecordingResult.Recorded(flatten(chunks, totalSamples)))
                        }
                        VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT -> {
                            flushRemainder()
                            return@withContext CarMicOutcome.Result(RecordingResult.NoSpeech)
                        }
                    }
                }

                if (stopRequested.get()) return@withContext CarMicOutcome.Result(finishOnStop())
            }
            CarMicOutcome.Result(RecordingResult.Cancelled)
        } catch (e: Exception) {
            if (!anyBytes) {
                CarMicOutcome.Unavailable
            } else {
                CarMicOutcome.Result(RecordingResult.Error("Recording failed: ${e.message ?: "error"}"))
            }
        } finally {
            try {
                if (started) record.stopRecording()
            } catch (_: Exception) {
            }
            audioManager?.abandonAudioFocusRequest(focusRequest)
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

    private object VoiceRecorderConstants {
        const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz
    }
}
