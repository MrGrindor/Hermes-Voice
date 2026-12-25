package com.hermesvoice

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.text.DateFormat
import java.util.Date

/**
 * Timers and alarms kept by the app itself, like [Reminders]: the fallback for when the system Clock
 * app cannot be used. That one can only be asked through an activity launch, which Android silently
 * blocks while the app is in the background (e.g. when the request came from the car screen) without
 * "Display over other apps". [ClockStore] owns the list, AlarmManager fires into [ClockReceiver].
 */
internal object ClockAlarms {
    const val ACTION_FIRE = "com.hermesvoice.action.CLOCK_FIRE"
    const val ACTION_STOP = "com.hermesvoice.action.CLOCK_STOP"

    private const val CHANNEL_RUNNING = "timers_running"
    private const val CHANNEL_RINGING = "clock_ringing"
    private const val NOTIFICATION_ID = 1
    private const val RING_TIMEOUT_MS = 10 * 60 * 1000L

    /** Stores and arms [entry]. Anything but [ClockStore.Added.OK] means that nothing was set. */
    fun schedule(context: Context, entry: ClockEntry): ClockStore.Added {
        val appContext = context.applicationContext
        return store(appContext).add(entry) { arm(appContext, entry, entry.triggerAt) }
    }

    /** Re-arms everything stored. Not for the main thread: several system calls per entry. */
    fun rescheduleAll(context: Context) {
        val appContext = context.applicationContext
        try {
            store(appContext).rearm(System.currentTimeMillis()) { entry, alarmAt -> arm(appContext, entry, alarmAt) }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "re-arming timers and alarms failed: ${describeForLog(e)}")
        }
    }

    /** Whether a timer or alarm that goes off can be seen and heard. */
    fun canRing(context: Context): Boolean {
        ensureChannels(context)
        return Reminders.notificationsAllowed(context) && context.isChannelEnabled(CHANNEL_RINGING)
    }

    /** The alarm of [id] went off. */
    fun fire(context: Context, id: String) {
        // Fired means done, shown or not: left in the store it would be re-armed again.
        val entry = store(context).remove(id) ?: return
        NotificationManagerCompat.from(context).cancel(runningTag(id), NOTIFICATION_ID)
        if (!canRing(context)) {
            Log.w(LOG_TAG, "a timer or alarm went off with notifications turned off")
            return
        }
        post(context, ringingTag(id), ringingNotification(context, entry))
    }

    /** Cancels a pending entry, or silences one that is ringing. */
    fun stop(context: Context, id: String) {
        store(context).remove(id)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        alarmManager?.cancel(broadcast(context, ACTION_FIRE, id))
        val notifications = NotificationManagerCompat.from(context)
        notifications.cancel(runningTag(id), NOTIFICATION_ID)
        notifications.cancel(ringingTag(id), NOTIFICATION_ID)
    }

    private fun store(context: Context): ClockStore {
        val settings = SettingsStore(context)
        return ClockStore(read = { settings.clockJson }, write = { settings.clockJson = it })
    }

    /** Runs under the store's lock, so the "running" notification cannot appear after [fire]. */
    private fun arm(context: Context, entry: ClockEntry, alarmAt: Long): Boolean {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        val operation = broadcast(context, ACTION_FIRE, entry.id)
        val armed = (entry.kind == ClockKind.ALARM && setAlarmClock(context, alarmManager, alarmAt, operation)) ||
            setAlarm(alarmManager, alarmAt, operation)
        if (armed && entry.kind == ClockKind.TIMER && Reminders.notificationsAllowed(context)) {
            ensureChannels(context)
            post(context, runningTag(entry.id), runningNotification(context, entry))
        }
        return armed
    }

    /** Shows the system's alarm icon and rings on time in Doze. */
    private fun setAlarmClock(
        context: Context,
        alarmManager: AlarmManager,
        alarmAt: Long,
        operation: PendingIntent,
    ): Boolean = try {
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(alarmAt, openApp(context)), operation)
        true
    } catch (e: RuntimeException) {
        Log.w(LOG_TAG, "setAlarmClock failed: ${describeForLog(e)}")
        false
    }

    private fun setAlarm(alarmManager: AlarmManager, alarmAt: Long, operation: PendingIntent): Boolean = try {
        alarmManager.setExactOrInexact(alarmAt, operation)
        true
    } catch (e: RuntimeException) {
        Log.w(LOG_TAG, "setting an alarm failed: ${describeForLog(e)}")
        false
    }

    private fun runningNotification(context: Context, entry: ClockEntry): Notification {
        fun builder(title: String) = NotificationCompat.Builder(context, CHANNEL_RUNNING)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(title)
            .setContentText("Timer running")
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(true)
            .setWhen(entry.triggerAt)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setContentIntent(openApp(context))
            .addAction(0, "Cancel", broadcast(context, ACTION_STOP, entry.id))

        return builder(entry.label ?: "Timer")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(builder("Timer").build())
            .build()
    }

    private fun ringingNotification(context: Context, entry: ClockEntry): Notification {
        val isTimer = entry.kind == ClockKind.TIMER
        val name = if (isTimer) "Timer" else "Alarm"
        val text = if (isTimer) {
            "Time's up"
        } else {
            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(entry.triggerAt))
        }
        val stop = broadcast(context, ACTION_STOP, entry.id)

        // The label stays off the lock screen, but it can be silenced there.
        fun builder(title: String) = NotificationCompat.Builder(context, CHANNEL_RINGING)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .addAction(0, if (isTimer) "Stop" else "Dismiss", stop)

        return builder(entry.label ?: name)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(builder(name).build())
            .setTimeoutAfter(RING_TIMEOUT_MS)
            .build()
            // Repeats the sound until the notification is dismissed.
            .apply { flags = flags or Notification.FLAG_INSISTENT }
    }

    private fun post(context: Context, tag: String, notification: Notification) {
        try {
            NotificationManagerCompat.from(context).notify(tag, NOTIFICATION_ID, notification)
        } catch (e: RuntimeException) {
            Log.w(LOG_TAG, "timer/alarm notification failed: ${describeForLog(e)}")
        }
    }

    private fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_RUNNING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_RUNNING, "Running timers", NotificationManager.IMPORTANCE_LOW),
            )
        }
        if (manager.getNotificationChannel(CHANNEL_RINGING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_RINGING,
                    "Timers and alarms",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Rings when a timer ends or an alarm goes off"
                    enableVibration(true)
                    setSound(
                        Settings.System.DEFAULT_ALARM_ALERT_URI,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                }
            )
        }
    }

    private fun runningTag(id: String) = "timer-running:$id"
    private fun ringingTag(id: String) = "clock-ringing:$id"

    /** The id is the intent's data: unlike extras, it tells the PendingIntents of two entries apart. */
    private fun broadcast(context: Context, action: String, id: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ClockReceiver::class.java).setAction(action).setData(Uri.fromParts("clock", id, null)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

class ClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.schemeSpecificPart ?: return
        when (intent.action) {
            ClockAlarms.ACTION_FIRE -> ClockAlarms.fire(context, id)
            ClockAlarms.ACTION_STOP -> ClockAlarms.stop(context, id)
        }
    }
}
