package com.hermesvoice

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ReminderEntry(
    val id: String,
    val text: String,
    val triggerAt: Long,
)

/**
 * Reminders persisted as JSON in [SettingsStore.remindersJson] and fired by AlarmManager into
 * [ReminderReceiver]. Alarms are re-armed on app start and after boot ([rescheduleAll]).
 */
object Reminders {
    const val CHANNEL_ID = "reminders"
    const val EXTRA_REMINDER_ID = "id"
    const val MAX_REMINDERS = 50
    const val MAX_TEXT_LENGTH = 200

    fun clampText(text: String): String = text.trim().take(MAX_TEXT_LENGTH)

    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(6)

    fun loadAll(context: Context): List<ReminderEntry> {
        val out = mutableListOf<ReminderEntry>()
        try {
            val arr = JSONArray(SettingsStore(context).remindersJson)
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_REMINDERS) break
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val text = clampText(obj.optString("text", ""))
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

    fun saveAll(context: Context, entries: List<ReminderEntry>) {
        val arr = JSONArray()
        for (entry in entries.take(MAX_REMINDERS)) {
            arr.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("text", clampText(entry.text))
                    .put("triggerAt", entry.triggerAt)
            )
        }
        SettingsStore(context).remindersJson = arr.toString()
    }

    fun schedule(context: Context, id: String, text: String, triggerAt: Long): Boolean {
        val appContext = context.applicationContext
        val clampedText = clampText(text)
        val existing = loadAll(appContext).filterNot { it.id == id }
        if (existing.size >= MAX_REMINDERS) {
            return false
        }
        val updated = existing.plus(ReminderEntry(id = id, text = clampedText, triggerAt = triggerAt))
        saveAll(appContext, updated)
        scheduleAlarm(appContext, id, triggerAt)
        return true
    }

    fun cancelAll(context: Context): Int {
        val appContext = context.applicationContext
        val existing = loadAll(appContext)
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        for (entry in existing) {
            alarmManager?.cancel(reminderPendingIntent(appContext, entry.id))
        }
        saveAll(appContext, emptyList())
        return existing.size
    }

    /** Re-arms every stored reminder; ones already due fire about a second from now. */
    fun rescheduleAll(context: Context) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val entries = loadAll(appContext)
        saveAll(appContext, entries)
        for (entry in entries) {
            val alarmAt = if (entry.triggerAt <= now) now + 1_000L else entry.triggerAt
            scheduleAlarm(appContext, entry.id, alarmAt)
        }
    }

    fun canPostNotifications(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun removeById(context: Context, id: String): ReminderEntry? {
        val appContext = context.applicationContext
        val all = loadAll(appContext)
        val found = all.firstOrNull { it.id == id }
        if (found != null) {
            saveAll(appContext, all.filterNot { it.id == id })
        }
        return found
    }

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Reminders",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Hermes Voice reminders"
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    /** Exact alarm when allowed (Android 12+ may deny it), otherwise an inexact idle-safe one. */
    private fun scheduleAlarm(context: Context, id: String, triggerAt: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pendingIntent = reminderPendingIntent(context, id)
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
        try {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
        }
    }

    private fun reminderPendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java)
            .putExtra(EXTRA_REMINDER_ID, id)
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(Reminders.EXTRA_REMINDER_ID) ?: return
        if (!Reminders.canPostNotifications(context)) return

        val entry = Reminders.removeById(context, id) ?: return

        Reminders.ensureChannel(context)
        val contentIntent = PendingIntent.getActivity(
            context,
            id.hashCode(),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val publicNotification = NotificationCompat.Builder(context, Reminders.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes Voice")
            .setContentText("Reminder")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        // Reminder text stays off the lock screen; only the public version shows there.
        val notification = NotificationCompat.Builder(context, Reminders.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Reminder")
            .setContentText(entry.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(entry.text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        NotificationManagerCompat.from(context).notify(id.hashCode(), notification)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Reminders.rescheduleAll(context)
        }
    }
}
