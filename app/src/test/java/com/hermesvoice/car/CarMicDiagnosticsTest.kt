package com.hermesvoice.car

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CarMicDiagnosticsTest {

    private fun le(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, s ->
            out[2 * i] = (s and 0xFF).toByte()
            out[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    // ---------------------------------------------------------------- Pcm16LeDecoder

    @Test
    fun decodesLittleEndianSamples() {
        val d = Pcm16LeDecoder()
        assertArrayEquals(
            shortArrayOf(0, 1, -1, 32767, -32768, 0x1234),
            d.decode(le(0, 1, -1, 32767, -32768, 0x1234)),
        )
        assertFalse(d.hasCarry)
    }

    @Test
    fun oddByteCountIsCarriedToTheNextRead() {
        val bytes = le(1000, -2000, 3000)
        val d = Pcm16LeDecoder()
        val first = d.decode(bytes.copyOfRange(0, 3), 3) // sample 0 + low byte of sample 1
        assertArrayEquals(shortArrayOf(1000), first)
        assertTrue(d.hasCarry)
        val second = d.decode(bytes.copyOfRange(3, 6), 3)
        assertArrayEquals(shortArrayOf(-2000, 3000), second)
        assertFalse(d.hasCarry)
    }

    @Test
    fun singleBytesReassemble() {
        val bytes = le(-12345, 54)
        val d = Pcm16LeDecoder()
        val out = ArrayList<Short>()
        for (b in bytes) out += d.decode(byteArrayOf(b), 1).toList()
        assertEquals(listOf<Short>(-12345, 54), out)
    }

    @Test
    fun respectsLengthAndEmptyReads() {
        val d = Pcm16LeDecoder()
        val buf = le(7, 8, 9)
        assertArrayEquals(shortArrayOf(7, 8), d.decode(buf, 4))
        assertEquals(0, d.decode(buf, 0).size)
        assertFalse(d.hasCarry)
        d.decode(buf, 1)
        assertTrue(d.hasCarry)
        assertEquals(0, d.decode(buf, 0).size)
        assertTrue("an empty read keeps the carry", d.hasCarry)
    }

    // ---------------------------------------------------------------- CarMicStats

    @Test
    fun tracksBytesPeakRmsAndFirstByte() {
        val s = CarMicStats()
        assertEquals(-1L, s.firstByteMs)
        s.onBytes(0, 10)
        assertEquals(-1L, s.firstByteMs)
        s.onBytes(640, 1234)
        s.onBytes(640, 1300)
        assertEquals(1280L, s.bytes)
        assertEquals(1234L, s.firstByteMs)

        assertEquals(50, s.onFrame(shortArrayOf(10, -50, 20), 31.0))
        assertEquals(32768, s.onFrame(shortArrayOf(Short.MIN_VALUE, 0), 900.0))
        assertEquals(2, s.frames)
        assertEquals(5L, s.samples)
        assertEquals(32768, s.peak)
        assertEquals(900.0, s.maxRms, 0.0)
    }

    @Test
    fun silentMeansNoFrameReachedTheFloor() {
        val s = CarMicStats()
        assertTrue("no audio at all is silent", s.silent)
        s.onFrame(ShortArray(1600), 0.0)
        assertTrue("digital zeros are silent", s.silent)
        s.onFrame(shortArrayOf(99, -99), 99.0)
        assertTrue("below the floor is silent", s.silent)
        s.onFrame(shortArrayOf(0, CarMicStats.SILENT_PEAK.toShort()), 70.0)
        assertFalse("a quiet but live cabin is not silent", s.silent)
    }

    @Test
    fun summaryHasCountsButNoAudio() {
        val s = CarMicStats()
        s.onBytes(3200, 850)
        s.onFrame(ShortArray(1600) { 40 }, 40.0)
        val line = s.summary("NoSpeech, silent stream", 8012, false, "none", "no sound within 8000 ms")
        assertEquals(
            "car mic: NoSpeech, silent stream (no sound within 8000 ms); 8012 ms, bytes=3200, " +
                "samples=1600, firstByte=850 ms, peak=40, maxRms=40, speech=false, endpointer=none",
            line,
        )
        assertEquals(
            "$line, floor=17, threshold=50",
            s.summary("NoSpeech, silent stream", 8012, false, "none", "no sound within 8000 ms", 16.6, 50.0),
        )
        val none = CarMicStats().summary("Unavailable", 3, false, "none", "")
        assertTrue(none, none.contains("firstByte=none"))
        assertFalse(none, none.contains("()"))
    }

    // ---------------------------------------------------------------- CarMicWatch

    @Test
    fun waitsForTheFirstSoundThenGivesUp() {
        val w = CarMicWatch(startMs = 1_000)
        assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(1_000))
        assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(1_000 + CarMicWatch.FIRST_SOUND_TIMEOUT_MS - 1))
        assertEquals(CarMicWatch.Verdict.NO_SOUND, w.check(1_000 + CarMicWatch.FIRST_SOUND_TIMEOUT_MS))
    }

    @Test
    fun firstSoundWaitIsLongerThanTheEndpointersNoSpeechWindow() {
        // A car that takes a while to start must not cost the driver's first words.
        assertTrue(CarMicWatch.FIRST_SOUND_TIMEOUT_MS > com.hermesvoice.VoiceEndpointer().noSpeechTimeoutMs)
        assertTrue(
            CarMicWatch.OVERALL_CAP_MS >=
                CarMicWatch.FIRST_SOUND_TIMEOUT_MS + com.hermesvoice.VoiceEndpointer().maxDurationMs
        )
    }

    @Test
    fun silentBytesStillHitTheFirstSoundTimeout() {
        val w = CarMicWatch(startMs = 0)
        var t = 0L
        while (t < CarMicWatch.FIRST_SOUND_TIMEOUT_MS) {
            w.onBytes(t)
            assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(t))
            t += 20
        }
        w.onBytes(t)
        assertEquals(CarMicWatch.Verdict.NO_SOUND, w.check(t))
    }

    @Test
    fun soundStopsTheFirstSoundClock() {
        val w = CarMicWatch(startMs = 0)
        assertFalse(w.soundStarted)
        w.onBytes(7_000)
        w.onSound(7_000)
        w.onSound(7_500) // the first one counts
        assertTrue(w.soundStarted)
        w.onBytes(9_000)
        assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(9_000))
    }

    @Test
    fun stalledStreamEnds() {
        val w = CarMicWatch(startMs = 0)
        w.onBytes(500)
        w.onSound(500)
        assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(500 + CarMicWatch.STALL_MS - 1))
        assertEquals(CarMicWatch.Verdict.STALLED, w.check(500 + CarMicWatch.STALL_MS))
    }

    @Test
    fun noBytesAtAllIsNoSoundNotStalled() {
        val w = CarMicWatch(startMs = 0)
        assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(CarMicWatch.STALL_MS + 1))
        assertEquals(CarMicWatch.Verdict.NO_SOUND, w.check(CarMicWatch.FIRST_SOUND_TIMEOUT_MS))
    }

    @Test
    fun overallCapAlwaysEnds() {
        val w = CarMicWatch(startMs = 0)
        w.onSound(100)
        var t = 0L
        while (t < CarMicWatch.OVERALL_CAP_MS) {
            w.onBytes(t)
            assertEquals(CarMicWatch.Verdict.CONTINUE, w.check(t))
            t += 100
        }
        w.onBytes(t)
        assertEquals(CarMicWatch.Verdict.OVERALL_CAP, w.check(t))
    }

    // ---------------------------------------------------------------- notes

    @Test
    fun noSpeechNoteChoice() {
        assertEquals("silent", CarMicNotes.noSpeechNote(true, "quiet", "silent"))
        assertEquals("quiet", CarMicNotes.noSpeechNote(false, "quiet", "silent"))
    }

    @Test
    fun silentNoteStringExists() {
        // Unit tests run from the module directory.
        val xml = File("src/main/res/values/strings.xml").readText()
        val match = Regex("<string name=\"car_note_car_mic_silent\">([^<]*)</string>").find(xml)
        assertTrue("car_note_car_mic_silent missing", match != null)
        val text = match!!.groupValues[1].replace("\\'", "'")
        assertEquals(
            "No sound from the car mic — check the host's microphone or its car-audio settings, then try again.",
            text,
        )
        assertTrue("fits the two-line status row", CarTexts.lines(text).joinToString(" ") == text)
    }
}
