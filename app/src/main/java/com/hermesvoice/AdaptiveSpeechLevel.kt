package com.hermesvoice

/**
 * Speech level for a microphone of unknown gain (the car's or the phone's), from the noise floor of
 * the last few seconds. Pure; fed one frame RMS at a time.
 *
 * The floor is the lowest level that two consecutive frames stayed at or under within
 * [windowFrames], so a single dropout frame cannot pull it down in a noisy cabin. The threshold is
 * `floor * 3`, clamped to [minRms]..[maxRms]: quiet streams accept quiet speech, noisy ones keep
 * the fixed level. Once speech has started, [releaseThresholdRms] (`floor * 2`, same clamp) decides
 * what still counts as speech, so a long quiet sentence that lifts the floor is not cut short.
 */
class AdaptiveSpeechLevel(
    private val minRms: Double = 50.0,
    private val maxRms: Double = 800.0,
    private val windowFrames: Int = 30, // 3 s of 100 ms frames
) {
    private val recent = ArrayDeque<Double>()

    /** Estimated noise floor, or null until two frames were observed. */
    var floorRms: Double? = null
        private set

    /** Level that starts speech; [maxRms] while the floor is unknown. */
    val thresholdRms: Double
        get() = scaledFloor(START_FACTOR)

    /** Level that keeps speech going once detected. */
    val releaseThresholdRms: Double
        get() = scaledFloor(RELEASE_FACTOR)

    fun observe(rms: Double) {
        recent.addLast(rms)
        if (recent.size > windowFrames) recent.removeFirst()
        floorRms = recent.zipWithNext { a, b -> maxOf(a, b) }.minOrNull()
    }

    /**
     * Whether the current run of [runFrames] frames above the threshold (at least [minFrames]) is
     * speech: either [minFrames] frames at the fixed [maxRms] level, or a level that varies the way
     * syllables do. Steady noise that sets in after a silent microphone start is above the still
     * low threshold too, but flat. The run's first frame may be only partly filled, so it is not
     * used to judge the variation.
     */
    fun isSpeechRun(runFrames: Int, minFrames: Int): Boolean {
        if (recent.takeLast(minFrames).all { it >= maxRms }) return true
        val levels = recent.takeLast(minOf(minFrames, runFrames - 1))
        if (levels.isEmpty()) return false
        return levels.max() >= levels.min() * MIN_VARIATION
    }

    private fun scaledFloor(factor: Double): Double =
        floorRms?.let { (it * factor).coerceIn(minRms, maxRms) } ?: maxRms

    private companion object {
        const val START_FACTOR = 3.0
        const val RELEASE_FACTOR = 2.0
        const val MIN_VARIATION = 1.7
    }
}
