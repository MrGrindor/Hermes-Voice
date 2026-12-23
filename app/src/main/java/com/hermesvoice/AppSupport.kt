package com.hermesvoice

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/** Shared logcat tag for the phone app. Never log tokens, codes, audio or transcript text. */
internal const val LOG_TAG = "HermesVoice"

internal fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** False when the user has turned the (existing) notification channel off. */
internal fun Context.isChannelEnabled(channelId: String): Boolean =
    getSystemService(NotificationManager::class.java)?.getNotificationChannel(channelId)?.importance !=
        NotificationManager.IMPORTANCE_NONE

/** System "App info" screen for this app, where the user can grant denied permissions. */
internal fun Context.appDetailsSettingsIntent(): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

/**
 * Asks for POST_NOTIFICATIONS (Android 13+) at most once per install, on first composition.
 * [skip] is evaluated once; return true to avoid stacking this dialog on another permission request.
 */
@Composable
internal fun RequestNotificationPermissionOnce(
    settingsStore: SettingsStore,
    skip: () -> Boolean = { false },
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    LaunchedEffect(Unit) {
        if (!skip() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !settingsStore.askedNotificationPermission
        ) {
            settingsStore.askedNotificationPermission = true
            if (!context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
