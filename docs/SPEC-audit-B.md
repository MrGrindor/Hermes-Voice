# SPEC — audit fixes, batch B: actions/clock/audio/car/UI

Implements audit findings **A-01, A-02, A-03, A-06, A-07, A-11, A-12, A-13, A-18, A-19, A-20, A-22, A-24,
I-01, I-03, I-04, I-07, I-09** from `<audit-report>`. Read those
entries first. Repo `hermes-voice` (current tree, incl. batch A changes to gateway/parser — build
on them, don't revert). Ground rules: no commit/push, no device/network commands, no new deps, no Gradle
edits. Build+test:
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
Keep all tests green. Never log user/reply text, transcripts, tokens or audio.

## Prompts / actions / clock

- **A-01 (`Prompts.kt`):** add an explicit line to the phone-context prompt: the fenced
  ```` ```hermes-device ```` block is read by the app, is never spoken aloud, and must be included when a
  phone action is requested even if the model is told not to use code blocks/markdown. Keep the reply
  text short/plain. Update `PromptsTest` for the new wording while keeping every action name present.
- **A-03 + I-01 (`DeviceActions.kt`, `ActivityLaunch.kt`):**
  - Before starting the Clock intent, resolve the handler explicitly:
    `val resolved = appContext.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo`;
    if null or the package is the system chooser (`android` / `com.android.internal.app`) → use the in-app
    fallback (never report a timer as set when only a chooser would open). Otherwise set the explicit
    component on the intent (`intent.setComponent(ComponentName(pkg, name))`) and start it. Keep the
    `SecurityException`/`ActivityNotFoundException` fallback. Add a pure helper (e.g.
    `isChooserPackage(pkg: String?)` in ActivityLaunch.kt) and truth-table tests in `ActivityLaunchTest`.
  - I-01: clamp user-provided action strings (`web_search.query`, `open_app.name`, `call.target`, and any
    display `type` text) with `Reminders.clampText` (200 chars) before building intents/notifications/chips;
    reject unbounded inputs.
- **A-20 (`Reminders.kt`, `ReminderStore.kt`, `DeviceActions.kt`):**
  - `ReminderStore.add`: change `arm` to `() -> Boolean = { true }`; arm under the store lock; if arming
    returns false or throws, roll the stored list back to `others` and return false (mirror `ClockStore`).
  - `Reminders.scheduleAlarm` returns Boolean (false when no AlarmManager, or on exception around
    `setExactOrInexact`); `Reminders.schedule` passes it as the arm result.
  - `Reminders.canPostNotifications`: ensure the Reminders channel exists (`ensureChannel`) and also
    require the channel to be enabled/not IMPORTANCE_NONE (`context.isChannelEnabled(CHANNEL_ID)` if such a
    helper exists — else check channel importance in NotificationManager). `DeviceActions.setReminder`:
    only report plain success when armed AND notifications can show; otherwise report the honest
    `... · notifications off` style result (same pattern as timers), and `notDone` when scheduling failed.
  - Update `ReminderStoreTest` and add cases for rollback on failed arm and channel-disabled delivery.
- **A-02 (`car/CarVoiceController.kt`):** replace the single `carMicUnavailable` boolean with a consecutive
  failure counter: skip the car recorder only when `carMicRecorder == null` (API < 5) or the counter has
  reached 2; reset the counter to 0 on any `CarMicOutcome.Result`; increment on `Unavailable`; reset on
  `close()`. Update the comment and add one short note to `docs/SPEC-car.md` (or `docs/SPEC.md` car
  bullet) describing the retry policy.
- **A-11 (`car/CarVoiceController.kt`, `car/HermesCarScreen.kt`):** allow cancelling a turn while in
  `THINKING`: `onTalk()` in THINKING cancels the active job/playback and returns to IDLE with
  `note = "Cancelled"` (keep user/reply text and the conversation); make the car Talk action enabled in
  THINKING (car API 5+ `setEnabled(true)`) and label it `Stop` while THINKING (keep existing labels for
  the other phases). Do not clear the session.

## Phone TTS streaming / audio

- **A-06 (`SpeakStream.kt`, `SpeakStreamSession.kt`, `VoiceViewModel.kt`):** detect audio idle while the
  stream is still open (written audio played out and server silent during a tool call):
  - Writer: when a sink exists and the queue is empty, poll with a short timeout (injectable
    `idlePollMs = 200L`); if playback has caught up to total written frames and no command arrived, fire an
    `onAudioIdle` callback once per idle stretch, release audio focus, and set focus to null. When the next
    PCM chunk arrives, re-create/acquire focus, fire `onAudioActive`, and continue. Reset the idle state.
    All existing stop/end/fallback/stall paths unchanged; callbacks fire once per transition, not after
    terminal or stop.
  - `SpeakStreamSession`: accept/forward `onAudioIdle` / `onAudioActive` to `SpeakStream.start`.
  - `VoiceViewModel`: `onAudioIdle` → if phase is Speaking set `Thinking` + status `"Working…"`;
    `onAudioActive` → if phase is Thinking set `Speaking` + `"Speaking…"`. Timing marks stay as they are.
  - Tests in `SpeakStreamTest`: idle fires after playback catches up with focus released, active fires on
    next PCM with focus re-acquired; no callbacks after `stop()`/terminal.
- **A-07 (`VoiceEndpointer.kt`, `PcmTrim.kt`, `VoiceRecorder.kt`, `car/CarMicRecorder.kt`):**
  - `VoiceEndpointer`: expose `val speechDetectedAtIndex: Int?` (0-based index of the frame whose processing
    first set `speechDetected = true`) and `val endedAtMaxDuration: Boolean` (true only when the DONE was
    caused by `elapsedMs >= maxDurationMs`; false otherwise). Add tests in `VoiceEndpointerTest`.
  - `PcmTrim.trimFrames` new signature:
    ```kotlin
    fun trimFrames(
        frames: List<ShortArray>,
        thresholdRms: Double,
        speechDetectedIndex: Int?,
        endedOnSilence: Boolean,
        preRollFrames: Int = 5,
        postRollFrames: Int = 3,
    ): List<ShortArray>
    ```
    - end = if `endedOnSilence`: last frame with rms >= threshold + postRoll (clamped; if none, last frame),
      else `frames.lastIndex` (never trim the end of a max-duration / non-silence-ended utterance).
    - start = if `speechDetectedIndex != null`: `max(0, speechDetectedIndex - (3 + preRollFrames))`
      (the endpointer reports detection ~300 ms = 3 frames after onset, so this keeps ~preRollFrames
      before onset); else fall back to first loud frame minus preRollFrames (or 0 if none).
    - Ensure `end >= start` (clamp), empty input returns empty, never mutate input.
    - Rewrite `PcmTrimTest` for the new rules: quiet lead-in kept via detection index even when the final
      floor is high; non-silence end (max duration) not trimmed at the end; silence end trims trailing;
      fallback path without detection index.
  - `VoiceRecorder` DONE path: pass `endpointer.speechDetectedAtIndex` and
    `endedOnSilence = !endpointer.endedAtMaxDuration` with `level.releaseThresholdRms` as threshold.
  - `CarMicRecorder` DONE path and host-ended path (where `speechDetected`): same call using
    `endpointer.speechDetectedAtIndex` and `!endpointer.endedAtMaxDuration`. Manual stop / other paths stay
    untrimmed.
- **A-19 (temp file cleanup, phone + car):** make sure a fetched TTS file is deleted on every path,
  including cancellation between fetch and playback: keep the pending `File?` in a local and delete it in
  `finally` unless ownership was handed to playback (then playback deletes it as today). In
  `HermesVoiceApp.onCreate` (background thread) delete stale cache files starting with `tts_` or `cartts_`.
  Do the same fetch/play cleanup in `CarVoiceController`.
- **I-03 (`HermesClient.warmConnection`):** after `session.fresh()`, issue a best-effort authenticated
  `GET {base}/api/audio/voice-config` (with the fresh bearer, through the shared client) and ignore its
  response/errors (rethrow cancellation) so DNS/TLS/HTTP is actually warmed; keep the comment truthful.
- **I-04 (`DeviceActions.kt` + callers):** add `suspend fun executeAll(actions, userText): List<String>`
  that calls `currentCoroutineContext().ensureActive()` before each `execute(...)` (sequential). Replace the
  action loops in `VoiceViewModel` and `CarVoiceController` with it (inside IO) so cancellation stops
  remaining actions.

## Settings / MainActivity / sign-in / car focus

- **A-12 (`SettingsActivity.kt`):**
  - Save `speakReplies` and `autoListen` to the store immediately when their switches change (not only on
    Save/Connect/Test).
  - Confirm before signing out on a server change: when `persistSettings` would change base URL while
    `settingsStore.hasAuth`, show an `AlertDialog` ("Changing the server signs you out. Continue?" with
    Cancel / Change server); only apply on confirm. Keep Save/Connect/Test behaviour otherwise.
- **A-18 (`MainActivity.kt`):** auto-dismiss must not fire while the user is typing: hoist/track whether the
  text field is focused or has non-empty text (callback from `AssistantOverlay`), include it in the
  auto-dismiss `LaunchedEffect` condition/keys so the 6 s timer is cancelled/not started while typing.
- **A-22 (`ActivityLaunch.kt`/`HermesVoiceApp`, `MainActivity.kt`):** call `Rearming.onAppStart` from
  `HermesVoiceApp.onCreate` (existing background-thread + once-gate) and remove the MainActivity call so
  alarms/reminders are restored after force-stop even when only Settings/car is used.
- **A-24 (`NativeAuth.kt`):** `CallbackServer.acceptLoop`: once `acceptedCount > MAX_ACCEPTED_CONNECTIONS`
  (256), keep closing excess connections immediately but DO NOT fail the sign-in; continue accepting until
  a valid callback arrives or the overall deadline expires (keep worker slots cap and close-quietly).
  Update `CallbackServerTest` accordingly (e.g. excess connections are dropped, a later valid callback still
  completes the flow).
- **A-13 (car audio focus):**
  - `CarVoiceController.requestPlaybackFocus(onLost)`: give the `AudioFocusRequest` an
    `OnAudioFocusChangeListener` (using the main-looper `Handler`) that calls `onLost` on
    `AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT` (not on CAN_DUCK); `playAudioFile` passes its `finish`
    so a call stops playback cleanly.
  - `CarMicRecorder`: add the same listener to its recording focus request; on permanent/transient loss set
    an atomic `focusLost` flag and call `stopOnce()`; the read loop returns
    `CarMicOutcome.Result(RecordingResult.Cancelled)` when `focusLost` is set (after flushRemainder is not
    needed). Keep focus abandon in `finally`.
- **I-07 (`car/CarVoiceController.describe`):** never include arbitrary exception messages that can carry
  URLs/host names in logs: log the exception simple class name plus an HTTP status code only if present
  (e.g. regex `HTTP (\d{3})`); keep it one short line.
- **I-09 (`SettingsActivity.kt` "Timers in Clock app" copy):** change the subtitle so it no longer claims
  timers *always* go to the Clock app: e.g. "Timers and alarms go to your Clock app when it is available;
  otherwise Hermes Voice keeps its own timer. From the car, Android also needs \"Display over other apps\"
  for Hermes Voice." Keep the green "Allowed — car timers use the Clock app" state text.

## Docs touched by these fixes

- `docs/SPEC-car.md` (or `docs/SPEC.md` car bullet): car-mic retry policy (two consecutive `Unavailable`
  before caching for the session; any result resets it).
- Keep all other doc sync for a later batch.

## Report

Files changed, test count before/after, build/test output, and what still needs phone/car verification.
