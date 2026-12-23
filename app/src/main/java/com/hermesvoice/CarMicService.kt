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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the app allowed to record from the phone microphone while the car app screen is in use.
 *
 * Android 11+ gives a background app silence from AudioRecord unless a foreground service is
 * running, and a microphone-type foreground service can only be started while the app itself is
 * in the foreground. So the driver switches this on from the phone (Settings → Car mic) before
 * driving; the car app checks [active] before recording.
 */
class CarMicService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            active = false
            stopSelf()
            return START_NOT_STICKY
        }
        return try {
            ensureChannel()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            active = true
            START_NOT_STICKY
        } catch (_: Exception) {
            // No microphone permission or not allowed to start from the background: leave the
            // service off and let the car screen show the "turn on Car mic" hint.
            active = false
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        active = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Car microphone",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Shown while the Hermes car screen may use the microphone"
                    }
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, CarMicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes car mic")
            .setContentText("The car screen can listen. Tap to stop.")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.hermesvoice.action.STOP_CAR_MIC"
        private const val CHANNEL_ID = "car_mic"
        private const val NOTIFICATION_ID = 4201

        @Volatile
        var active: Boolean = false
            private set

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CarMicService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CarMicService::class.java))
            active = false
        }
    }
}
