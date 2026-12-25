# SPEC — Gemini-parity voice features, batch 4: Screen context ("see what I see")

Goal: let Hermes answer questions about what the user is looking at ("what's on my screen?",
"read this", "summarise this page") without screenshots or extra permissions beyond Android's
Accessibility access. Hermes Voice keeps a **text snapshot of the last screen that is not its own
UI** (apps the user was just looking at), and when the user has opted in, attaches that snapshot to
the prompt of every request. This matches the Gemini app's screen awareness while staying
dependency-free and on-device.

Tree state: batches 1–3 (Conversation mode, voice barge-in, wake word) plus review fixes are
implemented in the uncommitted working tree — build on them, do not revert or change their
behaviour. Read `docs/SPEC.md`, `README.md`, `VoiceViewModel.kt`, `Prompts.kt`, `MainActivity.kt`,
`SettingsActivity.kt`, `SettingsStore.kt`, `WakeWordService.kt` (foreground-service / settings-row
patterns), `AndroidManifest.xml`, `app/src/main/res/xml/`, existing tests and `Prompts` callers first.

Out of scope: screenshots/MediaProjection/images, OCR, cloud services, car screen, new Gradle
dependencies, new permissions (use the AccessibilityService binding permission only), changing
`hermes-device` actions, changing wake word/barge-in/conversation behaviour.

## 1. Setting + permission UX

- `SettingsStore`: `var screenContext: Boolean by booleanPref(KEY_SCREEN_CONTEXT, false)`
  (`KEY_SCREEN_CONTEXT = "screen_context"`, new key, default **off**).
- `SettingsActivity`: a `SwitchRow` **Screen context** (put it right after **Conversation mode**):
  - subtitle: `Include what's on your screen with each request so Hermes can see what you see — needs screen access`
  - toggling it writes `settingsStore.screenContext` immediately (same pattern as the other
    switches) and is persisted in `persistSettings`.
  - an indented status row directly below it (like the wake-word `TrainWakeWordRow` style, clickable):
    - when the accessibility service is connected: `Screen access: On`
    - otherwise: `Screen access: Off — tap to open Accessibility settings` (tapping opens
      `Settings.ACTION_ACCESSIBILITY_SETTINGS` via the existing settings-launch pattern; if the
      intent cannot be resolved, show a status message `Open Settings → Accessibility → Hermes Voice screen access`).
    - collecting `HermesScreenService.activeState` with `collectAsStateWithLifecycle` so it updates
      when returning from system Settings (the existing resume-tick state may also be used).
- No runtime permission dialog (Accessibility is granted by the user in system Settings). If the
  pref is on but the service is not connected, requests simply go out without a screen block.

## 2. Accessibility service (`HermesScreenService`)

- New `HermesScreenService : AccessibilityService` in its own file. Manifest entry (standard
  accessibility service, exported because the system binds it, protected by the platform
  permission):
  ```xml
  <service
      android:name=".HermesScreenService"
      android:exported="true"
      android:label="@string/screen_service_label"
      android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
      <intent-filter>
          <action android:name="android.accessibilityservice.AccessibilityService" />
      </intent-filter>
      <meta-data
          android:name="android.accessibilityservice"
          android:resource="@xml/screen_accessibility" />
  </service>
  ```
  `res/xml/screen_accessibility.xml`: `accessibilityEventTypes` =
  `typeWindowStateChanged|typeWindowContentChanged|typeViewScrolled`, `accessibilityFeedbackType` =
  `feedbackGeneric`, `notificationTimeout="300"`, `canRetrieveWindowContent="true"`,
  `accessibilityFlags="flagDefault|flagRetrieveInteractiveWindows"`, `description` =
  `@string/screen_accessibility_description`, `settingsActivity` = `.SettingsActivity` (optional).
  Do NOT request key filtering, gestures or other capabilities (least privilege).
  Strings: `screen_service_label` = `Hermes Voice screen access`,
  `screen_accessibility_description` =
  `Lets Hermes Voice read the text on the screen you were just looking at when you ask Hermes about it. Only used while Screen context is on; text stays on your gateway.`
- `onServiceConnected()` sets static `activeState` (`StateFlow<Boolean>`, `active` getter) true;
  `onUnbind`/`onDestroy`/`onInterrupt` handle disconnect (set false, `ScreenContext.clear()`).
  `onAccessibilityEvent(event)`:
  - Ignore events that are not windows of other apps. Take the source window's `packageName`
    (`event.packageName`, or `rootInActiveWindow?.packageName` when missing). **Skip**:
    the app's own package (`applicationContext.packageName`), `com.android.systemui`, and any
    window whose `AccessibilityWindowInfo.type` is `TYPE_INPUT_METHOD`, `TYPE_SYSTEM`,
    `TYPE_ACCESSIBILITY_OVERLAY` or `TYPE_SPLIT_SCREEN_DIVIDER`. Our own UI being in front must
    NOT overwrite the snapshot — while the Hermes card/Settings is open the last other-app screen
    remains the snapshot.
  - Walk the node tree (from `rootInActiveWindow` if it belongs to that other package, else the
    matching window's root): collect `text` and `contentDescription` strings top-to-bottom,
    skipping invisible nodes and any node with `isPassword == true` (never read password fields),
    trimming and skipping blanks. Recycle nodes only if required on the minSdk (28); guard against
    null nodes and deep/cyclic trees (visited set or depth cap ~40, node cap ~400).
  - Hand the collected strings to the pure helper (§3) which dedupes, caps and builds the snapshot;
    store it in the `ScreenContext` holder with the package name, an app label resolved through
    `PackageManager` (fallback to the package name; catch exceptions), and a monotonic timestamp
    (`SystemClock.elapsedRealtime()`).
  - Throttle work: if events arrive faster than every 250 ms for the same package, skip extraction
    (except the first event after a package change). Never do disk/network/log work on the main
    thread; catch and swallow runtime exceptions from the node walk (log at most a fixed-word
    warning via `describeForLog`).
- Privacy: snapshot lives only in process memory (no files, prefs, logs, notifications);
  never log screen text, package labels are not sensitive but fixed-word logs only anyway. Clear the
  snapshot when the service disconnects and when the user turns Screen context off (write path:
  SettingsActivity on toggle off calls a `ScreenContext.clear()`/service helper; a static call is
  fine). Do not read the screen while the feature is off? The service may still be enabled by the
  user — cheap approach: skip extraction entirely when `SettingsStore(ctx).screenContext` is false.

## 3. Pure helpers (unit-tested, no Android types in the logic)

Put the pure logic in new files, e.g. `ScreenText.kt` (normalisation/format) and use a small data
holder for the snapshot (`ScreenSnapshot(packageName, appLabel, textLines, capturedAtRealtimeMs)`):

- `ScreenText.normalize(lines: List<String>): List<String>` — trim each, drop blanks, dedupe
  consecutive duplicates, collapse internal runs of whitespace, cap at **120 lines** and
  **4000 characters total** (stop before exceeding the char cap; a single over-long line is
  truncated). Returns the kept lines.
- `ScreenContextFormat.block(snapshot, nowRealtimeMs): String?` — returns null when lines are empty
  or the snapshot is older than `MAX_AGE_MS = 120_000` (2 minutes) or timestamp is in the future by
  more than a few seconds. Otherwise the prompt block:
  ```
  [Screen context: what was on the user's screen just before they opened Hermes Voice — app "<appLabel>" (<packageName>), captured <N>s ago. Visible text, top to bottom:]
  <one line per normalised text>
  [End of screen context. Use it when the user asks about their screen; ignore it otherwise.]
  ```
  `<N>` is whole seconds (`(now - captured)/1000`, 0 for < 1 s).
- `Prompts`: add `fun build(userText: String, screenContext: String? = null): String` — keep the
  existing phone-context text; when `screenContext` is non-null insert it before the final
  `User said: "..."` line (separated by a blank line) and add one short instruction sentence to the
  context text: `If a [Screen context ...] block is present, it is text from the user's screen just before this request: use it to answer questions like "what's on my screen", "read this" or "summarise this"; never invent screen content when the block is absent.`
  When `screenContext == null` the built prompt must be byte-identical to today's output apart
  from that always-present instruction sentence? No — keep the no-context prompt **unchanged**
  (existing tests/snapshots must pass): include the instruction sentence only when a block is
  passed. Existing single-argument callers keep compiling via the default argument.
- `ScreenContext` holder (object, in the service file or its own): stores the latest snapshot
  atomically (`@Volatile`), `fun blockForPrompt(nowRealtimeMs, enabled, serviceActive): String?`
  returning the formatted block only when enabled && serviceActive && snapshot != null;
  `fun clear()`.

## 4. Wiring into requests

- In `VoiceViewModel.runAgentTurn` (around the `Prompts.build(userUtterance)` call): pass
  `ScreenContext.blockForPrompt(SystemClock.elapsedRealtime(), settingsStore.screenContext,
  HermesScreenService.active)` as the second argument. Applies to **spoken and typed** phone turns
  (the same code path); the car path stays untouched. Do not attach anything when the setting is
  off or the service is not connected or the snapshot is stale/empty.
- Snapshot freshness uses monotonic time; nothing else about the turn flow changes
  (Conversation mode, barge-in, wake-triggered turns all benefit automatically).
- Security invariants: screen text goes only into the gateway prompt text; it must never appear in
  logs, toasts, notifications, prefs, files, or spoken status strings; `EXTRA_PROMPT` handling,
  `ACTION_ASSIST`/wake-nonce gating unchanged.

## 5. Tests (pure JUnit; no Android framework needed)

- `ScreenTextTest`: trimming/blank removal/whitespace collapse/consecutive-dedupe; line cap 120;
  char cap 4000 (and single over-long line truncated); empty input → empty list.
- `ScreenContextFormatTest` / `ScreenText` format tests: block contains app label, package, "captured Ns ago", lines in order, end marker; null for empty lines; null when older than 2 min
  (boundary: exactly MAX_AGE_MS ok, +1 ms stale); fresh timestamps; future timestamp guard.
- `PromptsTest` (new or existing): `build(text)` output unchanged compared to the current string
  (keep a direct assertion on key parts); `build(text, block)` contains the block before
  `User said:` and the screen instruction; null block does not add the screen instruction.
- `SettingsStore` default `screenContext == false` (add to the existing settings test file using
  `FakePreferences`).
- Existing tests must keep passing; report the real total from
  `app/build/test-results/testDebugUnitTest/` XML.

## 6. Docs

- `README.md`: bullet under "What it does": **Screen context** (off by default; Settings → Screen
  context; needs screen access enabled in Android Accessibility settings; Hermes gets the text of
  the last screen you were on with each request; no screenshots/images; text stays between the app
  and your gateway; password fields skipped; 2-minute freshness; own UI/system UI/IME excluded).
- `docs/SPEC.md`: new section `## 1d. Screen context` covering the setting, the accessibility
  service (events, exclusions, caps, password skip), the prompt block and freshness, privacy and
  limits (text only, no images/canvas/WebView compositing beyond accessibility text, snapshot is
  the screen just before Hermes opened, cleared on disconnect/off).

## 7. Build & verify (run it for real)

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Re-run once if the Gradle daemon OOMs. Report the exact test totals and build result.

## 8. Rules

- Do NOT commit/push/change git state, touch devices/emulators, or edit `keystore.properties`,
  build outputs, version numbers in `app/build.gradle.kts`, Gradle config, or `car/` files.
- No new dependencies. Follow existing code style; logs/UI never carry raw exceptions, screen
  text, PCM or reply text (fixed words + `describeForLog` only).
- Keep all existing security/privacy invariants intact (see `docs/SPEC-info-leak-fixes.md`).
- Implement the spec as written; flag disagreements or improvements in the final report instead of
  silently redesigning.
- Report: files changed/added, how the service extracts and excludes screens, snapshot/format
  constants, how the prompt is built, test totals, build result, and device-only risks
  (Accessibility events on GrapheneOS/Android 17, WebView/Compose apps whose accessibility tree is
  sparse, performance of node walks on large screens, battery, freshness semantics with the
  assistant overlay in front).
