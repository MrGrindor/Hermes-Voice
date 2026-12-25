package com.hermesvoice

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Synthetic 16 kHz signals for the wake word tests. */
internal object WakeWordSignals {
    const val RATE = 16_000

    /** One vowel: its two formant frequencies. */
    data class Vowel(val f1: Double, val f2: Double)

    val EH = Vowel(550.0, 1_900.0)
    val EE = Vowel(320.0, 2_500.0)
    val ER = Vowel(480.0, 1_300.0)
    val AH = Vowel(850.0, 1_200.0)
    val OO = Vowel(330.0, 800.0)

    val WORD = listOf(EH, EE, ER, EE)
    val OTHER_WORD = listOf(OO, AH, OO, AH)

    fun samples(ms: Int): Int = ms * RATE / 1_000

    fun silence(ms: Int) = ShortArray(samples(ms))

    fun noise(ms: Int, amplitude: Int, seed: Int = 1): ShortArray {
        val random = Random(seed)
        return ShortArray(samples(ms)) { random.nextInt(-amplitude, amplitude + 1).toShort() }
    }

    fun tone(ms: Int, hz: Double) = ShortArray(samples(ms)) { (8_000 * sin(2 * PI * hz * it / RATE)).toInt().toShort() }

    /**
     * Harmonics of [pitch] shaped by the formants of [vowels], gliding from one vowel to the next,
     * with a syllable-like loudness. [variation] randomly shifts pitch, formants and harmonics (a
     * fraction, by [seed]), as between two utterances of the same speaker; a little noise is added.
     */
    fun speech(
        vowels: List<Vowel> = WORD,
        ms: Int = 800,
        pitch: Double = 120.0,
        variation: Double = 0.0,
        seed: Int = 1,
    ): ShortArray {
        val random = Random(seed)
        fun vary() = 1 + variation * (random.nextDouble() * 2 - 1)
        val f0 = pitch * vary()
        val shaped = vowels.map { Vowel(it.f1 * vary(), it.f2 * vary()) }
        val harmonics = (1..(7_000 / f0).toInt()).toList()
        val gains = harmonics.map { vary() }
        val total = samples(ms)
        return ShortArray(total) { n ->
            val at = n.toDouble() / total * (shaped.size - 1)
            val from = at.toInt().coerceAtMost(shaped.size - 2)
            val part = at - from
            val f1 = shaped[from].f1 * (1 - part) + shaped[from + 1].f1 * part
            val f2 = shaped[from].f2 * (1 - part) + shaped[from + 1].f2 * part
            var sum = 0.0
            harmonics.forEachIndexed { i, h ->
                val hz = h * f0
                sum += gains[i] * (resonance(hz, f1) + 0.6 * resonance(hz, f2) + 0.01) * sin(2 * PI * hz * n / RATE)
            }
            val loudness = 0.15 + 0.85 * sin(PI * ((n.toDouble() / total * 3) % 1.0))
            (2_500 * loudness * sum + random.nextInt(-20, 21)).toInt().coerceIn(-32_768, 32_767).toShort()
        }
    }

    /**
     * A plain harmonic stack without formants, its pitch gliding through [pitches]. The spectrum
     * moves with the pitch here, unlike in [speech]. [variation] and [seed] as there.
     */
    fun harmonicStack(pitches: List<Double>, ms: Int = 800, variation: Double = 0.0, seed: Int = 1): ShortArray {
        val random = Random(seed)
        fun vary() = 1 + variation * (random.nextDouble() * 2 - 1)
        val glide = pitches.map { it * vary() }
        val gains = List(12) { vary() / (it + 1) }
        val total = samples(ms)
        var phase = 0.0
        return ShortArray(total) { n ->
            val at = n.toDouble() / total * (glide.size - 1)
            val from = at.toInt().coerceAtMost(glide.size - 2)
            phase += 2 * PI * (glide[from] + (glide[from + 1] - glide[from]) * (at - from)) / RATE
            var sum = 0.0
            gains.forEachIndexed { i, gain -> sum += gain * sin((i + 1) * phase) }
            (4_000 * sum + random.nextInt(-20, 21)).toInt().toShort()
        }
    }

    private fun resonance(hz: Double, centre: Double): Double {
        val d = (hz - centre) / 150.0
        return exp(-d * d / 2)
    }
}
