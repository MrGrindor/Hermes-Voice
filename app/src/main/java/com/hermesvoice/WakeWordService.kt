package com.hermesvoice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Listens for the enrolled wake word while none of our activities is on screen, and then opens the
 * assistant. Everything happens on the phone: audio is only compared with the enrolled samples
 * ([WakeWordMatcher]) and dropped.
 *
 * Like [CarMicService], a microphone foreground service that can only be started from Settings.
 */
class WakeWordService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Only used on the main thread. */
    private var listenJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            leaveForeground(startId)
            return START_NOT_STICKY
        }
        try {
            ensureChannel(
                CHANNEL_ID,
                "Wake word",
                NotificationManager.IMPORTANCE_LOW,
                "Shown while Hermes listens for “Hey Hermes”",
            )
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            _activeState.value = true
            if (listenJob?.isActive != true) listenJob = scope.launch { listenLoop() }
        } catch (e: Exception) {
            // SecurityException (no microphone permission) or IllegalStateException (not allowed
            // to start from the background): leave the service off.
            Log.w(LOG_TAG, "Wake word service could not start: ${describeForLog(e)}")
            leaveForeground(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopListening()
        SettingsStore(this).wakeWordEnabled = false
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Turns the service off; a start that is already queued after [startId] keeps it alive (the
     * saved switch is cleared in [onDestroy] then, i.e. only once the service really stops).
     */
    private fun leaveForeground(startId: Int) {
        stopListening()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun stopListening() {
        listenJob?.cancel()
        listenJob = null
        cancelPrompt()
        _activeState.value = false
    }

    private enum class Pass { Detected, Ended, Failed }

    private suspend fun listenLoop() {
        val store = WakeWordStore(this)
        var busyDelay = RETRY_DELAY_MS
        while (currentCoroutineContext().isActive) {
            // With the card open there is nothing to wake, and we would hear our own reply.
            if (AppVisibility.visible) {
                busyDelay = RETRY_DELAY_MS
                delay(CARD_VISIBLE_DELAY_MS)
                continue
            }
            val pass = try {
                val templates = store.load() // again each time: Settings may have replaced them
                if (templates.isEmpty()) {
                    Pass.Failed
                } else {
                    VoiceRecorder.micGate.hold(busy = { Pass.Ended }) { listen(templates) }
                }
            } catch (e: Exception) {
                rethrowIfCancelled(e)
                Log.w(LOG_TAG, "wake word: listening failed: ${describeForLog(e)}")
                Pass.Failed
            }
            when (pass) {
                Pass.Detected -> {
                    busyDelay = RETRY_DELAY_MS
                    // On the main thread, so that a stopped service neither launches nor posts.
                    withContext(Dispatchers.Main) { wake() }
                    delay(AFTER_WAKE_DELAY_MS)
                }
                // Backs off while the microphone stays busy (e.g. a long drive with Car mic on).
                Pass.Ended -> {
                    delay(busyDelay)
                    busyDelay = minOf(busyDelay * 2, MAX_BUSY_DELAY_MS)
                }
                Pass.Failed -> delay(FAILURE_DELAY_MS)
            }
        }
    }

    /**
     * Keeps the microphone until the wake word is heard, one of our activities appears or another
     * recording wants it. Takes no audio focus: the phone may be playing something.
     */
    private suspend fun listen(templates: List<WakeTemplate>): Pass {
        val recorder = openMicrophone() ?: return Pass.Failed
        val capture = WakeWordCapture()
        val assembler = PcmFrameAssembler(VoiceRecorder.CHUNK_SAMPLES)
        val readBuf = ShortArray(VoiceRecorder.CHUNK_SAMPLES)

        fun CoroutineScope.readUntilDone(): Pass {
            var zeroReads = 0
            while (isActive) {
                // Before the blocking read as well: another recorder waits at most 1 s.
                if (AppVisibility.visible || VoiceRecorder.micGate.isWanted) return Pass.Ended
                val read = recorder.read(readBuf, 0, readBuf.size)
                if (read < 0) return Pass.Failed
                if (read == 0) {
                    // A driver returning 0 at once must not spin this loop with the mic held.
                    zeroReads++
                    if (zeroReads >= MAX_ZERO_READS) return Pass.Failed
                    continue
                }
                zeroReads = 0
                if (AppVisibility.visible || VoiceRecorder.micGate.isWanted) return Pass.Ended
                for (frame in assembler.append(readBuf, read)) {
                    val utterance = capture.onFrame(frame) ?: continue
                    if (WakeWordMatcher.matches(utterance, templates)) return Pass.Detected
                }
            }
            return Pass.Ended
        }

        try {
            // Released only after this scope, so the stop on cancellation never meets a released
            // recorder.
            return coroutineScope {
                recorder.startRecording()
                val watch = stopOnCancel(recorder::stopQuietly)
                try {
                    readUntilDone()
                } finally {
                    watch.cancel()
                }
            }
        } finally {
            recorder.stopQuietly()
            recorder.release()
        }
    }

    @SuppressLint("MissingPermission") // checked in start(); without it this fails like any other error
    private fun openMicrophone(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            VoiceRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, BUFFER_BYTES),
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }
        return recorder
    }

    /** Opens the assistant, or offers a notification to tap when Android would drop the launch. */
    private fun wake() {
        Log.i(LOG_TAG, "wake word: detected")
        val intent = Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_WAKE)
            .putExtra(MainActivity.EXTRA_WAKE_NONCE, WakeDispatch.issue())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            if (clockLaunchAllowed(AppVisibility.visible, Settings.canDrawOverlays(this))) {
                cancelPrompt() // its nonce is no longer valid
                startActivity(intent)
            } else {
                postPrompt(intent)
            }
        } catch (e: RuntimeException) { // includes ActivityNotFoundException and SecurityException
            Log.w(LOG_TAG, "wake word: could not open the assistant: ${describeForLog(e)}")
            // The launch was blocked after all: offer the tap notification instead.
            try {
                postPrompt(intent)
            } catch (_: RuntimeException) {
            }
        }
    }

    @SuppressLint("MissingPermission") // see notificationsAllowed()
    private fun postPrompt(intent: Intent) {
        ensureChannel(
            PROMPT_CHANNEL_ID,
            "Wake word heard",
            NotificationManager.IMPORTANCE_HIGH,
            "Opens Hermes after “Hey Hermes” when Android does not let it open by itself",
        )
        if (!Reminders.notificationsAllowed(this) || !isChannelEnabled(PROMPT_CHANNEL_ID)) {
            Log.w(LOG_TAG, "wake word: notifications off")
            return
        }
        // FLAG_UPDATE_CURRENT also replaces the nonce in a notification that is still showing.
        val tap = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun builder(shown: String) = NotificationCompat.Builder(this, PROMPT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes Voice")
            .setContentText(shown)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)

        val notification = builder("Tap to talk to Hermes")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(builder("Tap to open").build())
            .build()
        NotificationManagerCompat.from(this).notify(PROMPT_NOTIFICATION_ID, notification)
    }

    private fun cancelPrompt() {
        NotificationManagerCompat.from(this).cancel(PROMPT_NOTIFICATION_ID)
    }

    private fun ensureChannel(id: String, name: String, importance: Int, about: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(id) != null) return
        manager.createNotificationChannel(NotificationChannel(id, name, importance).apply { description = about })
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
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes wake word")
            .setContentText("Listening for “Hey Hermes”")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.hermesvoice.action.STOP_WAKE_WORD"
        private const val CHANNEL_ID = "wake_word"
        private const val PROMPT_CHANNEL_ID = "wake_word_prompt"
        private const val NOTIFICATION_ID = 4202
        private const val PROMPT_NOTIFICATION_ID = 4203

        private const val MAX_ZERO_READS = 20
        private const val RETRY_DELAY_MS = 300L
        private const val MAX_BUSY_DELAY_MS = 2_000L
        private const val CARD_VISIBLE_DELAY_MS = 1_000L
        private const val FAILURE_DELAY_MS = 1_000L

        /** Lets the assistant come up and take the microphone before listening goes on. */
        private const val AFTER_WAKE_DELAY_MS = 2_000L

        /** 1 s, so that nothing is lost while an utterance is compared. */
        private const val BUFFER_BYTES = VoiceRecorder.SAMPLE_RATE * 2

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
                ContextCompat.startForegroundService(context, Intent(context, WakeWordService::class.java))
                true
            } catch (e: IllegalStateException) {
                Log.w(LOG_TAG, "Unable to start wake word service: ${describeForLog(e)}")
                false
            } catch (e: SecurityException) {
                Log.w(LOG_TAG, "Unable to start wake word service: ${describeForLog(e)}")
                false
            }
        }

        /** Stops through a command that queues behind a pending start, see [CarMicService.stop]. */
        fun stop(context: Context) {
            val intent = Intent(context, WakeWordService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                Log.w(LOG_TAG, "Unable to send stop to wake word service: ${describeForLog(e)}")
                // Active means startForeground() is behind us, so stopping directly is safe.
                if (active) context.stopService(intent)
            }
        }
    }
}
