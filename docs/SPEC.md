# Hermes Voice — implementation spec (v1)

> **Status (0.5.6):** This started as the v1 build brief and is kept in step with the app. The app has **no
> username/password or cookie login any more**: it signs in with native OAuth in the browser (PKCE + loopback callback +
> bearer tokens), see [`docs/SPEC-oauth.md`](SPEC-oauth.md). The parts below marked *historical* (the login fields of §1,
> three keys of §2, §3.1) describe v0.1 only and must not be implemented. §0 and §12 were instructions for the first build.

Build an Android app (Kotlin + Jetpack Compose) that turns the user's **Hermes Agent** gateway into the phone's
**default voice assistant** on **GrapheneOS** (AOSP, no Google Play Services, no Google STT/TTS).

The app is a thin voice client. Everything smart happens on the Hermes gateway:
- STT (speech → text) is a Hermes HTTP endpoint.
- The agent turn (LLM + tools + memory) is the Hermes gateway WebSocket JSON-RPC protocol.
- TTS (text → audio) is a Hermes WebSocket endpoint for spoken turns on the phone, and an HTTP endpoint otherwise.
- **Phone actions** (timers, alarms, reminders, opening apps, …) are emitted by Hermes as a fenced JSON block that
  the app parses and executes natively on the phone.

The wire protocol below was verified live against a real Hermes gateway (`Hermes Agent v1.0.8`) — implement it
**exactly** as written. Do not invent endpoints or parameters. Later additions (`voice_turn`, `omit_messages`,
`gateway.ping`, `/api/audio/speak-stream`) were checked against the gateway's source code, not as part of that live check.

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
   - Speaking: spoken turns play the reply while it streams in (§3.4), others play one clip afterwards. The phase
     starts with the audio, not before. When everything received has been played but the turn goes on (e.g. a tool
     runs), the phase returns to `Thinking` ("Working…") until more audio comes. When playback finishes → back to
     `Idle` showing the reply; "Speech was interrupted" if it broke off part-way.
   - Tapping the mic while speaking (or thinking) cancels that turn and starts listening.
   - Listening prepares the OAuth token and gateway connection early (failures fall back to connecting at
     submit, §4 step 9), and after a reply arrives speech and device actions overlap.
   - If the activity was opened by `ACTION_ASSIST` (not the launcher), auto-finish **6 s after** returning to
     `Idle` after a successful exchange that completed since that launch (cancel the timer on any touch/typing/button;
     it does not run while the text field has the focus or holds a draft). When launched from the
     launcher, stay open.
5. Not configured yet → show a short message and an "Open settings" button (SettingsActivity).
6. Errors (server unreachable, bad login, STT/TTS failure, timeout) are shown inline in the card, never crash.
   A mic tap is always possible. `Retry` is offered only for failures known to precede `prompt.submit` (or when the
   gateway refused the submit itself); ambiguous mid-turn failures are never auto-resubmitted.

**Settings screen** (`SettingsActivity`, reachable from the card's gear and the launcher icon long-press is not
needed — the main activity opens the card when launched normally):
- Server URL (placeholder: `https://your-machine.tailnet.ts.net` or `http://192.168.1.50:30629`)
- Connection: **Connect** / **Reconnect** (browser sign-in, `SPEC-oauth.md`), **Disconnect**, **Cancel sign-in**, and
  **Test connection**, which fetches `/api/audio/voice-config` and shows "Connected as …" or the error text.
- Switches, saved as soon as they change: **Speak replies** (default ON), **Listen automatically** (default **OFF**,
  see `SPEC-security.md` S2). **Car mic** starts or stops `CarMicService` (`SPEC-car.md`).
- **Timers in Clock app**: the state of "Display over other apps" and a button to its system screen (§8).
- **New conversation** → clears the saved Hermes session id.
- **Save** stores the form and returns to the previous screen. Save, Connect and Test ask "Changing the server signs you
  out. Continue?" when the URL differs from the one signed in to; nothing changes on Cancel.
- *Historical (v0.1):* Username and Password fields and a **Save & test** button.

---

## 2. Settings storage (SharedPreferences, file name `hermes_voice`, private)

| key | type | default |
|---|---|---|
| `base_url` | string | `""` (trimmed, trailing `/` stripped; must start `http://` or `https://`) |
| `access_token`, `refresh_token`, `token_provider`, `account_label` | string | `""` — the OAuth sign-in |
| `token_expires_at` | long | `0` |
| `speak_replies` | boolean | `true` |
| `auto_listen` | boolean | `false` |
| `asked_notifications` | boolean | `false` — the notification permission was requested once |
| `username`, `password`, `cookies` | string | *historical (v0.1)*: only deleted when still present |
| `session_id` | string | `""` — Hermes session used for the voice conversation |
| `reminders` | string | `"[]"` — JSON array of pending reminders |
| `clock_alarms` | string | `"[]"` — JSON array of pending timers and alarms (§9a) |

A URL helper should accept `http://host:port` / `https://host` and derive the WebSocket base by replacing
`http`→`ws`, `https`→`wss`. Reject an empty/invalid URL with a clear message. Do not append a port.
`ServerUrl.requireSecureUrl` also rejects plain `http://` to anything but a private LAN address or `localhost`, user
info (`user@host`), a query, a fragment, and IPv4 addresses with leading zeros.

Two in-memory counters, shared by the whole process, tell a running turn that the user moved on (§4 step 10):
`authGeneration()` grows with every new sign-in, sign-out and server change, `sessionGeneration()` with every cleared or
changed session id (signing out included).

---

## 3. Hermes HTTP endpoints (verified)

All requests/responses are JSON (`Content-Type: application/json`). Every authenticated call carries
`Authorization: Bearer <access token>`. If one returns **401**, the token is refreshed once and the call retried; a
second 401 ends the sign-in. Response bodies over 8 MiB are an error ("Response too large").

### 3.1 Login (historical, v0.1 only — replaced by `SPEC-oauth.md`)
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
→ `200 {"ticket":"<single-use 30s ticket>"}`. Each WebSocket (`/api/ws`, `/api/audio/speak-stream`) gets its own.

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
Decode the base64 to a temp file (`tts_<millis>.<ext>`, in the car `cartts_…`, in `cacheDir`; ext from the mime) and play
it with `android.media.MediaPlayer`. The file is deleted when playback ends, fails or is cancelled, also between fetch and
playback (`PendingSpeechFile`); leftovers of an earlier process go at app start. On any failure fall back to showing the
text silently. Timeouts: connect 10 s; read 60 s for speak and transcribe, 15 s for the other calls.

**Streaming (phone, spoken turns).** `SpeakStream` opens `WS {wsBase}/api/audio/speak-stream?ticket=…` when the turn
starts:
- Client → server: `{"text":…}` deltas, `{"done":true}` after the final text, `{"stop":true}` when interrupted.
  Server → client: `{"type":"start","sample_rate":N,"channels":1}`, binary int16 PCM frames, `{"type":"end"}`, or
  `{"type":"fallback"}` when it could produce no audio.
- The text is the `message.delta` stream filtered by `SpeakableText`, which drops every fenced block (device actions and
  code, fences included) and never lets a part of a fence through. Text that arrives before the socket is open is
  buffered.
- PCM plays through `AudioTrack` (`MODE_STREAM`, `USAGE_ASSISTANT`) on a writer thread, holding may-duck focus. When all
  received audio was played and the stream is still open, focus is given back and taken again with the next audio.
  Losing focus ends the speech.
- After `done`, 15 s without any frame from the server ends the stream (`stallTimeoutMs`); what is queued is still played.
  Before `done`, silence is normal because a tool may be running. Queued audio is capped at 4 MiB; beyond that the
  socket is closed and the queue played out.
- Result: `Played` (the server sent `end`), `Interrupted` (audio was played, but the stream ended without `end`: the
  reply is **not** spoken again, the status says "Speech was interrupted"), `Fallback` (nothing was played: use
  `POST /api/audio/speak`), `Stopped`.

Typed phone turns and the car always use `POST /api/audio/speak` + `MediaPlayer`.

### 3.5 Connectivity check
`GET {base}/api/audio/voice-config` (authenticated) → `200 {"ok":true,"stt":{...},"tts":{…,"available":true}}`.
Used by **Test connection**, and as the small request that warms up DNS/TCP/TLS while listening (§4 step 9).

---

## 4. Hermes WebSocket agent protocol (verified)

1. `POST /api/auth/ws-ticket` → `ticket`.
2. Open WebSocket to `{wsBase}/api/ws?ticket={urlencoded ticket}` (OkHttp `newWebSocket`). Let `N` be a
   monotonically increasing JSON-RPC id starting at 1.
3. Server sends `{"method":"event","params":{"type":"gateway.ready","payload":{…}}}` right after accept.
   Wait for it (timeout 15 s) before doing anything else.
4. Send `{"jsonrpc":"2.0","id":N,"method":"client.capabilities","params":{"server_requests":true}}`.
5. **Session**: if a saved `session_id` exists, send `session.resume` with
   `{"session_id":"<id>","omit_messages":true}` (only the id is used, not the transcript; an older gateway that
   answers `4001 invalid_params` is asked again without `omit_messages`, which then stays off) and wait for
   its response (id match, timeout 15 s). Success if the result contains a `session_id`; when it differs from
   the saved one (the gateway redirected to the session that continues it), save and use the new id. Only a
   not-found error (`error.data.reason` or message `not_found`; older gateway: code `4007` / `session not
   found`, but not its `session no longer live; retry resume`) or a result without an id → clear the saved id
   and create a new session. Any other error (`storage_unavailable`, `runtime_draining`, `permission_denied`,
   …), a timeout or a lost connection fails the turn and keeps the saved id (since v0.5.1; network failures
   since v0.4.9), so a gateway restart does not lose the conversation. If the conversation was cleared while the
   resume was running, the answer is ignored and a new session is created. Creating a session:
   ```json
   {"jsonrpc":"2.0","id":N,"method":"session.create","params":{
      "source":"tui","request_id":"<uuid4 hex>","client":{"name":"hermes-voice","version":"0.1.0"}}}
   ```
   → result `{"session_id":"local-<hex>", "messages":[…], …}`. Persist `session_id`, but only while the session
   generation is still the one the turn started with; this turn uses the new id either way.
6. **Send the turn**:
   ```json
   {"jsonrpc":"2.0","id":N,"method":"prompt.submit","params":{
      "session_id":"<id>","text":"<full prompt, see §6>","submission_id":"<uuid4 hex>"}}
   ```
   `submission_id` is **required** by the gateway (omitting it → `-32601`/`4001 invalid_params`). Spoken
   turns add `"voice_turn":true`; if an older gateway answers `4001 invalid_params`, the prompt is submitted once
   more with a fresh `submission_id` and without `voice_turn`, which then stays off. (Both fallbacks, this and
   `omit_messages`, only stay off when the attempt without the field was not refused with `invalid_params` too.)
   With `voice_turn` the gateway by default adds a note that forbids code blocks, which contradicts the
   `hermes-device` block: set `voice.concise_responses: false` on the gateway. The prompt (§6) also insists on the
   block; its effect with the note left on has not been measured. Besides `session_id`, `text`
   and `submission_id` are otherwise the only params to send (do **not** send `surface`).
   → result `{"admission_id":"…","status":"queued"|"started"|…,"execution_generation":<int|null>, …}`
   (the generation is null while the prompt is queued).
7. **Read events** (frames with `"method":"event"`; `params.type` + `params.payload`):
   - The session's viewers receive **every** turn's events, stamped with `params.admission_id` and
     `params.execution_generation` (`message.complete` repeats the id in its payload). Only events of our own
     `admission_id` count; those naming another one are ignored, those without one are accepted. Turn events
     arriving between `prompt.submit` and its response are held (the latest 256) and then filtered; earlier ones are
     dropped.
   - `message.delta` → `payload.text` appended to the streaming reply (show it live, at most every 50 ms:
     `StreamedText`, which keeps at most 200,000 characters).
   - `message.complete` → done. It also reports failures: anything but `outcome` absent/`completed`, `status`
     absent/`complete` and no `error` is an error, never a reply (`outcome`: `failed`, `cancelled`, `unknown`…;
     `status`: `error`, `interrupted`). Message: `error`, `error_surface.message`, then `text` (not for a
     stopped turn, where it is the partial answer) or `warning`. Otherwise final text = `payload.text` (fall
     back to accumulated deltas).
   - `run.failed` / `run.cancelled` (not sent by the current gateway) → done with error (payload `error` if
     present; else the accumulated text).
   - Any field may be JSON `null`, which counts as absent (`message.delta` uses `text: null` as a segment break,
     which adds a space when the text so far does not end in whitespace).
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
9. **Preparing while the user speaks** (`TurnPreparation`, spoken turns on phone and car): refresh an expiring token, make
   one small request (at most 2 s), then do steps 1–5 except creating a session. After transcription the turn waits at
   most 3 s for this, then connects afresh. A prepared socket is reused only while sign-in, server and saved session are
   unchanged and it answers `gateway.ping` (params `{}`) within 2 s; any answer counts, also an error. Otherwise it is
   dropped for a fresh connection. The ping comes before the submit because a submit cannot safely be repeated.
10. **Stale turns** (`TurnGuard`): when the reply is complete, the auth and session generations are compared with those at
   the start of the turn (session ids stored by the turn itself do not count). If the user signed in or out or changed the
   server, or started a new conversation, no device action runs and speech stops: "Signed out — reply dropped" / "New
   conversation started — reply dropped".
11. A text frame of more than 4 M (4 × 1024 × 1024) characters fails the connection ("Gateway frame too large"). JSON that
   is nested too deeply to parse is ignored like any other invalid frame.

**Timing log.** Each spoken turn that completes writes one line with tag `HermesVoice`, when a fetched clip starts playing
or else (also for streamed speech) when the turn ends; `total` runs until playback started, if it did:
`turn timing: rec=… stt=… ws=… agent=… tts=… play=… total=…`
(ms, `-1` = did not happen; the car's line starts with `car `). Numbers only, never content.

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
    max recording 15000 ms. The recorders pass a shorter silence to stop, 750 ms (phone) / 900 ms (car); the
    class default stays 1200 ms.
  - before upload, `PcmTrim` cuts off the non-speech around the utterance. The start is about 500 ms before speech
    began, counted back from the frame in which the endpointer detected it (`speechDetectedAtIndex`), so quiet first
    words stay. The end is 300 ms after the last frame at or above the release threshold, and is only trimmed when the
    recording did not end at the maximum duration. Nothing is trimmed after a manual Stop, or in the car when the
    watchdog ended the recording.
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
Available actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders. Omit the block when no phone action is needed.
The hermes-device block is read by the app and never spoken aloud: whenever a phone action is requested you must include it, even if you are told not to use code blocks or markdown. Keep the rest of the reply short and plain.]

User said: "<userText>"
```

(It lives in `Prompts.kt`. The last line was added in 0.5.6 because of the gateway's `voice_turn` note, §4 step 6; unlike
the rest it has not been tested against the live agent.)

---

## 7. Reply parsing (`HermesDeviceBlocks.kt`, `DeviceActionParser.kt`, pure Kotlin)

- Input: the assistant's final text (CRLF is normalised to LF).
- **Fence rules** (`HermesFenceScanner`, shared by the action parser, the speech filter and the partial reply on screen,
  so they never disagree):
  - A fence is a run of at least three backticks **anywhere** in the text, also in the middle of a line. The next run at
    least as long closes it.
  - It is a device block when `hermes-device` follows the backticks, in any case and with optional spaces before it.
  - Any other fence is an ordinary code block. It stays in the displayed text, and a `hermes-device` fence **inside** it is
    quoted content: not parsed, not executed.
  - A block without a closing fence runs to the end of the text; its actions still count if the JSON is complete.
- Inside each block: a small pure-Kotlin JSON parser (nesting limit 64). Accept either `{"actions":[…]}`, a bare array
  `[…]`, or a single action object `{"type":…}`. Each action must be a JSON object with a non-empty string `type`. At most
  5 actions per reply; exact duplicates are dropped.
- Displayed text = input without the device blocks, 3+ newlines collapsed to 2, trimmed; "Done." when that is empty and
  there are actions. While streaming, unfinished device blocks and trailing backticks that may start a fence are hidden
  (`DeviceActionParser.visibleReply`).
- A block without any readable action (bad or cut-off JSON, no `type`) is removed too and sets `unreadableDeviceBlock`; if
  the reply has no other action, phone and car show "Couldn't read the phone action".
- Output: `ParsedReply(text, actions, unreadableDeviceBlock)` with `DeviceAction(type: String, args: Map<String, Any?>)`.

---

## 8. Executing phone actions (`DeviceActions.kt`)

`class DeviceActions(context)` with `fun execute(action, userText): ActionResult`: a short result label (also used
for the UI chips) and `done`, false when the action failed or still needs the user; the car screen puts ✓ only on
done ones. `executeAll` runs a reply's actions one after the other and skips the remaining ones once the turn is cancelled.
Labels, reminder texts, app names, queries, call targets and shown type names are cut to 200 characters.
Unknown/invalid → `"Unsupported: <type>"`; never throw out. Use application
context; every `startActivity` needs `Intent.FLAG_ACTIVITY_NEW_TASK`; check `resolveActivity` / try-catch
`ActivityNotFoundException` → `"No app found for <type>"`.

| type | args | behavior |
|---|---|---|
| `set_timer` | `seconds` (number, 1..86400), `label` (optional string) | System Clock app: `AlarmClock.ACTION_SET_TIMER` with `EXTRA_LENGTH`, `EXTRA_MESSAGE` (if labelled) and `EXTRA_SKIP_UI`, when that is possible; otherwise in-app via `ClockAlarms` (see "Timers and alarms" below, §9a). Result, only once it is launched or scheduled: `Timer set · <label or "Timer"> · <m:ss>`. |
| `set_alarm` | `hour` 0..23, `minute` 0..59, `label` optional | System Clock app: `AlarmClock.ACTION_SET_ALARM` with `EXTRA_HOUR`, `EXTRA_MINUTES`, `EXTRA_MESSAGE` (if labelled) and `EXTRA_SKIP_UI`, when that is possible; otherwise in-app via `ClockAlarms` (§9a) at the next occurrence. Result, only once it is launched or scheduled: `Alarm set · <label> · HH:mm` (no label: `Alarm set · HH:mm`). |
| `set_reminder` | `text` (string), one of `in_seconds`, `in_minutes`, `when_iso` (ISO-8601 local or with offset) | Compute trigger time > now (invalid/past → result "Reminder time is in the past"). Store + schedule via `Reminders` (§9). Result: `Reminder set · <text> · <local time>`, with ` · notifications off` (not done) when it could not be shown; `Couldn't set the reminder` when it could not be armed; `Too many reminders — clear some first` at 50. |
| `cancel_reminders` | none | Only if the user's own words ask to cancel reminders (a cancel word followed by "reminder(s)" in the same clause, not inside "remind me to …"). Cancel all pending in-app reminders. Result: `Cleared <n> reminders`; without such a request `Not cancelled — ask again to confirm`. |
| `open_app` | `name` (string) | Find a launchable activity (MAIN/LAUNCHER) whose label equals (case-insensitive) then contains the name; launch it. Result: `Opened <label>` / `Couldn't find an app called <name>`. |
| `web_search` | `query` (string) | Always `Intent.ACTION_VIEW` with `https://duckduckgo.com/?q=<URL-encoded query>` (`SPEC-security.md` S4). Result: `Searching · <query>`. |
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

**Timers and alarms** go to the system Clock app first. `clockLaunchAllowed` = one of our activities is started (phone),
or "Display over other apps" (`SYSTEM_ALERT_WINDOW`, `Settings.canDrawOverlays`) is granted, which exempts the app from
the background launch block (car).
- Allowed: resolve the handler first (`resolveActivity`, `MATCH_DEFAULT_ONLY`), then launch exactly that component. If there
  is none, if Android would only open its chooser (several clock apps, no default; `isChooserPackage`), or if the app
  refuses the launch, set it in-app (§9a) instead, with the same result text and no hint.
- Not allowed: set it in-app (§9a) and append ` · allow "Display over other apps" to use Clock` to the result. No
  tap-to-run notification: tapping it would set a second timer.
- The Clock app does not report back, so `Timer set` / `Alarm set` then means "launched with these values".
- The overlay permission is only used here: `open_app`, `web_search` and `call` still need the app on screen.
- Settings shows the state of that permission under **Timers in Clock app**, with a button to its system screen.

---

## 9. In-app reminders (`Reminders.kt`, `ReminderReceiver`, `BootReceiver`)

- Persist pending reminders in prefs key `reminders` as a JSON array of `{id, text, triggerAt}`.
- `Reminders.schedule(context, id, text, triggerAt)` → store the entry and schedule
  `AlarmManager.setExactAndAllowWhileIdle(RTC_WAKEUP, triggerAt, pendingIntent)` (if
  `alarmManager.canScheduleExactAlarms()` is false on API 31+, fall back to `setAndAllowWhileIdle`).
  `PendingIntent.getBroadcast(context, requestCode, Intent(context, ReminderReceiver::class.java).putExtra("id", id),
  FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE)`.
- Every change to the list is a read-modify-write under one process-wide lock (`ReminderStore`). At most 50 entries, texts
  cut to 200 characters. An entry that could not be armed is removed again.
- `ReminderReceiver.onReceive`: remove the reminder from the store first, whether or not it can be shown (a fired
  reminder left there would be re-armed forever), then, if notifications are allowed, post one:
  channel `reminders` (IMPORTANCE_HIGH, sound default), `NotificationCompat.Builder` from `androidx.core.app`
  (available via core-ktx), small icon `R.drawable.ic_stat_voice` (create a simple white vector),
  title `Reminder`, text = reminder text, `setAutoCancel(true)`, content intent → `MainActivity`. Guard with
  POST_NOTIFICATIONS permission check (`NotificationManagerCompat.areNotificationsEnabled()`) and the state of the
  `reminders` channel (`Reminders.canPostNotifications`).
- `BootReceiver` (`ACTION_BOOT_COMPLETED`, permission `RECEIVE_BOOT_COMPLETED`): reschedule all
  reminders from the store (ones that came due meanwhile fire about a second later).
- Also reschedule on app start (`HermesVoiceApp.onCreate`, so also when only the car or Settings is used after a
  force-stop), once per process (idempotent; same PendingIntent requestCode = `id.hashCode()`).
  Both run on a background thread and rewrite the store only when invalid entries had to be pruned.
- `id`: short random string (e.g. 6 hex chars) or incrementing integer string.

---

## 9a. In-app timers and alarms (`ClockAlarms.kt`, `ClockStore.kt`, since v0.5.2)

The fallback for when the system Clock app cannot be launched, does not exist or is ambiguous (see §8). Built like reminders:
- Prefs key `clock_alarms`: JSON array of `{id, kind: TIMER|ALARM, label, triggerAt}`, at most 50, changed only under
  the lock of `ClockStore`. An entry that could not be armed is removed again and reported as
  `Couldn't set the timer` / `Couldn't set the alarm`.
- Timer: `now + seconds * 1000`, armed like a reminder (`setExactOrInexact`). This is wall-clock time (`RTC_WAKEUP`), so
  changing the phone's time shifts a running timer. While it runs, a silent ongoing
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
  `USE_EXACT_ALARM`, `RECEIVE_BOOT_COMPLETED`, `VIBRATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`
  (`AuthCallbackService`), `FOREGROUND_SERVICE_MICROPHONE` (`CarMicService`), `SYSTEM_ALERT_WINDOW` (Clock app launches
  from the car, §8), `com.android.alarm.permission.SET_ALARM` (required by the AOSP Clock app for its intents).
- `<uses-feature android:name="android.hardware.camera.flash" android:required="false" />`
- `<queries>`: MAIN+LAUNCHER intent (to list launchable apps), `tel:` VIEW, `tel:` DIAL, `https:` VIEW,
  `android.intent.action.SET_TIMER`, `android.intent.action.SET_ALARM` (to resolve the Clock app).
- `<application android:label="Hermes Voice" android:icon="@mipmap/ic_launcher" android:roundIcon="@mipmap/ic_launcher" android:theme="@style/Theme.HermesVoice" android:usesCleartextTraffic="true" android:allowBackup="false" android:dataExtractionRules="@xml/data_extraction_rules">`
  — `usesCleartextTraffic` is needed for `http://192.168.x.x:30629` LAN URLs; https works unchanged.
- `MainActivity`: `exported="true"`, `excludeFromRecents="true"`, `launchMode="singleTop"`,
  `windowSoftInputMode="adjustResize"`, two intent-filters:
  1. `android.intent.action.MAIN` + `android.intent.category.LAUNCHER`
  2. `android.intent.action.ASSIST` + `android.intent.category.DEFAULT`
- `SettingsActivity`: `exported="false"`.
- `<application android:name=".HermesVoiceApp">` (registers `AppVisibility`, re-arms alarms, deletes old speech files).
- Services: `AuthCallbackService` (`dataSync`) and `CarMicService` (`microphone`), both `exported="false"`;
  `.car.HermesCarAppService`, `exported="true"` and restricted by its host allowlist, plus the two car `<meta-data>`
  entries (`SPEC-car.md`).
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

## 10a. Security invariants and limits

Details and reasons are in `SPEC-security.md`; these must keep holding:
- External text (`--es prompt`) only prefills the input; auto-listen is off by default.
- Bearer tokens go only to the server that issued them, never over plain `http://` to a public host; redirects are not
  followed. Tokens, transcripts, reply text and audio are never logged; car logs name an exception by type and HTTP status
  only (`describeForLog`).
- Device actions: only top-level blocks run, never one quoted in another code block (§7); at most 5 per reply; numbers
  range-checked, strings cut to 200 characters; 50 reminders and 50 timers plus alarms. `cancel_reminders` needs the
  user's own words, `call` only opens the dialer, `web_search` only opens the fixed DuckDuckGo URL. The other actions
  run without confirmation (accepted prompt-injection risk).
- `SET_ALARM` and the `SET_TIMER` / `SET_ALARM` queries only serve to reach the Clock app. The resolved component is set
  explicitly, so the label never goes to a chooser.
- A reply that outlives its sign-in or conversation neither acts nor speaks on (§4 step 10), and a conversation cleared
  during a turn is not brought back.
- Sign-in callbacks: the loopback listener serves at most 8 connections at once (request line up to 2 KB, headers 8 KB,
  3 s read timeout). Excess connections are closed but do not end the sign-in; a valid callback or the overall timeout
  (10 min) does. State is compared in constant time before anything else is looked at.
- Input from the gateway is bounded: frames 4 M characters, HTTP bodies 8 MiB, held events 256, streamed text 200,000
  characters, queued PCM 4 MiB.

---

## 11. Code layout (flat under `com.hermesvoice`, the car app in `car/`)

```
MainActivity.kt        Assist overlay activity: Compose UI + permissions + orchestration via VoiceViewModel
VoiceViewModel.kt      State machine (UiState), calls HermesClient / VoiceRecorder / SpeakStream / DeviceActions
SettingsActivity.kt    Settings form (also Compose): server, sign-in, switches, Clock app permission
SettingsStore.kt       SharedPreferences wrapper (§2) + URL helpers + auth/session generations
AppSupport.kt          shared helpers: log tag, permission and channel checks

NativeAuth.kt          PKCE, authorize URL, loopback callback server
NativeAuthFlow.kt      application-scoped sign-in state machine
AuthCallbackService.kt dataSync foreground service while the browser sign-in runs
AuthSession.kt         access tokens: process-wide single-flight refresh, guarded against sign-out/new sign-in
HermesHttp.kt          the shared OkHttp clients
CancellableCalls.kt    cancellable HTTP calls with a response size limit
HermesClient.kt        token exchange, wsTicket, transcribe, speak, openSpeakStream, runTurn; TurnPreparation

GatewayTurnRunner.kt   one turn over the gateway WebSocket: prepare, ping, resume/create, submit, stop
GatewayTurn.kt         which events belong to our prompt, and how the turn ended (pure, JVM-tested)
GatewayJson.kt         JSON helpers and gateway error classification
StreamedText.kt        the streaming reply, shown at a bounded rate (pure, JVM-tested)
TurnGuard.kt           drops the reply after a sign-out, server change or new conversation
TurnTiming.kt          the per-turn timing log line (pure, JVM-tested)
Prompts.kt             prompt builder (§6)

VoiceRecorder.kt       AudioRecord loop using VoiceEndpointer; returns a RecordingResult
RecordingControl.kt    per-recording stop token, stop-on-cancel, one-recording-at-a-time microphone gate
FocusHold.kt           audio focus of the phone path: one balanced request per recording / reply
VoiceEndpointer.kt     pure VAD state machine
AdaptiveSpeechLevel.kt pure noise floor and speech threshold
PcmFrameAssembler.kt   pure: fixed-size frames from short reads
PcmTrim.kt             pure: cuts off non-speech before the upload (§5)
WavEncoder.kt          pure WAV encoding
CarMicService.kt       microphone foreground service for the car's phone-mic fallback

SpeakStream.kt         streaming TTS: socket, AudioTrack writer, stall watchdog; SpeakStreamSession (§3.4)
SpeakableText.kt       pure: which part of the streamed reply may be spoken
SpeechFiles.kt         temp files of fetched TTS clips

HermesDeviceBlocks.kt  pure fence rules shared by parser, speech filter and display (§7)
DeviceActionParser.kt  pure action parser (§7)
DeviceActions.kt       native action executor (§8)
ActivityLaunch.kt      launch another app or offer a tap-to-run notification; HermesVoiceApp, AppVisibility
ClockAlarms.kt         in-app timers and alarms (fallback): scheduling, notifications, ClockReceiver (§9a)
ClockStore.kt          the locked timer/alarm list and its time math (pure, JVM-tested)
Reminders.kt           AlarmManager scheduling + ReminderReceiver + BootReceiver + Rearming
ReminderStore.kt       the locked reminder list (pure, JVM-tested)

car/HermesCarAppService.kt, HermesCarSession.kt, HermesCarScreen.kt   the car tile (SPEC-car.md)
car/CarVoiceController.kt   the car's state machine and playback
car/CarMicRecorder.kt       recording from the car's microphone
car/CarMicRetry.kt          when to give up on the car's microphone (pure, JVM-tested)
car/CarMicDiagnostics.kt    pure parts of the car recorder: decoding, statistics, watchdog, log text
car/CarTexts.kt             pure text fitting and captions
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
  JSON block ignored + block still stripped; CRLF; unclosed fence; "Done." when only a block; same-line, case and
  space variants; blocks nested in other fences; unreadable blocks; the partial reply.
- `WavEncoderTest` — RIFF/WAVE header fields, sizes, sample rate 16000, mono, 16-bit, data length = samples*2.
- `VoiceEndpointerTest` — all-silence → NO_SPEECH_TIMEOUT; speech + 1.2 s silence → DONE; short blip then
  long silence → continues until stop; speech up to max → DONE; silence before speech ignored.
- `PromptsTest` — includes user text (quoted), `hermes-device`, and every action name from §8.
- `SettingsStoreUrlTest` — URL normalization + ws derivation (pure helper function, no Android types).
- Sign-in: `PkceTest`, `NativeAuthTest`, `CallbackParserTest`, `CallbackServerTest`, `AuthSessionTest`,
  `SettingsStoreAuthTest`.
- Turns: `GatewayTurnRunnerTest`, `GatewayTurnTest` (against `FakeGateway`), `HermesClientHelpersTest`,
  `CancellableCallsTest`, `StreamedTextTest`, `TurnGuardTest`, `TurnTimingTest`, `UiStateTest`.
- Audio: `PcmFrameAssemblerTest`, `PcmTrimTest`, `AdaptiveSpeechLevelTest`, `RecordingControlTest`, `FocusHoldTest`,
  `SpeakStreamTest`, `SpeakableTextTest`, `SpeechFilesTest`.
- Actions: `DeviceActionGuardsTest`, `DeviceActionsRunTest`, `ActivityLaunchTest`, `ReminderStoreTest`,
  `ReminderTimeTest`, `ClockStoreTest`, `ClockTimeTest`.
- Car (`car/`): `CarTextsTest`, `CarMicDiagnosticsTest`, `CarMicRetryTest`.

---

## 11a. Known limits and next steps

- Done: streaming TTS for spoken phone turns, interrupting speech with the mic button.
- The car still fetches one clip per reply (`POST /api/audio/speak`, `MediaPlayer`); so do typed turns.
- Transcription is not streamed: the recording is uploaded after the user stops speaking.
- After an ambiguous mid-turn failure the app cannot tell whether the request was carried out; it only says that it may
  already have been sent (§1).
- Audio that arrives much faster than it plays is cut off at the 4 MiB queue limit (about 87 s at 24 kHz mono).
- A speech provider that fails after some audio still ends with `end`, so the app cannot tell and reports it as played.
- In-app alarms cannot be listed or cancelled in the app, and in-app timers follow the wall clock.
- To check on a device, in a car or on a live gateway: phone actions with `voice.concise_responses` on and off, the Clock
  app from the car and with several clock apps, a network change while speaking, a call during car speech and recording.

---

## 12. Report back (first build only)

When done, report:
1. Files created/changed.
2. The **exact** `./gradlew :app:testDebugUnitTest :app:assembleDebug` result: tests run/failed counts (from the
   XML in `app/build/test-results/testDebugUnitTest/`) and the APK path.
3. Any protocol deviation, ambiguity, or risk you noticed (be explicit — do not silently redesign anything).
4. Anything you could not implement or verify.

Do not commit. The reviewer (parent) will read the diff, run the build/tests again, and test on an emulator.
