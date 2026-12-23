package com.hermesvoice.car

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.car.app.CarContext
import androidx.car.app.media.CarAudioRecord
import androidx.core.content.ContextCompat
import com.hermesvoice.AdaptiveSpeechLevel
import com.hermesvoice.FocusHold
import com.hermesvoice.PcmFrameAssembler
import com.hermesvoice.PcmTrim
import com.hermesvoice.RecordingResult
import com.hermesvoice.StopToken
import com.hermesvoice.VoiceEndpointer
import com.hermesvoice.stopOnCancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** What the car microphone attempt produced. [Unavailable] means "fall back to the phone mic". */
sealed class CarMicOutcome {
    /**
     * [silentStream]: the result is [RecordingResult.NoSpeech] and the stream never carried sound
     * (nothing at all, or only near-silence below [CarMicStats.SILENT_PEAK]) - a dead microphone
     * stream rather than a quiet cabin.
     */
    data class Result(val result: RecordingResult, val silentStream: Boolean = false) : CarMicOutcome()
    object Unavailable : CarMicOutcome()
}

/**
 * Records from the car's own microphone through the Car App Library (CarAudioRecord, car API 5+).
 *
 * A host that offers the car microphone (Gearslip does, after its openMicrophone support, AARE
 * does, and Google's Android Auto does) pipes 16 kHz mono PCM to the app; no phone microphone and
 * no microphone foreground service is involved. When the host has no car microphone (or does not
 * implement openMicrophone) the very first read returns end-of-stream and [record] reports
 * [CarMicOutcome.Unavailable] at once, so the controller can fall back to the phone microphone.
 *
 * Timing: the endpointer's no-speech clock starts at the first frame with sound (peak at or above
 * [CarMicStats.SILENT_PEAK]); leading silence while the car's microphone spins up is dropped. A
 * [CarMicWatch] bounds the wait in wall-clock time (no sound within 8 s, bytes stopping for 3 s,
 * 30 s overall) and unblocks the pipe read by stopping the recording.
 *
 * Car microphones differ widely in gain, so the speech level adapts to the stream's noise floor
 * ([AdaptiveSpeechLevel]); the dropped leading silence still counts towards that floor.
 *
 * Losing audio focus (e.g. to a phone call) ends the recording as [RecordingResult.Cancelled].
 *
 * Each recording logs one summary line (byte/sample counts, peak, max RMS, outcome, noise floor and
 * speech threshold; never audio).
 */
class CarMicRecorder(
    private val carContext: CarContext,
    private val appContext: Context,
) {
    /** Per-recording facts for the log line, filled in by [recordFrom]. */
    private class Diag {
        val stats = CarMicStats()
        val level = AdaptiveSpeechLevel()
        var decision = "none"
        var reason = ""
        var speechDetected = false
    }

    /** [stop] ends the recording early, keeping what was captured so far. */
    suspend fun record(
        stop: StopToken,
        onLevel: (Float) -> Unit = {},
    ): CarMicOutcome = withContext<CarMicOutcome>(Dispatchers.IO) {
        if (stop.isRequested) {
            Log.i(LOG_TAG, "car mic: stopped before it was opened")
            return@withContext CarMicOutcome.Result(RecordingResult.Cancelled)
        }

        val hasPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            Log.w(LOG_TAG, "car mic: not started, RECORD_AUDIO not granted")
            return@withContext CarMicOutcome.Result(RecordingResult.Error("Microphone permission needed"))
        }

        val record = try {
            CarAudioRecord.create(carContext)
        } catch (e: Throwable) {
            Log.i(LOG_TAG, "car mic: unavailable (CarAudioRecord.create failed: ${e.javaClass.simpleName})")
            return@withContext CarMicOutcome.Unavailable
        }

        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val focusLost = StopToken()
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(
                { change -> if (FocusHold.isLoss(change)) focusLost.request() },
                Handler(Looper.getMainLooper()),
            )
            .build()
        audioManager?.requestAudioFocus(focusRequest)

        val diag = Diag()
        val startMs = SystemClock.elapsedRealtime()
        var outcome: CarMicOutcome? = null
        try {
            recordFrom(record, startMs, diag, stop, focusLost, onLevel).also { outcome = it }
        } finally {
            audioManager?.abandonAudioFocusRequest(focusRequest)
            onLevel(0f)
            Log.i(
                LOG_TAG,
                diag.stats.summary(
                    outcome = describe(outcome),
                    durationMs = SystemClock.elapsedRealtime() - startMs,
                    speechDetected = diag.speechDetected,
                    decision = diag.decision,
                    reason = diag.reason,
                    floorRms = diag.level.floorRms,
                    thresholdRms = diag.level.floorRms?.let { diag.level.thresholdRms },
                ),
            )
        }
    }

    private suspend fun recordFrom(
        record: CarAudioRecord,
        startMs: Long,
        diag: Diag,
        stop: StopToken,
        focusLost: StopToken,
        onLevel: (Float) -> Unit,
    ): CarMicOutcome = coroutineScope {
        val stats = diag.stats
        val endpointer = VoiceEndpointer(adaptiveLevel = diag.level, silenceToStopMs = SILENCE_TO_STOP_MS)
        val assembler = PcmFrameAssembler(CHUNK_SAMPLES)
        val decoder = Pcm16LeDecoder()
        val watch = CarMicWatch(startMs)
        val chunks = ArrayList<ShortArray>()
        var totalSamples = 0
        val readBuf = ByteArray(CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)
        val started = AtomicBoolean(false)
        val stopIssued = AtomicBoolean(false)
        val verdict = AtomicReference<CarMicWatch.Verdict?>(null)

        // Also ends the host's side: CarAudioRecord.stopRecording() calls the host's stop
        // callback, which closes the pipe, so a read blocked on it returns end-of-stream.
        fun stopOnce() {
            if (!started.get() || !stopIssued.compareAndSet(false, true)) return
            try {
                record.stopRecording()
            } catch (_: Exception) {
            }
        }

        fun flatten(frames: List<ShortArray> = chunks): ShortArray {
            val out = ShortArray(frames.sumOf { it.size })
            var offset = 0
            for (chunk in frames) {
                chunk.copyInto(out, offset)
                offset += chunk.size
            }
            return out
        }

        fun flattenTrimmed(): ShortArray =
            flatten(
                PcmTrim.trimFrames(
                    chunks,
                    thresholdRms = diag.level.releaseThresholdRms,
                    speechDetectedIndex = endpointer.speechDetectedAtIndex,
                    endedOnSilence = !endpointer.endedAtMaxDuration,
                ),
            )

        fun flushRemainder() {
            // Only once the endpointer runs: before the first sound everything is dropped silence.
            if (!watch.soundStarted) {
                assembler.flush()
                return
            }
            val remainder = assembler.flush()
            if (remainder != null && remainder.isNotEmpty()) {
                chunks.add(remainder)
                totalSamples += remainder.size
            }
        }

        fun finishOnStop(): CarMicOutcome {
            diag.reason = "stopped"
            flushRemainder()
            return CarMicOutcome.Result(
                if (totalSamples > 0) RecordingResult.Recorded(flatten()) else RecordingResult.NoSpeech
            )
        }

        fun finishOnVerdict(v: CarMicWatch.Verdict): CarMicOutcome {
            diag.reason = when (v) {
                CarMicWatch.Verdict.NO_SOUND ->
                    if (stats.bytes == 0L) "no bytes within ${watch.firstSoundTimeoutMs} ms"
                    else "no sound within ${watch.firstSoundTimeoutMs} ms"
                CarMicWatch.Verdict.STALLED -> "stream stalled for ${watch.stallMs} ms"
                CarMicWatch.Verdict.OVERALL_CAP -> "overall cap ${watch.overallCapMs} ms"
                CarMicWatch.Verdict.CONTINUE -> ""
            }
            flushRemainder()
            return if (endpointer.speechDetected && totalSamples > 0) {
                CarMicOutcome.Result(RecordingResult.Recorded(flatten()))
            } else {
                CarMicOutcome.Result(RecordingResult.NoSpeech, silentStream = stats.silent)
            }
        }

        try {
            record.startRecording()
            started.set(true)
        } catch (e: Exception) {
            diag.reason = "startRecording failed: ${e.javaClass.simpleName}"
            return@coroutineScope CarMicOutcome.Unavailable
        }

        // The turn was cancelled while the read is blocked: let the read go.
        val cancelWatch = stopOnCancel(::stopOnce)
        // Only now that it has started: stopOnce() does nothing before, and a listener fires once.
        stop.onStop { stopOnce() }
        focusLost.onStop { stopOnce() }
        val watchdog = launch {
            var stopSeen = false
            while (isActive) {
                delay(WATCH_TICK_MS)
                val v = watch.check(SystemClock.elapsedRealtime())
                if (v != CarMicWatch.Verdict.CONTINUE) {
                    verdict.compareAndSet(null, v)
                    stopOnce()
                    break
                }
                // Fallback for a Stop whose listener did not get to end the recording.
                if (stop.isRequested) {
                    if (stopSeen) {
                        stopOnce()
                        break
                    }
                    stopSeen = true
                }
            }
        }

        try {
            while (coroutineContext.isActive) {
                val read = try {
                    record.read(readBuf, 0, readBuf.size)
                } catch (e: Exception) {
                    // The watchdog, a Stop or a lost audio focus ended the recording under the read.
                    if (stopIssued.get()) -1 else throw e
                }
                if (focusLost.isRequested) {
                    diag.reason = "audio focus lost"
                    return@coroutineScope CarMicOutcome.Result(RecordingResult.Cancelled)
                }
                verdict.get()?.let { return@coroutineScope finishOnVerdict(it) }
                if (read < 0) {
                    if (stop.isRequested) return@coroutineScope finishOnStop()
                    if (stats.bytes == 0L) {
                        // No bytes at all: the host has no car microphone for us - use the phone's.
                        diag.reason = "end of stream before any byte"
                        return@coroutineScope CarMicOutcome.Unavailable
                    }
                    // The host ended the stream (its voice button, another listener took the mic).
                    diag.reason = "host ended the stream"
                    return@coroutineScope if (totalSamples > 0 && endpointer.speechDetected) {
                        flushRemainder()
                        CarMicOutcome.Result(RecordingResult.Recorded(flattenTrimmed()))
                    } else {
                        CarMicOutcome.Result(RecordingResult.Cancelled)
                    }
                }
                if (read == 0) continue
                val now = SystemClock.elapsedRealtime()
                watch.onBytes(now)
                stats.onBytes(read, now - startMs)

                val shorts = decoder.decode(readBuf, read)
                for (frame in assembler.append(shorts, shorts.size)) {
                    val rms = VoiceEndpointer.computeRms(frame)
                    val framePeak = stats.onFrame(frame, rms)
                    onLevel((rms / LEVEL_FULL_SCALE_RMS).toFloat().coerceIn(0f, 1f))

                    if (stop.isRequested) return@coroutineScope finishOnStop()

                    if (!watch.soundStarted) {
                        // Leading silence (the car's mic starting up): not counted against the
                        // driver; the watchdog bounds the wait for the first sound. It does
                        // tell the noise floor.
                        if (framePeak < CarMicStats.SILENT_PEAK) {
                            diag.level.observe(rms)
                            continue
                        }
                        watch.onSound(now)
                    }
                    chunks.add(frame)
                    totalSamples += frame.size

                    val decision = endpointer.onFrame(frame)
                    diag.decision = decision.name
                    diag.speechDetected = endpointer.speechDetected
                    when (decision) {
                        VoiceEndpointer.Decision.CONTINUE -> Unit
                        VoiceEndpointer.Decision.DONE -> {
                            flushRemainder()
                            return@coroutineScope CarMicOutcome.Result(RecordingResult.Recorded(flattenTrimmed()))
                        }
                        VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT -> {
                            return@coroutineScope CarMicOutcome.Result(
                                RecordingResult.NoSpeech,
                                silentStream = stats.silent,
                            )
                        }
                    }
                }

                if (stop.isRequested) return@coroutineScope finishOnStop()
            }
            diag.reason = "cancelled"
            CarMicOutcome.Result(RecordingResult.Cancelled)
        } catch (e: Exception) {
            diag.reason = "read failed: ${e.javaClass.simpleName}"
            if (stats.bytes == 0L) {
                CarMicOutcome.Unavailable
            } else {
                CarMicOutcome.Result(RecordingResult.Error("Recording failed: ${e.message ?: "error"}"))
            }
        } finally {
            stopOnce()
            watchdog.cancel()
            cancelWatch.cancel()
        }
    }

    private companion object {
        const val LOG_TAG = "HermesVoice"
        const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz
        const val LEVEL_FULL_SCALE_RMS = 5000.0
        const val WATCH_TICK_MS = 250L

        /** Longer than the phone's: cabin noise and the car link make pauses less clear-cut. */
        const val SILENCE_TO_STOP_MS = 900L

        fun describe(outcome: CarMicOutcome?): String = when (outcome) {
            null -> "aborted"
            CarMicOutcome.Unavailable -> "Unavailable"
            is CarMicOutcome.Result -> when (val r = outcome.result) {
                is RecordingResult.Recorded -> "Recorded"
                RecordingResult.NoSpeech -> if (outcome.silentStream) "NoSpeech, silent stream" else "NoSpeech"
                RecordingResult.Cancelled -> "Cancelled"
                is RecordingResult.Error -> "Error: ${r.message.take(80)}"
            }
        }
    }
}
