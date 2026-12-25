package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WakeWordFeaturesTest {
    @Test
    fun oneSecondHas98FramesOf12FiniteCoefficients() {
        val frames = WakeWordFeatures.extract(WakeWordSignals.speech(ms = 1_000))
        assertEquals(98, frames.size) // 1 + (16000 - 400) / 160
        assertTrue(frames.all { it.size == 12 && it.all(Double::isFinite) })
        assertTrue(frames.any { frame -> frame.any { abs(it) > 0.5 } })
    }

    @Test
    fun silenceIsAllZeros() {
        val frames = WakeWordFeatures.extract(WakeWordSignals.silence(500))
        assertEquals(48, frames.size)
        assertTrue(frames.all { frame -> frame.all { abs(it) < 1e-9 } })
    }

    @Test
    fun fullScaleAudioStaysFinite() {
        val square = ShortArray(8_000) { if (it / 20 % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        assertTrue(WakeWordFeatures.extract(square).all { frame -> frame.all(Double::isFinite) })
    }

    @Test
    fun theMeanOfEachCoefficientIsRemoved() {
        val frames = WakeWordFeatures.extract(WakeWordSignals.speech())
        for (c in 0 until 12) assertEquals(0.0, frames.sumOf { it[c] } / frames.size, 1e-9)
    }

    @Test
    fun loudnessDoesNotMatter() {
        val loud = WakeWordSignals.tone(300, 1_000.0)
        val quiet = ShortArray(loud.size) { (loud[it] / 2).toShort() }
        assertTrue(WakeWordMatcher.score(quiet, listOf(WakeWordFeatures.extract(loud))) < 0.1)
    }

    @Test
    fun fewerThanFiveFramesGiveNothing() {
        assertTrue(WakeWordFeatures.extract(ShortArray(0)).isEmpty())
        assertTrue(WakeWordFeatures.extract(ShortArray(1_039)).isEmpty())
        assertEquals(5, WakeWordFeatures.extract(ShortArray(1_040)).size) // 400 + 4 * 160
    }
}
