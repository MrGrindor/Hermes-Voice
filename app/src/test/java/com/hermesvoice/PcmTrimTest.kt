package com.hermesvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmTrimTest {

    private fun frame(level: Int) = ShortArray(4) { level.toShort() }

    /** Every frame has a level of its own, so the result shows which ones were kept. */
    private fun levels(frames: List<ShortArray>) = frames.map { it[0].toInt() }

    /** 12 quiet frames (0..11), loud ones at 12, 13 and 14, then 8 quiet ones (50..57). */
    private val utterance: List<ShortArray> =
        List(12) { frame(it) } + listOf(frame(500), frame(501), frame(502)) + List(8) { frame(50 + it) }

    @Test
    fun theStartComesFromTheDetectionIndexAndTheEndFromTheLastLoudFrame() {
        val trimmed = PcmTrim.trimFrames(utterance, 100.0, speechDetectedIndex = 14, endedOnSilence = true)
        assertEquals((6..11) + listOf(500, 501, 502, 50, 51, 52), levels(trimmed))
    }

    @Test
    fun aQuietLeadInIsKeptEvenWhenTheFinalFloorIsHigh() {
        // Quiet words at 12..14 were detected; loud ones follow and lift the threshold to 1000.
        val frames = List(12) { frame(it) } + listOf(frame(200), frame(201), frame(202)) +
            List(10) { frame(300 + it) } + frame(2000) + List(6) { frame(50 + it) }
        val trimmed = PcmTrim.trimFrames(frames, 1000.0, speechDetectedIndex = 14, endedOnSilence = true)
        assertEquals((6..11) + listOf(200, 201, 202) + (300..309) + listOf(2000, 50, 51, 52), levels(trimmed))
    }

    @Test
    fun theEndIsNotTrimmedWhenTheTimeLimitEndedIt() {
        val trimmed = PcmTrim.trimFrames(utterance, 100.0, speechDetectedIndex = 14, endedOnSilence = false)
        assertEquals(utterance.drop(6), trimmed)
    }

    @Test
    fun withoutADetectionIndexTheFirstLoudFrameCounts() {
        val trimmed = PcmTrim.trimFrames(utterance, 100.0, speechDetectedIndex = null, endedOnSilence = true)
        assertEquals((7..11) + listOf(500, 501, 502, 50, 51, 52), levels(trimmed))
    }

    @Test
    fun rollLengthsAreExactAndIndependent() {
        val trimmed = PcmTrim.trimFrames(
            utterance, 100.0, speechDetectedIndex = null, endedOnSilence = true, preRollFrames = 1, postRollFrames = 0,
        )
        assertEquals(listOf(11, 500, 501, 502), levels(trimmed))
    }

    @Test
    fun rollsStopAtTheEndsOfTheRecording() {
        val frames = listOf(frame(1), frame(500), frame(501), frame(502), frame(2))
        assertEquals(frames, PcmTrim.trimFrames(frames, 100.0, speechDetectedIndex = 3, endedOnSilence = true))
        assertEquals(frames, PcmTrim.trimFrames(frames, 100.0, speechDetectedIndex = null, endedOnSilence = true))
    }

    @Test
    fun allBelowTheThresholdKeepsTheEndAndWithoutIndexEverything() {
        val frames = List(20) { frame(it) }
        assertEquals(frames, PcmTrim.trimFrames(frames, 100.0, speechDetectedIndex = null, endedOnSilence = true))
        assertEquals(
            frames.drop(4),
            PcmTrim.trimFrames(frames, 100.0, speechDetectedIndex = 12, endedOnSilence = true),
        )
    }

    @Test
    fun theEndNeverComesBeforeTheStart() {
        // The only loud frame is long before the detected speech.
        val frames = listOf(frame(500)) + List(30) { frame(it) }
        val trimmed = PcmTrim.trimFrames(frames, 100.0, speechDetectedIndex = 28, endedOnSilence = true)
        assertEquals(listOf(frames[20]), trimmed)
    }

    @Test
    fun emptyListStaysEmpty() {
        assertTrue(PcmTrim.trimFrames(emptyList(), 100.0, speechDetectedIndex = 3, endedOnSilence = true).isEmpty())
        assertTrue(PcmTrim.trimFrames(emptyList(), 100.0, speechDetectedIndex = null, endedOnSilence = false).isEmpty())
    }

    @Test
    fun theInputIsNotModified() {
        val frames = utterance.toMutableList()
        val order = frames.toList()
        val samples = frames.map { it.copyOf() }
        PcmTrim.trimFrames(frames, 100.0, speechDetectedIndex = 14, endedOnSilence = true)
        assertEquals(order, frames)
        frames.forEachIndexed { i, frame -> assertArrayEquals(samples[i], frame) }
    }
}
