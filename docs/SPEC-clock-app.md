# SPEC — set timers & alarms in the system Clock app (phone + car)

User requirement: both the phone path and the car path must set timers (and alarms) in the **system Clock
app**, like pre-0.5.2 behaviour, not only in-app. Keep the in-app `ClockAlarms` implementation as the
fallback when the Clock app cannot be launched (and for the honest message when Android blocks it).

Repo `hermes-voice` (0.5.4, 295 tests). Same ground rules: no commit/push, no device commands,
no new deps, no Gradle edits (version stays 0.5.4; the parent bumps it).

Build+test:
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## Background facts (verified)

- Pre-0.5.2 `DeviceActions` used:
  - timer: `Intent(AlarmClock.ACTION_SET_TIMER)` with `EXTRA_LENGTH = seconds`,
    `EXTRA_MESSAGE = label` (optional), `EXTRA_SKIP_UI = true`, `FLAG_ACTIVITY_NEW_TASK`
    (see `git show 198018a:app/src/main/java/com/hermesvoice/DeviceActions.kt`).
  - alarm: `Intent(AlarmClock.ACTION_SET_ALARM)` with `EXTRA_HOUR`, `EXTRA_MINUTES`,
    `EXTRA_MESSAGE`, `EXTRA_SKIP_UI = true`, `FLAG_ACTIVITY_NEW_TASK`.
- Starting another app's activity from the background is blocked by Android Background Activity Launch
  (BAL) unless the app is exempt. Two relevant exemptions:
  1. one of our activities is visible (`AppVisibility.visible` — the phone path), or
  2. the app holds `SYSTEM_ALERT_WINDOW` ("Display over other apps"; `Settings.canDrawOverlays(context)`),
     which is what makes the car path's launch allowed.
  `startActivity` does not throw when BAL blocks it, so never report success unless the launch was allowed
  (`visible || canDrawOverlays`) and `resolveActivity` found a handler.

## 1. `DeviceActions` (`app/src/main/java/com/hermesvoice/DeviceActions.kt`)

- `setTimer` / `setAlarm`:
  - Validate args as today (`seconds` 1..86400, `hour` 0..23, `minute` 0..59, label via `clockLabel`).
  - Build the AlarmClock intent exactly as pre-0.5.2 (extras above, `EXTRA_SKIP_UI = true`,
    `FLAG_ACTIVITY_NEW_TASK`).
  - If `clockLaunchAllowed(visible = AppVisibility.visible, canDrawOverlays = Settings.canDrawOverlays(appContext))`
    is true:
    - `launchClock(intent)`: return false when `intent.resolveActivity(appContext.packageManager) == null`;
      otherwise `appContext.startActivity(intent)`; `ActivityNotFoundException` → false (other exceptions
      propagate to the existing catch → "Couldn't run set_timer").
    - On success return `done(ClockTexts.timerSet(label, seconds))` / `done(ClockTexts.alarmSet(label, hour, minute))`
      (e.g. "Timer set · Five minutes · 5:00", "Alarm set · 07:30").
    - On failure (no Clock app / launch threw) fall through to the existing in-app fallback below
      (result text unchanged).
  - If `clockLaunchAllowed(...)` is false (car/background without overlay permission):
    - schedule the existing in-app timer/alarm (`setClock(...)`) so the user still gets a working timer, and
      return its `text` with the hint ` · allow "Display over other apps" to use Clock` appended,
      keeping its `done` flag (e.g. `Timer set · Five minutes · 5:00 · allow "Display over other apps" to use Clock`).
    - Do not post a tap-to-run notification for timers/alarms (that would risk setting a second timer).
- Add a small pure helper (unit-testable, e.g. in `ActivityLaunch.kt` next to `launchOrOffer`):
  `internal fun clockLaunchAllowed(visible: Boolean, canDrawOverlays: Boolean): Boolean = visible || canDrawOverlays`
  and use it in `DeviceActions`. Add tests in `ActivityLaunchTest` for the truth table (visible only,
  overlay only, neither, both).

## 2. Manifest

- Add `<uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />` to
  `app/src/main/AndroidManifest.xml` (no other manifest change).

## 3. Settings UI (`SettingsActivity.kt`)

- In `SettingsScreen`, add a small "Clock app" row/section near the Car mic row (match the existing
  Compose style; do not redesign the screen):
  - title: `Timers in Clock app`
  - subtitle: `The phone always sets timers and alarms in your Clock app. From the car, Android also needs "Display over other apps" for Hermes Voice.`
  - If `Settings.canDrawOverlays(appContext)` is true: show a short status line `Allowed — car timers use the Clock app`
    (Neutral/Success styling like existing status text) and no button.
  - If false: show an `OutlinedButton` `Allow from the car (Display over other apps)` that starts
    `Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${appContext.packageName}"))`
    (catch `ActivityNotFoundException` and show a status error like existing patterns).
  - Refresh the overlay state when returning from that settings screen: use the existing `resumeSeq`
    (`LaunchedEffect(resumeSeq) { canDrawOverlays = Settings.canDrawOverlays(appContext) }`).
  - Keep imports tidy (`android.provider.Settings`).

## 4. Docs

- `docs/SPEC.md`: update the timer/alarm description where it currently says timers are in-app (search for
  `in-app`, `ClockAlarms`, `set_timer`, `set_alarm`): timers and alarms are set in the system Clock app via
  `AlarmClock.ACTION_SET_TIMER` / `ACTION_SET_ALARM` with `EXTRA_SKIP_UI` when the launch is allowed (phone
  foreground, or car with "Display over other apps" granted), and fall back to the in-app
  `ClockAlarms`/`ClockStore` timers (with a hint) when it is not or when no Clock app exists.
- `README.md`: update the `set_timer` / `set_alarm` table rows (currently "In-app timer (since v0.5.2)",
  "In-app alarm (since v0.5.2)") to the Clock-app-first behaviour with the in-app fallback and the
  overlay-permission note for the car.

## Report

Files changed, test count before/after, build/test result, and any risk that needs a device/car test
(especially the car-path launch with SYSTEM_ALERT_WINDOW granted vs not).
