package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** Quiet, loud and bursty frames for the music visualizer's auto-ranging meter. */
class SongLevelMeterTest {
    private fun frame(amplitude: Double, freq: Double = 440.0, n: Int = 1600): ShortArray =
        ShortArray(n) { i -> (amplitude * sin(2 * PI * freq * i / 16000.0)).toInt().toShort() }

    /** Sum of sine partials: (amplitude, frequency) pairs. */
    private fun mix(vararg parts: Pair<Double, Double>, n: Int = 1600): ShortArray =
        ShortArray(n) { i ->
            parts.sumOf { (amplitude, freq) -> amplitude * sin(2 * PI * freq * i / 16000.0) }.toInt().toShort()
        }

    @Test
    fun midsAndHighsMoveTheBarWithSteadyBass() {
        val meter = SongLevelMeter()
        // A bass line alone (100 Hz, loud): the bar should sit near the middle and stay there.
        var bassOnly = 0f
        repeat(25) { bassOnly = meter.onFrame(mix(3000.0 to 100.0)) }
        assertTrue("steady bass level was $bassOnly", bassOnly in 0.35f..0.65f)

        // Same bass, plus a bright mid/high layer (4.5 kHz hats/snare energy) for three frames.
        var bright = bassOnly
        repeat(3) { bright = meter.onFrame(mix(3000.0 to 100.0, 350.0 to 4500.0)) }
        assertTrue("mids/highs did not lift the bar: $bassOnly -> $bright", bright > bassOnly + 0.12f)
    }

    @Test
    fun deadSilenceAndDitherStayLow() {
        val meter = SongLevelMeter()
        var level = 0f
        repeat(30) { level = meter.onFrame(frame(1.0)) }
        assertTrue("near-silence level was $level", level < 0.25f)
    }

    @Test
    fun distantMusicSwingsAroundMidScale() {
        val meter = SongLevelMeter()
        // Music at a distance: RMS ~120, then quieter and louder phrases.
        var mid = 0f
        repeat(20) { mid = meter.onFrame(frame(170.0)) } // RMS ~120
        assertTrue("steady music level was $mid", mid in 0.35f..0.9f)

        // A louder phrase lifts the bar, a dip lets it fall again.
        var loud = mid
        repeat(10) { loud = meter.onFrame(frame(280.0)) }
        assertTrue("louder phrase did not rise: $mid -> $loud", loud > mid + 0.15f || loud > 0.9f)

        var quiet = loud
        repeat(25) { quiet = meter.onFrame(frame(70.0)) } // RMS ~50
        assertTrue("dip did not fall: $loud -> $quiet", quiet < loud - 0.15f)
    }

    @Test
    fun beatsShowUpAsMovement() {
        val meter = SongLevelMeter()
        var level = 0f
        repeat(15) { level = meter.onFrame(frame(170.0)) }
        val before = level
        // One beat: a much louder frame right after the steady body.
        val beat = meter.onFrame(frame(520.0))
        assertTrue("beat frame did not jump: $before -> $beat", beat > before + 0.15f)
        assertTrue(beat <= 1f)
    }

    @Test
    fun smallLevelChangesStillSwingTheBar() {
        val meter = SongLevelMeter()
        var steady = 0f
        repeat(25) { steady = meter.onFrame(frame(170.0)) }
        // Compressed music: a 15 % louder stretch should still move the bar clearly.
        var louder = steady
        repeat(3) { louder = meter.onFrame(frame(195.0)) }
        assertTrue("15% louder barely moved: $steady -> $louder", louder > steady + 0.12f)

        // ... and a 12 % dip should visibly drop it.
        var quieter = louder
        repeat(6) { quieter = meter.onFrame(frame(150.0)) }
        assertTrue("12% dip barely moved: $louder -> $quieter", quieter < louder - 0.12f)
    }

    @Test
    fun distantQuietMusicStillMoves() {
        val meter = SongLevelMeter()
        // Music far from the phone: very low absolute peaks (RMS ~40), still above room noise.
        var level = 0f
        repeat(15) { level = meter.onFrame(frame(60.0)) }
        assertTrue("far music did not register: $level", level > 0.2f)
        var louder = level
        repeat(4) { louder = meter.onFrame(frame(95.0)) }
        assertTrue("far music louder phrase barely moved: $level -> $louder", louder > level + 0.12f)
    }

    @Test
    fun closeLoudMusicDoesNotPeg() {
        val meter = SongLevelMeter()
        // Music right next to the phone: peaks near full scale.
        var steady = 0f
        repeat(25) { steady = meter.onFrame(frame(30000.0)) }
        assertTrue("loud steady music pegged at $steady", steady in 0.3f..0.75f)
        var dip = steady
        repeat(5) { dip = meter.onFrame(frame(18000.0)) }
        assertTrue("loud music dip barely moved: $steady -> $dip", dip < steady - 0.12f)
    }

    @Test
    fun silenceIsZeroAndNeverExceedsOne() {
        val meter = SongLevelMeter()
        assertEquals(0f, meter.onFrame(ShortArray(1600)), 1e-6f)
        var level = 0f
        repeat(50) { level = meter.onFrame(frame(32000.0)) }
        assertTrue(level <= 1f)
        assertTrue(level >= 0f)
    }
}
