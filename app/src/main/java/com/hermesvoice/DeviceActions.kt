package com.hermesvoice

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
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
    /** A cancel word whose object, a few words later in the same clause, is "reminder(s)". */
    private val CANCEL_REMINDERS = Regex(
        "\\b(?:cancel|clear|delete|remove|stop|wipe|reset|dismiss|forget)" +
            "(?:[\\s,]+(?!(?:to|then|set|add|create|make|give|schedule|remind)\\b)[\\w'’-]+){0,6}?" +
            "[\\s,]+reminders?\\b",
        RegexOption.IGNORE_CASE,
    )

    /** What follows is the content of a new reminder, not a request to cancel. */
    private val NEW_REMINDER = Regex("\\b(?:remind\\s+me|reminders?\\s+to)\\b", RegexOption.IGNORE_CASE)

    /** Whether [text] asks to cancel reminders, rather than to be reminded to cancel something. */
    fun isExplicitCancelRequest(text: String): Boolean {
        val request = CANCEL_REMINDERS.find(text) ?: return false
        return !NEW_REMINDER.containsMatchIn(text.substring(0, request.range.first))
    }
}

/** [text] as a literal inside an SQL `LIKE ? ESCAPE '\'` pattern. */
internal fun escapeLike(text: String): String = text.replace(Regex("[\\\\%_]")) { "\\" + it.value }

/** Result of resolving a set_reminder action's time arguments. */
internal sealed class ReminderTimeResult {
    data class Valid(val triggerAt: Long) : ReminderTimeResult()
    data object InPast : ReminderTimeResult()
    data object Unparseable : ReminderTimeResult()
}

/**
 * Pure reminder-time resolution (unit-testable without Android framework). Precedence:
 * `in_seconds`, then `in_minutes`, then `when_iso`.
 */
internal object ReminderTime {
    fun triggerAt(action: DeviceAction, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): ReminderTimeResult {
        if (action.args["in_seconds"] != null) {
            return relative(action.doubleArg("in_seconds"), 1000.0, nowMs)
        }
        if (action.args["in_minutes"] != null) {
            return relative(action.doubleArg("in_minutes"), 60_000.0, nowMs)
        }
        val iso = action.stringArg("when_iso")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ReminderTimeResult.Unparseable
        val triggerAt = parseIsoTimestamp(iso, zone) ?: return ReminderTimeResult.Unparseable
        return if (triggerAt > nowMs) ReminderTimeResult.Valid(triggerAt) else ReminderTimeResult.InPast
    }

    private fun relative(amount: Double?, msPerUnit: Double, nowMs: Long): ReminderTimeResult {
        if (amount == null || !amount.isFinite()) return ReminderTimeResult.Unparseable
        if (amount <= 0.0) return ReminderTimeResult.InPast
        val triggerAt = nowMs + (amount * msPerUnit).toLong()
        return if (triggerAt > nowMs) ReminderTimeResult.Valid(triggerAt) else ReminderTimeResult.InPast
    }

    /**
     * Accepts an offset/zoned/instant ISO-8601 timestamp, or a local date-time in [zone].
     * A space instead of 'T' between date and time is tolerated.
     */
    fun parseIsoTimestamp(iso: String, zone: ZoneId = ZoneId.systemDefault()): Long? {
        val normalized = if (iso.length >= 16 && iso[10] == ' ') {
            iso.substring(0, 10) + "T" + iso.substring(11)
        } else {
            iso
        }
        val parsers: List<(String) -> Long> = listOf(
            { OffsetDateTime.parse(it).toInstant().toEpochMilli() },
            { ZonedDateTime.parse(it).toInstant().toEpochMilli() },
            { Instant.parse(it).toEpochMilli() },
            { LocalDateTime.parse(it).atZone(zone).toInstant().toEpochMilli() },
        )
        for (parse in parsers) {
            try {
                return parse(normalized)
            } catch (_: Exception) {
                // Try the next format.
            }
        }
        return null
    }
}

/**
 * Executes parsed [DeviceAction]s. Every action validates its arguments and returns a short
 * result chip for the UI; nothing throws to the caller.
 */
class DeviceActions(context: Context) {
    private val appContext = context.applicationContext

    /** [userText] is what the user actually said; it gates destructive actions. */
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

        val triggerAt = when (val result = ReminderTime.triggerAt(action, System.currentTimeMillis())) {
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

    /** Only runs when the user's own words ask to cancel (not just the model's reply). */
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
            if (!appContext.hasPermission(Manifest.permission.READ_CONTACTS)) {
                return "Allow Contacts access to call $target"
            }
            lookupContactNumber(target) ?: return "No contact named $target"
        }

        // ACTION_DIAL only pre-fills the dialer; the user still has to place the call.
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!launchSafe(dialIntent)) return "No app found for call"
        return "Calling $target"
    }

    private fun looksLikePhoneNumber(value: String): Boolean {
        if (!value.any { it.isDigit() }) return false
        return PHONE_PATTERN.matches(value)
    }

    /** The contact called [name], else the first one whose name contains it. */
    private fun lookupContactNumber(name: String): String? {
        val literal = escapeLike(name)
        return firstNumberWithNameLike(literal) ?: firstNumberWithNameLike("%$literal%")
    }

    private fun firstNumberWithNameLike(pattern: String): String? {
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI.buildUpon()
            .appendQueryParameter(ContactsContract.LIMIT_PARAM_KEY, CONTACT_ROWS_MAX.toString())
            .build()
        appContext.contentResolver.query(
            uri,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? ESCAPE '\\'",
            arrayOf(pattern),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val phone = cursor.getString(0)?.trim().orEmpty()
                if (phone.isNotEmpty()) return phone
            }
        }
        return null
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

        /** More than one row only because a row's number may be blank. */
        private const val CONTACT_ROWS_MAX = 10
    }
}
