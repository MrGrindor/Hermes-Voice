package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {
    private val signals = WakeWordSignals
    private val word = signals.speech()

    private fun templates(vararg pcm: ShortArray) = pcm.map(WakeWordFeatures::extract)

    private fun assertMatches(sample: ShortArray, templates: List<WakeTemplate>) =
        assertTrue("score ${WakeWordMatcher.score(sample, templates)}", WakeWordMatcher.matches(sample, templates))

    /** Rejected by its score, not by its duration. */
    private fun assertDiffers(sample: ShortArray, templates: List<WakeTemplate>) {
        assertTrue(WakeWordMatcher.isDurationAllowed(sample))
        assertFalse("score ${WakeWordMatcher.score(sample, templates)}", WakeWordMatcher.matches(sample, templates))
    }

    @Test
    fun theSameRecordingScoresZero() {
        assertEquals(0.0, WakeWordMatcher.score(word, templates(word)), 1e-12)
        assertMatches(word, templates(word))
    }

    /** The recorder leaves some quiet around every utterance, only not always the same amount. */
    @Test
    fun moreSilenceAroundTheWordStillMatches() {
        val enrolled = templates(signals.noise(300, 20, seed = 1) + word + signals.noise(300, 20, seed = 2))
        assertMatches(signals.noise(600, 20, seed = 3) + word + signals.noise(300, 20, seed = 4), enrolled)
        assertMatches(signals.noise(300, 20, seed = 5) + word + signals.noise(600, 20, seed = 6), enrolled)

        val digital = templates(signals.silence(300) + word + signals.silence(300))
        assertMatches(signals.silence(500) + word + signals.silence(500), digital)
    }

    @Test
    fun otherSoundsDoNotMatch() {
        val enrolled = templates(word)
        assertDiffers(signals.speech(signals.OTHER_WORD), enrolled)
        assertDiffers(word.reversedArray(), enrolled)
        assertDiffers(signals.noise(800, 4_000), enrolled)
        assertDiffers(signals.tone(800, 1_000.0), enrolled)
        assertDiffers(signals.silence(800), enrolled)
    }

    @Test
    fun aSlightlyDifferentUtteranceMatches() {
        val enrolled = templates(word)
        for (seed in 2..6) assertMatches(signals.speech(variation = 0.05, seed = seed), enrolled)
    }

    @Test
    fun aHarmonicStackMatchesItsVariationsButNotAnotherPitch() {
        val pitches = listOf(200.0, 320.0, 240.0, 300.0)
        val enrolled = templates(signals.harmonicStack(pitches))
        for (seed in 2..6) assertMatches(signals.harmonicStack(pitches, variation = 0.05, seed = seed), enrolled)
        assertDiffers(signals.harmonicStack(pitches.map { it * 1.5 }), enrolled)
        assertDiffers(signals.harmonicStack(pitches.map { it * 2 }), enrolled)
    }

    @Test
    fun aFasterOrSlowerUtteranceIsAligned() {
        val enrolled = templates(word)
        for (ms in listOf(600, 700, 950, 1_100)) assertMatches(signals.speech(ms = ms), enrolled)
    }

    @Test
    fun theDurationIsLimited() {
        fun allowed(ms: Int) = WakeWordMatcher.isDurationAllowed(signals.silence(ms))
        assertEquals(listOf(false, true, true, false), listOf(349, 350, 2_200, 2_201).map(::allowed))

        for (ms in listOf(300, 2_500)) {
            val sample = signals.speech(ms = ms)
            assertEquals(0.0, WakeWordMatcher.score(sample, templates(sample)), 1e-12)
            assertFalse(WakeWordMatcher.matches(sample, templates(sample)))
        }
    }

    @Test
    fun oneMatchingTemplateIsEnough() {
        val other = signals.speech(signals.OTHER_WORD)
        assertDiffers(word, templates(other))
        assertMatches(word, templates(other, word))
        assertEquals(0.0, WakeWordMatcher.score(word, templates(other, word)), 1e-12)
    }

    @Test
    fun nothingToCompareNeverMatches() {
        assertFalse(WakeWordMatcher.matches(word, emptyList()))
        assertFalse(WakeWordMatcher.matches(word, listOf(emptyList())))
        assertEquals(Double.POSITIVE_INFINITY, WakeWordMatcher.score(ShortArray(100), templates(word)), 0.0)
    }
}
