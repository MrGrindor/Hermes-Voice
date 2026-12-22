# Hermes Voice — review fixes (SPEC-fixes)

Apply the following fixes to the existing app in `hermes-voice` (read `docs/SPEC.md` first for
context; it is the protocol/behavior spec). This is a **surgical fix pass** from an independent code review —
do not redesign, do not add dependencies, do not touch build files/gradle/git, do not start emulators.
Keep the existing code style. All existing tests must stay green (update a test only where the spec below
intentionally changes behavior, and add tests for the new pure logic). Build + test must be green:

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## F1 — HermesClient.kt
1. In the `session.resume` fallback (`try { sendRpc("session.resume", …) } catch (_: Exception) { … }`):
   a `CancellationException` must be rethrown, not swallowed (otherwise dismissing the assistant during
   resume wipes the saved session and keeps going). Catch `CancellationException` first, `throw` it; keep the
   generic fallback only for other exceptions.
2. `extractCookieHeader`: ignore `Set-Cookie` entries whose value is empty or whose attributes contain
   `Max-Age=0` / `max-age=0` (deletion cookies must not be persisted as `name=`).

## F2 — MainActivity.kt + AndroidManifest.xml
1. Manifest: add to **both** activities
   `android:configChanges="orientation|screenSize|smallestScreenWidth|screenLayout|keyboardHidden|uiMode"`
   so rotation does not recreate the activity mid-turn.
2. MainActivity: only handle the initial ASSIST launch on fresh creation. Keep `assistTriggerSeq` at 0
   initially; in `onCreate`, call `updateAssistState(intent)` only when `savedInstanceState == null`, and keep
   calling it from `onNewIntent`. (`LaunchedEffect(triggerSeq)` must not fire on a config change or on a
   normal `onCreate` of a launcher launch — seq 0 should be a no-op guard, or use a nullable/consumed flag.)
3. Backdrop tap: only dismiss when the phase is `Idle` or `Error` (not while Listening/Transcribing/Thinking/
   Speaking). The explicit X button must always dismiss.
4. `onStop`: if the current phase is `Listening`, call `viewModel.cancelActiveWork()` (don't record while the
   activity is not visible). Do NOT cancel on any other phase (opening Settings or the permission dialog must
   not kill an answer in flight; permission dialogs don't call onStop, Settings does — when Idle it's fine).

## F3 — Reminders.kt / DeviceActions.kt
1. `Reminders.rescheduleAll`: do not silently delete overdue reminders. Entries with `triggerAt <= now` should
   be scheduled to fire immediately-ish (e.g. `now + 1000ms`) so `ReminderReceiver` posts the notification and
   removes them; future entries are scheduled at their time. (Still call `saveAll` only with entries that were
   kept/scheduled, not dropping overdue ones before they fire.)
2. `ReminderReceiver.onReceive`: check that notifications are enabled (`NotificationManagerCompat.areNotificationsEnabled()`)
   and `POST_NOTIFICATIONS` is granted **before** removing the entry from the store. If notifications are off,
   leave the reminder in the store (do not notify). Only remove + notify when we can actually notify.
3. `DeviceActions.setReminder`: when notifications are disabled/permission missing, append
   `" · notifications off"` to the returned result chip text so the user knows the reminder won't alert until
   they enable notifications.
4. `DeviceActions.setReminder`: distinguish an unparseable `when_iso` from a past time — return
   `"Couldn't understand reminder time"` when the timestamp can't be parsed, keep
   `"Reminder time is in the past"` when it parses but is not in the future.

## F4 — DeviceActionParser.kt
1. Cap parsed actions at **5 per reply** (keep the first 5 valid ones in order) and drop exact duplicates
   (same `type` and equal args) preserving first occurrence.
2. `MiniJson`: add a nesting-depth limit (e.g. 64) — exceeding it throws `IllegalArgumentException` (so it is
   caught and the block ignored rather than blowing the stack).
3. `extractActions`: catch `Throwable` (not just `Exception`) around parsing so deeply nested/hostile JSON can
   never crash the app; malformed blocks are ignored.

## F5 — VoiceRecorder.kt / VoiceEndpointer.kt
1. `VoiceRecorder`: `AudioRecord.read()` may return fewer than `CHUNK_SAMPLES`. Assemble exact frames of
   `CHUNK_SAMPLES` (1600) samples before appending to `chunks` and calling `endpointer.onFrame(frame)` (keep a
   carry-over buffer; on stop/timeout flush the remaining partial samples into the final chunk list, but only
   call the endpointer with full frames). Timings must not drift on short reads.
2. `VoiceEndpointer`: `speechMs` must not accumulate across separate noise bursts — reset it to 0 on a silent
   frame, so `speechDetected` only becomes true after ~`minSpeechMs` of *continuous* speech. Keep the other
   timings as they are. Update `VoiceEndpointerTest` if a test assumed the old accumulation, and add a test
   that scattered short noise bursts separated by silence do not count as speech (→ NO_SPEECH_TIMEOUT).
3. Extract the frame-assembly logic as a small pure class (e.g. `PcmFrameAssembler`) and add a unit test for
   short reads (e.g. 700-sample reads reassemble into 1600-sample frames; remainder available on flush).

## F6 — SettingsActivity.kt
1. Under the Server URL field, when the normalized URL uses `http://` and the host is not obviously private
   (`localhost`, `127.*`, `10.*`, `192.168.*`, `172.16-31.*`, `*.local`, `*.ts.net`, or an IPv6 ULA/link-local),
   show a warning supporting text: "Unencrypted http:// — your password is sent in clear text. Use https://
   (e.g. Tailscale Serve) unless this is a private LAN." Keep the normal helper text otherwise.
2. Add a small text button "App permissions" that opens `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` for
   this package (so the user can grant Contacts / Notifications / Microphone permissions the app declares).
   Mention in the UI that "call by contact name needs Contacts permission".

## Tests to add
- Parser: cap at 5, dedupe, deep-nesting does not crash (ignored block).
- Endpointer: scattered bursts do not count as speech (and a continuous 300ms burst does).
- PcmFrameAssembler: short reads → full frames, flush returns remainder.
- Any pure helper you add for the http warning host check (if you extract one).

## Report
Report changed files, the exact test summary (counts from `app/build/test-results/testDebugUnitTest/*.xml`),
and anything you disagreed with or could not do. Do not commit.
