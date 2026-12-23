package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class ClockTimeTest {
    private val utc: ZoneId = ZoneOffset.UTC
    private val paris: ZoneId = ZoneId.of("Europe/Paris")

    private fun at(local: String, zone: ZoneId = utc): Long =
        LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun aTimerEndsAfterItsSeconds() {
        assertEquals(1_001_000L, ClockTime.timerTrigger(1_000_000L, 1))
        assertEquals(1_000_000L + 86_400_000L, ClockTime.timerTrigger(1_000_000L, 86_400))
    }

    @Test
    fun anAlarmLaterTodayIsToday() {
        assertEquals(at("2026-12-23T07:30:00"), ClockTime.nextAlarm(at("2026-12-23T07:29:59"), 7, 30, utc))
    }

    @Test
    fun anAlarmTimeAlreadyReachedIsTomorrow() {
        assertEquals(at("2026-12-24T07:30:00"), ClockTime.nextAlarm(at("2026-12-23T07:30:00"), 7, 30, utc))
        assertEquals(at("2026-12-24T07:30:00"), ClockTime.nextAlarm(at("2026-12-23T07:30:10"), 7, 30, utc))
    }

    @Test
    fun anAlarmWrapsAroundMidnightAndTheYear() {
        assertEquals(at("2027-01-01T00:00:00"), ClockTime.nextAlarm(at("2026-12-31T23:59:00"), 0, 0, utc))
    }

    @Test
    fun anAlarmFollowsTheWallClockOverADstChange() {
        // The clocks go forward in the night to 2026-03-29: only 23 hours to the same time.
        val evening = at("2026-03-28T07:30:00", paris)
        assertEquals(evening + 23 * 3_600_000L, ClockTime.nextAlarm(evening, 7, 30, paris))
    }

    @Test
    fun anAlarmInARepeatedHourUsesTheSecondPassWhenTheFirstIsOver() {
        // 02:45 summer time on 2026-10-25; 02:30 comes round again 45 minutes later.
        val now = at("2026-10-25T02:45:00", paris)
        assertEquals(now + 45 * 60_000L, ClockTime.nextAlarm(now, 2, 30, paris))
    }

    @Test
    fun overdueEntriesFireInASecondAndOthersOnTime() {
        assertEquals(6_000L, ClockTime.rearmAt(triggerAt = 1_000L, nowMs = 5_000L))
        assertEquals(6_000L, ClockTime.rearmAt(triggerAt = 5_000L, nowMs = 5_000L))
        assertEquals(5_001L, ClockTime.rearmAt(triggerAt = 5_001L, nowMs = 5_000L))
    }

    @Test
    fun entriesAreStaleOnlyAfterADay() {
        val now = 10 * ClockTime.STALE_AFTER_MS
        assertFalse(ClockTime.isStale(now + 1, now))
        assertFalse(ClockTime.isStale(now - ClockTime.STALE_AFTER_MS, now))
        assertTrue(ClockTime.isStale(now - ClockTime.STALE_AFTER_MS - 1, now))
    }

    @Test
    fun resultTexts() {
        assertEquals("Timer set · Pasta · 5:00", ClockTexts.timerSet("Pasta", 300))
        assertEquals("Timer set · Timer · 0:09", ClockTexts.timerSet(null, 9))
        assertEquals("Timer set · Timer · 1440:00", ClockTexts.timerSet(null, 86_400))
        assertEquals("Alarm set · Work · 07:05", ClockTexts.alarmSet("Work", 7, 5))
        assertEquals("Alarm set · 23:59", ClockTexts.alarmSet(null, 23, 59))
    }
}
