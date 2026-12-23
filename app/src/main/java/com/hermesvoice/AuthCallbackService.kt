package com.hermesvoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Short-lived foreground service (dataSync) that keeps the process unfrozen while the user
 * completes OAuth sign-in in the system browser and awaits the loopback callback.
 */
class AuthCallbackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_FINISH -> {
                val success = intent?.getBooleanExtra(EXTRA_SUCCESS, false) ?: false
                val label = intent?.getStringExtra(EXTRA_LABEL)
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (success) {
                    postResultNotification(label)
                }
                stopSelf()
            }

            else -> {
                startWaitingForeground()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(LOG_TAG, "AuthCallbackService reached foreground service timeout")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun startWaitingForeground() {
        try {
            ensureWaitingChannel()
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Failed to create waiting auth notification channel: ${e.message}")
        }
        try {
            NotificationManagerCompat.from(this).cancel(NOTIF_RESULT)
        } catch (_: SecurityException) {
        }

        val notification = buildWaitingNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_WAITING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIF_WAITING, notification)
            }
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Unable to start foreground auth service: ${e.message}")
            stopSelf()
        }
    }

    private fun buildWaitingNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_WAITING)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes Voice")
            .setContentText("Waiting for sign-in in your browser…")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(settingsPendingIntent(REQ_WAITING))
            .build()
    }

    private fun postResultNotification(label: String?) {
        if (!Reminders.canPostNotifications(this)) return
        try {
            ensureResultChannel()
            val trimmed = label?.trim().orEmpty()
            val text = if (trimmed.isNotEmpty() && trimmed != HermesClient.DEFAULT_CONNECTION_LABEL) {
                "Signed in as $trimmed"
            } else {
                "Signed in — tap to return to Hermes Voice"
            }
            val publicNotification = NotificationCompat.Builder(this, CHANNEL_RESULT)
                .setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle("Hermes Voice")
                .setContentText("Sign-in updated")
                .build()
            // The account label (e.g. email) only shows on the private version, not the lock screen.
            val notification = NotificationCompat.Builder(this, CHANNEL_RESULT)
                .setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle("Hermes Voice")
                .setContentText(text)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setAutoCancel(true)
                .setContentIntent(settingsPendingIntent(REQ_RESULT))
                .build()
            NotificationManagerCompat.from(this).notify(NOTIF_RESULT, notification)
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Unable to post sign-in result notification: ${e.message}")
        }
    }

    private fun settingsPendingIntent(requestCode: Int): PendingIntent {
        val intent = Intent(this, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun ensureWaitingChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_WAITING) != null) return
        val channel = NotificationChannel(
            CHANNEL_WAITING,
            "Sign-in",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun ensureResultChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_RESULT) != null) return
        val channel = NotificationChannel(
            CHANNEL_RESULT,
            "Sign-in result",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.hermesvoice.action.AUTH_CALLBACK_START"
        const val ACTION_FINISH = "com.hermesvoice.action.AUTH_CALLBACK_FINISH"
        const val EXTRA_SUCCESS = "success"
        const val EXTRA_LABEL = "label"

        private const val CHANNEL_WAITING = "auth"
        private const val CHANNEL_RESULT = "auth_result"
        private const val NOTIF_WAITING = 4001
        private const val NOTIF_RESULT = 4002
        private const val REQ_WAITING = 4001
        private const val REQ_RESULT = 4002

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, AuthCallbackService::class.java)
                .setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: IllegalStateException) {
                Log.w(LOG_TAG, "Unable to start AuthCallbackService: ${e.message}")
            } catch (e: SecurityException) {
                Log.w(LOG_TAG, "Unable to start AuthCallbackService: ${e.message}")
            }
        }

        fun finish(context: Context, success: Boolean, label: String?) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, AuthCallbackService::class.java)
                .setAction(ACTION_FINISH)
                .putExtra(EXTRA_SUCCESS, success)
                .putExtra(EXTRA_LABEL, label)
            try {
                appContext.startService(intent)
            } catch (e: IllegalStateException) {
                Log.w(LOG_TAG, "AuthCallbackService not running on finish: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            try {
                appContext.stopService(Intent(appContext, AuthCallbackService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
