package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.concurrent.thread

class ClockStoreTest {
    @Volatile
    private var json = "[]"
    private var writes = 0
    private val now = 10 * ClockTime.STALE_AFTER_MS
    private val store = newStore()

    /** Like in the app, where every use makes a new store over the same preferences. */
    private fun newStore() = ClockStore(read = { json }, write = { json = it; writes++ })

    private fun entry(id: String, triggerAt: Long = now + 5_000L, kind: ClockKind = ClockKind.TIMER, label: String? = null) =
        ClockEntry(id, kind, label, triggerAt)

    private fun rearmed(): List<Pair<String, Long>> {
        val out = ArrayList<Pair<String, Long>>()
        store.rearm(now) { entry, at -> out.add(entry.id to at) }
        return out
    }

    @Test
    fun entriesSurviveStorage() {
        val timer = entry("a", label = "Pasta")
        val alarm = entry("b", kind = ClockKind.ALARM)
        assertEquals(ClockStore.Added.OK, store.add(timer) { true })
        assertEquals(ClockStore.Added.OK, store.add(alarm) { true })
        assertEquals(listOf(timer, alarm), newStore().all())
    }

    @Test
    fun anEntryThatCouldNotBeArmedIsNotKept() {
        store.add(entry("a")) { true }
        assertEquals(ClockStore.Added.NOT_ARMED, store.add(entry("b")) { false })
        try {
            store.add(entry("c")) { error("alarm manager died") }
            fail("expected the failure to pass through")
        } catch (_: IllegalStateException) {
        }
        assertEquals(listOf(entry("a")), store.all())
    }

    @Test
    fun aRemovedEntryIsGoneAndNotRearmed() {
        store.add(entry("a")) { true }
        store.add(entry("b")) { true }
        assertEquals(entry("a"), store.remove("a"))
        assertNull(store.remove("a"))
        assertEquals(listOf("b" to now + 5_000L), rearmed())
    }

    @Test
    fun aFullListRefusesNewEntriesWithoutArmingThem() {
        repeat(ClockStore.MAX_ENTRIES) { store.add(entry("t$it")) { true } }
        var armed = false
        assertEquals(ClockStore.Added.FULL, store.add(entry("extra")) { armed = true; true })
        assertFalse(armed)
        assertEquals(ClockStore.MAX_ENTRIES, store.all().size)
    }

    @Test
    fun rearmingFiresOverdueEntriesSoonAndPrunesStaleOnes() {
        store.add(entry("late", now - 60_000L)) { true }
        store.add(entry("stale", now - ClockTime.STALE_AFTER_MS - 1)) { true }
        store.add(entry("ahead", now + 60_000L)) { true }
        assertEquals(listOf("late" to now + 1_000L, "ahead" to now + 60_000L), rearmed())
        assertEquals(listOf("late", "ahead"), store.all().map { it.id })
    }

    @Test
    fun rearmingACleanListWritesNothing() {
        store.add(entry("a")) { true }
        writes = 0
        rearmed()
        assertEquals(0, writes)
    }

    @Test
    fun invalidAndCorruptStorageIsCleanedUp() {
        json = """[{"id":"","kind":"TIMER","triggerAt":$now},{"id":"x","kind":"SUNDIAL","triggerAt":$now},{"id":"y","kind":"ALARM"}]"""
        assertTrue(rearmed().isEmpty())
        assertEquals("[]", json)
        json = "not json"
        assertTrue(rearmed().isEmpty())
        assertEquals("[]", json)
    }

    @Test
    fun concurrentChangesAreNotLost() {
        val threads = (0 until 4).map { t ->
            thread {
                repeat(10) { i ->
                    newStore().add(entry("$t-$i")) { true }
                    if (i % 2 == 0) newStore().remove("$t-$i")
                }
            }
        }
        threads.forEach { it.join() }
        assertEquals(20, store.all().size)
    }

    @Test
    fun clockEntriesHaveTheirOwnPreference() {
        val settings = SettingsStore(FakePreferences())
        assertEquals("[]", settings.clockJson)
        settings.clockJson = "[1]"
        assertEquals("[1]", settings.clockJson)
        assertEquals("[]", settings.remindersJson)
    }
}
