package com.hermesvoice

import com.hermesvoice.BargeInCapture.Step
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BargeInCaptureTest {

    /** A constant frame, so its RMS is [level] and the captured audio shows which frames are in it. */
    private fun frame(level: Int, size: Int = 1600) = ShortArray(size) { level.toShort() }

    private fun BargeInCapture.feed(vararg levels: Int) = levels.map { onFrame(frame(it)) }

    /** The level of each captured frame. */
    private fun BargeInCapture.levels() = utterance().toList().chunked(1600).map { it.first().toInt() }

    /** Feeds [level] until the utterance is over; returns how many frames that took. */
    private fun BargeInCapture.feedUntilDone(level: Int): Int {
        for (count in 1..500) if (onFrame(frame(level)) == Step.DONE) return count
        error("never done")
    }

    @Test
    fun nothingIsCapturedBeforeSpeech() {
        val capture = BargeInCapture()
        repeat(50) { assertEquals(Step.WAITING, capture.onFrame(frame(100))) }
        assertEquals(0, capture.utterance(remainder = frame(100, size = 10)).size)
    }

    @Test
    fun theUtteranceStartsFiveFramesBeforeItsFirstFrame() {
        val capture = BargeInCapture()
        capture.feed(101, 102, 103, 104, 105, 106, 107)
        assertEquals(listOf(Step.WAITING, Step.WAITING, Step.TRIGGERED), capture.feed(1000, 2000, 1000))
        assertEquals(Step.RECORDING, capture.onFrame(frame(1200)))
        assertEquals(listOf(103, 104, 105, 106, 107, 1000, 2000, 1000, 1200), capture.levels())
    }

    @Test
    fun theStartIsRightAfterALongReplyToo() {
        val capture = BargeInCapture()
        repeat(300) { capture.onFrame(frame(100)) }
        capture.feed(1000, 2000, 1000)
        assertEquals(List(5) { 100 } + listOf(1000, 2000, 1000), capture.levels())
    }

    @Test
    fun aShortCommandEndsAfterTheSilenceHangover() {
        val capture = BargeInCapture()
        repeat(6) { capture.onFrame(frame(100)) }
        capture.feed(1000, 2000, 1000)
        assertEquals(8, capture.feedUntilDone(level = 60)) // 750 ms in 100 ms frames
        // The silence is cut to the usual three frames.
        assertEquals(List(5) { 100 } + listOf(1000, 2000, 1000, 60, 60, 60), capture.levels())
    }

    @Test
    fun steadyLoudSpeechIsNotTakenForNoise() {
        val capture = BargeInCapture()
        repeat(6) { capture.onFrame(frame(100)) }
        capture.feed(3000, 5000, 2500)
        repeat(20) { assertEquals(Step.RECORDING, capture.onFrame(frame(if (it % 2 == 0) 3000 else 4000))) }
    }

    @Test
    fun roomNoiseAfterADigitallySilentStartStillEndsTheUtterance() {
        val capture = BargeInCapture()
        repeat(6) { capture.onFrame(frame(0)) }
        capture.feed(1000, 2000, 1000)
        assertEquals(8, capture.feedUntilDone(level = 120))
    }

    @Test
    fun endlessSpeechEndsAfterFifteenSecondsWithItsEndKept() {
        val capture = BargeInCapture()
        repeat(6) { capture.onFrame(frame(100)) }
        capture.feed(1000, 2000, 1000)
        var frames = 3
        while (true) {
            frames++
            // A short pause now and then, as in real speech.
            if (capture.onFrame(frame(if (frames % 10 < 2) 100 else 2000)) == Step.DONE) break
        }
        assertEquals(150, frames)
        assertEquals((5 + 150) * 1600, capture.utterance().size)
    }

    @Test
    fun anEarlyStopKeepsEverythingUpToTheIncompleteFrame() {
        val capture = BargeInCapture()
        repeat(6) { capture.onFrame(frame(100)) }
        capture.feed(1000, 2000, 1000, 90, 90, 90, 90, 90)
        val pcm = capture.utterance(remainder = frame(7, size = 10))
        assertEquals((5 + 3 + 5) * 1600 + 10, pcm.size)
        assertArrayEquals(frame(7, size = 10), pcm.copyOfRange(pcm.size - 10, pcm.size))
    }

    @Test
    fun aLongSteadyRunBeforeTheDetectionKeepsOnlyItsLatestFrames() {
        val capture = BargeInCapture()
        repeat(6) { capture.onFrame(frame(100)) }
        repeat(100) { assertEquals(Step.WAITING, capture.onFrame(frame(1000))) }
        assertEquals(Step.TRIGGERED, capture.onFrame(frame(1600)))
        // Only the detector's kept run (10 frames) plus the 5-frame pre-roll is kept.
        assertEquals(List(14) { 1000 } + 1600, capture.levels())
    }
}