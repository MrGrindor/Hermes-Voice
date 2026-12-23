package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TurnTimingTest {
    private var now = 1_000L
    private val timing = TurnTiming { now }

    private fun markAfter(ms: Long, mark: TurnMark) {
        now += ms
        timing.mark(mark)
    }

    private fun upToReply() {
        markAfter(10, TurnMark.Recorded)
        markAfter(20, TurnMark.Transcribed)
        markAfter(1, TurnMark.TurnRequested)
        markAfter(30, TurnMark.Connected)
        markAfter(40, TurnMark.Replied)
    }

    @Test
    fun aSpokenReplyIsReportedOnceUpToPlaybackStart() {
        upToReply()
        markAfter(2, TurnMark.SpeakRequested)
        markAfter(50, TurnMark.SpeechFetched)
        markAfter(60, TurnMark.PlaybackStarted)
        now += 5_000
        assertEquals("turn timing: rec=10 stt=20 ws=30 agent=40 tts=50 play=60 total=213", timing.reportOnce())
        assertNull(timing.reportOnce())
    }

    @Test
    fun stagesThatDidNotHappenAreMinusOne() {
        upToReply()
        now += 4
        assertEquals("turn timing: rec=10 stt=20 ws=30 agent=40 tts=-1 play=-1 total=105", timing.reportOnce())
    }

    @Test
    fun streamingPlaybackStartingBeforeReplyCompletesStillReportsAgentAndPlaybackTotal() {
        markAfter(10, TurnMark.Recorded)
        markAfter(20, TurnMark.Transcribed)
        markAfter(1, TurnMark.TurnRequested)
        markAfter(30, TurnMark.Connected)
        markAfter(5, TurnMark.SpeakRequested)
        markAfter(15, TurnMark.SpeechFetched)
        markAfter(4, TurnMark.PlaybackStarted) // t = 1085 (total = 85)
        markAfter(100, TurnMark.Replied) // t = 1185 (agent = 1185 - 1061 = 124)
        now += 500
        assertEquals("turn timing: rec=10 stt=20 ws=30 agent=124 tts=15 play=4 total=85", timing.reportOnce())
        assertNull(timing.reportOnce())
    }
}
