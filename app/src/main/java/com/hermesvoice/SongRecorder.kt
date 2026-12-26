package com.hermesvoice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Records a short clip of whatever is playing (music) for the gateway's Shazam-based song
 * identification. Modelled on [VoiceRecorder], but there is no VAD and no trimming — the music
 * itself is the signal — and the voice-cleaning audio effects are left off, so the clip stays as
 * close to the original sound as the microphone allows.
 *
 * Unlike the voice recorders, no audio focus is requested: asking for exclusive focus would pause
 * music that plays on this very phone, and that is exactly what song identification is for. An
 * active phone call still ends the capture (see [isCallMode]).
 */
class SongRecorder(private val context: Context) {

    /**
     * Captures until [stop] is requested (keeping what was captured) or [MAX_SECONDS] is reached.
     * [onLevel] gets the microphone level per chunk. An active phone call ends the capture as
     * [RecordingResult.Cancelled].
     */
    suspend fun record(
        stop: StopToken,
        onLevel: (Float) -> Unit = {},
    ): RecordingResult = withContext(Dispatchers.IO) {
        VoiceRecorder.micGate.hold(busy = { RecordingResult.Error("Microphone is still busy — try again") }) {
            if (stop.isRequested) return@hold RecordingResult.Cancelled
            capture(stop, onLevel)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(
        stop: StopToken,
        onLevel: (Float) -> Unit,
    ): RecordingResult {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            return RecordingResult.Error("Microphone unavailable on this device")
        }

        val bufferSizeBytes = maxOf(minBuf, CHUNK_SAMPLES * 2 * 4)
        val recorder = try {
            openMicrophone(bufferSizeBytes)
        } catch (_: SecurityException) {
            return RecordingResult.Error("Microphone permission needed")
        } catch (_: Exception) {
            return RecordingResult.Error("Could not initialize microphone")
        }
        if (recorder == null) {
            return RecordingResult.Error("Could not start microphone")
        }

        val chunks = ArrayList<ShortArray>()
        var totalSamples = 0
        val meter = SongLevelMeter()
        val readBuf = ShortArray(CHUNK_SAMPLES)

        fun finish(): RecordingResult =
            if (totalSamples >= MIN_SAMPLES) {
                RecordingResult.Recorded(PcmTrim.flatten(chunks))
            } else {
                RecordingResult.NoSpeech
            }

        suspend fun CoroutineScope.readUntilDone(): RecordingResult {
            while (isActive && totalSamples < MAX_SAMPLES) {
                val read = recorder.read(readBuf, 0, CHUNK_SAMPLES)
                if (audioManager != null && isCallMode(audioManager.mode)) return RecordingResult.Cancelled
                if (read < 0) {
                    return RecordingResult.Error("Microphone read failed ($read)")
                }
                if (read > 0) {
                    val frame = readBuf.copyOf(read)
                    chunks.add(frame)
                    totalSamples += read
                    onLevel(meter.onFrame(frame))
                }
                if (stop.isRequested) {
                    return finish()
                }
            }
            return if (isActive) finish() else RecordingResult.Cancelled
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

    /**
     * The first source that initialises: the unprocessed mic (API 24+) keeps the music as-is;
     * otherwise the voice-recognition or plain mic source. No echo canceller or noise suppressor.
     */
    @SuppressLint("MissingPermission")
    private fun openMicrophone(bufferSizeBytes: Int): AudioRecord? {
        val sources = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(MediaRecorder.AudioSource.UNPROCESSED)
            }
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        for (source in sources) {
            val recorder = try {
                AudioRecord(
                    source,
                    VoiceRecorder.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes,
                )
            } catch (e: SecurityException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                return recorder
            }
            recorder.release()
        }
        return null
    }

    companion object {
        const val MAX_SECONDS = 12
        private const val MIN_SECONDS = 3
        private const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz

        private val MAX_SAMPLES = MAX_SECONDS * VoiceRecorder.SAMPLE_RATE
        private val MIN_SAMPLES = MIN_SECONDS * VoiceRecorder.SAMPLE_RATE

        /** Whether the phone is in a call, which ends a song capture (the mic would hear the call). */
        fun isCallMode(mode: Int): Boolean =
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }
}

/**
 * Level meter for the music visualizer (display only; the clip is untouched).
 *
 * Two features of each 100 ms frame are normalised against their own running averages and added
 * before the swing is taken:
 *
 *  - the raw peak sample (full-band amplitude, bass-heavy), divided by its average;
 *  - the RMS of the sample-to-sample difference (a cheap pre-emphasis, about +6 dB/octave: vocals,
 *    snares, hats, guitars), divided by its average.
 *
 * The combined value passes through `tanh` of its log (times [sensitivity]): loudness does not
 * matter (close and distant music swing alike), loud moments approach the top without pegging, and
 * a steady feature sits at 1 so it neither dilutes nor biases the other (unlike mixing the two
 * swings, where a constant high band dragged the bar down).
 *
 * The absolute floor matters only for dead silence: below [openFromPeak] average peak the bar is
 * scaled down; from [openFullPeak] up it has full range — both are tiny so even very quiet,
 * distant music swings the whole bar.
 */
internal class SongLevelMeter(
    private val openFromPeak: Double = 3.0,
    private val openFullPeak: Double = 12.0,
    private val averageAlpha: Double = 0.08,
    private val sensitivity: Float = 4.0f,
    private val highWeight: Float = 0.6f,
    private val attack: Float = 0.9f,
    private val release: Float = 0.35f,
) {
    private var averagePeak = 0.0
    private var averageHigh = 0.0
    private var shown = 0f

    fun onFrame(frame: ShortArray): Float {
        var peak = 0
        var diffSq = 0.0
        var previous = 0
        for (sample in frame) {
            val value = sample.toInt()
            val magnitude = if (value == Short.MIN_VALUE.toInt()) 32768 else kotlin.math.abs(value)
            if (magnitude > peak) peak = magnitude
            val diff = value - previous
            diffSq += diff.toDouble() * diff.toDouble()
            previous = value
        }
        val peakD = peak.toDouble()
        val highD = if (frame.isNotEmpty()) kotlin.math.sqrt(diffSq / frame.size) else 0.0
        averagePeak = if (averagePeak <= 0.0) peakD else averagePeak + (peakD - averagePeak) * averageAlpha
        averageHigh = if (averageHigh <= 0.0) highD else averageHigh + (highD - averageHigh) * averageAlpha
        val lowNorm = if (averagePeak > 0.0) peakD / averagePeak else 0.0
        val highNorm = if (averageHigh > 0.0) highD / averageHigh else 0.0
        val combined = (1.0 - highWeight) * lowNorm + highWeight * highNorm
        val swing = if (combined > 0.0) kotlin.math.tanh(kotlin.math.ln(combined) * sensitivity).toFloat() else -1f
        val openness = ((averagePeak - openFromPeak) / (openFullPeak - openFromPeak)).coerceIn(0.0, 1.0)
        val target = (openness * (0.5 + 0.5 * swing)).toFloat().coerceIn(0f, 1f)
        shown += (target - shown) * (if (target > shown) attack else release)
        return shown.coerceIn(0f, 1f)
    }
}
