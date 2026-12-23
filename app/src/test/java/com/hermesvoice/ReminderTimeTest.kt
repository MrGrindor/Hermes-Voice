package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

class ReminderTimeTest {
    private val now = 1_700_000_000_000L
    private val utc: ZoneId = ZoneOffset.UTC

    private fun action(vararg args: Pair<String, Any?>) =
        DeviceAction(type = "set_reminder", args = mapOf("type" to "set_reminder", *args))

    @Test
    fun inSecondsAndMinutesAreRelativeToNow() {
        assertEquals(ReminderTimeResult.Valid(now + 90_000L), ReminderTime.triggerAt(action("in_seconds" to 90), now, utc))
        assertEquals(ReminderTimeResult.Valid(now + 150_000L), ReminderTime.triggerAt(action("in_minutes" to "2.5"), now, utc))
    }

    @Test
    fun inSecondsTakesPrecedenceOverMinutesAndIso() {
        val result = ReminderTime.triggerAt(
            action("in_seconds" to 10, "in_minutes" to 5, "when_iso" to "2099-01-01T00:00:00Z"),
            now,
            utc,
        )
        assertEquals(ReminderTimeResult.Valid(now + 10_000L), result)
    }

    @Test
    fun nonPositiveOrSubMillisecondRelativeTimesAreInPast() {
        assertEquals(ReminderTimeResult.InPast, ReminderTime.triggerAt(action("in_seconds" to 0), now, utc))
        assertEquals(ReminderTimeResult.InPast, ReminderTime.triggerAt(action("in_minutes" to -1), now, utc))
        assertEquals(ReminderTimeResult.InPast, ReminderTime.triggerAt(action("in_seconds" to 0.0001), now, utc))
    }

    @Test
    fun nonNumericOrNonFiniteRelativeTimesAreUnparseable() {
        assertEquals(ReminderTimeResult.Unparseable, ReminderTime.triggerAt(action("in_seconds" to "soon"), now, utc))
        assertEquals(ReminderTimeResult.Unparseable, ReminderTime.triggerAt(action("in_minutes" to Double.NaN), now, utc))
        assertEquals(ReminderTimeResult.Unparseable, ReminderTime.triggerAt(action("in_seconds" to "Infinity"), now, utc))
    }

    @Test
    fun missingTimeIsUnparseable() {
        assertEquals(ReminderTimeResult.Unparseable, ReminderTime.triggerAt(action(), now, utc))
        assertEquals(ReminderTimeResult.Unparseable, ReminderTime.triggerAt(action("when_iso" to "  "), now, utc))
        assertEquals(ReminderTimeResult.Unparseable, ReminderTime.triggerAt(action("when_iso" to "tomorrow"), now, utc))
    }

    @Test
    fun isoInThePastIsRejected() {
        assertEquals(
            ReminderTimeResult.InPast,
            ReminderTime.triggerAt(action("when_iso" to "2001-01-01T00:00:00Z"), now, utc),
        )
    }

    @Test
    fun parsesOffsetZonedInstantAndLocalTimestamps() {
        val expected = 1_893_456_000_000L // 2030-01-01T00:00:00Z
        assertEquals(expected, ReminderTime.parseIsoTimestamp("2030-01-01T00:00:00Z", utc))
        assertEquals(expected, ReminderTime.parseIsoTimestamp("2030-01-01T01:00:00+01:00", utc))
        assertEquals(expected, ReminderTime.parseIsoTimestamp("2030-01-01T01:00+01:00[Europe/Paris]", utc))
        assertEquals(expected, ReminderTime.parseIsoTimestamp("2030-01-01T00:00", utc))
        assertEquals(expected - 3_600_000L, ReminderTime.parseIsoTimestamp("2030-01-01T00:00", ZoneOffset.ofHours(1)))
    }

    @Test
    fun acceptsSpaceBetweenDateAndTime() {
        assertEquals(1_893_456_000_000L, ReminderTime.parseIsoTimestamp("2030-01-01 00:00:00", utc))
    }

    @Test
    fun rejectsGarbage() {
        assertNull(ReminderTime.parseIsoTimestamp("2030-13-45T99:99", utc))
        assertNull(ReminderTime.parseIsoTimestamp("", utc))
    }
}
