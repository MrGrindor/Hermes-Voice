package com.hermesvoice

import org.json.JSONArray
import org.json.JSONObject

data class ReminderEntry(
    val id: String,
    val text: String,
    val triggerAt: Long,
)

/**
 * The stored reminder list, as JSON behind [read] and [write]. No Android types.
 *
 * Reminders are added from IO threads and removed by alarms on the main thread, so every change is
 * a read-modify-write under one process-wide lock. The callbacks run under it too: arming alarms
 * there keeps them in step with the list.
 */
internal class ReminderStore(
    private val read: () -> String,
    private val write: (String) -> Unit,
) {
    fun all(): List<ReminderEntry> = synchronized(lock) { parse(read()) }

    /**
     * Adds or replaces [entry] and calls [arm]. False when the list is full, or when [arm] returned
     * false or failed: the entry is not kept then.
     */
    fun add(entry: ReminderEntry, arm: () -> Boolean = { true }): Boolean = synchronized(lock) {
        val others = all().filterNot { it.id == entry.id }
        if (others.size >= Reminders.MAX_REMINDERS) return false
        write(toJson(others + entry))
        val armed = try {
            arm()
        } catch (_: Exception) {
            false
        }
        if (!armed) write(toJson(others))
        armed
    }

    fun remove(id: String): ReminderEntry? = synchronized(lock) {
        val all = all()
        val found = all.firstOrNull { it.id == id } ?: return null
        write(toJson(all.filterNot { it.id == id }))
        found
    }

    /** Empties the list, calling [disarm] for each entry; returns how many there were. */
    fun removeAll(disarm: (ReminderEntry) -> Unit = {}): Int = synchronized(lock) {
        val all = all()
        all.forEach(disarm)
        write(toJson(emptyList()))
        all.size
    }

    /** Calls [arm] for every entry; writes only when invalid or surplus entries had to go. */
    fun rearm(arm: (ReminderEntry) -> Unit) {
        synchronized(lock) {
            val stored = read()
            val entries = parse(stored)
            val cleaned = toJson(entries)
            if (cleaned != stored) write(cleaned)
            entries.forEach(arm)
        }
    }

    private companion object {
        val lock = Any()

        fun parse(json: String): List<ReminderEntry> {
            val out = mutableListOf<ReminderEntry>()
            try {
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    if (out.size >= Reminders.MAX_REMINDERS) break
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    val text = Reminders.clampText(obj.optString("text", ""))
                    val triggerAt = obj.optLong("triggerAt", 0L)
                    if (id.isNotEmpty() && text.isNotEmpty() && triggerAt > 0L) {
                        out.add(ReminderEntry(id = id, text = text, triggerAt = triggerAt))
                    }
                }
            } catch (_: Exception) {
                // Corrupt storage: keep whatever parsed so far (the next save rewrites it cleanly).
            }
            return out
        }

        fun toJson(entries: List<ReminderEntry>): String {
            val arr = JSONArray()
            for (entry in entries) {
                arr.put(
                    JSONObject()
                        .put("id", entry.id)
                        .put("text", Reminders.clampText(entry.text))
                        .put("triggerAt", entry.triggerAt)
                )
            }
            return arr.toString()
        }
    }
}
