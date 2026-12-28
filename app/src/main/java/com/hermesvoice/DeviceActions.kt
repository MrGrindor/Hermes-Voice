package com.hermesvoice

import android.Manifest
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    /** Negators that turn the cancel verb into a refusal: "don't cancel", "do not delete", "never clear". */
    private val NEGATOR = Regex(
        "\\b(?:do\\s*n[o']?t|don't|dont|never|no)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Interrogative words that turn the cancel verb into a question: "should I cancel", "can you clear". */
    private val INTERROGATIVE = Regex(
        "\\b(?:is|are|can|could|should|would|will|do|does|did|what|when|why|how)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Words allowed between an interrogative and the cancel verb ("can you …", "should we …"). */
    private val SUBJECT_WORDS = setOf(
        "i", "you", "he", "she", "it", "we", "they", "me", "us", "them",
        "my", "our", "your", "their", "this", "that", "these", "those",
        "there", "here", "all", "everything", "something", "anything", "one",
    )

    /** Filler words allowed between a negator and the cancel verb. */
    private val FILLER_WORDS = setOf(
        "please", "just", "now", "really", "still", "even", "only",
        "maybe", "perhaps", "actually", "simply", "again", "also",
    )

    private val WORD = Regex("[\\p{L}\\p{N}'’-]+")

    /** How many words may sit between a negator/interrogative and the cancel verb. */
    private const val MAX_GAP_WORDS = 3

    /** Whether [text] asks to cancel reminders, rather than to be reminded to cancel something. */
    fun isExplicitCancelRequest(text: String): Boolean {
        val request = CANCEL_REMINDERS.find(text) ?: return false
        val prefix = text.substring(0, request.range.first)
        if (NEW_REMINDER.containsMatchIn(prefix)) return false
        if (hasNegatedVerb(prefix)) return false
        if (hasInterrogativeVerb(prefix)) return false
        return true
    }

    /** True when a negator sits, within a small window of filler words, right before the cancel verb. */
    private fun hasNegatedVerb(prefix: String): Boolean =
        NEGATOR.findAll(prefix).any { negator ->
            val gap = gapWords(prefix, negator.range.last + 1)
            gap.size <= MAX_GAP_WORDS && gap.all { it in FILLER_WORDS }
        }

    /** True when an interrogative word sits, with only subject words in between, right before the cancel verb. */
    private fun hasInterrogativeVerb(prefix: String): Boolean =
        INTERROGATIVE.findAll(prefix).any { question ->
            val gap = gapWords(prefix, question.range.last + 1)
            gap.size <= MAX_GAP_WORDS && gap.all { it in SUBJECT_WORDS }
        }

    /** Lowercased words between [from] and the end of [prefix]. */
    private fun gapWords(prefix: String, from: Int): List<String> =
        WORD.findAll(prefix.substring(from)).map { it.value.lowercase() }.toList()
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

/** Runs [actions] one after the other; once the turn is cancelled the remaining ones do not run. */
internal suspend fun executeInOrder(
    actions: List<DeviceAction>,
    execute: suspend (DeviceAction) -> ActionResult,
): List<ActionResult> = actions.map { action ->
    currentCoroutineContext().ensureActive()
    execute(action)
}

/**
 * Executes parsed [DeviceAction]s. Every action validates its arguments and returns a short
 * result chip for the UI; nothing throws to the caller.
 */
class DeviceActions(context: Context) {
    private val appContext = context.applicationContext

    /** [execute]s all [actions] in order; cancelling the caller skips the ones not started yet. */
    suspend fun executeAll(actions: List<DeviceAction>, userText: String): List<ActionResult> =
        executeInOrder(actions) { execute(it, userText) }

    /** [userText] is what the user actually said; it gates destructive actions. */
    suspend fun execute(action: DeviceAction, userText: String): ActionResult {
        val shownType = Reminders.clampText(action.type)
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
                "media_control" -> mediaControl(action)
                "play_playlist" -> playPlaylist(action)
                else -> notDone("Unsupported: $shownType")
            }
        } catch (_: ActivityNotFoundException) {
            notDone("No app found for $shownType")
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            notDone("Couldn't run $shownType")
        }
    }

    private fun done(text: String) = ActionResult(text, done = true)
    private fun notDone(text: String) = ActionResult(text, done = false)

    private fun setTimer(action: DeviceAction): ActionResult {
        val seconds = action.intArg("seconds") ?: return notDone("Unsupported: set_timer")
        if (seconds !in 1..86400) return notDone("Unsupported: set_timer")
        val label = clockLabel(action)
        val intent = clockIntent(AlarmClock.ACTION_SET_TIMER, label)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        return setInClockApp(intent, set = ClockTexts.timerSet(label, seconds)) { set ->
            setClock(
                ClockEntry(
                    id = Reminders.newId(),
                    kind = ClockKind.TIMER,
                    label = label,
                    triggerAt = ClockTime.timerTrigger(System.currentTimeMillis(), seconds),
                ),
                set,
            )
        }
    }

    private fun setAlarm(action: DeviceAction): ActionResult {
        val hour = action.intArg("hour") ?: return notDone("Unsupported: set_alarm")
        val minute = action.intArg("minute") ?: return notDone("Unsupported: set_alarm")
        if (hour !in 0..23 || minute !in 0..59) return notDone("Unsupported: set_alarm")
        val label = clockLabel(action)
        val intent = clockIntent(AlarmClock.ACTION_SET_ALARM, label)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
        return setInClockApp(intent, set = ClockTexts.alarmSet(label, hour, minute)) { set ->
            setClock(
                ClockEntry(
                    id = Reminders.newId(),
                    kind = ClockKind.ALARM,
                    label = label,
                    triggerAt = ClockTime.nextAlarm(System.currentTimeMillis(), hour, minute),
                ),
                set,
            )
        }
    }

    private fun clockIntent(action: String, label: String?): Intent =
        Intent(action).apply {
            if (label != null) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** Sets it in the system Clock app, or with [inApp] when that is not allowed or not possible. */
    private fun setInClockApp(intent: Intent, set: String, inApp: (String) -> ActionResult): ActionResult {
        val allowed = clockLaunchAllowed(
            visible = AppVisibility.visible,
            canDrawOverlays = Settings.canDrawOverlays(appContext),
        )
        if (!allowed) return inApp(set).let { it.copy(text = it.text + CLOCK_APP_HINT) }
        return if (launchClock(intent)) done(set) else inApp(set)
    }

    /**
     * False when there is no Clock app to handle [intent], only a choice of several (Android would
     * open its chooser and set nothing), or the app refused the launch.
     */
    private fun launchClock(intent: Intent): Boolean {
        val handler = appContext.packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo
        if (handler == null || isChooserPackage(handler.packageName)) return false
        intent.setComponent(ComponentName(handler.packageName, handler.name))
        return try {
            appContext.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun clockLabel(action: DeviceAction): String? =
        action.stringArg("label")?.let { Reminders.clampText(it) }?.takeIf { it.isNotEmpty() }

    /** Schedules [entry] in the app itself; [set] is only reported once that succeeded. */
    private fun setClock(entry: ClockEntry, set: String): ActionResult =
        when (ClockAlarms.schedule(appContext, entry)) {
            ClockStore.Added.OK ->
                if (ClockAlarms.canRing(appContext)) done(set) else notDone("$set · notifications off")
            ClockStore.Added.FULL -> notDone("Too many timers and alarms — stop some first")
            ClockStore.Added.NOT_ARMED -> notDone("Couldn't set the ${entry.kind.name.lowercase(Locale.US)}")
        }

    private fun setReminder(action: DeviceAction): ActionResult {
        val rawText = action.stringArg("text")?.trim().orEmpty()
        if (rawText.isEmpty()) return notDone("Unsupported: set_reminder")
        val text = Reminders.clampText(rawText)

        val triggerAt = when (val result = ReminderTime.triggerAt(action, System.currentTimeMillis())) {
            is ReminderTimeResult.Valid -> result.triggerAt
            is ReminderTimeResult.InPast -> return notDone("Reminder time is in the past")
            is ReminderTimeResult.Unparseable -> return notDone("Couldn't understand reminder time")
        }

        val id = Reminders.newId()
        if (!Reminders.schedule(appContext, id, text, triggerAt)) {
            return notDone(
                if (Reminders.isFull(appContext)) {
                    "Too many reminders — clear some first"
                } else {
                    "Couldn't set the reminder"
                },
            )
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
        return reminderSetResult(baseResult, canShow = Reminders.canPostNotifications(appContext))
    }

    /** Only runs when the user's own words ask to cancel (not just the model's reply). */
    private fun cancelReminders(userText: String): ActionResult {
        if (!DeviceActionGuards.isExplicitCancelRequest(userText)) {
            return notDone("Not cancelled — ask again to confirm")
        }
        val count = Reminders.cancelAll(appContext)
        return done("Cleared $count reminders")
    }

    /** A text argument, bounded like reminder texts: it ends up in intents, notifications and chips. */
    private fun clampedArg(action: DeviceAction, key: String): String =
        action.stringArg(key)?.let { Reminders.clampText(it) }.orEmpty()

    private fun openApp(action: DeviceAction): ActionResult {
        val name = clampedArg(action, "name")
        if (name.isEmpty()) return notDone("Unsupported: open_app")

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

        val chosen = exactMatch ?: containsMatch ?: return notDone("Couldn't find an app called $name")
        val (label, launchIntent) = chosen
        return ActivityLaunch.run(
            appContext,
            launchIntent,
            LaunchTexts("open $label", done = "Opened $label", failed = "Couldn't find an app called $name"),
        )
    }

    private fun webSearch(action: DeviceAction): ActionResult {
        val query = clampedArg(action, "query")
        if (query.isEmpty()) return notDone("Unsupported: web_search")

        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://duckduckgo.com/?q=$encoded"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityLaunch.run(
            appContext,
            searchIntent,
            LaunchTexts("search for $query", done = "Searching · $query", failed = "No app found for web_search"),
        )
    }

    private fun callTarget(action: DeviceAction): ActionResult {
        val target = clampedArg(action, "target")
        if (target.isEmpty()) return notDone("Unsupported: call")

        val number = if (looksLikePhoneNumber(target)) {
            target
        } else {
            if (!appContext.hasPermission(Manifest.permission.READ_CONTACTS)) {
                return notDone("Allow Contacts access to call $target")
            }
            lookupContactNumber(target) ?: return notDone("No contact named $target")
        }

        // ACTION_DIAL only pre-fills the dialer; the user still has to place the call.
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityLaunch.run(
            appContext,
            dialIntent,
            LaunchTexts("call $target", done = "Calling $target", failed = "No app found for call"),
        )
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

    private fun flashlight(action: DeviceAction): ActionResult {
        val on = action.booleanArg("on") ?: return notDone("Unsupported: flashlight")
        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return notDone("No flashlight")
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return notDone("No flashlight")
            cameraManager.setTorchMode(cameraId, on)
            done(if (on) "Flashlight on" else "Flashlight off")
        } catch (_: Exception) {
            notDone("No flashlight")
        }
    }

    /**
     * Transport control for whatever is playing on the phone: one media key down+up on the active
     * session. Needs no permission and never inspects the media session.
     */
    private fun mediaControl(action: DeviceAction): ActionResult {
        val command = MediaControl.parse(action.stringArg("action"))
            ?: return notDone("Unsupported: media_control")
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return notDone("Couldn't control media")
        return try {
            val code = MediaControl.keyCode(command)
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            done(MediaControl.label(command))
        } catch (_: Exception) {
            notDone("Couldn't control media")
        }
    }

    /**
     * Plays the Plexamp playlist called exactly as the user said (without the word "playlist"),
     * through Plexamp's media library, which works from the background too.
     *
     * Without such a playlist, or when that fails, Plexamp's own search-and-play gets the name and
     * plays its first hit (song, album or artist). That is launched through [ActivityLaunch]; with
     * "Display over other apps" granted this launches directly from the car/background as well (no
     * notification tap), otherwise the normal tap-to-run rules apply.
     */
    private suspend fun playPlaylist(action: DeviceAction): ActionResult {
        val name = clampedArg(action, "name")
        if (name.isEmpty()) return notDone("Unsupported: play_playlist")
        val playing = "Playing $name · Plexamp"

        val outcome = PlaylistPlayer.play(name, PlexampSession(appContext))
        Log.i(LOG_TAG, outcome.describeForLog())
        if (outcome.fallback == null) return done(playing)

        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(PLEXAMP_PACKAGE)
            .putExtra(SearchManager.QUERY, name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityLaunch.run(
            appContext,
            intent,
            LaunchTexts(
                task = "play \"$name\" in Plexamp",
                done = playing,
                failed = "Plexamp isn't installed",
            ),
            allowOverlay = true,
        )
    }

    companion object {
        private val PHONE_PATTERN = Regex("^[+0-9\\s\\-()]+$")

        private const val CLOCK_APP_HINT = " · allow \"Display over other apps\" to use Clock"

        /** More than one row only because a row's number may be blank. */
        private const val CONTACT_ROWS_MAX = 10
    }
}
