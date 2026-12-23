# Hermes Voice — implementation spec (v1)

> **Note:** The authentication layer and Settings connection flow have been superseded by browser OAuth (PKCE + loopback callback + bearer tokens) — see [`docs/SPEC-oauth.md`](SPEC-oauth.md).

Build an Android app (Kotlin + Jetpack Compose) that turns the user's **Hermes Agent** gateway into the phone's
**default voice assistant** on **GrapheneOS** (AOSP, no Google Play Services, no Google STT/TTS).

The app is a thin voice client. Everything smart happens on the Hermes gateway:
- STT (speech → text) is a Hermes HTTP endpoint.
- The agent turn (LLM + tools + memory) is the Hermes gateway WebSocket JSON-RPC protocol.
- TTS (text → audio) is a Hermes HTTP endpoint.
- **Phone actions** (timers, alarms, reminders, opening apps, …) are emitted by Hermes as a fenced JSON block that
  the app parses and executes natively on the phone.

The wire protocol below was verified live against a real Hermes gateway (`Hermes Agent v1.0.8`) — implement it
**exactly** as written. Do not invent endpoints or parameters.

---

## 0. Ground rules

- Project root: `hermes-voice` (already scaffolded: Gradle wrapper 8.11.1, AGP 8.7.3, Kotlin 2.0.21,
  Compose BOM 2024.12.01, okhttp 4.12.0, minSdk 28, compileSdk/targetSdk 35, package `com.hermesvoice`).
- **Do not add dependencies** beyond what is in `app/build.gradle.kts`. Do not upgrade versions. If you believe
  something is truly required, stop and report it instead of editing the build files.
- Do not modify `gradlew`, `gradle/wrapper/*`, `settings.gradle.kts`, root `build.gradle.kts`,
  `gradle/libs.versions.toml` or `local.properties`. (You may edit `app/build.gradle.kts` only to add nothing
  new; it is already complete.)
- Do not run git commit/push, do not start emulators, do not start/stop the Hermes server, do not touch files
  outside `hermes-voice`.
- Build + test command (must be green before you report):
  ```bash
  export JAVA_HOME=/path/to/jdk-17
  export PATH="$JAVA_HOME/bin:$PATH"
  cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
  ```
  (Unit test XML results land in `app/build/test-results/testDebugUnitTest/`.)
- No secrets in the repo. No telemetry/analytics, no Google Play Services, no Firebase, no GMS dependencies.
  The app must work with `usesCleartextTraffic="true"` for LAN URLs **and** `https://` (Tailscale Serve).
- Keep the code small and direct: no DI framework, no Room, no DataStore, no Navigation library. ViewModel +
  SharedPreferences + OkHttp + `org.json` (built into Android) only.
- Write code comments only where the reason is non-obvious (protocol quirks, workarounds).

---

## 1. What the user experiences

1. User long-presses home / uses the assistant gesture → Android launches our `ACTION_ASSIST` activity.
2. A bottom-sheet-style card appears over a dimmed transparent background:
   - header: **Hermes Voice** + status label, buttons: new conversation (refresh), settings (gear), close (X)
   - transcript: the last user utterance (muted, italic) and the assistant reply (larger text)
   - a small mic level bar while listening
   - chips listing executed phone actions, e.g. `Timer set · Pasta · 5:00`
   - bottom row: round mic button (tap to start/stop listening) + a single-line text field with send button
     ("Type instead…") so it also works without a mic / on an emulator.
3. If configured + mic permission granted + "listen automatically" is on, recording starts immediately when the
   activity opens from `ACTION_ASSIST`.
4. States: `Idle` → `Listening` → `Transcribing` → `Thinking` → `Speaking` → `Idle` (or `Error`).
   - Listening auto-stops when the user stops speaking (VAD, see §5). Tapping the mic while listening stops early
     and processes what was captured. A recording that contains no speech within 6 s shows "Didn't hear anything".
   - Transcribing: upload WAV to Hermes STT; empty transcript → status "Didn't catch that — try again", back to Idle.
   - Thinking: send to Hermes; show partial text as `message.delta` arrives (optional but nice); on completion
     parse + execute phone actions, then speak the cleaned text if "Speak replies" is on.
   - Speaking: play the returned audio. When playback finishes → back to `Idle` showing the reply.
   - If the activity was opened by `ACTION_ASSIST` (not the launcher), auto-finish **6 s after** returning to
     `Idle` after a successful exchange that completed since that launch (cancel the timer on any touch/typing/button). When launched from the
     launcher, stay open.
5. Not configured yet → show a short message and an "Open settings" button (SettingsActivity).
6. Errors (server unreachable, bad login, STT/TTS failure, timeout) are shown inline in the card, never crash.
   A `Retry` / mic tap is always possible.

**Settings screen** (`SettingsActivity`, reachable from the card's gear and the launcher icon long-press is not
needed — the main activity opens the card when launched normally):
- Server URL (placeholder: `https://your-machine.tailnet.ts.net` or `http://192.168.1.50:30629`)
- Username, Password (masked)
- Switches: **Speak replies** (default ON), **Listen automatically** (default ON)
- Buttons: **Save & test** → logs in, fetches `/api/auth/ws-ticket`, fetches `/api/audio/voice-config`; shows
  "Connected ✓" or the error text. **New conversation** → clears the saved Hermes session id.
- Save persists to SharedPreferences and returns to the previous screen.

---

## 2. Settings storage (SharedPreferences, file name `hermes_voice`, private)

| key | type | default |
|---|---|---|
| `base_url` | string | `""` (trimmed, trailing `/` stripped; must start `http://` or `https://`) |
| `username` | string | `""` |
| `password` | string | `""` |
| `speak_replies` | boolean | `true` |
| `auto_listen` | boolean | `true` |
| `cookies` | string | `""` — persisted `Cookie` request header value |
| `session_id` | string | `""` — Hermes session used for the voice conversation |
| `reminders` | string | `"[]"` — JSON array of pending reminders |
| `clock_alarms` | string | `"[]"` — JSON array of pending timers and alarms (§9a) |

A URL helper should accept `http://host:port` / `https://host` and derive the WebSocket base by replacing
`http`→`ws`, `https`→`wss`. Reject an empty/invalid URL with a clear message. Do not append a port.

---

## 3. Hermes HTTP endpoints (verified)

All requests/responses are JSON (`Content-Type: application/json`). Attach the persisted cookie header
(`Cookie: …`) to every authenticated call. If an authenticated call returns **401**, re-run login once and retry.

### 3.1 Login
`POST {base}/auth/password-login`
Body: `{"provider":"basic","username":"<user>","password":"<pass>","next":""}`
→ `200 {"ok":true,"next":"/"}`
→ sets cookies via one or more `Set-Cookie` headers (names look like `hermes_session_at_<hex>`,
`hermes_session_rt_<hex>`, `hermes_session_provider_<hex>`, `hermes_webapp_signin_<hex>`, and may be
`__Host-…`/`__Secure-…` over https). Capture the **raw `name=value`** of every `Set-Cookie` (everything before
the first `;`; keep values exactly as sent, including quotes), join with `"; "` and persist as `cookies`.
Failure: 401 `{"detail":"Invalid credentials"}`, 429 rate-limited, 404 unknown provider → surface status text.

### 3.2 WebSocket ticket
`POST {base}/api/auth/ws-ticket` with body `{}`
→ `200 {"ticket":"<single-use 30s ticket>"}`.

### 3.3 Transcribe (STT)
`POST {base}/api/audio/transcribe`
Body: `{"data_url":"data:audio/wav;base64,<base64 of the WAV>","mime_type":"audio/wav"}`
→ `200 {"ok":true,"transcript":"<text>","provider":"local"}`
- `transcript` may be `""` (silence) — treat as "didn't catch that", not an error.
- Errors: 400 with `{"detail":"…"}` → show `detail`.

### 3.4 Speak (TTS)
`POST {base}/api/audio/speak` with body `{"text":"<text to say>"}`
→ `200 {"ok":true,"data_url":"data:audio/mpeg;base64,<audio>"}` (mime may be `audio/mpeg`, `audio/wav`,
`audio/ogg`; parse the prefix generically: `data:<mime>;base64,<data>`).
Decode the base64 to a temp file (e.g. `cacheDir/tts.<ext>` where ext = mp3/wav/ogg from the mime) and play it
with `android.media.MediaPlayer`. Delete old temp files. On any failure fall back to showing the text silently.
Timeouts: connect 10 s, read 60 s. Transcribe timeout 60 s; login 15 s.

### 3.5 Connectivity check
`GET {base}/api/audio/voice-config` with cookie → `200 {"ok":true,"stt":{...},"tts":{…,"available":true}}`.
Use this (after login) for "Save & test".

---

## 4. Hermes WebSocket agent protocol (verified)

1. `POST /api/auth/ws-ticket` → `ticket`.
2. Open WebSocket to `{wsBase}/api/ws?ticket={urlencoded ticket}` (OkHttp `newWebSocket`). Let `N` be a
   monotonically increasing JSON-RPC id starting at 1.
3. Server sends `{"method":"event","params":{"type":"gateway.ready","payload":{…}}}` right after accept.
   Wait for it (timeout 15 s) before doing anything else.
4. Send `{"jsonrpc":"2.0","id":N,"method":"client.capabilities","params":{"server_requests":true}}`.
5. **Session**: if a saved `session_id` exists, send `session.resume` with `{"session_id":"<id>"}` and wait for
   its response (id match, timeout 15 s). Success if the result contains a `session_id`; when it differs from
   the saved one (the gateway redirected to the session that continues it), save and use the new id. Only a
   not-found error (`error.data.reason` or message `not_found`; older gateway: code `4007` / `session not
   found`, but not its `session no longer live; retry resume`) or a result without an id → clear the saved id
   and create a new session. Any other error (`storage_unavailable`, `runtime_draining`, `permission_denied`,
   …), a timeout or a lost connection fails the turn and keeps the saved id (since v0.5.1; network failures
   since v0.4.9), so a gateway restart does not lose the conversation. Creating a session:
   ```json
   {"jsonrpc":"2.0","id":N,"method":"session.create","params":{
      "source":"tui","request_id":"<uuid4 hex>","client":{"name":"hermes-voice","version":"0.1.0"}}}
   ```
   → result `{"session_id":"local-<hex>", "messages":[…], …}`. Persist `session_id`.
6. **Send the turn**:
   ```json
   {"jsonrpc":"2.0","id":N,"method":"prompt.submit","params":{
      "session_id":"<id>","text":"<full prompt, see §6>","submission_id":"<uuid4 hex>"}}
   ```
   `submission_id` is **required** by the gateway (omitting it → `-32601`/`4001 invalid_params`). `text` and
   `submission_id` are the only params to send (do **not** send `surface`).
   → result `{"admission_id":"…","status":"queued"|"started"|…,"execution_generation":<int|null>, …}`
   (the generation is null while the prompt is queued).
7. **Read events** (frames with `"method":"event"`; `params.type` + `params.payload`):
   - The session's viewers receive **every** turn's events, stamped with `params.admission_id` and
     `params.execution_generation` (`message.complete` repeats the id in its payload). Only events of our own
     `admission_id` count; those naming another one are ignored, those without one are accepted. Turn events
     arriving between `prompt.submit` and its response are held and then filtered; earlier ones are dropped.
   - `message.delta` → `payload.text` appended to the streaming reply (show it live, at most every 50 ms: `StreamedText`).
   - `message.complete` → done. It also reports failures: anything but `outcome` absent/`completed`, `status`
     absent/`complete` and no `error` is an error, never a reply (`outcome`: `failed`, `cancelled`, `unknown`…;
     `status`: `error`, `interrupted`). Message: `error`, `error_surface.message`, then `text` (not for a
     stopped turn, where it is the partial answer) or `warning`. Otherwise final text = `payload.text` (fall
     back to accumulated deltas).
   - `run.failed` / `run.cancelled` (not sent by the current gateway) → done with error (payload `error` if
     present; else the accumulated text).
   - Any field may be JSON `null`, which counts as absent (`message.delta` uses `text: null` as a segment break).
   - `session.info`, `session.usage`, `thinking.delta`, `agent.step`, `message.start`, `tool.start`,
     `tool.complete`, `cron.changed`, `sessions.changed`, `platforms.changed`, `model_catalog.changed`,
     `gateway.ready` → ignore (or show "Working…" on tool events).
   - Frames with an `"id"` and `"result"`/`"error"` are responses to our requests: match by id.
   - **Server→client requests**: frames with `"method"` (not `"event"`) **and** an `"id"` and no
     `result`/`error` (e.g. `approval`, `clarify`, `sudo`, `device.exec`). Always answer immediately with a
     JSON-RPC error so the agent fails fast instead of waiting (exactly these three fields, no `method` field):
     `{"jsonrpc":"2.0","id":<their id>,"error":{"code":-32601,"message":"not supported by hermes-voice"}}`.
   - Turn timeout: 120 s from `prompt.submit` → fail with "Hermes took too long to answer".
   - **Stopping**: closing the socket does not stop a turn. When the user cancels or the turn times out, first
     send `session.interrupt` `{"session_id","execution_generation"}` (the generation from our events or the
     submit response), or, when our prompt is still queued and has no generation,
     `prompt.cancel` `{"session_id","admission_id"}`. Wait at most 2 s for the submit response if it is still
     outstanding and 2 s for the answer.
8. Close the socket when done (after a cancel, timeout or failure: drop it with `cancel()`). One WebSocket per turn is fine (connect → resume → submit → wait → close).
   A reply may legitimately be empty text — treat as an error message for the UI.

Transport details: use `okhttp3.OkHttpClient` with `pingInterval(20s)`, `readTimeout` long enough (0 default for
WS is fine; set connect/read timeouts for HTTP calls only). Run all blocking work on `Dispatchers.IO`.
HTTP calls are enqueued and cancelled with their coroutine; only a token refresh runs to completion, because its
response carries the rotated refresh token. All clients derive from one process-wide root (`HermesHttp`). Generic `catch` blocks check for cancellation before they touch UI state.
Use a `Channel`/`LinkedBlockingQueue` or `CompletableDeferred` map keyed by request id inside the
`WebSocketListener` (`onMessage`, `onFailure`, `onClosed`); convert failures into exceptions the ViewModel shows.
Note the gateway is fine with one JSON message per WebSocket text frame.

---

## 5. Audio capture & VAD

- `AudioRecord` with `MediaRecorder.AudioSource.VOICE_RECOGNITION`, 16 000 Hz, `CHANNEL_IN_MONO`,
  `ENCODING_PCM_16BIT`; read `ShortArray` chunks of ~100 ms (1600 samples).
- Implement a **pure** `VoiceEndpointer` class (no Android types) so it is unit-testable:
  - inputs: `onFrame(frame: ShortArray): Decision` returning `CONTINUE`, `DONE` (speech followed by enough
    silence), or `NO_SPEECH_TIMEOUT`; plus `elapsedMs`.
  - constants: frame length 100 ms, default speech threshold RMS ≈ 800 (configurable constructor params),
    silence to stop ≈ 1200 ms after speech was heard, min speech duration ≈ 300 ms, no-speech timeout 6000 ms,
    max recording 15000 ms.
  - silence before speech doesn't count; once speech was seen, continuous silence ≥ silenceToStop ends recording;
    reaching max duration always ends (`DONE` if speech was seen, else `NO_SPEECH_TIMEOUT`).
  - RMS = sqrt(mean(sample²)) over the frame.
  - adaptive level (v0.4.8, same as the car path): `VoiceRecorder` passes an `AdaptiveSpeechLevel`, so the
    threshold follows the noise floor of the last 3 s (`floor * 3` to start speech, `floor * 2` to continue it,
    both clamped to 50..max(800, `floor * 1.3`)) and a 300 ms run must also vary by at least 1.7x (1.5x when far
    above the floor), so steady noise of any level is not speech; short commands are judged when they end. The fixed 800 applies without an `AdaptiveSpeechLevel` and while the floor is still unknown.
    Details in `SPEC-car.md` → *Quiet car microphone*.
- `WavEncoder.encode(pcm: ShortArray, sampleRate: Int = 16000): ByteArray` → 44-byte RIFF/WAVE header
  (PCM, mono, 16-bit, little-endian) + little-endian samples. Pure Kotlin, unit-testable.
- Permission: `RECORD_AUDIO` requested with `rememberLauncherForActivityResult(RequestPermission())` when the
  card opens and listening is needed. Denied → status "Microphone permission needed" + button to open app
  settings (`Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)`), text input still works.
- `POST_NOTIFICATIONS` (API 33+) requested once on first launch of the card/settings; needed for timers, alarms, reminders and tap-to-run actions.

---

## 6. Prompt sent to Hermes

Build `text` as `Prompts.build(userText)`:

```
[Hermes Voice phone context: the user is speaking through their Android phone app; your reply will be read aloud, so keep it short (1-2 sentences, plain text, no markdown lists).
If the user asks for a phone action, ALSO include one fenced block exactly like:
```hermes-device
{"actions":[{"type":"set_timer","seconds":300,"label":"Pasta"}]}
```
Available actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders. Omit the block when no phone action is needed.]

User said: "<userText>"
```

(Keep this wording — it is tested against the live agent and works. Put it in `Prompts.kt` as a function taking
the user text.)

---

## 7. Reply parsing (`DeviceActionParser.kt`, pure Kotlin)

- Input: the assistant's final text.
- Find every fenced block introduced by a line starting with ```` ```hermes-device ```` (allow trailing
  whitespace) and ending at the next ```` ``` ````. Be tolerant of CRLF and leading/trailing whitespace.
  If the opening fence has no closing fence, treat the rest of the text as the block body.
- Inside each block: parse JSON with `org.json`. Accept either `{"actions":[…]}`, a bare array `[…]`, or a
  single action object `{"type":…}`. Each action must be a JSON object with a non-empty string `type`.
  Malformed JSON or missing type → ignore that block (never crash).
- `cleanText` = input with all `hermes-device` blocks removed, then collapse 3+ newlines to 2 and trim.
  If `cleanText` ends up empty, use a short fallback like "Done." when actions exist.
- Output: `ParsedReply(text: String, actions: List<DeviceAction>)` where `DeviceAction(type: String,
  args: org.json.JSONObject)`.

---

## 8. Executing phone actions (`DeviceActions.kt`)

`class DeviceActions(context)` with `fun execute(action, userText): ActionResult`: a short result label (also used
for the UI chips) and `done`, false when the action failed or still needs the user; the car screen puts ✓ only on
done ones. Unknown/invalid → `"Unsupported: <type>"`; never throw out. Use application
context; every `startActivity` needs `Intent.FLAG_ACTIVITY_NEW_TASK`; check `resolveActivity` / try-catch
`ActivityNotFoundException` → `"No app found for <type>"`.

| type | args | behavior |
|---|---|---|
| `set_timer` | `seconds` (number, 1..86400), `label` (optional string) | In-app timer via `ClockAlarms` (§9a). Result, only once it is scheduled: `Timer set · <label or "Timer"> · <m:ss>`. |
| `set_alarm` | `hour` 0..23, `minute` 0..59, `label` optional | In-app alarm via `ClockAlarms` (§9a) at the next occurrence. Result, only once it is scheduled: `Alarm set · <label> · HH:mm` (no label: `Alarm set · HH:mm`). |
| `set_reminder` | `text` (string), one of `in_seconds`, `in_minutes`, `when_iso` (ISO-8601 local or with offset) | Compute trigger time > now (invalid/past → result "Reminder time is in the past"). Store + schedule via `Reminders` (§9). Result: `Reminder set · <text> · <local time>`. |
| `cancel_reminders` | none | Only if the user's own words ask to cancel reminders (a cancel word followed by "reminder(s)" in the same clause, not inside "remind me to …"). Cancel all pending in-app reminders. Result: `Cleared <n> reminders`. |
| `open_app` | `name` (string) | Find a launchable activity (MAIN/LAUNCHER) whose label equals (case-insensitive) then contains the name; launch it. Result: `Opened <label>` / `Couldn't find an app called <name>`. |
| `web_search` | `query` (string) | `Intent(Intent.ACTION_WEB_SEARCH)` + `SearchManager.QUERY`; if it doesn't resolve, `Intent.ACTION_VIEW` `https://duckduckgo.com/?q=<encoded>`. Result: `Searching · <query>`. |
| `call` | `target` (string) | If it looks like a phone number (digits, +, spaces, -, ()) → `Intent.ACTION_DIAL` `tel:`. Else if `READ_CONTACTS` granted, look up a contact whose display name equals, else contains `target` (`ContactsContract.CommonDataKinds.Phone`, filtered in the query) and dial the first number; if permission missing → `"Allow Contacts access to call <target>"`; not found → `"No contact named <target>"`. Result: `Calling <target>`. |
| `flashlight` | `on` (boolean) | `CameraManager.setTorchMode(cameraId, on)` on the first camera with `FLASH_INFO_AVAILABLE`. Result `Flashlight on` / `Flashlight off` / `No flashlight`. |

Numbers in JSON may arrive as `Int`, `Double` or String — coerce safely.

**Background behaviour (since v0.5.2).** Android drops `startActivity` from a background app without an error (e.g.
while only the car screen is in use), so a launch must not be reported as done there. `open_app`, `web_search` and
`call` go through `ActivityLaunch`:
- One of our activities is started (`AppVisibility`, lifecycle callbacks registered in `HermesVoiceApp`): launch and
  return the result above. Process importance is no substitute: `CarMicService` and a bound car host raise it too.
- Otherwise nothing is launched. A notification (channel `phone_actions`) "Tap to open <label>" / "Tap to search for
  <query>" / "Tap to call <target>" carries the intent as its `PendingIntent.getActivity`, and the result is
  `Open the phone and tap the notification to <open <label>|search for <query>|call <target>>`.
- With notifications off: `Open Hermes Voice on the phone to <…> · notifications off`.

---

## 9. In-app reminders (`Reminders.kt`, `ReminderReceiver`, `BootReceiver`)

- Persist pending reminders in prefs key `reminders` as a JSON array of `{id, text, triggerAt}`.
- `Reminders.schedule(context, id, text, triggerAt)` → store the entry and schedule
  `AlarmManager.setExactAndAllowWhileIdle(RTC_WAKEUP, triggerAt, pendingIntent)` (if
  `alarmManager.canScheduleExactAlarms()` is false on API 31+, fall back to `setAndAllowWhileIdle`).
  `PendingIntent.getBroadcast(context, requestCode, Intent(context, ReminderReceiver::class.java).putExtra("id", id),
  FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE)`.
- Every change to the list is a read-modify-write under one process-wide lock (`ReminderStore`).
- `ReminderReceiver.onReceive`: remove the reminder from the store first, whether or not it can be shown (a fired
  reminder left there would be re-armed forever), then, if notifications are allowed, post one:
  channel `reminders` (IMPORTANCE_HIGH, sound default), `NotificationCompat.Builder` from `androidx.core.app`
  (available via core-ktx), small icon `R.drawable.ic_stat_voice` (create a simple white vector),
  title `Reminder`, text = reminder text, `setAutoCancel(true)`, content intent → `MainActivity`. Guard with
  POST_NOTIFICATIONS permission check (`NotificationManagerCompat.areNotificationsEnabled()`).
- `BootReceiver` (`ACTION_BOOT_COMPLETED`, permission `RECEIVE_BOOT_COMPLETED`): reschedule all
  reminders from the store (ones that came due meanwhile fire about a second later).
- Also reschedule on app start, once per process (idempotent; same PendingIntent requestCode = `id.hashCode()`).
  Both run on a background thread and rewrite the store only when invalid entries had to be pruned.
- `id`: short random string (e.g. 6 hex chars) or incrementing integer string.

---

## 9a. In-app timers and alarms (`ClockAlarms.kt`, `ClockStore.kt`, since v0.5.2)

Built like reminders, because the system clock app is only reachable through an activity launch (see §8):
- Prefs key `clock_alarms`: JSON array of `{id, kind: TIMER|ALARM, label, triggerAt}`, at most 50, changed only under
  the lock of `ClockStore`. An entry that could not be armed is removed again and reported as
  `Couldn't set the timer` / `Couldn't set the alarm`.
- Timer: `now + seconds * 1000`, armed like a reminder (`setExactOrInexact`). While it runs, a silent ongoing
  notification counts down (chronometer) with a **Cancel** action.
- Alarm: the next time the wall clock shows `hour:minute` (today if still ahead, else tomorrow; no repeats), armed with
  `AlarmManager.setAlarmClock`, or like a reminder if that throws.
- `ClockReceiver` (not exported) gets `CLOCK_FIRE` and `CLOCK_STOP`, with the id as the intent's data. Fire: remove the
  entry, then post a high-importance notification on channel `clock_ringing` (default alarm sound with alarm usage,
  repeated until dismissed, removed after 10 min) with a **Stop** (timer) or **Dismiss** (alarm) action. Stop: remove
  the entry, cancel its AlarmManager alarm and both notifications. Labels stay off the lock screen.
- With notifications (or that channel) off, the result ends in ` · notifications off`: it cannot ring.
- `Rearming` re-arms timers, alarms and reminders after boot and once per process at app start, off the main thread.
  Overdue entries fire about a second later; ones overdue by more than 24 h are dropped.

---

## 10. Manifest / resources

`app/src/main/AndroidManifest.xml`:
- permissions: `INTERNET`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `READ_CONTACTS`, `SCHEDULE_EXACT_ALARM`,
  `USE_EXACT_ALARM`, `RECEIVE_BOOT_COMPLETED`, `VIBRATE`.
- `<uses-feature android:name="android.hardware.camera.flash" android:required="false" />`
- `<queries>`: MAIN+LAUNCHER intent (to list launchable apps), `tel:` VIEW, `https:` VIEW.
- `<application android:label="Hermes Voice" android:icon="@mipmap/ic_launcher" android:roundIcon="@mipmap/ic_launcher" android:theme="@style/Theme.HermesVoice" android:usesCleartextTraffic="true" android:allowBackup="false">`
  — `usesCleartextTraffic` is needed for `http://192.168.x.x:30629` LAN URLs; https works unchanged.
- `MainActivity`: `exported="true"`, `excludeFromRecents="true"`, `launchMode="singleTop"`,
  `windowSoftInputMode="adjustResize"`, two intent-filters:
  1. `android.intent.action.MAIN` + `android.intent.category.LAUNCHER`
  2. `android.intent.action.ASSIST` + `android.intent.category.DEFAULT`
- `SettingsActivity`: `exported="false"`.
- `<application android:name=".HermesVoiceApp">` (registers `AppVisibility`).
- `ReminderReceiver`, `ClockReceiver`: `exported="false"`; `BootReceiver`: `exported="true"` with `android.intent.action.BOOT_COMPLETED`.

Resources:
- `res/values/strings.xml` (`app_name` = `Hermes Voice` + any UI strings), `res/values/themes.xml`:
  `Theme.HermesVoice` parent `android:Theme.DeviceDefault.NoActionBar` with
  `android:windowIsTranslucent=true`, `android:windowBackground=@android:color/transparent`, `android:windowNoTitle=true`,
  `android:windowIsFloating=false`, `android:colorAccent` optional.
- Adaptive icon: `res/mipmap-anydpi-v26/ic_launcher.xml` (+ `ic_launcher_round.xml`) referencing
  `@color/ic_launcher_background` and `@drawable/ic_launcher_foreground`; foreground vector 108×108dp with a
  simple white microphone + sound-wave glyph inside the 66dp safe zone. `res/values/colors.xml`.
- `res/drawable/ic_stat_voice.xml`: 24dp white simple mic glyph for notifications (vector).
- The Compose UI uses `MaterialTheme(colorScheme = darkColorScheme(...))` — a dark card look (works on any
  wallpaper); no dynamic color (needs API 31 + is not on AOSP reliably).

---

## 11. Code layout (suggested, keep it flat under `com.hermesvoice`)

```
MainActivity.kt        Assist overlay activity: Compose UI + permissions + orchestration via VoiceViewModel
VoiceViewModel.kt      State machine (UiState), calls HermesClient / VoiceRecorder / DeviceActions
SettingsActivity.kt    Settings form (also Compose) + "Save & test"
AuthSession.kt         access tokens: process-wide single-flight refresh, guarded against sign-out/new sign-in
HermesHttp.kt          the shared OkHttp clients
HermesClient.kt        login, wsTicket, transcribe(WAV), speak(text), runTurn(text, sessionId, onDelta)
GatewayTurnRunner.kt   one turn over the gateway WebSocket: resume/create, submit, stop on cancel/timeout
StreamedText.kt        the streaming reply, shown at a bounded rate (pure, JVM-tested)
GatewayTurn.kt         which events belong to our prompt, and how the turn ended (pure, JVM-tested)
VoiceRecorder.kt       AudioRecord loop using VoiceEndpointer; returns ShortArray or NO_SPEECH
RecordingControl.kt    per-recording stop token, stop-on-cancel, one-recording-at-a-time microphone gate
FocusHold.kt           audio focus of the phone path: one balanced request per recording / reply
VoiceEndpointer.kt     pure VAD state machine
WavEncoder.kt          pure WAV encoding
Prompts.kt             prompt builder (§6)
DeviceActionParser.kt  pure parser (§7)
DeviceActions.kt       native action executor (§8)
ActivityLaunch.kt      launch another app, or offer it as a tap-to-run notification in the background
ClockAlarms.kt         in-app timers and alarms: scheduling, notifications, ClockReceiver (§9a)
ClockStore.kt          the locked timer/alarm list and its time math (pure, JVM-tested)
Reminders.kt           AlarmManager scheduling + ReminderReceiver + BootReceiver + Rearming
ReminderStore.kt       the locked reminder list (pure, JVM-tested)
SettingsStore.kt       SharedPreferences wrapper (§2) + URL helpers
```

Recording and playback (since v0.5.0): the stop token is created before "Listening…" is shown and is never reset, so
an early Stop counts. Cancelling a turn stops `AudioRecord` even while `read()` is blocked, and a new recording waits
up to 1 s for the previous one to release the microphone. Recording holds transient-exclusive audio focus and a spoken
reply transient-may-duck focus; losing focus ends the recording (discarded) or the speech (the text stays), and it is
not requested again. A `FocusHold` released before or while it is acquired never keeps focus. A refused request (e.g. during a call) is logged and does not block recording or speech.

`VoiceViewModel` exposes `StateFlow<UiState>` with: phase, userText, replyText, actionResults (list),
partialReply, error, canRetry, etc.; the mic level is a separate flow read only by the level bar. Keep the activity composable dumb.

Unit tests (`app/src/test/java/com/hermesvoice/`, JUnit 4 only, no Android framework):
- `DeviceActionParserTest` — single block; multiple actions; bare array; no block (text unchanged); malformed
  JSON block ignored + block still stripped; CRLF; unclosed fence; `cleanText` fallback when text only block.
- `WavEncoderTest` — RIFF/WAVE header fields, sizes, sample rate 16000, mono, 16-bit, data length = samples*2.
- `VoiceEndpointerTest` — all-silence → NO_SPEECH_TIMEOUT; speech + 1.2 s silence → DONE; short blip then
  long silence → continues until stop; speech up to max → DONE; silence before speech ignored.
- `PromptsTest` — includes user text (quoted), `hermes-device`, and every action name from §8.
- `SettingsStoreUrlTest` — URL normalization + ws derivation (pure helper function, no Android types).

---

## 12. Report back

When done, report:
1. Files created/changed.
2. The **exact** `./gradlew :app:testDebugUnitTest :app:assembleDebug` result: tests run/failed counts (from the
   XML in `app/build/test-results/testDebugUnitTest/`) and the APK path.
3. Any protocol deviation, ambiguity, or risk you noticed (be explicit — do not silently redesign anything).
4. Anything you could not implement or verify.

Do not commit. The reviewer (parent) will read the diff, run the build/tests again, and test on an emulator.
