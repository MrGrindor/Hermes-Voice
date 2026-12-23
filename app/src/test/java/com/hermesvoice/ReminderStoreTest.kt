package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderStoreTest {
    private var json = "[]"
    private var writes = 0
    private val store = ReminderStore(read = { json }, write = { json = it; writes++ })

    private fun entry(id: String) = ReminderEntry(id, "text $id", triggerAt = 1_000L)

    @Test
    fun aFiredReminderIsGoneAndNotRearmed() {
        store.add(entry("a"))
        store.add(entry("b"))
        assertEquals(entry("a"), store.remove("a"))
        assertNull(store.remove("a"))
        val armed = ArrayList<String>()
        store.rearm { armed.add(it.id) }
        assertEquals(listOf("b"), armed)
    }

    @Test
    fun rearmingACleanListWritesNothing() {
        store.add(entry("a"))
        store.add(entry("b"))
        writes = 0
        store.rearm { }
        assertEquals(0, writes)
    }

    @Test
    fun rearmingPrunesInvalidEntriesOnce() {
        json = """[{"id":"a","text":"text a","triggerAt":1000},{"id":"","text":"x","triggerAt":5},{"id":"c"}]"""
        val armed = ArrayList<ReminderEntry>()
        store.rearm { armed.add(it) }
        store.rearm { }
        assertEquals(listOf(entry("a")), armed)
        assertEquals(1, writes)
        assertEquals(listOf(entry("a")), store.all())
    }

    @Test
    fun corruptStorageBecomesAnEmptyList() {
        json = "not json"
        store.rearm { }
        assertEquals("[]", json)
    }

    @Test
    fun aFullListRefusesNewRemindersButReplacesExistingOnes() {
        repeat(Reminders.MAX_REMINDERS) { assertTrue(store.add(entry("r$it"))) }
        var armed = false
        assertFalse(store.add(entry("extra")) { armed = true; true })
        assertFalse(armed)
        assertTrue(store.add(ReminderEntry("r0", "new text", 2_000L)) { armed = true; true })
        assertTrue(armed)
        assertEquals(Reminders.MAX_REMINDERS, store.all().size)
    }

    @Test
    fun aReminderThatCouldNotBeArmedIsNotKept() {
        store.add(entry("a"))
        assertFalse(store.add(entry("b")) { false })
        assertEquals(listOf(entry("a")), store.all())
    }

    @Test
    fun aFailureWhileArmingRollsBackAndIsReported() {
        store.add(entry("a"))
        assertFalse(store.add(entry("b")) { throw SecurityException("no") })
        assertEquals(listOf(entry("a")), store.all())
    }

    @Test
    fun theReminderIsAlreadyStoredWhileArming() {
        var stored = emptyList<ReminderEntry>()
        assertTrue(store.add(entry("a")) { stored = store.all(); true })
        assertEquals(listOf(entry("a")), stored)
    }

    @Test
    fun aDisabledChannelOrAppMeansTheReminderCannotShow() {
        assertTrue(canShowReminders(notificationsAllowed = true, channelEnabled = true))
        assertFalse(canShowReminders(notificationsAllowed = true, channelEnabled = false))
        assertFalse(canShowReminders(notificationsAllowed = false, channelEnabled = true))
        assertFalse(canShowReminders(notificationsAllowed = false, channelEnabled = false))
    }

    @Test
    fun aReminderThatCannotShowIsNotReportedAsPlainSuccess() {
        assertEquals(ActionResult("Reminder set", done = true), reminderSetResult("Reminder set", canShow = true))
        assertEquals(
            ActionResult("Reminder set · notifications off", done = false),
            reminderSetResult("Reminder set", canShow = false),
        )
    }

    @Test
    fun removingAllDisarmsEveryEntry() {
        store.add(entry("a"))
        store.add(entry("b"))
        val disarmed = ArrayList<String>()
        assertEquals(2, store.removeAll { disarmed.add(it.id) })
        assertEquals(listOf("a", "b"), disarmed)
        assertTrue(store.all().isEmpty())
    }
}
