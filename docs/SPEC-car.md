# Hermes Voice — Car App tile (v0.4.0)

> **Status (0.5.6):** The first sections (up to *Strings*, *Tests*, *Docs*) are the v0.4.0 build brief; where the app has
> moved on, the text says so. Current behaviour in short:
> - **Dependencies**: `androidx.car.app:app` and `androidx.car.app:app-projected`, both 1.8.0. The car microphone
>   (`CarAudioRecord`) comes first, the phone microphone is the fallback (*Mic*).
> - **Speech**: one clip per reply from `POST /api/audio/speak`, played with `MediaPlayer` as `USAGE_MEDIA`. The phone's
>   streaming speech (`/api/audio/speak-stream`) is **not** used in the car.
> - **Turn**: same as on the phone (`SPEC.md` §4): connection prepared while listening, `voice_turn`, a reply is dropped
>   after a sign-out or a new conversation, one `car turn timing: …` log line per turn.
> - **Talk/Stop**: Stop (red) while listening ends the recording; Stop while thinking cancels the turn and keeps the
>   conversation (note "Cancelled"); Talk while speaking interrupts and listens.
> - **Timers and alarms** go to the phone's Clock app, see *Timers and alarms from the car*.

Add a Car App Library templated app ("Hermes" tile) to Hermes Voice so the driver can talk
to Hermes from the car screen. Primary hosts: **Gearslip** (`app.seb3thehacker.gearslip`,
upstream AA-protocol client, no Google) and **myCar** (`io.github.sirionero.mycar`, fork).
The tile runs in the existing app process on the phone and reuses the phone app's Hermes
connection (same SettingsStore OAuth tokens, same Hermes session), HermesClient, Prompts,
DeviceActionParser, DeviceActions, VoiceRecorder, WavEncoder.

## Constraints
- Add exactly ONE dependency: `androidx.car.app:app:1.8.0`. (If its `kotlin-stdlib 2.1.20`
  transitive dependency breaks the Kotlin 2.0.21 build, pin the library to `1.7.0` instead —
  the host allowlist works the same — and report the switch.)
  - `gradle/libs.versions.toml`: `carApp = "1.8.0"` under `[versions]`;
    `androidx-car-app = { module = "androidx.car.app:app", version.ref = "carApp" }` under `[libraries]`.
  - `app/build.gradle.kts`: `implementation(libs.androidx.car.app)`.
  - Superseded since v0.4.1: `androidx.car.app:app-projected:1.8.0` (`libs.androidx.car.app.projected`) is a dependency
    too; `CarAudioRecord` needs it (see "Mic"). `app-automotive` is still not used.
  - No other new dependencies. Do not change Kotlin/AGP/compileSdk/minSdk.
- Do not change existing phone-app behaviour or security (0.3.0 stays); all existing unit tests must stay green.
- Bump `versionCode = 5`, `versionName = "0.4.0"`.
- No `startCarApp` "open phone app" action (Gearslip's host only logs startCarApp, so it would be a dead button).

## Manifest
Inside `<application>` in `app/src/main/AndroidManifest.xml`:

```xml
<service
    android:name=".car.HermesCarAppService"
    android:exported="true"
    android:label="@string/car_app_label">
    <intent-filter>
        <action android:name="androidx.car.app.CarAppService" />
        <category android:name="androidx.car.app.category.IOT" />
    </intent-filter>
</service>

<meta-data
    android:name="com.google.android.gms.car.application"
    android:resource="@xml/automotive_app_desc" />
```

- `app/src/main/res/xml/automotive_app_desc.xml`:
  ```xml
  <?xml version="1.0" encoding="utf-8"?>
  <automotiveApp>
      <uses name="template" />
  </automotiveApp>
  ```
- `app/src/main/res/values/arrays.xml`:
  ```xml
  <?xml version="1.0" encoding="utf-8"?>
  <resources>
      <!-- Hosts allowed to render the car app. Entry format: <sha256 of host signing cert>,<package> -->
      <string-array name="hosts_allowlist">
          <!-- Gearslip release signing certificate (twinksoftware/gearslip) -->
          <item>4cc56ebdd13a54d260eca9b7e2b2ae6b30e2f225bfda8f508f0709edf084948b,app.seb3thehacker.gearslip</item>
          <!-- myCar release signing certificate (SirioNero/MyCar) -->
          <item>e477a4794b984927360e9ae4a31e87cb08a26c54e0e27e4334116d1c7cdccc31,io.github.sirionero.mycar</item>
      </string-array>
  </resources>
  ```

## HostValidator
`CarAppService.createHostValidator()`:
- If debuggable (`applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0`):
  `HostValidator.ALLOW_ALL_HOSTS_VALIDATOR` (lets debug builds work with debug Gearslip/myCar and emulator harnesses).
- Else: `HostValidator.Builder(applicationContext).addAllowedHosts(R.array.hosts_allowlist).build()`.
- Library 1.8.0 does not support wildcard digests; release uses only the explicit entries above.

## Classes (package `com.hermesvoice.car`)
Use Car App Library 1.8.0 APIs. Gearslip offers car API level 8 and renders all 16 templates.
Keep `minCarApiLevel` at its default (do not set `androidx.car.app.minCarApiLevel` metadata).
Use only level-1 template APIs: `PaneTemplate`, `Pane`, `Row`, `ActionStrip`, `Action`, `CarIcon`,
`CarColor`, `CarText`, `Screen.invalidate()`. Do NOT use `CarContext.requestPermissions` or maps. (Superseded: `Header`
is used on car API 7+ since v0.4.3 and `CarAudioRecord` on car API 5+ since v0.4.1, each behind a level check.)

### `HermesCarAppService : CarAppService()`
- `override fun onCreateSession(): Session = HermesCarSession()`
- `override fun createHostValidator(): HostValidator` as above.

### `HermesCarSession : Session()`
- `onCreateScreen(intent: Intent): Screen` → create one `CarVoiceController(carContext)` and return
  `HermesCarScreen(carContext, controller)`.
- Observe `lifecycle`: on `ON_DESTROY` call `controller.close()`.
- Keep `onNewIntent` default.

### `HermesCarScreen(carContext: CarContext, private val controller: CarVoiceController) : Screen(carContext)`
- In `init`: `controller.onStateChanged = { invalidate() }`;
  add a lifecycle observer: on `ON_STOP` call `controller.cancelActive()`; on `ON_DESTROY` clear
  `controller.onStateChanged = null`.
- `onGetTemplate(): Template` builds a `PaneTemplate`:
  - `.setTitle("Hermes")` (string resource `car_title`)
  - `Pane.Builder()` with at most **4 rows** (Gearslip pane-row limit 4):
    1. **Status row** — title = status label by phase (see Strings): `Ready`, `Listening…`,
       `Thinking…`, `Speaking…`, `Not connected`, `Microphone permission needed`, `Error`.
       Add one text when `state.hint` is non-blank (fitted).
    2. **You row** — only when `state.userText` is non-blank: title `You`, up to 2 texts
       (`fit(userText, 78)`; remainder chunk as second text if any).
    3. **Hermes row** — only when `state.replyText` is non-blank: title `Hermes`,
       up to 2 texts (`fit(replyText, 78)`, remainder second text).
    4. **Actions row** — only when `state.actionText` is non-blank: title `Done`,
       one text `fit(actionText, 78)` (+ remainder second text).
  - `.setActionStrip(ActionStrip.Builder() ... )`:
    - Mic action: `Action.Builder().setTitle(<"Talk" | "Stop">).setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_stat_voice)).setTint(CarColor.DEFAULT).build()).setOnClickListener { controller.onTalk() }.setEnabled(true).build()`
      Title is `Stop` while `phase` is `LISTENING` or `THINKING`, otherwise `Talk`.
    - `Action.Builder().setTitle("New chat").setOnClickListener { controller.newConversation() }.build()`
      (text-only action; keep the title ≤ 9 chars).
  - No header action.

### `CarVoiceController(context: CarContext)`
Owns: `SettingsStore(context)`, `HermesClient(settings)`, `VoiceRecorder()`, `DeviceActions(context)`,
`CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`.

State:
```kotlin
enum class CarPhase { IDLE, LISTENING, THINKING, SPEAKING, ERROR }
data class CarUiState(
    val phase: CarPhase = CarPhase.IDLE,
    val userText: String = "",
    val replyText: String = "",
    val actionText: String = "",
    val note: String = "",   // short transient note shown as hint in the status row, e.g. "Didn't hear anything — tap Talk and try again."
    val hint: String = "",   // persistent hint (connection / permission / "Tap Talk and ask Hermes.")
)
```
- `var onStateChanged: (() -> Unit)? = null` — invoked on the main thread after every state
  change (the screen calls `invalidate()`).
- Initial state hint:
  - if `!settings.isConfigured` → `hint = "Not connected — open Hermes Voice on your phone → Settings → Connect, then reopen Hermes."`, phase IDLE.
  - else → `hint = "Tap Talk and ask Hermes."`
- `onTalk()`:
  - `LISTENING` → request the recording's `StopToken`.
  - `THINKING` → `cancelActiveJobAndPlayback()`, phase IDLE, note `"Cancelled"`; the exchange on screen and the
    conversation stay (until 0.5.5: ignored).
  - `SPEAKING` → `cancelActiveJobAndPlayback()` then `startListening()` (barge-in).
  - `IDLE` / `ERROR` → `startListening()`.
- `startListening()`:
  - If `!settings.isConfigured` → error state (hint as above, note "").
  - If RECORD_AUDIO not granted (`ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)`) →
    phase ERROR, hint `"Microphone permission needed — open Hermes Voice on your phone and allow the microphone."`, note "".
  - Cancel any active job; clear `replyText`/`actionText`/`note`; phase = LISTENING; launch job in scope:
    - `val result = recorder.record()`
    - `NoSpeech` → IDLE, note `"Didn't hear anything — tap Talk and try again."` — or, when the
      car-mic stream never carried sound (`CarMicOutcome.Result.silentStream`), the note
      `car_note_car_mic_silent` "No sound from the car mic — check the host's microphone or its
      car-audio settings, then try again." (`CarMicNotes.noSpeechNote`; see "Car mic timing &
      diagnostics" below).
    - `Cancelled` → IDLE, note `""`
    - `Error(message)` → phase ERROR, note `message`
    - `Recorded(pcm)` → `phase = THINKING`; encode WAV (`WavEncoder.encode(pcm, VoiceRecorder.SAMPLE_RATE)` on `Dispatchers.Default`),
      `val transcript = client.transcribe(wav)`. Blank transcript → IDLE + note `"Didn't catch that — try again."`.
      Else `runAgentTurn(transcript.trim())`.
  - Catch `CancellationException` → rethrow. Catch other exceptions → phase ERROR with `carErrorNote(e)` (fixed text:
    `"Sign in again on your phone"` / `"Request failed (HTTP nnn)"` / `"Request failed"` / `"Can't switch agents on this server"`),
    never the exception's message.
- `runAgentTurn(utterance)`:
  - `userText = utterance`; phase THINKING; replyText/actionText/note cleared.
  - `val rawReply = client.runTurn(Prompts.build(utterance))` (default lambdas — ignore deltas/status).
  - `val parsed = DeviceActionParser.parse(rawReply)`.
  - Execute actions off the main thread: `withContext(Dispatchers.IO) { parsed.actions.map { deviceActions.execute(it, utterance) } }`;
    `actionText = results.joinToString(" · ")` (empty when no actions).
  - `replyText = parsed.text`.
  - If `parsed.text.isNotBlank()`: phase = SPEAKING; `playTtsSafely(parsed.text)` (always speak in the car,
    regardless of `settings.speakReplies`). TTS failures do not fail the turn (text still shown) but
    are logged as one `Log.w("HermesVoice", …)` line (see "Car audio routing").
  - phase = IDLE.
- `playTtsSafely(text)`: `val audio = client.speak(text)`; write bytes to
  `context.cacheDir/tts_car_<millis>.<audio.extension>` (delete older `tts_car_*` files first, on Dispatchers.IO);
  play via `MediaPlayer` with `USAGE_MEDIA` / `CONTENT_TYPE_SPEECH` (changed from `USAGE_ASSISTANT`
  in the car-audio fix, see "Car audio routing") and the same suspendCancellableCoroutine pattern
  (completion/error/cancel all clean up the player and delete the file). Keep an `activePlayer`
  guarded by a lock so `stopPlayback()` can stop it. Copy the pattern from `VoiceViewModel`
  rather than changing VoiceViewModel.
- `newConversation()`: `cancelActive()`; `settings.clearSession()`; clear userText/replyText/actionText;
  phase IDLE; note `"New conversation"`.
- `cancelActive()`: cancel active job (which also ends its recording) and preparation; `stopPlayback()`; phase IDLE;
  clear `note`; notify (do not clear userText/replyText — the driver can still read the last exchange).
- `close()`: `cancelActive()`; `scope.cancel()`.
- Internal helper `cancelActiveJobAndPlayback()` used by onTalk barge-in: cancels the job and stops playback.
- No Android `Handler`/`postDelayed`; all state updates happen on the main dispatcher via the scope,
  and `notify()` calls `onStateChanged` on main.

### `CarTexts` (pure Kotlin, file `app/src/main/java/com/hermesvoice/car/CarTexts.kt`)
```kotlin
object CarTexts {
    fun fit(text: String, max: Int = 80): String
}
```
- Collapse all runs of whitespace (spaces, tabs, newlines) to single spaces and trim.
- If the result length ≤ max: return as-is.
- Else: take at most `max - 1` chars (using code points / never splitting a surrogate pair),
  trimEnd, append `"…"` (U+2026). The returned string's length (UTF-16) must be ≤ max.
- `max <= 0` → return "".
- Example: `fit("hello\nworld", 80) == "hello world"`.

### `CarScreenTexts` helper (in the screen file)
- A small local helper that adds up to two fitted texts to a `Row.Builder`:
  `fit(text, 78)`; if the fitted text ended with `…` because text was longer, put the remainder
  (`text` after the consumed chars, trimmed) into the second text (`fit(remainder, 78)`).
  Simpler acceptable approach: split the whitespace-collapsed text into two chunks of ≤ 78 chars each
  and add each as a text via `CarTexts.fit` — as long as every `addText` receives ≤ 80 chars
  and no row has more than 2 texts.

## Strings (res/values/strings.xml)
Add: `car_app_label` = "Hermes", `car_title` = "Hermes", `car_talk` = "Talk", `car_stop` = "Stop",
`car_new_chat` = "New chat", status labels (`car_status_ready` "Ready", `car_status_listening`
"Listening…", `car_status_thinking` "Thinking…", `car_status_speaking` "Speaking…",
`car_status_not_connected` "Not connected", `car_status_mic_needed` "Microphone permission needed",
`car_status_error` "Error", `car_row_you` "You", `car_row_hermes` "Hermes", `car_row_done` "Done").
Other hint/note strings may be built in code.

## Mic (important)
Two microphone paths, tried in this order (v0.4.1):

1. **Car microphone** — `CarMicRecorder` uses `CarAudioRecord` (Car App Library car API 5+, needs the
   `androidx.car.app:app-projected` artifact). A host that implements `IAppHost.openMicrophone` pipes the
   car's 16 kHz mono PCM through a `ParcelFileDescriptor`; the recorder reads it, runs the same
   `PcmFrameAssembler` + `VoiceEndpointer`, and records from the car's microphone with **no phone
   microphone and no foreground-service toggle**. When the host returns `null` (or the first read
   returns end-of-stream) the outcome is `CarMicOutcome.Unavailable`. **Retry policy**
   (`CarMicRetry`): a host may refuse only once (e.g. a voice-button launch before the tile is on
   screen), so the car microphone is skipped for the rest of the session only after two consecutive
   `Unavailable`; any `CarMicOutcome.Result` resets the count. Car API < 5 never tries it. A failed
   `CarAudioRecord.create` or `startRecording`, or a read error before the first byte, counts as `Unavailable` too.
2. **Phone microphone fallback** — `VoiceRecorder` (existing 16 kHz VAD recorder). Android 11+ only
   lets a background app record through `AudioRecord` while a microphone-type foreground service is
   already running, and such a service only gets audio if started while the app was in the foreground
   (a car screen tap cannot grant that). So `CarMicService` (foregroundServiceType `microphone`,
   permission `FOREGROUND_SERVICE_MICROPHONE`) is switched on from the phone UI (Settings → **Car
   mic**); without it the tile shows *Car mic off*.

Gearslip upstream returns `null` from `openMicrophone`; `docs/gearslip-openmicrophone.patch` implements
it there (piping `audio/CarMic.kt`'s PCM into a pipe and handing the read end to the app) plus a
debug-harness tone hook (`CarPreviewActivity --ez fakemic true`). The patch is derived from Gearslip's
AGPL-3.0 source, so that file alone is licensed AGPL-3.0-only; see `docs/licenses/AGPL-3.0.txt`.
Tested on a test phone: with the patched
host the tile records from the car-mic pipe with the Car mic toggle **off**; with the unpatched host it
falls back to the *Car mic off* hint. The real car microphone itself still needs a car test.

### Car mic timing & diagnostics
`CarMicRecorder` only (the phone `VoiceRecorder` is unchanged). Pure parts in `car/CarMicDiagnostics.kt`,
tested by `CarMicDiagnosticsTest`.
- **Decoding**: `Pcm16LeDecoder` turns the pipe's bytes into little-endian 16-bit samples and carries
  an odd trailing byte to the next read (before, an odd read dropped a byte and shifted every later
  sample).
- **No-speech clock starts at the first sound**: `VoiceEndpointer` counts delivered audio, not wall
  time, so a car that is slow to answer never ran it early; but leading silence (the car's mic or a
  host fallback starting up) did count. Frames before the first one whose peak reaches
  `CarMicStats.SILENT_PEAK` (100 of 32767) are dropped and not fed to the endpointer; from then on the
  usual 6 s no-speech / 15 s max rules apply, and 900 ms of silence end the recording (1.2 s until
  v0.5.2). The silence around the speech is cut off before the upload (`PcmTrim`, `SPEC.md` §5).
- **Wall-clock watchdog** (`CarMicWatch`, checked every 250 ms): no sound within 8 s of
  `startRecording()` (`NO_SOUND`), bytes stopping for 3 s (`STALLED`), or 30 s overall
  (`OVERALL_CAP`) end the recording via `CarAudioRecord.stopRecording()` — which also tells the host,
  so its pipe closes and a read blocked on a car that sends nothing returns. Before this, a host that
  never sent a byte kept *Listening…* forever, and Stop or a cancelled turn could not unblock it; the
  watchdog now also unblocks the read for those. Outcome: speech already detected → `Recorded`,
  otherwise `NoSpeech` (with `silentStream` when no frame reached the floor).
- **Dead stream vs quiet cabin**: `CarMicStats` tracks the whole recording's peak; `NoSpeech` with a
  peak below 100 is reported as `silentStream` and shows `car_note_car_mic_silent` instead of the
  generic note. Digital silence is what Android hands a recorder that may not hear the microphone
  (a background app without a microphone foreground-service type), and what a car mic path delivering
  nothing looks like.
- **Diagnostics**: one `Log.i("HermesVoice", …)` line per car recording, no audio content, e.g.
  `car mic: NoSpeech, silent stream (no sound within 8000 ms); 8012 ms, bytes=256000, samples=128000,
  firstByte=120 ms, peak=0, maxRms=0, speech=false, endpointer=none` — outcome, reason (`end of stream
  before any byte`, `no bytes within 8000 ms`, `stream stalled…`, `host ended the stream`, `stopped`,
  `read failed: …`, `overall cap…`, `audio focus lost`, `startRecording failed: …`), duration, bytes, samples, time to first byte,
  peak |sample|, max frame RMS, `speechDetected`, last endpointer decision. Read with
  `adb logcat -s HermesVoice AareMic AareCarApp`.

## Implementation notes (deviations from the first draft of this spec)
- `Talk`/`Stop` is a **Pane body action** (`Pane.Builder.addAction`), not in the ActionStrip:
  `PaneTemplate` validates the strip against `ACTIONS_CONSTRAINTS_SIMPLE` (max 1 custom title),
  so the strip holds only `New chat`.
- `Action.Builder.setEnabled` is API 5 (`@RequiresCarApi(5)`), guarded by
  `carContext.carAppApiLevel >= 5`. It is always `true` now that Stop also works while thinking.
- `HermesCarAppService.createHostValidator()` allowlist format (`[digest,package]`) and both
  release digests were verified against the 1.8.0 library source and the real release APKs
  (Gearslip 0.5.4-alpha, myCar 0.8.2-alpha).
- The manifest must declare `<meta-data android:name="androidx.car.app.minCarApiLevel"
  android:value="1" />`: Car App Library 1.8.0 throws "Min API level not declared in manifest"
  from `AppInfo.create` otherwise, and Gearslip rejects the app at `getAppInfo`. Found by
  running the Gearslip CarPreview harness on the test phone.
- `CarVoiceController` uses `applicationContext`, a `CoroutineExceptionHandler`, a bounded
  (400 ms) join of a cancelled job, and `ensureActive()` after the agent turn and in its catch blocks, so a
  cancelled turn holds neither "Listening…" nor a stale state update. Car TTS temp files use the
  `cartts_` prefix so the phone app's `tts_` cleanup cannot delete them. They are deleted after playback and when a
  turn is cancelled between fetch and playback (`PendingSpeechFile`); leftovers of an earlier process go at app start.
- Exchange rows are kept to three (Status, You, Hermes + action result as the Hermes row's
  second line) and the idle hint is hidden once an exchange exists: on an 800x480 car screen a
  fourth row falls below the fold and Gearslip's pane does not scroll (seen in the CarPreview
  harness on the test phone).

## Tests
Add `app/src/test/java/com/hermesvoice/car/CarTextsTest.kt` (JUnit4) covering: short text unchanged,
whitespace collapsing, truncation with ellipsis and max bound, `max <= 0`, surrogate-pair safety
(e.g. a string of emoji), empty input.

## Timers and alarms from the car
Rules and result texts are in `SPEC.md` §8; what matters in the car, where none of the app's activities is on screen:
- With **"Display over other apps"** granted to Hermes Voice (phone: **Settings → Timers in Clock app**), `set_timer` and
  `set_alarm` launch the phone's Clock app with `EXTRA_SKIP_UI`. The handler is resolved first and launched explicitly; if
  there is none, or only Android's chooser (several clock apps, no default), the in-app timer or alarm is used instead.
- Without it Android would silently block the launch, so the timer or alarm is set in-app (`ClockAlarms`) and the result
  ends in ` · allow "Display over other apps" to use Clock`.
- The permission changes nothing for `open_app`, `web_search` and `call`: from the car they post a notification to tap.
- A launch from the car with and without the permission still needs a car test.

## Docs (v0.4.0 brief, done; the README's car section has since been rewritten)
README.md: add a "Car (Gearslip / myCar / Android Auto)" section: what the tile is; Gearslip launcher
→ Apps → Hermes; Talk button records with the phone microphone (hosts don't expose the car mic to
Car App Library apps); requires the same Hermes connection as the phone app; device actions
(timers, reminders, alarms) execute on the phone; how the host allowlist works (Gearslip + myCar
release certs; debug builds accept all hosts); version 0.4.0.

## Build & test (must be green)
```
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```
Report: files added/changed, exact test counts from app/build/test-results/testDebugUnitTest/*.xml,
APK paths, and anything ambiguous or skipped.

## AARE host (v0.4.2)

AARE (prototux/AARE, GPL-3.0) is a complete open-source Android Auto client; we do not modify it.
Its Car App Library host already implements `IAppHost.openMicrophone` (car mic to `CarAudioRecord`
apps) and its `Assistants.query` lists every non-navigation Car App Library app (including this
app) as a choosable "assistant with a car app": *On the car screen, with the car's microphone*.

When the steering-wheel voice button / rail mic button is pressed for such an assistant, AARE
starts the car-app session with `Intent(Intent.ACTION_VOICE_COMMAND).setComponent(service)`
(`CarRuntime.assistant()` → `connect(intent)` → `ICarApp.onAppCreate(..., intent)`), and the
library delivers that intent to `Session.onCreateScreen(intent)`. `HermesCarSession` therefore:
- calls `controller.startListening()` when `intent.action == Intent.ACTION_VOICE_COMMAND` on
  create, and
- overrides `onNewIntent(intent)`: same action while the phase is not LISTENING → `startListening()`
  (AARE sends a new intent for a second press while idle; while listening, AARE's press stops the
  mic instead).

`arrays.xml` lists AARE's release cert: `63ef0de1db2c09bb7fb25ce7ea4adc3538af423b885278b59df2889c7f18286f,net.prototux.aare`
(AARE v1.6.0 APK, sha256 75d5a677…4f281 verified against its published SHA256SUMS).

AARE's in-app **Preview car screen** runs the real car UI on the phone and gives hosted apps the
phone's microphone through the same host mic path — used to verify on a test phone (Android 17):
voice button → tile auto-listens (Car mic foreground service OFF, audio focus held by
com.hermesvoice as USAGE_ASSISTANT), spoken phrase transcribed via Hermes STT, turn answered.

Note: AARE, Gearslip and myCar all declare `android.car.permission.TEMPLATE_RENDERER`, so only one
of them can be installed on a phone at a time (INSTALL_FAILED_DUPLICATE_PERMISSION).

### AARE car microphone in a real car ("Didn't hear anything", real car, AARE 1.6.0 + Shizuku)
Seen on a test phone (GrapheneOS) in a real car: voice button → tile listens → driver speaks →
*Didn't hear anything*. The same flow works in AARE's Preview, but the Preview never uses a car mic:
`CarPreviewActivity` builds `MicRouter({ null }, {})`, so it is always AARE's phone-mic path with AARE
in the foreground. Read from AARE's source (read-only):
- `MicRouter.open()` sends `MicrophoneChannel.openMic()` (MicrophoneRequest open, anc/ec off,
  maxUnacked 2) **before** `voiceSession(true)` (VoiceSessionNotification START). Gearslip's `CarMic`
  sends START first and documents that a 2024 car answered a bare MicrophoneRequest with status -7.
  A non-zero MICROPHONE_RESPONSE makes `MicrophoneChannel` report not-open and drop all DATA, and
  `MicRouter.onCarMicOpened(false)` logs `AareMic: car microphone refused, using the phone's` and
  switches to the **phone's** microphone.
- That phone-mic fallback is an `AudioRecord` in AARE's process, with AARE in the background. AARE's
  `ProjectionService` asks for the microphone foreground-service type, but Android 14+ refuses it
  when projection was started from the background (USB/Bluetooth); AARE then logs `no microphone
  foreground type`. Without it Android hands AARE's recorder digital silence, so the app hears zeros
  — `NoSpeech`. With the type, the phone mic (pocket/mount) may simply be too far away.
- Ruled out for this symptom: AARE's own gate (`CarRuntime.openMicrophone`, "microphone refused, not
  on screen") and a host with no mic both return no pipe → end-of-stream → *Car mic off* hint, not
  *Didn't hear anything*; a slow car start can't end the old endpointer early (it counted delivered
  audio, and `NoSpeech` needs 6 s of delivered audio); `downmixResample` is little-endian and only
  runs for non-16 kHz/mono car configs. The head unit's `micSetup: false` rule matches that
  car only; Gearslip sends the same SETUP to the car without trouble.

The app cannot change AARE's request order. It now says *No sound from the car mic — check the
host's microphone or its car-audio settings, then try again.* when the stream was silent, and logs a
summary line (above). **What to check:**
1. `adb logcat -s AareMic AareCarApp HermesVoice` during one attempt: `car microphone refused, using
   the phone's` = the car refused (likely the order above → report upstream to AARE with the car
   model); no such line + `peak=0` = the car's mic sends silence.
2. AARE log `no microphone foreground type`: the phone-mic fallback is muted — open AARE on the phone
   once before connecting, so its service starts from the foreground.
3. Our line's `firstByte`, `bytes`, `peak`: `bytes=0` → nothing ever reached the pipe; `peak` < 100
   → silent stream; `peak` in the hundreds with `speech=false` → a live but quiet mic (phone far away).
4. AARE's *Car microphone for phone apps* (Shizuku) shares the same car mic and the same refusal.

### Quiet car microphone (adaptive threshold) (v0.4.7)

**Reproduction.** test phone + AARE 1.6.0 + AARE's headless desktop head unit, playing a TTS clip
("Set a timer for five minutes.") as the car's microphone, with Hermes Voice 0.4.6:

| Clip level | Peak | Max frame RMS | 0.4.6 |
|---|---|---|---|
| full | 12720 | 2867 | `Recorded`, `speech=true`, turn ran |
| -18 dB | 1601 | 361 | `NoSpeech`, `speech=false` |
| -24 dB | 803 | 181 | `NoSpeech`, `speech=false` |

The gateway's STT transcribes the same clips correctly at -12, -18, -24 and -30 dB.

**Root cause.** `VoiceEndpointer` needed 300 ms at or above an absolute 800 RMS. A quiet car microphone
never gets there, so intelligible audio was thrown away. Upstream AARE 1.6.0 was **not** modified: the
earlier mic-order hypothesis was wrong for this car.

**Fix**. `CarMicRecorder` gives its `VoiceEndpointer` an `AdaptiveSpeechLevel` (since v0.4.8 the phone's
`VoiceRecorder`, also the car's phone-mic fallback, does the same; its leading silence counts as time):
- **Floor**: over the last 3 s of 100 ms frames, the lowest value of max(two neighbouring frames), so a
  single dropout frame is ignored. The leading near-silent frames that are dropped from the recording
  feed the floor too, but still do not count as endpointer time.
- **Threshold**: `clamp(floor * 3, 50, max)` to start speech. Once speech is detected,
  `clamp(floor * 2, 50, max)` decides what continues it, so a long quiet sentence is not cut short.
  `max` is 800, or `floor * 1.3` when that is higher (since v0.5.1), so steady noise at or above 800 RMS
  stays below the threshold.
- **Variation**: a 300 ms run counts as speech if its level varies by at least 1.7x, as syllables do, or
  1.5x when it is at least 6x the floor (since v0.5.1). This keeps steady noise that sets in after a
  digitally silent microphone start from counting as speech while the floor is still catching up; until
  v0.5.0 any run at or above 800 RMS was exempt. The run's first frame may be partly filled and is ignored.
- **Short commands** (since v0.5.1): noise that sets in stays, so a run that ends after 300-600 ms is
  judged again when it ends, first frame included: speech if it varies as above or was all at or above
  800 RMS. That catches a quiet "Yes" with frame levels like 120, 260, 240.

This change left all timings as they were. The `car mic: …` log line ends with `floor=<rms>, threshold=<rms>` (the start
threshold at the end of the recording), left out when fewer than two frames arrived.

## UI polish & live captions (v0.4.3)

- `CarTexts.lines(text, maxChars, maxLines)` (pure, tested) replaces the screen's private text splitter;
  `CarTexts.spokenPrefix(text, positionMs, durationMs)` gives the word-boundary prefix of the reply to
  show at a playback position.
- `CarUiState.spokenText` (set only while SPEAKING): `CarVoiceController` runs a 250 ms main-looper
  caption ticker during TTS playback (started when the MediaPlayer starts, stopped on completion,
  error, release, cancellation, barge-in and screen stop/close; state updates only when the caption
  text changes). The Hermes row shows the **last** lines of `spokenText` while SPEAKING
  (`CarTexts.lastLines`, since v0.5.1; before, captions stopped after two lines), else `replyText`.
- `HermesCarScreen`: API >= 7 uses `Header` (title + `Action.APP_ICON` start action); older hosts use
  the deprecated `setTitle`. "New chat" stays in the deprecated `ActionStrip` even with a Header:
  the library mirrors header end actions into the strip, and AARE 1.6.0 draws header end actions plus
  the strip (its main branch fixed that with `ifEmpty`), so an end header action shows twice there.
  Pane action: mic icon + "Talk", stop-square icon + "Stop" with `CarColor.RED` background while
  listening or thinking (pane body actions allow a background colour). No leading row images (height on 800x480).
- Verified in AARE 1.6.0 preview on a test phone: header + app icon + one New chat + red Stop.
  Not verified: Google's Android Auto host may limit a task to about five template steps, which changing
  row titles/counts would use up in one or two turns.
  Caption timing on a real host (250 ms refresh) and 800x480 height across hosts still need a car test.

## Car audio routing (car TTS fix)

Symptom (real car via a Car App Library host on GrapheneOS): the whole flow worked on screen,
but the spoken reply was silent.

**Why.** A Car App Library app cannot hand audio to the host — the library (1.8.0) has only an
input path (`CarAudioRecord`), no output API. The app just plays on the phone, and the host copies
the phone's audio to the car:
- **AARE** (1.6.0) without root/Shizuku/Magisk can only use *Screen-capture permission*
  (`PlaybackCaptureSource`, `audio/PcmSources.kt`), whose `AudioPlaybackCaptureConfiguration` matches
  `CaptureMethods.MEDIA_USAGES` = MEDIA, GAME, UNKNOWN only. `USAGE_ASSISTANT` is in `GUIDANCE_USAGES`,
  and `CaptureOrder.plan()` skips the guidance channel for every non-audio-policy method. AARE's
  `PhoneMute` also sets the phone's music volume to 0 while the car plays (assistant audio normally
  follows that volume on phones), so the old reply was very likely silent on the phone as well.
- **Gearslip** captures with `MediaProjection` playback capture matching MEDIA, GAME, UNKNOWN
  (`audio/AudioCaptureService.kt`); its Shizuku audio policy takes only navigation guidance.

So the reply now plays as **`USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`**: every host captures it
(unprivileged: the one mixed stream; with an audio policy: the car's media channel), and AARE's
`PhoneMute` keeps the phone's own copy muted. We don't call `setAllowedCapturePolicy`: with targetSdk 35
and no `android:allowAudioPlaybackCapture="false"` in the manifest the default is already
`ALLOW_CAPTURE_BY_ALL` (AARE's `PhoneMute.blocksCapture` checks for exactly that).

While the reply plays, `CarVoiceController` holds `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` (same
attributes), so the music the host is copying ducks. Focus is requested when the player starts and
given back on completion, error, prepare failure, cancellation/barge-in and `stopPlayback()`. Losing it to
another app (e.g. a call; not a request to duck) ends the playback, the text stays.
`CarMicRecorder` holds transient-exclusive recording focus; losing that ends the recording as `Cancelled`. A host that
itself takes audio focus when it opens the microphone would therefore cancel every recording: not seen, but to be
checked in a car. The focus is always given back in its
`finally`, before transcription or the phone-microphone fallback, which holds its own (since v0.5.0
`VoiceRecorder` requests the same focus itself), so the two never overlap. Both recorders take the
session's `StopToken`, created before "Listening…" is shown. The phone app (`VoiceViewModel`) keeps `USAGE_ASSISTANT`: AARE opens
an assistant that has a car app (Hermes does) as that car app (`CarRuntime` →
`ACTION_VOICE_COMMAND`), never as the phone assistant session, so the phone path does not play in the car.

Silent failures are now logged (tag `HermesVoice`, no reply text or tokens): TTS fetch failure
(exception type, plus the HTTP status if there is one; never the message, which can hold the
server's address), MediaPlayer error (`what`, `extra`), prepare failure,
focus not granted, plus one line each when playback starts (duration) and ends.

**What to check in the car (AARE):** AARE → Car audio is set up (a method is available: the
screen-capture consent was given, or Shizuku/root); the car's media source is AARE's audio while
driving; the reply follows the car's **media** volume, not the navigation volume. With Gearslip:
its audio capture (screen-capture consent) is running. `adb logcat -s HermesVoice` shows why a
reply was silent if it still is.
