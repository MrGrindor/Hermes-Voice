package com.hermesvoice

import android.Manifest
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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
            leaveForeground(startId)
            return START_NOT_STICKY
        }
        try {
            ensureChannel()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            _activeState.value = true
        } catch (e: Exception) {
            // SecurityException (no microphone permission) or IllegalStateException (not allowed
            // to start from the background): leave the service off and let the car screen show the
            // "turn on Car mic" hint.
            Log.w(LOG_TAG, "Car mic service could not start: ${describeForLog(e)}")
            leaveForeground(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        _activeState.value = false
        super.onDestroy()
    }

    /** Turns the mic service off; a start that is already queued after [startId] keeps it alive. */
    private fun leaveForeground(startId: Int) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        _activeState.value = false
        stopSelf(startId)
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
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

        private val _activeState = MutableStateFlow(false)

        /** True exactly while the microphone foreground service is running. */
        val activeState: StateFlow<Boolean> = _activeState.asStateFlow()
        val active: Boolean get() = _activeState.value

        /**
         * Asks for the service; [activeState] turns true once it runs. Returns false when it
         * cannot be started (no microphone permission, app not in the foreground).
         */
        fun start(context: Context): Boolean {
            if (!context.hasPermission(Manifest.permission.RECORD_AUDIO)) return false
            return try {
                ContextCompat.startForegroundService(context, Intent(context, CarMicService::class.java))
                true
            } catch (e: IllegalStateException) {
                Log.w(LOG_TAG, "Unable to start Car mic service: ${describeForLog(e)}")
                false
            } catch (e: SecurityException) {
                Log.w(LOG_TAG, "Unable to start Car mic service: ${describeForLog(e)}")
                false
            }
        }

        /**
         * Stops through a command that queues behind a pending start: stopService() before that
         * start reached startForeground() would crash the app.
         */
        fun stop(context: Context) {
            val intent = Intent(context, CarMicService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                Log.w(LOG_TAG, "Unable to send stop to Car mic service: ${describeForLog(e)}")
                // Active means startForeground() is behind us, so stopping directly is safe.
                if (active) context.stopService(intent)
            }
        }
    }
}
