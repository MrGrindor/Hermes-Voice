package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEndpointerTest {

    private fun frameOf(amplitude: Short, size: Int = 1600): ShortArray =
        ShortArray(size) { amplitude }

    private val silentFrame = frameOf(0)
    private val speechFrame = frameOf(2000)

    @Test
    fun allSilenceTriggersNoSpeechTimeoutAt6Seconds() {
        val ep = VoiceEndpointer()
        repeat(59) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        }
        assertEquals(VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT, ep.onFrame(silentFrame))
        assertEquals(6000L, ep.elapsedMs)
    }

    @Test
    fun speechFollowedBy1200msSilenceReturnsDone() {
        val ep = VoiceEndpointer()
        // 500 ms speech
        repeat(5) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
        }
        // 1100 ms silence -> still continuing
        repeat(11) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        }
        // 1200 ms silence -> DONE
        assertEquals(VoiceEndpointer.Decision.DONE, ep.onFrame(silentFrame))
        assertEquals(1700L, ep.elapsedMs)
    }

    @Test
    fun shortBlipThenLongSilenceContinuesUntilNoSpeechTimeout() {
        val ep = VoiceEndpointer()
        // 100 ms blip (< minSpeechMs of 300 ms)
        assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
        // 1.2 s+ silence should NOT end early as DONE; continues until 6 s no-speech timeout.
        repeat(58) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        }
        assertEquals(VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT, ep.onFrame(silentFrame))
        assertEquals(6000L, ep.elapsedMs)
    }

    @Test
    fun continuousSpeechUpToMaxDurationReturnsDone() {
        val ep = VoiceEndpointer()
        repeat(149) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
        }
        assertEquals(VoiceEndpointer.Decision.DONE, ep.onFrame(speechFrame))
        assertEquals(15000L, ep.elapsedMs)
    }

    @Test
    fun silenceBeforeSpeechIsIgnored() {
        val ep = VoiceEndpointer()
        // 3 s of initial silence
        repeat(30) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        }
        // 300 ms of speech
        repeat(3) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
        }
        // 1100 ms of trailing silence
        repeat(11) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        }
        // 1200 ms of trailing silence -> DONE
        assertEquals(VoiceEndpointer.Decision.DONE, ep.onFrame(silentFrame))
        assertEquals(4500L, ep.elapsedMs)
    }

    @Test
    fun briefPauseMidSpeechResetsTrailingSilence() {
        val ep = VoiceEndpointer()
        repeat(4) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame)) }
        // 800 ms pause (< 1200 ms)
        repeat(8) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame)) }
        // User keeps speaking
        repeat(2) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame)) }
        // Now needs a full 1200 ms of silence again
        repeat(11) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame)) }
        assertEquals(VoiceEndpointer.Decision.DONE, ep.onFrame(silentFrame))
    }

    @Test
    fun theFrameThatDetectedSpeechIsRememberedOnce() {
        val ep = VoiceEndpointer()
        repeat(10) { ep.onFrame(silentFrame) }
        repeat(2) { ep.onFrame(speechFrame) }
        assertNull(ep.speechDetectedAtIndex)
        ep.onFrame(speechFrame)
        assertEquals(12, ep.speechDetectedAtIndex)
        repeat(5) { ep.onFrame(silentFrame) }
        repeat(5) { ep.onFrame(speechFrame) }
        assertEquals(12, ep.speechDetectedAtIndex)
    }

    @Test
    fun aShortUtteranceIsDetectedAtTheFrameThatEndsIt() {
        val ep = VoiceEndpointer(adaptiveLevel = AdaptiveSpeechLevel())
        repeat(10) { ep.onFrame(frameOf(20)) }
        repeat(3) { ep.onFrame(speechFrame) } // loud but flat: only its end settles it
        assertNull(ep.speechDetectedAtIndex)
        ep.onFrame(frameOf(20))
        assertEquals(13, ep.speechDetectedAtIndex)
    }

    @Test
    fun onlyTheDurationLimitCountsAsEndedAtMaxDuration() {
        val onSilence = VoiceEndpointer()
        repeat(5) { onSilence.onFrame(speechFrame) }
        repeat(11) { onSilence.onFrame(silentFrame) }
        assertEquals(VoiceEndpointer.Decision.DONE, onSilence.onFrame(silentFrame))
        assertFalse(onSilence.endedAtMaxDuration)

        val atLimit = VoiceEndpointer()
        repeat(149) { atLimit.onFrame(speechFrame) }
        assertFalse(atLimit.endedAtMaxDuration)
        assertEquals(VoiceEndpointer.Decision.DONE, atLimit.onFrame(speechFrame))
        assertTrue(atLimit.endedAtMaxDuration)

        val nothingSaid = VoiceEndpointer(noSpeechTimeoutMs = 1_000L, maxDurationMs = 1_000L)
        repeat(9) { nothingSaid.onFrame(silentFrame) }
        assertEquals(VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT, nothingSaid.onFrame(silentFrame))
        assertFalse(nothingSaid.endedAtMaxDuration)
    }

    @Test
    fun computeRmsMatchesConstantAmplitude() {
        assertEquals(0.0, VoiceEndpointer.computeRms(ShortArray(0)), 0.001)
        assertEquals(0.0, VoiceEndpointer.computeRms(silentFrame), 0.001)
        assertEquals(2000.0, VoiceEndpointer.computeRms(speechFrame), 0.001)
    }

    @Test
    fun scatteredShortNoiseBurstsDoNotCountAsSpeech() {
        val ep = VoiceEndpointer()
        // Repeat 200 ms burst + 100 ms silence (20 cycles = 6000 ms total).
        // Each burst is < minSpeechMs (300 ms), so speechMs resets on silence and never triggers.
        repeat(19) {
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
            assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        }
        assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
        assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame))
        assertEquals(VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT, ep.onFrame(silentFrame))
        assertFalse(ep.speechDetected)
        assertEquals(6000L, ep.elapsedMs)
    }

    @Test
    fun continuous300msBurstCountsAsSpeech() {
        val ep = VoiceEndpointer()
        // Initial scattered noise burst (200 ms) followed by silence should not count yet.
        repeat(2) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame)) }
        assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame))
        assertFalse(ep.speechDetected)

        // Now a continuous 300 ms burst triggers speechDetected.
        repeat(3) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(speechFrame)) }
        assertTrue(ep.speechDetected)

        // Followed by 1200 ms of silence -> DONE.
        repeat(11) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame)) }
        assertEquals(VoiceEndpointer.Decision.DONE, ep.onFrame(silentFrame))
    }

    @Test
    fun anUtteranceAlreadyUnderWayOnlyNeedsItsEnd() {
        val ep = VoiceEndpointer(speechAlreadyDetected = true)
        repeat(11) { assertEquals(VoiceEndpointer.Decision.CONTINUE, ep.onFrame(silentFrame)) }
        assertEquals(VoiceEndpointer.Decision.DONE, ep.onFrame(silentFrame))
        assertFalse(ep.endedAtMaxDuration)
        assertNull(ep.speechDetectedAtIndex)
    }
}
