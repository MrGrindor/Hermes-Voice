# SPEC — Gemini-parity voice features, batch 3: Wake word ("Hey Hermes")

Goal: say "Hey Hermes" to the phone and Hermes Voice opens and starts listening, like the Gemini
app's hotword — fully on-device, no cloud STT, no Google services, **no new dependencies**. The user
enrolls their own pronunciation in Settings (3 recordings); a microphone foreground service listens
while enabled and wakes the assistant on a match.

Tree state: batches 1 (Conversation mode) and 2 (voice barge-in) are already implemented in the
(uncommitted) working tree — build on them, do not revert or change their behaviour except where
stated here. Read `docs/SPEC.md`, `README.md`, `VoiceViewModel.kt`, `MainActivity.kt`,
`SettingsActivity.kt`, `SettingsStore.kt`, `CarMicService.kt`, `VoiceRecorder.kt`,
`RecordingControl.kt`, `ActivityLaunch.kt`, `VoiceEndpointer.kt`, `PcmTrim.kt`, and the tests first.

Out of scope: screen context, camera/vision, car screen, cloud STT, any network call, new gradle
dependencies, new permissions beyond what the manifest already declares (it already has
RECORD_AUDIO, FOREGROUND_SERVICE, FOREGROUND_SERVICE_MICROPHONE, POST_NOTIFICATIONS,
SYSTEM_ALERT_WINDOW), changing the action of `EXTRA_PROMPT`, changing `ACTION_ASSIST` behaviour.

## 1. Settings + enrollment

- `SettingsStore`: `var wakeWordEnabled: Boolean by booleanPref(KEY_WAKE_WORD_ENABLED, false)`
  (`KEY_WAKE_WORD_ENABLED = "wake_word_enabled"`, new key, default **off**).
- Templates: new `WakeWordStore` storing enrolled feature templates in an app-private file in
  `context.filesDir` (e.g. `wakeword_templates`), never in logs, never world-readable; simple
  documented format (e.g. one template per line, base64 of little-endian floats, or JSON — keep it
  safe against corrupt/truncated files: unreadable/empty → treated as not enrolled, no crash).
  API like `hasTemplates(context)`, `load(context): List<Template>`, `save(context, templates)`,
  `clear(context)`. Template = the extracted MFCC features of one enrolled sample (see §2).
- `SettingsActivity`, directly after the **Car mic** row: a **Wake word** section with
  - a `SwitchRow` title `Wake word`, subtitle `Say “Hey Hermes” to open Hermes and listen — keeps the microphone on in the background (a notification stays while it is on)`;
    - turning on without RECORD_AUDIO → request the permission (existing launcher pattern; on grant retry enabling);
    - turning on without enrolled templates → open the enrollment dialog instead of starting the
      service (switch stays off until enrolled; after successful enrollment with 3 samples, start
      the service and set the pref on);
    - turning **off**: clear pref and stop the service (`WakeWordService.stop(context)`);
    - initial checked state = `WakeWordService.activeState` (like the Car mic switch shows what
      the service reports) combined with the pref. Service start failure → status message
      `Could not turn on Wake word`.
  - a second row/button `Train wake word` (shows `Enrolled` / `Not set up`) that opens the
    enrollment dialog (enrolling again replaces the templates; keep the service running if it was on).
- **Enrollment dialog** (`AlertDialog`): title `Say “Hey Hermes”`, text shows progress
  `Sample 1 of 3` / `2 of 3` / `3 of 3` and a short hint (`Tap Record and say “Hey Hermes”`), a
  `Record` button (starts a recording, button disabled while recording, shows `Listening…`), a
  `Close` button (cancels any recording, leaves stored templates unchanged unless all 3 were
  saved), and messages:
  - `Didn't hear anything` (NoSpeech) / `Didn't catch that — try again` (too short / matcher
    could not extract features, e.g. under 350 ms of speech) / `Recording failed` (Error);
  - after the 3rd sample: save templates atomically (write temp file then rename), close dialog,
    status `Wake word ready`, and if the switch is on (or the user opened enrollment by toggling
    the switch on) start the service.
  - Record one sample with the existing phone recorder (`VoiceRecorder.record(stop)` — it returns
    `RecordingResult.Recorded(pcm)` / NoSpeech / Cancelled / Error; it already waits on `MicGate`,
    requests recording focus and trims). If the microphone is busy it may return Error/NoSpeech —
    show the message above, never crash. A `StopToken` per recording; re-enable Record after it ends.
  - While the enrollment dialog records, the wake service may already be running: it must not fight
    for the mic (MicGate) and the enrollment recording must win (it will, MicGate is FIFO-ish;
    the service retries on busy). If the Card/Settings loses focus, cancel the recording and leave.

## 2. Pure wake-word matcher (new files; unit-tested)

- `WakeWordFeatures` (pure Kotlin, no Android types): MFCC of 16 kHz mono 16-bit PCM:
  25 ms windows / 10 ms hop, pre-emphasis 0.97, Hamming window, power spectrum, 26 triangular mel
  filters from 300 Hz to 8000 Hz, log, DCT-II → 12 cepstral coefficients (skip c0), then per
  utterance cepstral mean normalisation (subtract the mean of each coefficient over the utterance).
  `fun extract(pcm: ShortArray): List<DoubleArray>` (empty list if the audio is too short for at
  least 5 frames). All finite doubles; no NaNs.
- `WakeWordMatcher` (pure): `fun score(samplePcm: ShortArray, templates: List<List<DoubleArray>>): Double`
  and `fun matches(...): Boolean`. Use DTW between the sample's feature sequence and each template
  (Sakoe-Chiba band, e.g. radius = max(8, 30% of the longer sequence length)), local cost = mean
  squared difference over the 12 coefficients, path cost normalised by path length; take the
  minimum over templates. `matches` = duration of the candidate within 0.35 s–2.2 s AND
  `score <= THRESHOLD`. Choose `THRESHOLD` from the unit tests' synthetic data and document that it
  is the main device tunable (like the barge-in detector constants); keep it as a named constant.
- `WakeWordStore` (Android file I/O only, thin): loads/saves the templates as produced by §2.
- `WakeDispatch` (in-process one-shot wake token, pure logic, unit-tested): `fun issue(): Long`
  returns a fresh unguessable nonce (`SecureRandom` or `java.util.Random` seeded from it); keeps only
  the latest issued nonce; `fun consume(nonce: Long): Boolean` returns true at most once for the
  latest nonce (constant-time compare not required, but single-use and previous nonces rejected);
  issuing a new nonce invalidates the old one. This is what makes a wake launch unforgeable from
  another app (see §4).

## 3. `WakeWordService` (new, FGS like `CarMicService`)

- `class WakeWordService : Service()` in its own file, mirroring `CarMicService`: microphone
  foreground service type (`FOREGROUND_SERVICE_TYPE_MICROPHONE` on Q+), `START_NOT_STICKY`, low
  importance notification channel `wake_word` (`Wake word`), ongoing silent notification
  `Hermes wake word` / `Listening for “Hey Hermes”` with a `Stop` action (ACTION_STOP command via
  `startService`, same queueing pattern as `CarMicService.stop`), content intent → SettingsActivity.
  Static `activeState: StateFlow<Boolean>`, `active: Boolean`, `start(context): Boolean` (false when
  no RECORD_AUDIO permission or start fails), `stop(context)`. Manifest:
  `<service android:name=".WakeWordService" android:exported="false" android:foregroundServiceType="microphone" />`.
  Start only from Settings (foreground), same as Car mic; on start failure log fixed words only
  (`describeForLog`).
- Capture loop (coroutine in the service, `SupervisorJob` cancelled in `onDestroy`):
  - Do **not** listen while `AppVisibility.visible` (our own UI on screen — the assistant is open;
    also prevents hearing our own reply). Skipped cycles just `delay(300)` and retry.
  - Hold the microphone via `VoiceRecorder.micGate` (make it usable from here) with a short busy
    fallback; if busy (assistant recording/speaking, car mic, enrollment) `delay(300)` and retry.
  - Capture with `AudioRecord` 16 kHz mono PCM16, `MediaRecorder.AudioSource.VOICE_RECOGNITION`
    (like `VoiceRecorder`), `stopOnCancel` so cancellation unblocks `read()`, release in `finally`.
  - Segment utterances with the existing `VoiceEndpointer(adaptiveLevel = AdaptiveSpeechLevel(),
    silenceToStopMs = 750)`; on `DONE` trim like `VoiceRecorder` (`PcmTrim.trimFrames` with
    `thresholdRms = level.releaseThresholdRms`, `speechDetectedIndex = endpointer.speechDetectedAtIndex`,
    `endedOnSilence = !endpointer.endedAtMaxDuration`, flatten via `PcmTrim.flatten`).
    `NO_SPEECH_TIMEOUT` ends the current capture pass and the loop simply starts a new one; the
    15 s max duration does the same after matching. `Error`/`Cancelled` ends the loop iteration with
    a short delay (do not spin hot); never crash.
  - Run `WakeWordMatcher.matches(pcm, templates)` (templates loaded from `WakeWordStore`; reload on
    each pass or cache with file mtime — simple reload is fine). On a match: **wake** (§4).
    No logging of audio, features or user speech; at most a fixed `wake word: detected` log line
    (Info) and fixed error words via `describeForLog`.
  - Keep running after a match (listening resumes when our UI is no longer visible and the mic is
    free). The service must not request audio focus (it listens while the phone may be playing
    audio; focus handling belongs to the assistant).
- When the service stops (`onDestroy`, Stop action, start failure): remove notification, cancel the
  loop, release mic, clear any pending wake notification that this service posted.

## 4. Waking the assistant (unforgeable, BAL-safe)

- On a match, `WakeWordService` posts/launches the assistant with a one-shot token:
  - `val nonce = WakeDispatch.issue()`; intent = `Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_WAKE).putExtra(MainActivity.EXTRA_WAKE_NONCE, nonce).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)`.
  - Direct launch only when `AppVisibility.visible || Settings.canDrawOverlays(this)` (same rule as
    `clockLaunchAllowed`); otherwise post a high-priority, tap-to-open notification
    (`Tap to talk to Hermes`, fixed text, `PENDING` auto-cancel, PendingIntent.getActivity with the
    same intent, same privacy style as `ActivityLaunch`: VISIBILITY_PRIVATE with a generic public
    version, its own channel e.g. `wake_word_prompt` or reusing `phone_actions`). Catch
    `ActivityNotFoundException`/`SecurityException`/`RuntimeException` → log fixed words. When the
    service stops, cancel that notification (a tap then can't hit a dead nonce).
- `MainActivity`:
  - `const val ACTION_WAKE = "com.hermesvoice.action.WAKE"`, `const val EXTRA_WAKE_NONCE = "wake_nonce"`.
  - In `updateAssistState` (and `onNewIntent` path): when `intent.action == ACTION_WAKE` and
    `WakeDispatch.consume(intent.getLongExtra(EXTRA_WAKE_NONCE, 0L))` is true → treat as an assist
    launch (`launchedFromAssist = true`, `viewModel.onAssistLaunch()`) **and** request listening
    immediately regardless of the `autoListen` setting (a new internal trigger counter like
    `assistTriggerSeq`, e.g. `wakeTriggerSeq`; the `LaunchedEffect` starts listening if mic
    permission is granted, else requests it — and never via the `shouldAutoListen()` gate).
    On `ACTION_WAKE` with a missing/invalid/used nonce: behave like a plain launcher launch (no
    auto-listen, no assist state) — an external app must not be able to force the mic on.
    `EXTRA_PROMPT` handling and the security invariant that `prompt` only prefills stay unchanged.
  - Rotate/recreate: do not re-trigger listening on recreation (same rule as the existing assist
    trigger: only fresh intents trigger).
  - A wake-triggered exchange auto-dismisses with the existing 6 s rule (it is an assist launch).
- Conversation mode and barge-in continue to work after a wake-triggered turn. The wake service
  doesn't listen while the card is visible, so it can't self-trigger on our own TTS.

## 5. Tests (pure JUnit; no Android framework in these)

- `WakeWordFeaturesTest`: frame count for a known length (16 kHz, 25 ms/10 ms hop), 12 finite
  coefficients per frame, silence → finite/zero-ish frames, too-short audio → empty list.
- `WakeWordMatcherTest`: identical utterance matches (score 0); same utterance with added leading /
  trailing silence matches (DTW alignment); a clearly different synthetic signal (e.g. other
  frequencies / white noise / reversed clip) does not match; duration limits reject very short and
  very long candidates; min-over-templates (match against template set when only the 2nd matches);
  banded DTW still aligns a modest time warp.
  Because synthetic tones are a poor stand-in for speech, also include a self-consistency test
  building two similar synthetic "vowel-like" signals (harmonic stacks with slight random
  perturbations) that match, and a differently-pitched one that does not.
- `WakeDispatchTest`: issue→consume true once, second consume false, wrong nonce false, issuing a
  new nonce invalidates the old one.
- `SettingsStore` default `wakeWordEnabled == false` (extend the existing settings test file or a new
  one using `FakePreferences`); `WakeWordStore` round-trip with a temp directory if practical (pure
  JVM test with a temp file, no Android types — make `WakeWordStore` take a `File` instead of a
  `Context` if that keeps it testable).
- Do not weaken existing tests. Report the real test total from
  `app/build/test-results/testDebugUnitTest/` XML.

## 6. Docs

- `README.md`: bullet under "What it does": **Wake word** — "Hey Hermes" after enrolling 3 samples
  in Settings; microphone foreground service, notification while on, on-device DTW matching (no
  cloud STT), opens the assistant and listens; overlay permission avoids the tap notification.
- `docs/SPEC.md`: new section `## 1c. Wake word` (settings/enrollment, features/matcher/threshold,
  service lifecycle and mic sharing, unforgeable wake nonce + BAL rule, limits: own-voice
  enrollment accuracy, battery/mic indicator, not when card visible, reinstall stops it).
  Update the "What this does not do (yet)" / known-limits list to drop wake word and keep screen
  context/camera.

## 7. Build & verify (run it for real)

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Re-run once if the daemon OOMs. Report the exact result and test totals.

## 8. Rules

- Do NOT commit/push/change git state, touch devices/emulators, or edit `keystore.properties`,
  build outputs, version numbers, Gradle config, or `car/` files.
- No new dependencies. Follow existing style; logs/UI never carry raw exceptions, PCM, features,
  templates, transcripts or reply text (fixed words + `describeForLog` only).
- Keep the existing security invariants intact (exported MainActivity cannot be made to auto-listen
  by another app; `EXTRA_PROMPT` only prefills; `autoListen` default off; notifications
  VISIBILITY_PRIVATE with generic public text).
- Implement the spec as written; flag disagreements or improvements in the report instead of
  silently redesigning.
- Report: files changed/added, MFCC/DTW/threshold constants chosen and why, how the wake nonce +
  BAL rule works, how the service shares the mic and avoids self-trigger, test totals, build result,
  and risks only a real phone can prove (matcher accuracy with real voices/accents/noise,
  false-accept rate, battery, Android 14/15 FGS microphone rules on GrapheneOS, background launch
  behaviour, enrollment UX).
