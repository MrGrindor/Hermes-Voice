package com.hermesvoice

import com.hermesvoice.BargeInDetector.State.IGNORE
import com.hermesvoice.BargeInDetector.State.LISTEN
import com.hermesvoice.BargeInDetector.State.TRIGGERED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BargeInDetectorTest {

    private fun BargeInDetector.feed(vararg rms: Double) = rms.map { onFrame(it) }

    /** A detector past its warm-up on a steady [floor]; the next frame has index 4. */
    private fun warmedUp(floor: Double) = BargeInDetector().apply { repeat(4) { onFrame(floor) } }

    @Test
    fun speechAfterTheWarmUpTriggersOnceItsFramesVary() {
        val detector = BargeInDetector()
        assertEquals(List(4) { IGNORE }, detector.feed(100.0, 110.0, 100.0, 105.0))
        assertEquals(listOf(LISTEN, LISTEN), detector.feed(120.0, 110.0))
        // 1500/1200 is below the variation limit; the quieter fourth frame settles it.
        assertEquals(listOf(LISTEN, LISTEN, LISTEN, TRIGGERED), detector.feed(800.0, 1500.0, 1200.0, 700.0))
        assertEquals(9, detector.triggeredAtFrame)
        assertEquals(6, detector.speechStartFrame)
    }

    @Test
    fun theWarmUpNeverTriggersNorCountsTowardsARun() {
        val detector = BargeInDetector()
        assertEquals(List(4) { IGNORE }, detector.feed(50.0, 1000.0, 3000.0, 1500.0))
        assertEquals(listOf(LISTEN, LISTEN, TRIGGERED), detector.feed(1000.0, 2000.0, 900.0))
        assertEquals(6, detector.triggeredAtFrame)
        assertEquals(4, detector.speechStartFrame)
    }

    @Test
    fun aSteadyLoudEchoDoesNotTrigger() {
        val detector = warmedUp(100.0)
        repeat(100) { assertEquals(LISTEN, detector.onFrame(2000.0)) }
        assertNull(detector.triggeredAtFrame)
        assertNull(detector.speechStartFrame)
    }

    @Test
    fun aSteadyToneStartingMidFrameDoesNotTrigger() {
        // The partly filled first frame must not pass for a quiet syllable of a steady tone.
        val detector = warmedUp(100.0)
        assertEquals(List(4) { LISTEN }, detector.feed(1000.0, 2000.0, 2000.0, 2000.0))
        assertNull(detector.triggeredAtFrame)
    }

    @Test
    fun theVariationMustReachItsLimit() {
        assertEquals(LISTEN, warmedUp(100.0).feed(1000.0, 1499.0, 1000.0).last())
        assertEquals(TRIGGERED, warmedUp(100.0).feed(1000.0, 1500.0, 1000.0).last())
    }

    @Test
    fun aRunThatStartsSteadyTriggersOnceItVaries() {
        val detector = warmedUp(100.0)
        assertEquals(listOf(LISTEN, LISTEN, LISTEN, LISTEN), detector.feed(1000.0, 1000.0, 1000.0, 1000.0))
        assertEquals(TRIGGERED, detector.onFrame(1600.0))
        assertEquals(8, detector.triggeredAtFrame)
        assertEquals(4, detector.speechStartFrame)
    }

    @Test
    fun aHighEchoFloorNeedsLouderSpeech() {
        val barelyAbove = warmedUp(500.0)
        assertEquals(1500.0, barelyAbove.thresholdRms, 0.001)
        assertEquals(List(4) { LISTEN }, barelyAbove.feed(700.0, 1400.0, 900.0, 1450.0))
        assertEquals(TRIGGERED, warmedUp(500.0).feed(1600.0, 3000.0, 1800.0).last())
    }

    @Test
    fun theThresholdIsClamped() {
        assertEquals(250.0, warmedUp(0.0).thresholdRms, 0.001)
        assertEquals(250.0, warmedUp(80.0).thresholdRms, 0.001)
        assertEquals(300.0, warmedUp(100.0).thresholdRms, 0.001)
        assertEquals(3000.0, warmedUp(1000.0).thresholdRms, 0.001)
        assertEquals(3000.0, warmedUp(5000.0).thresholdRms, 0.001)
        assertEquals(3000.0, BargeInDetector().thresholdRms, 0.001)
        // The limit itself counts as speech.
        assertEquals(TRIGGERED, warmedUp(10.0).feed(250.0, 400.0, 250.0).last())
        assertEquals(LISTEN, warmedUp(10.0).feed(249.0, 400.0, 250.0).last())
    }

    @Test
    fun aFrameBelowTheThresholdResetsTheRun() {
        val detector = warmedUp(100.0)
        assertEquals(
            List(5) { LISTEN } + TRIGGERED,
            detector.feed(1000.0, 2000.0, 200.0, 1000.0, 2600.0, 1200.0),
        )
        assertEquals(9, detector.triggeredAtFrame)
        assertEquals(7, detector.speechStartFrame)
    }

    @Test
    fun theFloorFollowsQuieterFramesButNotTheRun() {
        val detector = warmedUp(500.0)
        detector.onFrame(200.0)
        assertEquals(600.0, detector.thresholdRms, 0.001)
        detector.onFrame(400.0) // louder than the floor: no change
        assertEquals(600.0, detector.thresholdRms, 0.001)

        val aboveTheUpperLimit = warmedUp(4000.0)
        aboveTheUpperLimit.onFrame(3200.0) // below the floor, yet part of a run
        assertEquals(3000.0, aboveTheUpperLimit.thresholdRms, 0.001)
    }

    @Test
    fun aLongSteadyRunBeforeTheSpeechKeepsOnlyItsLatestFrames() {
        val detector = warmedUp(100.0)
        repeat(50) { assertEquals(LISTEN, detector.onFrame(1000.0)) }
        assertEquals(TRIGGERED, detector.onFrame(1600.0))
        assertEquals(54, detector.triggeredAtFrame)
        assertEquals(45, detector.speechStartFrame)
    }

    @Test
    fun itStaysTriggered() {
        val detector = warmedUp(100.0)
        detector.feed(1000.0, 2000.0, 900.0)
        assertEquals(List(3) { TRIGGERED }, detector.feed(0.0, 100.0, 3000.0))
        assertEquals(6, detector.triggeredAtFrame)
        assertEquals(4, detector.speechStartFrame)
    }
}
