package com.hermesvoice

/**
 * Decides from frame levels whether someone talks over the reply that is being played. Pure; fed the
 * RMS of one 100 ms frame at a time.
 *
 * What the echo canceller leaves of the reply is part of the noise floor, the lowest level seen so
 * far. Speech is [minSpeechFrames] frames in a row at or above [thresholdRms] whose levels vary the
 * way syllables do, so a steady loud echo is not speech. The first [warmupFrames] only count for the
 * floor: the echo canceller still settles, and playback may start with a click.
 *
 * Only the latest [maxRunFrames] loud frames are kept for the run, so the utterance starts at most
 * that long before the trigger even after a long steady echo.
 *
 * The defaults are starting points to be tuned on real phones.
 */
internal class BargeInDetector(
    private val warmupFrames: Int = 4,
    private val minSpeechFrames: Int = 3,
    private val maxRunFrames: Int = 10,
    private val floorFactor: Double = 3.0,
    private val minThresholdRms: Double = 250.0,
    private val maxThresholdRms: Double = 3000.0,
    private val minVariation: Double = 1.5,
) {
    enum class State {
        /** Warming up: the frame only counted for the floor. */
        IGNORE,

        /** Armed, no speech so far. */
        LISTEN,

        /** Speech was detected; final. */
        TRIGGERED,
    }

    /** 0-based index of the frame that completed the detection, or null before it. */
    var triggeredAtFrame: Int? = null
        private set

    /** 0-based index of the first frame of the run that led to the detection, or null before it. */
    var speechStartFrame: Int? = null
        private set

    /** Level a frame must reach to count as speech; the upper limit while nothing was observed. */
    val thresholdRms: Double
        get() = (floorRms * floorFactor).coerceIn(minThresholdRms, maxThresholdRms)

    private var floorRms = Double.POSITIVE_INFINITY
    private var frameIndex = -1
    private val run = ArrayDeque<Double>()
    private var runStartFrame = -1

    fun onFrame(rms: Double): State {
        if (triggeredAtFrame != null) return State.TRIGGERED
        frameIndex++
        if (frameIndex < warmupFrames) {
            floorRms = minOf(floorRms, rms)
            return State.IGNORE
        }
        if (rms < thresholdRms) {
            floorRms = minOf(floorRms, rms)
            run.clear()
            runStartFrame = -1
            return State.LISTEN
        }

        if (run.isEmpty()) runStartFrame = frameIndex
        run.addLast(rms)
        if (run.size > maxRunFrames) run.removeFirst()
        val windowStart = frameIndex - run.size + 1
        // The run's first frame may be only partly filled, so it must not fake a loud syllable.
        val compared = if (runStartFrame == windowStart) run.drop(1) else run.toList()
        if (run.size < minSpeechFrames || compared.size < 2) return State.LISTEN
        if (compared.max() < compared.min() * minVariation) return State.LISTEN
        triggeredAtFrame = frameIndex
        speechStartFrame = windowStart
        return State.TRIGGERED
    }
}
