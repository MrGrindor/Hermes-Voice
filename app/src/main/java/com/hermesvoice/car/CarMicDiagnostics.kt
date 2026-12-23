package com.hermesvoice.car

import kotlin.math.abs
import kotlin.math.roundToLong

/*
 * Pure parts of the car-microphone recorder (no Android dependencies, unit-tested):
 * byte decoding, per-recording statistics for the diagnostic log line, and the wall-clock
 * watchdog that bounds a car microphone which starts slowly, never sends sound, or stops sending.
 */

/**
 * Little-endian 16-bit PCM bytes to samples. The host's pipe may hand back any byte count; an
 * odd trailing byte is kept and joined to the next read, so samples never shift out of alignment.
 */
class Pcm16LeDecoder {
    /** The pending low byte of a split sample, or -1. */
    private var carry = -1

    val hasCarry: Boolean
        get() = carry >= 0

    fun decode(buf: ByteArray, len: Int = buf.size): ShortArray {
        require(len in 0..buf.size) { "len $len out of bounds for size ${buf.size}" }
        val pending = if (carry >= 0) 1 else 0
        val out = ShortArray((len + pending) / 2)
        var i = 0
        var o = 0
        if (pending == 1 && len > 0) {
            out[o++] = ((buf[0].toInt() shl 8) or carry).toShort()
            carry = -1
            i = 1
        }
        while (o < out.size) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            out[o++] = ((hi shl 8) or lo).toShort()
            i += 2
        }
        if (i < len) carry = buf[i].toInt() and 0xFF
        return out
    }
}

/** Which note a no-speech car turn shows. */
object CarMicNotes {
    /**
     * [silentNote] (`R.string.car_note_car_mic_silent`) when the car-mic stream never carried
     * sound - the host's microphone path is dead - and [quietNote] for a live mic that heard no words.
     */
    fun noSpeechNote(silentStream: Boolean, quietNote: String, silentNote: String): String =
        if (silentStream) silentNote else quietNote
}

/** What one car-mic recording received, for the log line and the "dead stream" note. No audio is kept. */
class CarMicStats {
    var bytes: Long = 0L
        private set
    var samples: Long = 0L
        private set
    var frames: Int = 0
        private set
    /** Largest |sample| over the whole recording (0..32768). */
    var peak: Int = 0
        private set
    var maxRms: Double = 0.0
        private set
    /** Milliseconds from start to the first byte, or -1 if none came. */
    var firstByteMs: Long = -1L
        private set

    fun onBytes(count: Int, elapsedMs: Long) {
        if (count <= 0) return
        if (bytes == 0L) firstByteMs = elapsedMs
        bytes += count
    }

    /** Records one assembled frame; returns its peak. */
    fun onFrame(frame: ShortArray, rms: Double): Int {
        frames += 1
        samples += frame.size
        val framePeak = peakOf(frame)
        if (framePeak > peak) peak = framePeak
        if (rms > maxRms) maxRms = rms
        return framePeak
    }

    /** No frame ever rose above the near-silence floor: a dead stream, not a quiet cabin. */
    val silent: Boolean
        get() = peak < SILENT_PEAK

    /** [floorRms] / [thresholdRms]: what the adaptive speech level settled on; left out when unknown. */
    fun summary(
        outcome: String,
        durationMs: Long,
        speechDetected: Boolean,
        decision: String,
        reason: String,
        floorRms: Double? = null,
        thresholdRms: Double? = null,
    ): String =
        buildString {
            append("car mic: ").append(outcome)
            if (reason.isNotEmpty()) append(" (").append(reason).append(')')
            append("; ").append(durationMs).append(" ms")
            append(", bytes=").append(bytes)
            append(", samples=").append(samples)
            append(", firstByte=").append(if (firstByteMs < 0) "none" else "$firstByteMs ms")
            append(", peak=").append(peak)
            append(", maxRms=").append(maxRms.roundToLong())
            append(", speech=").append(speechDetected)
            append(", endpointer=").append(decision)
            if (floorRms != null) append(", floor=").append(floorRms.roundToLong())
            if (thresholdRms != null) append(", threshold=").append(thresholdRms.roundToLong())
        }

    companion object {
        /** Frames whose loudest sample stays below this (out of 32767) carry no sound at all. */
        const val SILENT_PEAK = 100

        fun peakOf(frame: ShortArray): Int {
            var p = 0
            for (s in frame) {
                val a = abs(s.toInt())
                if (a > p) p = a
            }
            return p
        }
    }
}

/**
 * Wall-clock bounds for one car-mic recording. [VoiceEndpointer][com.hermesvoice.VoiceEndpointer]
 * counts delivered audio only, so a car that is slow to start, sends only silence, or stops sending
 * would otherwise keep "Listening…" up indefinitely (the pipe read blocks). Thread-safe for one
 * writer (the read loop) and one reader (the watchdog).
 */
class CarMicWatch(
    private val startMs: Long,
    val firstSoundTimeoutMs: Long = FIRST_SOUND_TIMEOUT_MS,
    val stallMs: Long = STALL_MS,
    val overallCapMs: Long = OVERALL_CAP_MS,
) {
    enum class Verdict {
        CONTINUE,
        /** No sound (no bytes, or only near-silence) within [firstSoundTimeoutMs] of the start. */
        NO_SOUND,
        /** Bytes flowed, then none for [stallMs]. */
        STALLED,
        /** The whole recording ran [overallCapMs]. */
        OVERALL_CAP,
    }

    @Volatile private var lastBytesMs = -1L
    @Volatile private var soundMs = -1L

    val soundStarted: Boolean
        get() = soundMs >= 0

    fun onBytes(nowMs: Long) {
        lastBytesMs = nowMs
    }

    fun onSound(nowMs: Long) {
        if (soundMs < 0) soundMs = nowMs
    }

    fun check(nowMs: Long): Verdict {
        val elapsed = nowMs - startMs
        if (elapsed >= overallCapMs) return Verdict.OVERALL_CAP
        if (soundMs < 0 && elapsed >= firstSoundTimeoutMs) return Verdict.NO_SOUND
        val last = lastBytesMs
        if (last >= 0 && nowMs - last >= stallMs) return Verdict.STALLED
        return Verdict.CONTINUE
    }

    companion object {
        /**
         * Voice-session START, MicrophoneRequest, the car's answer and its first DATA (or a host's
         * fallback microphone starting) all come before the first sound; longer than the
         * endpointer's 6 s no-speech window so a slow car never costs the driver's first words.
         */
        const val FIRST_SOUND_TIMEOUT_MS = 8_000L
        const val STALL_MS = 3_000L
        /** First-sound wait + the endpointer's 15 s cap + slack: a dead stream always ends. */
        const val OVERALL_CAP_MS = 30_000L
    }
}

private val HTTP_STATUS = Regex("HTTP (\\d{3})\\b")

/**
 * A failure for the log: its type and, if the message has one, the HTTP status. Never the message
 * itself, which can hold the server's address or whatever the server answered.
 */
internal fun describeForLog(e: Throwable): String {
    val status = e.message?.let { HTTP_STATUS.find(it) }?.value
    return if (status == null) e.javaClass.simpleName else "${e.javaClass.simpleName}: $status"
}
