package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordCaptureTest {
    private val signals = WakeWordSignals
    private val word = signals.speech()

    private fun WakeWordCapture.feed(pcm: ShortArray): List<ShortArray> =
        pcm.toList().chunked(1_600).mapNotNull { onFrame(it.toShortArray()) }

    private fun quiet(ms: Int, seed: Int) = signals.noise(ms, 20, seed)

    @Test
    fun utterancesAreCutOutAndCompared() {
        val capture = WakeWordCapture()
        val enrolled = capture.feed(quiet(300, 1) + word + quiet(1_000, 2)).single()
        val heard = capture.feed(
            quiet(1_000, 3) + signals.speech(signals.OTHER_WORD) + quiet(1_000, 4) +
                signals.speech(variation = 0.03, seed = 5) + quiet(1_000, 6),
        )
        val templates = listOf(WakeWordFeatures.extract(enrolled))
        assertEquals(listOf(false, true), heard.map { WakeWordMatcher.matches(it, templates) })
    }

    @Test
    fun silenceNeverBecomesAnUtterance() {
        assertTrue(WakeWordCapture().feed(quiet(20_000, 1)).isEmpty())
    }

    /** The no-speech timeout, after 6 s, falls into the word at each of these offsets. */
    @Test
    fun aWordAcrossTheTimeoutIsNotCut() {
        val templates = listOf(WakeWordFeatures.extract(WakeWordCapture().feed(quiet(600, 1) + word + quiet(1_000, 2)).single()))
        for (before in 5_500..6_000 step 100) {
            val heard = WakeWordCapture().feed(quiet(before, 3) + word + quiet(1_000, 4))
            assertEquals("after $before ms", 1, heard.size)
            assertTrue("after $before ms", WakeWordMatcher.matches(heard.single(), templates))
        }
    }

    @Test
    fun endlessSpeechIsHandedOverButTooLongToMatch() {
        val talking = List(18) { word }.reduce { all, next -> all + next } // 14.4 s without a pause
        val heard = WakeWordCapture().feed(quiet(600, 1) + talking)
        assertEquals(1, heard.size)
        assertFalse(WakeWordMatcher.isDurationAllowed(heard.single()))
    }
}
