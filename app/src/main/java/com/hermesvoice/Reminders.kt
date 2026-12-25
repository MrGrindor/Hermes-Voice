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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Reminders persisted as JSON in [SettingsStore.remindersJson] and fired by AlarmManager into
 * [ReminderReceiver]. Alarms are re-armed on app start and after boot ([Rearming]).
 * [ReminderStore] owns the list.
 */
object Reminders {
    const val CHANNEL_ID = "reminders"
    const val EXTRA_REMINDER_ID = "id"
    const val MAX_REMINDERS = 50
    const val MAX_TEXT_LENGTH = 200

    fun clampText(text: String): String = text.trim().take(MAX_TEXT_LENGTH)

    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(6)

    /** Stores and arms a reminder. False means that nothing was set: the list is full or arming failed. */
    fun schedule(context: Context, id: String, text: String, triggerAt: Long): Boolean {
        val appContext = context.applicationContext
        return store(appContext).add(ReminderEntry(id = id, text = clampText(text), triggerAt = triggerAt)) {
            scheduleAlarm(appContext, id, triggerAt)
        }
    }

    fun isFull(context: Context): Boolean = store(context.applicationContext).all().size >= MAX_REMINDERS

    fun cancelAll(context: Context): Int {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        return store(appContext).removeAll { entry ->
            alarmManager?.cancel(reminderPendingIntent(appContext, entry.id))
        }
    }

    /**
     * Re-arms every stored reminder; ones already due fire about a second from now. Not for the
     * main thread: it may make one system call per reminder.
     */
    fun rescheduleAll(context: Context) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        try {
            store(appContext).rearm { entry ->
                val alarmAt = if (entry.triggerAt <= now) now + 1_000L else entry.triggerAt
                scheduleAlarm(appContext, entry.id, alarmAt)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "re-arming reminders failed: ${describeForLog(e)}")
        }
    }

    /** Whether a reminder that goes off can be seen: [notificationsAllowed] and its channel is on. */
    fun canPostNotifications(context: Context): Boolean {
        ensureChannel(context)
        return canShowReminders(notificationsAllowed(context), context.isChannelEnabled(CHANNEL_ID))
    }

    /** Whether the app may post notifications at all; each kind also has a channel of its own. */
    fun notificationsAllowed(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun removeById(context: Context, id: String): ReminderEntry? =
        store(context.applicationContext).remove(id)

    private fun store(context: Context): ReminderStore {
        val settings = SettingsStore(context)
        return ReminderStore(read = { settings.remindersJson }, write = { settings.remindersJson = it })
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

    private fun scheduleAlarm(context: Context, id: String, triggerAt: Long): Boolean {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return try {
            alarmManager.setExactOrInexact(triggerAt, reminderPendingIntent(context, id))
            true
        } catch (e: RuntimeException) {
            Log.w(LOG_TAG, "arming a reminder failed: ${describeForLog(e)}")
            false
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

internal fun canShowReminders(notificationsAllowed: Boolean, channelEnabled: Boolean): Boolean =
    notificationsAllowed && channelEnabled

/** The result of a reminder that was armed; [set] is only plain success when it [canShow]. */
internal fun reminderSetResult(set: String, canShow: Boolean): ActionResult =
    if (canShow) ActionResult(set, done = true) else ActionResult("$set · notifications off", done = false)

/** Exact alarm when allowed (Android 12+ may deny it), otherwise an inexact idle-safe one. */
internal fun AlarmManager.setExactOrInexact(triggerAt: Long, operation: PendingIntent) {
    val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || canScheduleExactAlarms()
    try {
        if (canExact) {
            setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, operation)
        } else {
            setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, operation)
        }
    } catch (_: SecurityException) {
        setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, operation)
    }
}

/** Re-arms the stored reminders, timers and alarms after a reboot or app start. */
internal object Rearming {
    private val doneOnAppStart = AtomicBoolean(false)

    /** Off the main thread; [onDone] runs on that thread afterwards. */
    fun inBackground(context: Context, onDone: () -> Unit = {}) {
        val appContext = context.applicationContext
        thread(name = "alarms-rearm") {
            try {
                ClockAlarms.rescheduleAll(appContext)
                Reminders.rescheduleAll(appContext)
            } finally {
                onDone()
            }
        }
    }

    /** Alarms outlive the activity, so once per process is enough. */
    fun onAppStart(context: Context) {
        if (doneOnAppStart.compareAndSet(false, true)) inBackground(context)
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(Reminders.EXTRA_REMINDER_ID) ?: return
        // Fired means done, shown or not: left in the store it would be re-armed forever.
        val entry = Reminders.removeById(context, id) ?: return
        if (!Reminders.canPostNotifications(context)) return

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
            val pending = goAsync()
            Rearming.inBackground(context, onDone = { pending.finish() })
        }
    }
}
