package com.hermesvoice

import com.hermesvoice.VoiceEndpointer.Decision
import com.hermesvoice.car.CarMicStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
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

    private val minus30 = listOf(
        0, 0, 0, 4, 91, 61, 29, 82, 87, 56, 23, 30, 20, 61, 61, 31, 55, 26, 3, 19, 2, 0,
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
    fun minus30DbClipIsSpeech() = assertRecorded(minus30)

    @Test
    fun shortQuietCommandsAreSpeech() {
        for (command in listOf(listOf(120, 260, 240), listOf(90, 60, 180), listOf(120, 260, 240, 200))) {
            for (lead in listOf(List(10) { 10 }, List(10) { 0 })) {
                val car = Car()
                assertEquals(Decision.CONTINUE, car.feedAll(lead + command + 10))
                assertTrue("$command", car.endpointer.speechDetected)
                assertEquals(Decision.CONTINUE, car.feedAll(List(10) { 10 }))
                assertEquals("1.2 s after the command", Decision.DONE, car.feed(frame(10)))

                val phone = phoneEndpointer()
                assertEquals(Decision.CONTINUE, phone.feedAll(lead + command + List(11) { 10 }))
                assertEquals(Decision.DONE, phone.onFrame(frame(10)))
            }
        }
    }

    @Test
    fun shortLoudCommandIsSpeechEvenWhenFlat() {
        val ep = phoneEndpointer()
        assertEquals(Decision.CONTINUE, ep.feedAll(List(10) { 10 } + listOf(2000, 2600, 2200) + List(11) { 10 }))
        assertEquals(Decision.DONE, ep.onFrame(frame(10)))
    }

    @Test
    fun aShortBlipIsNotSpeech() {
        val ep = phoneEndpointer()
        assertEquals(Decision.CONTINUE, ep.feedAll(List(10) { 10 } + listOf(120, 260) + List(47) { 10 }))
        assertEquals(Decision.NO_SPEECH_TIMEOUT, ep.onFrame(frame(10)))
    }

    /** 100 ms of white noise with about the given RMS, which varies a little like real noise. */
    private fun noiseFrame(rms: Int, random: Random): ShortArray =
        ShortArray(1600) { (random.nextGaussian() * rms).roundToInt().toShort() }

    @Test
    fun veryLoudSteadyNoiseIsNotSpeech() {
        for (noise in listOf(300, 600, 750, 900, 1500, 4000)) {
            // From the first frame on, or after a silent microphone start with a partly filled frame.
            for (lead in listOf(emptyList(), List(10) { 0 } + noise / 2)) {
                val random = Random(noise.toLong())
                val car = Car()
                val phone = phoneEndpointer()
                car.feedAll(lead)
                phone.feedAll(lead)
                var carDecision = Decision.CONTINUE
                var phoneDecision = Decision.CONTINUE
                repeat(60) {
                    val frame = noiseFrame(noise, random)
                    if (carDecision == Decision.CONTINUE) carDecision = car.feed(frame)
                    if (phoneDecision == Decision.CONTINUE) phoneDecision = phone.onFrame(frame)
                }
                assertEquals("$noise", Decision.NO_SPEECH_TIMEOUT, carDecision)
                assertEquals("$noise", Decision.NO_SPEECH_TIMEOUT, phoneDecision)
            }
        }
    }

    @Test
    fun speechOverVeryLoudNoiseIsHeardAndEnds() {
        for (noise in listOf(600, 900)) {
            val car = Car()
            // The loud clip on top of the noise.
            val speech = full.subList(4, 18).map { sqrt((it * it + noise * noise).toDouble()).roundToInt() }
            assertEquals(Decision.CONTINUE, car.feedAll(List(10) { noise } + speech))
            assertTrue("$noise", car.endpointer.speechDetected)
            assertEquals(Decision.DONE, car.feedAll(List(12) { noise }))
        }
    }

    @Test
    fun longLoudSentenceIsNotCutShort() {
        for (gain in listOf(1, 3)) {
            val car = Car()
            val speech = full.subList(4, 18).map { it * gain }
            val sentence = List(8) { speech }.flatten()
            assertEquals(Decision.CONTINUE, car.feedAll(full.take(4) + sentence))
            assertTrue(car.endpointer.speechDetected)
            assertEquals(Decision.DONE, car.feedAll(List(12) { 0 }))
        }
    }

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
        // Noise above the fixed level lifts both thresholds over itself.
        repeat(30) { level.observe(1500.0) }
        assertEquals(1950.0, level.thresholdRms, 0.001)
        assertEquals(1950.0, level.releaseThresholdRms, 0.001)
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
