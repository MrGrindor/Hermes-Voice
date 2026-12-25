package com.hermesvoice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** The features of one enrolled sample: [WakeWordFeatures.COEFFICIENTS] values per 10 ms frame. */
internal typealias WakeTemplate = List<DoubleArray>

/** MFCC features of 16 kHz mono speech, for [WakeWordMatcher]. Pure. */
internal object WakeWordFeatures {
    const val SAMPLE_RATE = 16_000
    const val WINDOW_SAMPLES = 400 // 25 ms
    const val HOP_SAMPLES = 160 // 10 ms
    const val COEFFICIENTS = 12
    const val MIN_FRAMES = 5

    private const val PRE_EMPHASIS = 0.97
    private const val FFT_SIZE = 512
    private const val MEL_FILTERS = 26
    private const val LOW_HZ = 300.0
    private const val HIGH_HZ = 8_000.0

    /** Keeps the logarithm finite; far below the energy of any real microphone signal. */
    private const val ENERGY_FLOOR = 1.0

    private val window = DoubleArray(WINDOW_SAMPLES) {
        0.54 - 0.46 * cos(2 * PI * it / (WINDOW_SAMPLES - 1))
    }
    private val melFilters: Array<DoubleArray> = buildMelFilters()

    /** Orthonormal DCT-II rows 1..[COEFFICIENTS]; row 0, the overall loudness, is left out. */
    private val dct = Array(COEFFICIENTS) { row ->
        DoubleArray(MEL_FILTERS) { n ->
            sqrt(2.0 / MEL_FILTERS) * cos(PI * (row + 1) * (n + 0.5) / MEL_FILTERS)
        }
    }

    /**
     * One vector per frame, with the mean of each coefficient over the utterance subtracted, which
     * takes out the microphone's and the room's constant colouring. Empty when [pcm] is too short
     * for [MIN_FRAMES] frames.
     */
    fun extract(pcm: ShortArray): WakeTemplate {
        if (pcm.size < WINDOW_SAMPLES) return emptyList()
        val frameCount = 1 + (pcm.size - WINDOW_SAMPLES) / HOP_SAMPLES
        if (frameCount < MIN_FRAMES) return emptyList()
        val frames = List(frameCount) { cepstrum(pcm, it * HOP_SAMPLES) }
        subtractMean(frames)
        return frames
    }

    private fun cepstrum(pcm: ShortArray, start: Int): DoubleArray {
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        for (i in 0 until WINDOW_SAMPLES) {
            val at = start + i
            val previous = if (at > 0) pcm[at - 1].toDouble() else 0.0
            re[i] = (pcm[at] - PRE_EMPHASIS * previous) * window[i]
        }
        fft(re, im)
        val power = DoubleArray(FFT_SIZE / 2 + 1) { (re[it] * re[it] + im[it] * im[it]) / FFT_SIZE }
        val logMel = DoubleArray(MEL_FILTERS) { filter ->
            ln(maxOf(dot(melFilters[filter], power), ENERGY_FLOOR))
        }
        return DoubleArray(COEFFICIENTS) { dot(dct[it], logMel) }
    }

    private fun subtractMean(frames: List<DoubleArray>) {
        for (c in 0 until COEFFICIENTS) {
            val mean = frames.sumOf { it[c] } / frames.size
            for (frame in frames) frame[c] -= mean
        }
    }

    private fun dot(a: DoubleArray, b: DoubleArray): Double {
        var sum = 0.0
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    /** Triangles evenly spaced on the mel scale; each row holds the weights of the power bins. */
    private fun buildMelFilters(): Array<DoubleArray> {
        val low = hzToMel(LOW_HZ)
        val step = (hzToMel(HIGH_HZ) - low) / (MEL_FILTERS + 1)
        return Array(MEL_FILTERS) { filter ->
            val left = melToHz(low + filter * step)
            val centre = melToHz(low + (filter + 1) * step)
            val right = melToHz(low + (filter + 2) * step)
            DoubleArray(FFT_SIZE / 2 + 1) { bin ->
                val hz = bin * SAMPLE_RATE.toDouble() / FFT_SIZE
                maxOf(0.0, minOf((hz - left) / (centre - left), (right - hz) / (right - centre)))
            }
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)

    private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    /** In-place radix-2 FFT; the size must be a power of two. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            for (k in 0 until half) {
                val angle = -2 * PI * k / size
                val wr = cos(angle)
                val wi = sin(angle)
                for (top in k until n step size) {
                    val bottom = top + half
                    val tr = re[bottom] * wr - im[bottom] * wi
                    val ti = re[bottom] * wi + im[bottom] * wr
                    re[bottom] = re[top] - tr
                    im[bottom] = im[top] - ti
                    re[top] += tr
                    im[top] += ti
                }
            }
            size *= 2
        }
    }
}
