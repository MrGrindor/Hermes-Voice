package com.hermesvoice

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure security guards for device actions (unit-testable without Android framework).
 */
object DeviceActionGuards {
    private val CANCEL_KEYWORDS = Regex(
        "\\b(?:cancel|clear|delete|remove|stop|wipe|reset|dismiss|forget)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun isExplicitCancelRequest(text: String): Boolean {
        if (text.isBlank()) return false
        return CANCEL_KEYWORDS.containsMatchIn(text)
    }
}

class DeviceActions(context: Context) {
    private val appContext = context.applicationContext

    fun execute(action: DeviceAction, userText: String): String {
        return try {
            when (action.type) {
                "set_timer" -> setTimer(action)
                "set_alarm" -> setAlarm(action)
                "set_reminder" -> setReminder(action)
                "cancel_reminders" -> cancelReminders(userText)
                "open_app" -> openApp(action)
                "web_search" -> webSearch(action)
                "call" -> callTarget(action)
                "flashlight" -> flashlight(action)
                else -> "Unsupported: ${action.type}"
            }
        } catch (_: ActivityNotFoundException) {
            "No app found for ${action.type}"
        } catch (_: Exception) {
            "Couldn't run ${action.type}"
        }
    }

    private fun setTimer(action: DeviceAction): String {
        val seconds = action.intArg("seconds") ?: return "Unsupported: set_timer"
        if (seconds !in 1..86400) return "Unsupported: set_timer"
        val label = action.stringArg("label")?.trim()?.takeIf { it.isNotEmpty() }

        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            if (label != null) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!launchSafe(intent)) return "No app found for set_timer"

        val minutes = seconds / 60
        val remSeconds = seconds % 60
        val duration = String.format(Locale.US, "%d:%02d", minutes, remSeconds)
        return "Timer set · ${label ?: "Timer"} · $duration"
    }

    private fun setAlarm(action: DeviceAction): String {
        val hour = action.intArg("hour") ?: return "Unsupported: set_alarm"
        val minute = action.intArg("minute") ?: return "Unsupported: set_alarm"
        if (hour !in 0..23 || minute !in 0..59) return "Unsupported: set_alarm"
        val label = action.stringArg("label")?.trim()?.takeIf { it.isNotEmpty() }

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            if (label != null) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!launchSafe(intent)) return "No app found for set_alarm"

        val timeText = String.format(Locale.US, "%02d:%02d", hour, minute)
        return if (label != null) {
            "Alarm set · $label · $timeText"
        } else {
            "Alarm set · $timeText"
        }
    }

    private fun setReminder(action: DeviceAction): String {
        val rawText = action.stringArg("text")?.trim().orEmpty()
        if (rawText.isEmpty()) return "Unsupported: set_reminder"
        val text = Reminders.clampText(rawText)

        val now = System.currentTimeMillis()
        val triggerAt = when (val result = computeReminderTriggerAt(action, now)) {
            is ReminderTimeResult.Valid -> result.triggerAt
            is ReminderTimeResult.InPast -> return "Reminder time is in the past"
            is ReminderTimeResult.Unparseable -> return "Couldn't understand reminder time"
        }

        val id = Reminders.newId()
        if (!Reminders.schedule(appContext, id, text, triggerAt)) {
            return "Too many reminders — clear some first"
        }

        val zone = ZoneId.systemDefault()
        val zdt = Instant.ofEpochMilli(triggerAt).atZone(zone)
        val today = LocalDate.now(zone)
        val formatter = if (zdt.toLocalDate() == today) {
            DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
        } else {
            DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault())
        }
        val baseResult = "Reminder set · $text · ${zdt.format(formatter)}"
        return if (Reminders.canPostNotifications(appContext)) {
            baseResult
        } else {
            "$baseResult · notifications off"
        }
    }

    private sealed class ReminderTimeResult {
        data class Valid(val triggerAt: Long) : ReminderTimeResult()
        data object InPast : ReminderTimeResult()
        data object Unparseable : ReminderTimeResult()
    }

    private fun computeReminderTriggerAt(action: DeviceAction, nowMs: Long): ReminderTimeResult {
        if (action.args["in_seconds"] != null) {
            val sec = action.doubleArg("in_seconds")
            if (sec == null || !sec.isFinite()) return ReminderTimeResult.Unparseable
            if (sec <= 0.0) return ReminderTimeResult.InPast
            val triggerAt = nowMs + (sec * 1000.0).toLong()
            return if (triggerAt > nowMs) ReminderTimeResult.Valid(triggerAt) else ReminderTimeResult.InPast
        }
        if (action.args["in_minutes"] != null) {
            val min = action.doubleArg("in_minutes")
            if (min == null || !min.isFinite()) return ReminderTimeResult.Unparseable
            if (min <= 0.0) return ReminderTimeResult.InPast
            val triggerAt = nowMs + (min * 60_000.0).toLong()
            return if (triggerAt > nowMs) ReminderTimeResult.Valid(triggerAt) else ReminderTimeResult.InPast
        }
        val iso = action.stringArg("when_iso")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ReminderTimeResult.Unparseable
        val triggerAt = parseIsoTimestamp(iso) ?: return ReminderTimeResult.Unparseable
        return if (triggerAt > nowMs) ReminderTimeResult.Valid(triggerAt) else ReminderTimeResult.InPast
    }

    private fun parseIsoTimestamp(iso: String): Long? {
        val normalized = if (iso.length >= 16 && iso[10] == ' ') {
            iso.substring(0, 10) + "T" + iso.substring(11)
        } else {
            iso
        }
        try {
            return OffsetDateTime.parse(normalized).toInstant().toEpochMilli()
        } catch (_: Exception) {
        }
        try {
            return ZonedDateTime.parse(normalized).toInstant().toEpochMilli()
        } catch (_: Exception) {
        }
        try {
            return Instant.parse(normalized).toEpochMilli()
        } catch (_: Exception) {
        }
        try {
            return LocalDateTime.parse(normalized)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        } catch (_: Exception) {
        }
        return null
    }

    private fun cancelReminders(userText: String): String {
        if (!DeviceActionGuards.isExplicitCancelRequest(userText)) {
            return "Not cancelled — ask again to confirm"
        }
        val count = Reminders.cancelAll(appContext)
        return "Cleared $count reminders"
    }

    private fun openApp(action: DeviceAction): String {
        val name = action.stringArg("name")?.trim().orEmpty()
        if (name.isEmpty()) return "Unsupported: open_app"

        val pm = appContext.packageManager
        val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(queryIntent, 0)

        var exactMatch: Pair<String, Intent>? = null
        var containsMatch: Pair<String, Intent>? = null

        for (info in activities) {
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) continue
            val actInfo = info.activityInfo ?: continue
            val launchIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(actInfo.packageName, actInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (label.equals(name, ignoreCase = true)) {
                exactMatch = label to launchIntent
                break
            }
            if (containsMatch == null && label.contains(name, ignoreCase = true)) {
                containsMatch = label to launchIntent
            }
        }

        val chosen = exactMatch ?: containsMatch ?: return "Couldn't find an app called $name"
        if (!launchSafe(chosen.second)) return "Couldn't find an app called $name"
        return "Opened ${chosen.first}"
    }

    private fun webSearch(action: DeviceAction): String {
        val query = action.stringArg("query")?.trim().orEmpty()
        if (query.isEmpty()) return "Unsupported: web_search"

        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://duckduckgo.com/?q=$encoded"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!launchSafe(searchIntent)) return "No app found for web_search"
        return "Searching · $query"
    }

    private fun callTarget(action: DeviceAction): String {
        val target = action.stringArg("target")?.trim().orEmpty()
        if (target.isEmpty()) return "Unsupported: call"

        val number = if (looksLikePhoneNumber(target)) {
            target
        } else {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_CONTACTS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                return "Allow Contacts access to call $target"
            }
            lookupContactNumber(target) ?: return "No contact named $target"
        }

        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!launchSafe(dialIntent)) return "No app found for call"
        return "Calling $target"
    }

    private fun looksLikePhoneNumber(value: String): Boolean {
        if (!value.any { it.isDigit() }) return false
        return PHONE_PATTERN.matches(value)
    }

    private fun lookupContactNumber(name: String): String? {
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        var containsNumber: String? = null
        appContext.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            null,
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            if (nameIdx < 0 || numIdx < 0) return null
            while (cursor.moveToNext()) {
                val displayName = cursor.getString(nameIdx)?.trim().orEmpty()
                val phone = cursor.getString(numIdx)?.trim().orEmpty()
                if (phone.isEmpty()) continue
                if (displayName.equals(name, ignoreCase = true)) {
                    return phone
                }
                if (containsNumber == null && displayName.contains(name, ignoreCase = true)) {
                    containsNumber = phone
                }
            }
        }
        return containsNumber
    }

    private fun flashlight(action: DeviceAction): String {
        val on = action.booleanArg("on") ?: return "Unsupported: flashlight"
        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return "No flashlight"
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "No flashlight"
            cameraManager.setTorchMode(cameraId, on)
            if (on) "Flashlight on" else "Flashlight off"
        } catch (_: Exception) {
            "No flashlight"
        }
    }

    private fun launchSafe(intent: Intent): Boolean {
        if (intent.resolveActivity(appContext.packageManager) == null) return false
        return try {
            appContext.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    companion object {
        private val PHONE_PATTERN = Regex("^[+0-9\\s\\-()]+$")
    }
}
