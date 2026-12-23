package com.hermesvoice

import com.hermesvoice.VoiceEndpointer.Decision
import com.hermesvoice.car.CarMicStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class AdaptiveSpeechLevelTest {

    // 100 ms frame RMS of one TTS clip ("Set a timer for five minutes.") at different levels.
    private val full = listOf(
        0, 0, 1, 113, 2867, 1917, 910, 2600, 2751, 1780, 731, 952, 640, 1938, 1939, 975, 1741, 811, 81, 598, 62, 3, 2,
    )
    private val minus18 = listOf(
        0, 0, 0, 14, 360, 241, 114, 327, 346, 224, 92, 119, 80, 244, 244, 122, 219, 102, 10, 75, 7, 0, 0,
    )
    private val minus24 = listOf(
        0, 0, 0, 7, 180, 121, 57, 164, 173, 112, 46, 60, 40, 122, 122, 61, 109, 51, 5, 37, 3, 0, 0,
    )

    /** A 100 ms, 200 Hz tone with the given RMS. */
    private fun frame(rms: Int): ShortArray = ShortArray(1600) { i ->
        (rms * sqrt(2.0) * sin(2 * PI * 200 * i / 16000)).roundToInt().toShort()
    }

    /** Feeds frames the way CarMicRecorder does: near-silence before the first sound only sets the floor. */
    private class Car {
        val level = AdaptiveSpeechLevel()
        val endpointer = VoiceEndpointer(adaptiveLevel = level)
        private var soundStarted = false

        fun feed(frame: ShortArray): Decision {
            if (!soundStarted && CarMicStats.peakOf(frame) < CarMicStats.SILENT_PEAK) {
                level.observe(VoiceEndpointer.computeRms(frame))
                return Decision.CONTINUE
            }
            soundStarted = true
            return endpointer.onFrame(frame)
        }
    }

    /** Feeds [levels] until a decision other than CONTINUE. */
    private fun Car.feedAll(levels: List<Int>): Decision {
        for (rms in levels) {
            val d = feed(frame(rms))
            if (d != Decision.CONTINUE) return d
        }
        return Decision.CONTINUE
    }

    private fun assertRecorded(levels: List<Int>) {
        val car = Car()
        // The clip alone: speech is known, so a stream that stalls here ends as Recorded.
        assertEquals(Decision.CONTINUE, car.feedAll(levels))
        assertTrue(car.endpointer.speechDetected)
        // With trailing silence it ends by itself.
        assertEquals(Decision.DONE, car.feedAll(List(12) { 0 }))
    }

    @Test
    fun fullLevelClipIsSpeech() = assertRecorded(full)

    @Test
    fun minus18DbClipIsSpeech() = assertRecorded(minus18)

    @Test
    fun minus24DbClipIsSpeech() = assertRecorded(minus24)

    @Test
    fun fixedThresholdStillMissesTheQuietClip() {
        val ep = VoiceEndpointer()
        minus18.forEach { ep.onFrame(frame(it)) }
        assertFalse(ep.speechDetected)
    }

    @Test
    fun quietSpeechAfterAQuietRoomIsSpeech() =
        assertRecorded(listOf(0, 12, 20, 8, 15, 20, 5, 18, 11, 20) + minus24.drop(4))

    @Test
    fun longQuietSentenceIsNotCutShort() {
        val car = Car()
        val speech = minus24.subList(4, 18)
        assertEquals(Decision.CONTINUE, car.feedAll(minus24.take(4) + speech + speech + speech + speech))
        assertTrue(car.endpointer.speechDetected)
        assertEquals(Decision.DONE, car.feedAll(List(12) { 0 }))
    }

    @Test
    fun steadyNoiseIsNotSpeech() {
        for (noise in listOf(300, 600)) {
            val car = Car()
            assertEquals(Decision.CONTINUE, car.feedAll(List(59) { noise }))
            assertEquals(Decision.NO_SPEECH_TIMEOUT, car.feed(frame(noise)))
            assertFalse(car.endpointer.speechDetected)
            assertEquals(800.0, car.level.thresholdRms, 0.0)
        }
    }

    @Test
    fun noiseAfterASilentMicrophoneStartIsNotSpeech() {
        for (noise in listOf(300, 600)) {
            val car = Car()
            // Zeros while the mic spins up, one partly filled frame, then cabin noise.
            assertEquals(Decision.CONTINUE, car.feedAll(List(10) { 0 } + listOf(noise / 2) + List(58) { noise }))
            assertEquals(Decision.NO_SPEECH_TIMEOUT, car.feed(frame(noise)))
            assertFalse(car.endpointer.speechDetected)
        }
    }

    @Test
    fun singleDropoutInNoiseDoesNotLowerTheThreshold() {
        val car = Car()
        car.feedAll(List(10) { 300 } + 0 + List(5) { 300 })
        assertEquals(300.0, car.level.floorRms!!, 1.0)
        assertEquals(800.0, car.level.thresholdRms, 0.0)
        assertFalse(car.endpointer.speechDetected)
    }

    @Test
    fun loudSpeechOverNoiseEndsWhenOnlyNoiseIsLeft() {
        for (noise in listOf(300, 600)) {
            val car = Car()
            assertEquals(Decision.CONTINUE, car.feedAll(List(10) { noise } + List(5) { 2000 } + List(11) { noise }))
            assertTrue(car.endpointer.speechDetected)
            assertEquals(Decision.DONE, car.feed(frame(noise)))
        }
    }

    @Test
    fun silenceTimesOutAtSixSeconds() {
        val ep = VoiceEndpointer(adaptiveLevel = AdaptiveSpeechLevel())
        repeat(59) { assertEquals(Decision.CONTINUE, ep.onFrame(frame(0))) }
        assertEquals(Decision.NO_SPEECH_TIMEOUT, ep.onFrame(frame(0)))
        assertFalse(ep.speechDetected)
        assertEquals(6000L, ep.elapsedMs)
    }

    @Test
    fun leadingSilenceSetsTheFloorButNotTheClock() {
        val car = Car()
        car.feedAll(List(50) { 10 })
        assertEquals(0L, car.endpointer.elapsedMs)
        assertEquals(10.0, car.level.floorRms!!, 1.0)
        assertEquals(50.0, car.level.thresholdRms, 0.0)
    }

    @Test
    fun thresholdFollowsTheFloorWithinItsClamp() {
        val level = AdaptiveSpeechLevel()
        level.observe(100.0)
        assertNull("one frame is not a floor yet", level.floorRms)
        assertEquals(800.0, level.thresholdRms, 0.0)
        level.observe(90.0)
        assertEquals(100.0, level.floorRms!!, 0.0)
        assertEquals(300.0, level.thresholdRms, 0.0)
        assertEquals(200.0, level.releaseThresholdRms, 0.0)
        // The floor forgets what is older than its 3 s window.
        repeat(30) { level.observe(400.0) }
        assertEquals(400.0, level.floorRms!!, 0.0)
        assertEquals(800.0, level.thresholdRms, 0.0)
    }

    // Phone path: VoiceRecorder feeds every frame, leading silence included, to the endpointer.

    private fun phoneEndpointer() = VoiceEndpointer(adaptiveLevel = AdaptiveSpeechLevel())

    /** Feeds [levels] until a decision other than CONTINUE. */
    private fun VoiceEndpointer.feedAll(levels: List<Int>): Decision {
        for (rms in levels) {
            val d = onFrame(frame(rms))
            if (d != Decision.CONTINUE) return d
        }
        return Decision.CONTINUE
    }

    @Test
    fun phoneQuietClipsAreSpeech() {
        val roomTone = listOf(0, 12, 20, 8, 15, 20, 5, 18, 11, 20)
        for (lead in listOf(List(10) { 0 }, roomTone)) {
            for (clip in listOf(minus18, minus24)) {
                val ep = phoneEndpointer()
                assertEquals(Decision.CONTINUE, ep.feedAll(lead))
                assertFalse(ep.speechDetected)
                assertEquals(Decision.CONTINUE, ep.feedAll(clip))
                assertTrue(ep.speechDetected)
                assertEquals(Decision.DONE, ep.feedAll(List(12) { 0 }))
            }
        }
    }

    @Test
    fun phoneSteadyNoiseTimesOut() {
        for (noise in listOf(300, 600)) {
            val ep = phoneEndpointer()
            assertEquals(Decision.CONTINUE, ep.feedAll(List(59) { noise }))
            assertEquals(Decision.NO_SPEECH_TIMEOUT, ep.onFrame(frame(noise)))
            assertFalse(ep.speechDetected)
        }
    }

    @Test
    fun phoneQuietRoomToneTimesOut() {
        // Varies far more than 1.7x, but stays under the 50 RMS minimum threshold.
        val ep = phoneEndpointer()
        assertEquals(Decision.CONTINUE, ep.feedAll(List(59) { listOf(0, 12, 45, 8, 20, 40)[it % 6] }))
        assertEquals(Decision.NO_SPEECH_TIMEOUT, ep.onFrame(frame(20)))
        assertFalse(ep.speechDetected)
    }
}
