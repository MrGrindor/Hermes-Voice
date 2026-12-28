package com.hermesvoice

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class HermesVoiceApp : Application() {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(AppVisibility)
        // Here, not in an activity: after a force-stop the car or Settings may be all that is used.
        Rearming.onAppStart(this)
        val startedAtMs = System.currentTimeMillis()
        thread(name = "speech-cleanup") { deleteStaleSpeechFiles(cacheDir, startedAtMs) }
    }
}

/** Counts started activities. */
internal class StartedCount {
    private val count = AtomicInteger()
    val any: Boolean get() = count.get() > 0

    fun started() {
        count.incrementAndGet()
    }

    fun stopped() {
        count.decrementAndGet()
    }
}

/**
 * Whether one of our activities is on screen, i.e. whether Android lets us start another app's.
 * The process importance would not tell: the Car mic service and a bound car host raise it too.
 */
internal object AppVisibility : Application.ActivityLifecycleCallbacks {
    private val activities = StartedCount()
    val visible: Boolean get() = activities.any

    override fun onActivityStarted(activity: Activity) = activities.started()
    override fun onActivityStopped(activity: Activity) = activities.stopped()

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** What a phone action came to; [done] is false when it failed or the user still has to act. */
data class ActionResult(val text: String, val done: Boolean)

/** An action that opens another app. [task] completes "Tap to …", e.g. "open Spotify". */
internal data class LaunchTexts(val task: String, val done: String, val failed: String)

/**
 * Launches directly only when the app is [visible]: Android drops background launches without
 * telling us, so then [offer] posts a notification whose tap launches instead.
 */
internal fun launchOrOffer(
    texts: LaunchTexts,
    visible: Boolean,
    launch: () -> Boolean,
    offer: () -> Boolean,
): ActionResult = when {
    visible -> if (launch()) ActionResult(texts.done, true) else ActionResult(texts.failed, false)
    offer() -> ActionResult("Open the phone and tap the notification to ${texts.task}", false)
    else -> ActionResult("Open Hermes Voice on the phone to ${texts.task} · notifications off", false)
}

/**
 * Whether Android lets us open the Clock app: from the screen, or from the background (car) with
 * "Display over other apps". A blocked launch does not throw, so this has to be known beforehand.
 */
internal fun clockLaunchAllowed(visible: Boolean, canDrawOverlays: Boolean): Boolean = visible || canDrawOverlays

/**
 * Whether Android lets us start another app: from the screen, or from the background when the
 * caller opted in and "Display over other apps" is granted (Plexamp playback from the car).
 * A blocked launch does not throw, so this has to be known beforehand.
 */
internal fun launchAllowedFromHere(
    visible: Boolean,
    allowOverlay: Boolean,
    canDrawOverlays: Boolean,
): Boolean = visible || (allowOverlay && canDrawOverlays)

/**
 * Whether [pkg], the package an implicit intent resolved to, is the system's "Open with" chooser (or
 * nothing at all) rather than an app that handles the intent.
 */
internal fun isChooserPackage(pkg: String?): Boolean =
    pkg.isNullOrBlank() || pkg == "android" || pkg == "com.android.internal.app"

internal object ActivityLaunch {
    private const val CHANNEL_ID = "phone_actions"
    private const val NOTIFICATION_ID = 1

    /**
     * Every notification gets its own tag, so a second one does not replace the first. The tag shows
     * up in `dumpsys notification`, so it is only a counter with a fixed prefix: no text of the action.
     */
    private const val NOTIFICATION_TAG_PREFIX = "phone_action_"
    private val notificationCounter = AtomicInteger()

    fun run(
        context: Context,
        intent: Intent,
        texts: LaunchTexts,
        allowOverlay: Boolean = false,
    ): ActionResult {
        if (intent.resolveActivity(context.packageManager) == null) return ActionResult(texts.failed, false)
        return launchOrOffer(
            texts,
            visible = launchAllowedFromHere(
                visible = AppVisibility.visible,
                allowOverlay = allowOverlay,
                canDrawOverlays = allowOverlay && Settings.canDrawOverlays(context),
            ),
            launch = { start(context, intent) },
            offer = { postTapToRun(context, intent, "Tap to ${texts.task}") },
        )
    }

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun postTapToRun(context: Context, intent: Intent, text: String): Boolean {
        ensureChannel(context)
        if (!Reminders.notificationsAllowed(context) || !context.isChannelEnabled(CHANNEL_ID)) return false
        // One counter for both the PendingIntent requestCode and the tag: two actions whose
        // texts collide in hashCode() must not share a PendingIntent.
        val n = notificationCounter.incrementAndGet()
        val tap = PendingIntent.getActivity(
            context,
            n,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun builder(shown: String) = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle("Hermes Voice")
            .setContentText(shown)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)

        // Names and searches stay off the lock screen.
        val notification = builder(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(builder("Tap to finish a phone action").build())
            .build()
        return try {
            val tag = NOTIFICATION_TAG_PREFIX + n
            NotificationManagerCompat.from(context).notify(tag, NOTIFICATION_ID, notification)
            true
        } catch (e: RuntimeException) {
            Log.w(LOG_TAG, "tap-to-run notification failed: ${describeForLog(e)}")
            false
        }
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Phone actions", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Actions that need a tap because Hermes Voice was in the background"
            }
        )
    }
}
