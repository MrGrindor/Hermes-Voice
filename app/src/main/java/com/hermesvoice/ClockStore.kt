package com.hermesvoice

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

enum class ClockKind { TIMER, ALARM }

data class ClockEntry(
    val id: String,
    val kind: ClockKind,
    val label: String?,
    val triggerAt: Long,
)

/** Pure time math of timers and alarms. */
internal object ClockTime {
    /** A timer or alarm missed by more than this (phone off) is dropped instead of ringing late. */
    const val STALE_AFTER_MS = 24 * 60 * 60 * 1000L
    private const val OVERDUE_DELAY_MS = 1_000L

    fun timerTrigger(nowMs: Long, seconds: Int): Long = nowMs + seconds * 1000L

    /** The next time the clock in [zone] shows [hour]:[minute], strictly after [nowMs]. */
    fun nextAlarm(nowMs: Long, hour: Int, minute: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val date = now.toLocalDate()
        val today = date.atTime(hour, minute).atZone(zone)
        val tomorrow = date.plusDays(1).atTime(hour, minute).atZone(zone)
        // When the clocks go back, a time in the repeated hour comes round twice today.
        val next = listOf(today, today.withLaterOffsetAtOverlap()).firstOrNull { it.isAfter(now) } ?: tomorrow
        return next.toInstant().toEpochMilli()
    }

    /** When to re-arm an entry due at [triggerAt]: overdue ones about a second from now. */
    fun rearmAt(triggerAt: Long, nowMs: Long): Long =
        if (triggerAt <= nowMs) nowMs + OVERDUE_DELAY_MS else triggerAt

    fun isStale(triggerAt: Long, nowMs: Long): Boolean = triggerAt < nowMs - STALE_AFTER_MS
}

/** Result labels of `set_timer` and `set_alarm`. */
internal object ClockTexts {
    fun timerSet(label: String?, seconds: Int): String =
        "Timer set · ${label ?: "Timer"} · ${String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)}"

    fun alarmSet(label: String?, hour: Int, minute: Int): String =
        listOfNotNull("Alarm set", label, String.format(Locale.US, "%02d:%02d", hour, minute)).joinToString(" · ")
}

/**
 * The stored timers and alarms, as JSON behind [read] and [write]. No Android types. Like
 * [ReminderStore], every change is a read-modify-write under one process-wide lock, and the
 * callbacks run under it too, so the armed alarms stay in step with the list.
 */
internal class ClockStore(
    private val read: () -> String,
    private val write: (String) -> Unit,
) {
    enum class Added { OK, FULL, NOT_ARMED }

    fun all(): List<ClockEntry> = synchronized(lock) { parse(read()) }

    /** Adds [entry] and calls [arm]; the entry only stays when [arm] succeeded. */
    fun add(entry: ClockEntry, arm: () -> Boolean): Added = synchronized(lock) {
        val others = all().filterNot { it.id == entry.id }
        if (others.size >= MAX_ENTRIES) return Added.FULL
        write(toJson(others + entry))
        var armed = false
        try {
            armed = arm()
        } finally {
            if (!armed) write(toJson(others))
        }
        if (armed) Added.OK else Added.NOT_ARMED
    }

    fun remove(id: String): ClockEntry? = synchronized(lock) {
        val all = all()
        val found = all.firstOrNull { it.id == id } ?: return null
        write(toJson(all - found))
        found
    }

    /** Calls [arm] for every entry with the time to arm it for, after dropping stale and invalid ones. */
    fun rearm(nowMs: Long, arm: (ClockEntry, Long) -> Unit) {
        synchronized(lock) {
            val stored = read()
            val entries = parse(stored).filterNot { ClockTime.isStale(it.triggerAt, nowMs) }
            val cleaned = toJson(entries)
            if (cleaned != stored) write(cleaned)
            entries.forEach { arm(it, ClockTime.rearmAt(it.triggerAt, nowMs)) }
        }
    }

    companion object {
        const val MAX_ENTRIES = 50
        private val lock = Any()

        private fun parse(json: String): List<ClockEntry> {
            val out = mutableListOf<ClockEntry>()
            try {
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    if (out.size >= MAX_ENTRIES) break
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    val kind = ClockKind.entries.firstOrNull { it.name == obj.optString("kind", "") } ?: continue
                    val label = obj.optString("label", "").takeIf { it.isNotEmpty() }
                    val triggerAt = obj.optLong("triggerAt", 0L)
                    if (id.isNotEmpty() && triggerAt > 0L) out.add(ClockEntry(id, kind, label, triggerAt))
                }
            } catch (_: Exception) {
                // Corrupt storage: keep whatever parsed so far (the next save rewrites it cleanly).
            }
            return out
        }

        private fun toJson(entries: List<ClockEntry>): String {
            val arr = JSONArray()
            for (entry in entries) {
                arr.put(
                    JSONObject()
                        .put("id", entry.id)
                        .put("kind", entry.kind.name)
                        .put("label", entry.label.orEmpty())
                        .put("triggerAt", entry.triggerAt)
                )
            }
            return arr.toString()
        }
    }
}
