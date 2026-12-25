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
        if (intent?.action == ACTION_STOP) {
            leaveForeground(startId)
        } else {
            startWaitingForeground(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(LOG_TAG, "AuthCallbackService reached foreground service timeout")
        leaveForeground(startId)
    }

    /** Stops the service, unless a newer sign-in's start is already queued after [startId]. */
    private fun leaveForeground(startId: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun startWaitingForeground(startId: Int) {
        try {
            SignInNotifications.ensureWaitingChannel(this)
            val notification = SignInNotifications.waiting(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    SignInNotifications.NOTIF_WAITING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(SignInNotifications.NOTIF_WAITING, notification)
            }
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Unable to start foreground auth service: ${describeForLog(e)}")
            leaveForeground(startId)
        } catch (e: IllegalStateException) {
            // Includes ForegroundServiceStartNotAllowedException. The sign-in itself goes on, only
            // without protection from being frozen in the background.
            Log.w(LOG_TAG, "Unable to start foreground auth service: ${describeForLog(e)}")
            leaveForeground(startId)
        }
    }

    companion object {
        private const val ACTION_START = "com.hermesvoice.action.AUTH_CALLBACK_START"
        private const val ACTION_STOP = "com.hermesvoice.action.AUTH_CALLBACK_STOP"

        private val lock = Any()

        /** The sign-in flow the service was last started for; null once it was told to stop. */
        private var servedFlowId: Long? = null

        fun start(context: Context, flowId: Long) {
            synchronized(lock) {
                servedFlowId = flowId
                try {
                    ContextCompat.startForegroundService(context, command(context, ACTION_START))
                } catch (e: IllegalStateException) {
                    Log.w(LOG_TAG, "Unable to start AuthCallbackService: ${describeForLog(e)}")
                } catch (e: SecurityException) {
                    Log.w(LOG_TAG, "Unable to start AuthCallbackService: ${describeForLog(e)}")
                }
            }
        }

        /**
         * Stops the service if it still serves [flowId]; a late stop from a superseded flow does
         * nothing. Sent as a command that queues behind the start, because stopService() before
         * the service reached startForeground() would crash the app.
         */
        fun stop(context: Context, flowId: Long) {
            synchronized(lock) {
                if (servedFlowId != flowId) return
                servedFlowId = null
                try {
                    context.startService(command(context, ACTION_STOP))
                } catch (e: IllegalStateException) {
                    // Refused only for an app in the background without a foreground service.
                    Log.w(LOG_TAG, "AuthCallbackService not running on stop: ${describeForLog(e)}")
                }
            }
        }

        private fun command(context: Context, action: String): Intent =
            Intent(context, AuthCallbackService::class.java).setAction(action)
    }
}

/** The "waiting for the browser" notification of the service, and the sign-in result one. */
internal object SignInNotifications {
    const val NOTIF_WAITING = 4001
    private const val NOTIF_RESULT = 4002
    private const val REQ_WAITING = 4001
    private const val REQ_RESULT = 4002
    private const val CHANNEL_WAITING = "auth"
    private const val CHANNEL_RESULT = "auth_result"

    fun waiting(context: Context): Notification =
        NotificationCompat.Builder(context, CHANNEL_WAITING)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes Voice")
            .setContentText("Waiting for sign-in in your browser…")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(settingsPendingIntent(context, REQ_WAITING))
            .build()

    /** Posted directly, not through the service: the app is usually in the background by now. */
    fun postSuccess(context: Context, label: String) {
        if (!Reminders.notificationsAllowed(context)) return
        try {
            ensureResultChannel(context)
            val trimmed = label.trim()
            val text = if (trimmed.isNotEmpty() && trimmed != HermesClient.DEFAULT_CONNECTION_LABEL) {
                "Signed in as $trimmed"
            } else {
                "Signed in — tap to return to Hermes Voice"
            }
            val publicNotification = NotificationCompat.Builder(context, CHANNEL_RESULT)
                .setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle("Hermes Voice")
                .setContentText("Sign-in updated")
                .build()
            // The account label (e.g. email) only shows on the private version, not the lock screen.
            val notification = NotificationCompat.Builder(context, CHANNEL_RESULT)
                .setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle("Hermes Voice")
                .setContentText(text)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setAutoCancel(true)
                .setContentIntent(settingsPendingIntent(context, REQ_RESULT))
                .build()
            NotificationManagerCompat.from(context).notify(NOTIF_RESULT, notification)
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Unable to post sign-in result notification: ${describeForLog(e)}")
        }
    }

    fun cancelResult(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(NOTIF_RESULT)
        } catch (_: SecurityException) {
        }
    }

    fun ensureWaitingChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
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

    private fun ensureResultChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_RESULT) != null) return
        val channel = NotificationChannel(
            CHANNEL_RESULT,
            "Sign-in result",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        manager.createNotificationChannel(channel)
    }

    private fun settingsPendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
