package com.hermesvoice

import org.junit.Assert.assertEquals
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
    fun computeRmsMatchesConstantAmplitude() {
        assertEquals(0.0, VoiceEndpointer.computeRms(ShortArray(0)), 0.001)
        assertEquals(0.0, VoiceEndpointer.computeRms(silentFrame), 0.001)
        assertEquals(2000.0, VoiceEndpointer.computeRms(speechFrame), 0.001)
    }
}
