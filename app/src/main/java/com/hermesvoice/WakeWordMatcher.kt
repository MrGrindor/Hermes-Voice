package com.hermesvoice

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Compares a recording with the enrolled samples of the wake word: dynamic time warping (DTW) over
 * [WakeWordFeatures]. Pure. It recognises how the user said it when enrolling, not the words.
 */
internal object WakeWordMatcher {
    /**
     * Highest score that still counts as the wake word: the mean squared difference per
     * coefficient along the best alignment, 0 for identical audio. This is the main value to tune
     * on a device: higher wakes more easily, also by mistake. Chosen between the synthetic signals of
     * `WakeWordMatcherTest` that must match (up to about 0.5) and those that must not (from about
     * 2.6). Not tuned on people repeating "Hey Hermes".
     */
    const val THRESHOLD = 1.5

    const val MIN_DURATION_MS = 350L
    const val MAX_DURATION_MS = 2_200L

    private const val MIN_BAND_FRAMES = 8
    private const val BAND_FRACTION = 0.3

    fun isDurationAllowed(pcm: ShortArray): Boolean =
        pcm.size * 1_000L / WakeWordFeatures.SAMPLE_RATE in MIN_DURATION_MS..MAX_DURATION_MS

    fun matches(samplePcm: ShortArray, templates: List<WakeTemplate>): Boolean =
        isDurationAllowed(samplePcm) && score(samplePcm, templates) <= THRESHOLD

    /** The distance to the nearest of [templates]; infinite when there is nothing to compare. */
    fun score(samplePcm: ShortArray, templates: List<WakeTemplate>): Double {
        val sample = WakeWordFeatures.extract(samplePcm)
        return templates.minOfOrNull { distance(sample, it) } ?: Double.POSITIVE_INFINITY
    }

    /**
     * Cost of the cheapest alignment divided by its length. The Sakoe-Chiba band follows the
     * diagonal from corner to corner, so sequences of different lengths can always be aligned.
     */
    internal fun distance(a: WakeTemplate, b: WakeTemplate): Double {
        if (a.isEmpty() || b.isEmpty()) return Double.POSITIVE_INFINITY
        val radius = maxOf(MIN_BAND_FRAMES, ceil(BAND_FRACTION * maxOf(a.size, b.size)).toInt())
        val slope = if (a.size > 1) (b.size - 1).toDouble() / (a.size - 1) else 0.0

        var previousCost = DoubleArray(b.size) { Double.POSITIVE_INFINITY }
        var previousSteps = IntArray(b.size)
        for (i in a.indices) {
            val cost = DoubleArray(b.size) { Double.POSITIVE_INFINITY }
            val steps = IntArray(b.size)
            for (j in b.indices) {
                if (abs(j - i * slope) > radius) continue
                var best = if (i == 0 && j == 0) 0.0 else Double.POSITIVE_INFINITY
                var length = 0
                if (i > 0 && j > 0 && previousCost[j - 1] < best) {
                    best = previousCost[j - 1]
                    length = previousSteps[j - 1]
                }
                if (i > 0 && previousCost[j] < best) {
                    best = previousCost[j]
                    length = previousSteps[j]
                }
                if (j > 0 && cost[j - 1] < best) {
                    best = cost[j - 1]
                    length = steps[j - 1]
                }
                cost[j] = best + localCost(a[i], b[j])
                steps[j] = length + 1
            }
            previousCost = cost
            previousSteps = steps
        }
        return previousCost.last() / previousSteps.last()
    }

    private fun localCost(a: DoubleArray, b: DoubleArray): Double {
        var sum = 0.0
        for (c in 0 until WakeWordFeatures.COEFFICIENTS) {
            val d = a[c] - b[c]
            sum += d * d
        }
        return sum / WakeWordFeatures.COEFFICIENTS
    }
}
