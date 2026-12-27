# Hermes Voice — implementation spec (v1)

> **Status (0.5.9):** This started as the v1 build brief and is kept in step with the app. The app has **no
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
   - Tapping the mic while speaking (or thinking) cancels that turn and starts listening. Talking over the reply to a
     spoken turn does the same (§1b).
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
  see `SPEC-security.md` S2), **Conversation mode** (default **OFF**, §1a). **Car mic** starts or stops `CarMicService` (`SPEC-car.md`),
  **Wake word** (default **OFF**) `WakeWordService`, with **Train wake word** below it (§1c).
- **Agent**: which Hermes profile answers, picked from a list; **Server default** unless chosen (§4a).
- **Timers in Clock app**: the state of "Display over other apps" and a button to its system screen (§8).
- **New conversation** → clears the saved Hermes session id.
- **Save** stores the form and returns to the previous screen. Save, Connect and Test ask "Changing the server signs you
  out. Continue?" when the URL differs from the one signed in to; nothing changes on Cancel.
- *Historical (v0.1):* Username and Password fields and a **Save & test** button.

---

## 1a. Conversation mode (continuous listening)

Setting **Conversation mode** (`continuous_conversation`, default off). Phone card only; the car is unchanged.

- After a **spoken** turn that completed (reply shown, phone actions run, speech finished), the app listens again instead
  of settling in `Idle`. It does so too when the reply was not spoken aloud. The state goes straight to `Listening`, so
  the auto-dismiss (§1) does not run between turns; the exchange counts as completed as usual.
- It does not go on after a typed turn, an error, or a dropped (§4 step 10) or cancelled turn.
- **End phrases**: when the whole transcript is one of `stop`, `stop listening`, `end conversation`,
  `end the conversation`, `that's all`, `that's it`, `goodbye`, `good bye`, `bye`, `never mind`, `nevermind` (ignoring case,
  extra whitespace and trailing `.` `!` `?` `,`), nothing is sent to the gateway and the status says "Conversation ended".
  Anything more, like "stop the timer", is a normal turn. The phrases only apply while the setting is on.
- It also ends when nothing is heard, the transcript is empty, the user taps Stop while listening (what was said so far
  is still answered), starts a new conversation or closes the card, or when the card leaves the screen, even during a
  reply: the microphone never opens again in the background.
- The rules are in `ConversationLoop` (pure, JVM-tested).

---

## 1b. Voice barge-in (interrupting a reply by talking)

While the reply to a spoken turn is audible, the user can talk over it. There is no setting. Phone card only.

- **Armed** from the moment playback starts (stream or fetched clip) until it ends, pauses ("Working…"), loses focus or
  is cancelled, and only while the card is on screen and `RECORD_AUDIO` is granted. Never for typed turns, with
  "Speak replies" off, or in the car. If the microphone cannot be used, there is no barge-in for that reply: no error,
  one log line `barge-in: unavailable` (none without the permission).
- **Capture** (`BargeInRecorder`): 16 kHz mono from `VOICE_COMMUNICATION`. It requires `AcousticEchoCanceler` to be
  created and enabled (without it the reply's own voice would trigger it: no barge-in for that reply), adds
  `NoiseSuppressor` when available, and shares the `MicGate`. It holds no audio focus before the detection (the
  playback holds it); after the detection it takes the recording focus, so another app taking over (a call) ends
  the recording.
- **Detection** (`BargeInDetector`, pure), on 100 ms frames: the first 4 frames only count for the floor, the lowest RMS so
  far. After that 3 frames in a row at or above `clamp(floor * 3, 250, 3000)` whose loudest is at least 1.5x the
  quietest are speech. A quieter frame starts over; steady echo or noise never triggers.
- **On detection** the speech stops, its focus is released, and the turn is cancelled as by a mic tap (including the
  gateway's `session.interrupt`). The state goes to `Listening` and the same recording goes on until 750 ms of silence, 15 s or
  Stop (`BargeInCapture`, pure). It starts 5 frames before the first frame of speech; the echo before that is dropped,
  also on Stop. The utterance is then a normal spoken turn, so Conversation mode (§1a) goes on after it.
- **Ownership**: the recording is a job of its own in `VoiceViewModel` (`bargeInJob`), not a child of the turn. On
  detection it becomes the `activeJob` in place of the turn it cancels. Cancel, close and new conversation therefore
  end it before and after detection. When the card leaves the screen, an armed recording ends while the reply may go
  on, and a detected one is cancelled like any other recording.
- **Limits**: a reply is speech too, so on a phone with weak echo cancellation its echo can still interrupt it, and
  speech hardly louder than the echo is not noticed. Very short words (under about 300 ms) do not interrupt.

---

## 1c. Wake word

Setting **Wake word** (`wake_word_enabled`, default off): saying "Hey Hermes" opens the assistant and starts listening.
Everything up to that point runs on the phone; the comparison needs no network.

- **Settings and enrollment**: the switch asks for `RECORD_AUDIO` if needed and opens the training dialog when nothing is
  enrolled yet. It shows on while the user wants it *and* `WakeWordService` runs. **Train wake word** records three samples
  with `VoiceRecorder`; one that is not 0.35–2.2 s long (including the quiet around the word) is refused. Only after the
  third are they stored, replacing the old ones in one step (`WakeWordStore`: `filesDir/wakeword_templates`, features
  only). A missing or damaged file counts as not enrolled. Leaving Settings closes the dialog and changes nothing.
- **Features** (`WakeWordFeatures`, pure): MFCC of 25 ms Hamming windows every 10 ms, pre-emphasis 0.97, 512-point FFT, 26 mel
  filters from 300 to 8000 Hz, natural log, orthonormal DCT-II, coefficients 1–12, mean over the utterance subtracted.
- **Matcher** (`WakeWordMatcher`, pure): DTW with a Sakoe-Chiba band of max(8 frames, 30% of the longer sequence) around the
  corner-to-corner diagonal. The cost is the mean squared difference of the coefficients, divided by the path length; the
  best of the templates counts. A candidate matches when it is 0.35–2.2 s long and scores at most `THRESHOLD` = 1.5. That
  is the value to tune on a device: higher wakes more easily, also by mistake.
- **Service** (`WakeWordService`): a microphone foreground service like `CarMicService`, started only from Settings, not
  sticky, with a silent notification and Stop. It uses 16 kHz mono from `VOICE_RECOGNITION` and takes no audio focus.
  `WakeWordCapture` (pure) cuts out utterances with the end-pointing and trimming of `VoiceRecorder`. It logs
  `wake word: detected` and fixed error words only.
- **Sharing the microphone**: it holds the `MicGate` while it listens, and lets go within about a frame (100 ms) when one of
  our activities appears or another recording waits for the gate (`MicGate.isWanted`: assistant, training, the car's
  phone-microphone fallback). It tries again every 300 ms, 1 s after an error, 2 s after a detection.
- **Waking**: `MainActivity` with `ACTION_WAKE` and a nonce from `WakeDispatch` (random, in memory, single use, only the latest
  one valid). With a valid nonce it is an assist launch, including the auto-dismiss, that listens whatever `auto_listen`
  says. Without one it is a plain launch, so another app cannot switch the microphone on through the exported activity.
  A recreated activity does not listen again.
- **Background launch**: started directly only when `clockLaunchAllowed` (§8) holds. Otherwise a notification (channel
  `wake_word_prompt`) "Tap to talk to Hermes" carries the intent; it is removed when the service stops.
- **Limits**: it knows only the enrolled voice and pronunciation, and its accuracy depends on those samples and on noise.
  The microphone indicator stays on and it uses battery. It does not listen while the card or Settings is on screen. A
  reboot, a reinstall or update, or Android ending the process stops it until it is switched on again.

---

## 1d. Screen context ("see what I see")

Setting **Screen context** (`screen_context`, default **off**): when it is on and the accessibility service below is
connected, every phone request (spoken and typed) carries a text snapshot of **the last screen that was not Hermes
Voice's own UI**, so Hermes can answer "what's on my screen?", "read this", "summarise this page". No screenshots,
images, OCR or extra permissions — only Android's Accessibility access, which the user grants in system Settings.

- **Settings UI**: a **Screen context** switch right after **Conversation mode** (written immediately, also in
  `persistSettings`), with an indented clickable status row below it: `Screen access: On` when connected, otherwise
  `Screen access: Off — tap to open Accessibility settings` (opens `Settings.ACTION_ACCESSIBILITY_SETTINGS`; if the
  intent cannot be resolved the status line says `Open Settings → Accessibility → Hermes Voice screen access`). The
  row collects `HermesScreenService.activeState`, so it updates after returning from system Settings. No runtime
  permission dialog. If the pref is on but the service is not connected, requests go out without a screen block.
- **Service** (`HermesScreenService`, manifest: `exported="true"`,
  `android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"`, meta-data `@xml/screen_accessibility`):
  `onServiceConnected` sets the static `activeState` (`StateFlow<Boolean>` + `active` getter); `onUnbind` /
  `onDestroy` / `onInterrupt` clear it and the snapshot. `res/xml/screen_accessibility.xml` requests only
  `typeWindowStateChanged|typeWindowContentChanged|typeViewScrolled`, `feedbackGeneric`, `notificationTimeout="300"`,
  `canRetrieveWindowContent="true"`, `flagDefault|flagRetrieveInteractiveWindows` — no key filtering or gestures.
  Extraction is skipped entirely while `screen_context` is off.
- **Events**: the package comes from `event.packageName`, falling back to `rootInActiveWindow?.packageName`. Skipped:
  our own package (while the Hermes card/Settings is in front the last other-app screen stays the snapshot — also
  guarded by `AppVisibility.visible`), `com.android.systemui`, and windows of type `TYPE_INPUT_METHOD`, `TYPE_SYSTEM`,
  `TYPE_ACCESSIBILITY_OVERLAY`, `TYPE_SPLIT_SCREEN_DIVIDER`. The tree is walked from `rootInActiveWindow` when it
  belongs to that package, else from the matching window's root: `text` and `contentDescription`, top-to-bottom,
  skipping invisible nodes and `isPassword` nodes, with a visited set, depth cap 40 and node cap 400; nodes are recycled
  on API < 29 (minSdk 28). Work is throttled to one extraction per package per 250 ms (the first event after a package
  change always runs); exceptions are swallowed with a fixed-word log (`describeForLog` only).
- **Snapshot**: `ScreenText.normalize` (trim, drop blanks, collapse whitespace, dedupe consecutive duplicates, cap 120
  lines / 4000 chars, over-long line truncated) → `ScreenSnapshot(packageName, appLabel, textLines,
  capturedAtRealtimeMs)` in the in-memory `ScreenContext` holder (`@Volatile`; app label via `PackageManager`, package
  name as fallback; timestamp `SystemClock.elapsedRealtime()`). No files, prefs, logs or notifications.
- **Prompt block** (`ScreenContextFormat.block`, pure): null when there are no lines, the snapshot is older than
  `MAX_AGE_MS = 120_000` (exactly 120 s is still ok) or the timestamp is more than 5 s in the future; otherwise

  ```
  [Screen context: what was on the user's screen just before they opened Hermes Voice — app "<appLabel>" (<packageName>), captured <N>s ago. Visible text, top to bottom:]
  <one line per normalised text>
  [End of screen context. Use it when the user asks about their screen; ignore it otherwise.]
  ```

  `Prompts.build(userText, screenContext)` inserts the block before the final `User said:` line (blank line around it)
  and adds one instruction sentence to the context text — only when a block is passed, so the no-context prompt is
  byte-identical to before. `VoiceViewModel.runAgentTurn` passes
  `ScreenContext.blockForPrompt(elapsedRealtime, settingsStore.screenContext, HermesScreenService.active)`; the car path
  is untouched.
- **Privacy and limits**: the snapshot lives only in process memory and goes only into the gateway prompt text — never
  into logs, toasts, notifications, prefs, files or spoken status strings. It is the screen just before Hermes opened
  (text only; no images/canvas and no WebView compositing beyond what the accessibility tree exposes), cleared on
  service disconnect and when the setting is turned off. Screen text never appears in logs; package labels are not
  logged either (fixed-word warnings only).

---

## 1e. Song identification ("What song is this?")

Two flows, both ending on the gateway host through the `songid` Hermes plugin (`host/songid/`, installed by its
`install.sh` to `/opt/data/plugins/songid`; full plan in `docs/SPEC-song-id.md`):

- **By sound** — the song button (music-note `ic_song_id` IconButton between mic and text field, `onSongClick` →
  `VoiceViewModel.identifySongNow()`) or a spoken "what song is this?" (matched on the STT transcript by the pure
  `SongIdIntent.isSongRequest` in `transcribeAndRespond`, before the agent turn, so it is fast and cannot hallucinate
  a title). `runSongId` then: phase `SongListening` ("Listening for music…", mic level bar shown,
  `completedExchangeSeq` untouched until the result) → `SongRecorder.record` (16 kHz mono PCM16, 100 ms chunks, audio
  source UNPROCESSED → VOICE_RECOGNITION → MIC, **no** AEC/NS, **no** VAD/trimming, up to 12 s, mic tap ends the clip
  early via the shared `stopToken`; ≥ 3 s counts, less is "too short"; mic gate + recording focus + `stopOnCancel` as
  in `VoiceRecorder`) → phase `Identifying` ("Identifying song…", indeterminate bar) → `WavEncoder.encode` →
  `HermesClient.identifySong(wav)` → `POST /api/plugins/songid/identify` with
  `{"data_url":"data:audio/wav;base64,…","mime_type":"audio/wav"}` (bearer auth through `executeAuthenticated`,
  `HermesHttp.audio` 60 s timeouts, one 401 refresh/retry; a 404 throws `SONG_ID_UNAVAILABLE_MESSAGE` = "Song
  recognition isn't set up on this server"). Match → card `Title — Artist` (+ a second line `Album (Year)` when
  known), status "Identified", `completedExchangeSeq` bumped (assist auto-dismiss works), and when "Speak replies" is
  on the spoken line `That's "…" by …, from ….` via `POST /api/audio/speak` + `MediaPlayer` (typed-turn helpers, no
  stream, no barge-in, TTS failure silent); phase `Speaking` while audible, back to `Idle`/`Identified` after. No match
  → "Couldn't recognise that song — try again with the music playing". Mic tap while `SongListening` ends the clip and
  identifies; while `Identifying` it cancels and starts listening. One log line per run, fixed words/numbers only:
  `song id: listen=…ms identify=…ms source=… bytes=…`.
- **By lyrics** — a normal voice/typed turn asking which song has certain lyrics; the phone-context prompt names the
  agent tool `identify_song` (plugin toolset `songid`, one required string arg `lyrics` ≤ 500 chars), which runs
  `songid.py --lyrics-stdin …` on the host — the words go to the child's stdin, never its argv — (Genius
  `search/multi` lyric hits, Deezer search fallback) and the agent answers
  from its result.

**Visualizer meter** (`SongLevelMeter` in `SongRecorder.kt`; display only, the clip is untouched): each 100 ms frame
the raw peak sample and the RMS of the sample-to-sample difference (cheap pre-emphasis ~+6 dB/oct: mids/highs) are
each divided by their own running average and added (`highWeight` 0.6), then `tanh(ln(combined) · sensitivity)` with
`sensitivity` 4.0 — loudness-agnostic (close and distant music swing alike), never pegs, and a steady feature sits at
1 so it neither dilutes nor biases the other. The only absolute gate is dead silence: average peak `< 3 → 12`. Attack
0.9 / release 0.35 per frame. Lessons (test phone tests): a fixed gain on the speech scale (`RMS/5000`) and absolute
floors of 30–150 peak looked flat on a phone mic; mixing the two swings after the `tanh` let a steady high band drag
the bar down; the first design picked up bass only. `runSongId` also calls `hermesClient.warmConnection()` while
recording, so DNS/TCP/TLS are done before the upload (Vibe perf review: nothing else material; the host subprocess
spawn + shazamio import, ~0.4–0.7 s, is the remaining cost).

**Endpoint contract** (plugin routes mounted under `/api/plugins/songid/`, same bearer auth as `/api/audio/*`):
- `GET /health` → `{"ok":true,"audio":<venv python + script exist>,"lyrics":<script exists>}`.
- `POST /identify` — JSON body with exactly one of `data_url` (`data:…;base64,…`, mime `audio/wav|x-wav|wave`, decoded
  ≤ 5 MB) or `lyrics` (≤ 500 chars): 200 with `{"ok":true,"match":{title,artist,album,year,source}|null}`; 400 invalid
  request/wrong mime, 413 clip too large, 502 recognition failed, 504 timed out (30 s subprocess timeout). The app
  parses the 200 body with `parseSongIdBody` (`SongId.kt`): `match` object or JSON null, every string via
  `optStringValue` (strings only, trimmed, ≤ 200 chars), empty album/year → null, unparsable JSON or missing `match`
  key → `HermesException("Invalid song recognition response")`.
- `identify_song` agent tool: returns the same JSON as a string; `check_fn` = venv python + script exist.

**Clip format**: WAV, 16 kHz, mono, PCM16, 3–12 s (recorded up to 12 s, ≥ 3 s required).

**Privacy**: the clip goes only to the app's own gateway (bearer-authenticated), which queries Shazam from the host;
lyric words go to Genius/Deezer from the host. App and plugin logs carry fixed words/numbers only — no titles, artists,
lyrics, clip bytes or raw exceptions; the plugin never echoes stderr; the temp clip file is deleted in `finally`.

**Limits**: Shazam needs roughly 5–12 s of clear audio; short/ambiguous lyric fragments can misidentify (best effort,
never certainty); the sound flow needs the `songid` plugin in `plugins.enabled` on the gateway (otherwise the app
shows the 404 message).

---

## 2. Settings storage (SharedPreferences, file name `hermes_voice`, private)

| key | type | default |
|---|---|---|
| `base_url` | string | `""` (trimmed, trailing `/` stripped; must start `http://` or `https://`) |
| `access_token`, `refresh_token`, `token_provider`, `account_label` | string | `""` — the OAuth sign-in |
| `token_expires_at` | long | `0` |
| `speak_replies` | boolean | `true` |
| `auto_listen` | boolean | `false` |
| `continuous_conversation` | boolean | `false` — Conversation mode (§1a) |
| `wake_word_enabled` | boolean | `false` — Wake word (§1c) |
| `screen_context` | boolean | `false` — Screen context (§1d) |
| `asked_notifications` | boolean | `false` — the notification permission was requested once |
| `username`, `password`, `cookies` | string | *historical (v0.1)*: only deleted when still present |
| `session_id` | string | `""` — Hermes session used for the voice conversation |
| `agent_profile` | string | `""` — the Hermes profile that answers, `""` = server default (§4a) |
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
   - Turn timeout: no event of our turn for 60 s → fail with "Hermes took too long to answer" (each accepted
     `message.*`/`tool.*`/`run.*` event of our turn restarts that idle wait); overall cap 10 min from
     `prompt.submit` → same failure.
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

## 4a. Choose the agent (profile) (since v0.5.7)

One gateway serves several Hermes profiles ("agents"), each with its own model, memory and session store.

**Protocol**
- `GET {base}/api/profiles` (authenticated) → `200 {"profiles":[{"name":"default","display_name":"","is_default":true,
  "model":"…",…},…],…}`. Rows with a blank `name` are skipped; a blank `display_name` falls back to `name`.
- `session.create`, `session.resume`, `prompt.submit` and `session.interrupt` accept an optional
  `"profile":"<name>"`. Without it the gateway's launch profile is meant. Never send `"profile":""`.
- A session id belongs to one profile's store: `session.resume` with another profile, or without one for a session of a
  non-default profile, answers `4001 not_found`.
- A deleted or unserved profile answers `4001` with message and `data.reason` `profile_mismatch` (canonical gateway), or
  `4064` (legacy).
- `prompt.cancel` does not declare `profile` in its contract, but the gateway strips a non-empty one for it
  (`_PROFILE_IMPLICIT`), so sending it is accepted and harmless.

**Client**
- `agent_profile` (§2) is sent as `profile` in those five calls, for turns from every surface (card, car). When it is
  blank the frames are exactly those of §4.
- Choosing another agent clears the saved session id and bumps the session generation, like **New conversation**; the old
  conversation stays on the server. Changing the server forgets the agent, signing out keeps it.
- A prepared connection (§4 step 9) is only reused for the profile it was prepared for.
- If `session.create` or `session.resume` with `profile` answers `4001 invalid_params` (an older gateway), the turn
  fails with "This server can't switch agents — update Hermes or choose Server default". It is never asked again without
  `profile`: the prompt would silently go to the server's own agent. `session.resume` is only retried without
  `omit_messages`; if that is refused too, `session.create` is tried and raises the message.
- `4001 profile_mismatch` fails the turn with "Agent '<profile>' is not available on this server"; any other error,
  including the legacy `4064`, with the gateway's message. Neither is retried without `profile`, and the saved session
  id is kept.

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
[Hermes Voice Android phone; reply aloud: 1-2 sentences, plain text, no markdown lists.]
Phone action? include exactly:
```hermes-device
{"actions":[{"type":"set_timer","seconds":300,"label":"Pasta"}]}
```
Actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders, media_control{action:play|pause|next|previous|stop|toggle}, play_playlist{name}. Omit block if no phone action. Block is app-read, never spoken; include whenever phone action requested, even if told no code blocks/markdown. Else short/plain. Music: play/pause/skip/stop -> media_control; Plexamp playlist/song -> play_playlist{name} with exact name user said, without the word playlist. Lyrics question (quoted/sung/misheard): call identify_song with words said; answer title/artist returned; if nothing/unavailable, say couldn't identify it; never guess.

User said: "<userText>"
```

(It lives in `Prompts.kt`. Compressed with `tencent/hy4.1-flash` from the earlier wording (2026-12-26): the
hermes-device fence, its JSON example, the action list, the identify_song rule and the short/plain rule are
kept verbatim, and the compressed prompt was verified against the live agent for every action (set_timer,
set_alarm, set_reminder, open_app, web_search, flashlight, media_control, play_playlist), plain questions,
lyrics and screen context — the media actions the same way: pause/next/previous/stop/toggle map to
`media_control` with the right `action`, "Play the Example Playlist - Spotify playlist in Plexamp" to
`play_playlist{name:"Example Playlist - Spotify"}` (name as the user said it, without the word "playlist"), and
"Play some music" to `media_control{action:"play"}`. The
screen-context instruction is compressed the same way: `If [Screen context ...] present, it's text from
user's screen just before request: use for "what's on my screen", "read this", "summarise this"; never
invent screen content if absent.` — appended only when a screen block is attached.)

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
Labels, reminder texts, app names, queries, call targets, playlist names and shown type names are cut to 200 characters.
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
| `media_control` | `action`: `play` / `pause` / `toggle` / `next` / `previous` / `stop` (any case, trimmed) | `AudioManager.dispatchMediaKeyEvent` with one `KeyEvent(ACTION_DOWN, code)` and one `KeyEvent(ACTION_UP, code)` of the matching `KEYCODE_MEDIA_*`; needs no permission and does not inspect the media session. Result (done): `Playing` / `Paused` / `Play/pause` / `Next track` / `Previous track` / `Stopped`. Missing/unknown action → `Unsupported: media_control`; null `AudioManager` or a dispatch error → `Couldn't control media`. Pure mapping in `MediaControl.kt`. |
| `play_playlist` | `name` (string) | `MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH` with `setPackage("tv.plex.labs.plexamp")` and `SearchManager.QUERY` = `name` (the name as the user said it, without the word "playlist"), launched through `ActivityLaunch` like `open_app` (same background rules). Result: `Playing <name> · Plexamp`, or `Plexamp isn't installed` when the intent does not resolve. |

Numbers in JSON may arrive as `Int`, `Double` or String — coerce safely.

**Background behaviour (since v0.5.2).** Android drops `startActivity` from a background app without an error (e.g.
while only the car screen is in use), so a launch must not be reported as done there. `open_app`, `web_search`,
`call` and `play_playlist` go through `ActivityLaunch`:
- One of our activities is started (`AppVisibility`, lifecycle callbacks registered in `HermesVoiceApp`): launch and
  return the result above. Process importance is no substitute: `CarMicService` and a bound car host raise it too.
- Otherwise nothing is launched. A notification (channel `phone_actions`) "Tap to open <label>" / "Tap to search for
  <query>" / "Tap to call <target>" / "Tap to play \"<name>\" in Plexamp" carries the intent as its
  `PendingIntent.getActivity`, and the result is
  `Open the phone and tap the notification to <open <label>|search for <query>|call <target>|play "<name>" in Plexamp>`.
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
- The overlay permission is only used here: `open_app`, `web_search`, `call` and `play_playlist` still need the app on screen.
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
  (`AuthCallbackService`), `FOREGROUND_SERVICE_MICROPHONE` (`CarMicService`, `WakeWordService`), `SYSTEM_ALERT_WINDOW` (Clock app launches
  from the car, §8), `com.android.alarm.permission.SET_ALARM` (required by the AOSP Clock app for its intents).
- `<uses-feature android:name="android.hardware.camera.flash" android:required="false" />`
- `<queries>`: MAIN+LAUNCHER intent (to list launchable apps), `tel:` VIEW, `tel:` DIAL, `https:` VIEW,
  `android.intent.action.SET_TIMER`, `android.intent.action.SET_ALARM` (to resolve the Clock app),
  `android.media.action.MEDIA_PLAY_FROM_SEARCH` (to resolve Plexamp for `play_playlist`, §8 — without it
  `resolveActivity` returns null on Android 11+ and the action would claim Plexamp is not installed).
- `<application android:label="Hermes Voice" android:icon="@mipmap/ic_launcher" android:roundIcon="@mipmap/ic_launcher" android:theme="@style/Theme.HermesVoice" android:usesCleartextTraffic="true" android:allowBackup="false" android:dataExtractionRules="@xml/data_extraction_rules">`
  — `usesCleartextTraffic` is needed for `http://192.168.x.x:30629` LAN URLs; https works unchanged.
- `MainActivity`: `exported="true"`, `excludeFromRecents="true"`, `launchMode="singleTop"`,
  `windowSoftInputMode="adjustResize"`, two intent-filters:
  1. `android.intent.action.MAIN` + `android.intent.category.LAUNCHER`
  2. `android.intent.action.ASSIST` + `android.intent.category.DEFAULT`
- `SettingsActivity`: `exported="false"`.
- `<application android:name=".HermesVoiceApp">` (registers `AppVisibility`, re-arms alarms, deletes old speech files).
- Services: `AuthCallbackService` (`dataSync`) and `CarMicService`, `WakeWordService` (`microphone`), all `exported="false"`;
  `HermesScreenService` (`exported="true"`, `BIND_ACCESSIBILITY_SERVICE` + `@xml/screen_accessibility`, §1d);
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
- External text (`--es prompt`) only prefills the input; auto-listen is off by default, and `ACTION_WAKE` only listens with
  the app's own one-time nonce (§1c).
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
ConversationLoop.kt    when Conversation mode listens again, end phrases (pure, JVM-tested; §1a)
SettingsActivity.kt    Settings form (also Compose): server, sign-in, agent, switches, Clock app permission
SettingsStore.kt       SharedPreferences wrapper (§2) + URL helpers + auth/session generations
AppSupport.kt          shared helpers: log tag, permission and channel checks

NativeAuth.kt          PKCE, authorize URL, loopback callback server
NativeAuthFlow.kt      application-scoped sign-in state machine
AuthCallbackService.kt dataSync foreground service while the browser sign-in runs
AuthSession.kt         access tokens: process-wide single-flight refresh, guarded against sign-out/new sign-in
HermesHttp.kt          the shared OkHttp clients
CancellableCalls.kt    cancellable HTTP calls with a response size limit
HermesClient.kt        token exchange, wsTicket, transcribe, speak, openSpeakStream, listProfiles, runTurn; TurnPreparation
AgentProfile.kt        the server's agents and the rows of the picker (pure, JVM-tested; §4a)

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
BargeInRecorder.kt     microphone while a reply is spoken: echo canceller, no audio focus (§1b)
BargeInCapture.kt      pure: the frames of a barge-in recording, from detection to the end of the utterance
BargeInDetector.kt     pure: speech over a playing reply
VoiceEndpointer.kt     pure VAD state machine
AdaptiveSpeechLevel.kt pure noise floor and speech threshold
PcmFrameAssembler.kt   pure: fixed-size frames from short reads
PcmTrim.kt             pure: cuts off non-speech before the upload (§5)
WavEncoder.kt          pure WAV encoding
CarMicService.kt       microphone foreground service for the car's phone-mic fallback

WakeWordService.kt     microphone foreground service: listens for the wake word and opens the assistant (§1c)
WakeWordCapture.kt     pure: cuts the microphone's frames into utterances
WakeWordFeatures.kt    pure MFCC extraction
WakeWordMatcher.kt     pure DTW matcher and its threshold
WakeWordStore.kt       the enrolled samples' features in an app-private file (JVM-tested)
WakeWordTraining.kt    the training row and dialog in Settings
WakeDispatch.kt        pure one-shot nonce that proves a wake launch is ours

HermesScreenService.kt accessibility service: text snapshot of the last other-app screen (§1d)
ScreenText.kt          pure: normalisation and the prompt block of a snapshot (JVM-tested)
ScreenContext.kt       the in-memory snapshot holder (JVM-tested)

SpeakStream.kt         streaming TTS: socket, AudioTrack writer, stall watchdog; SpeakStreamSession (§3.4)
SpeakableText.kt       pure: which part of the streamed reply may be spoken
SpeechFiles.kt         temp files of fetched TTS clips

HermesDeviceBlocks.kt  pure fence rules shared by parser, speech filter and display (§7)
DeviceActionParser.kt  pure action parser (§7)
DeviceActions.kt       native action executor (§8)
MediaControl.kt        pure part of media_control: command parsing, key code, result label (§8)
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
up to 1 s for the previous one to release the microphone. Recording (except barge-in, §1b) holds transient-exclusive audio focus and a spoken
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
  `AgentProfileTest`, `CancellableCallsTest`, `StreamedTextTest`, `TurnGuardTest`, `TurnTimingTest`, `UiStateTest`,
  `ConversationLoopTest`.
- Audio: `BargeInDetectorTest`, `BargeInCaptureTest`, `PcmFrameAssemblerTest`, `PcmTrimTest`, `AdaptiveSpeechLevelTest`, `RecordingControlTest`, `FocusHoldTest`,
  `SpeakStreamTest`, `SpeakableTextTest`, `SpeechFilesTest`.
- Actions: `DeviceActionGuardsTest`, `DeviceActionsRunTest`, `ActivityLaunchTest`, `MediaControlTest`,
  `ReminderStoreTest`, `ReminderTimeTest`, `ClockStoreTest`, `ClockTimeTest`.
- Wake word: `WakeWordFeaturesTest`, `WakeWordMatcherTest`, `WakeWordCaptureTest`, `WakeWordStoreTest`, `WakeDispatchTest`.
- Car (`car/`): `CarTextsTest`, `CarMicDiagnosticsTest`, `CarMicRetryTest`.

---

## 11a. Known limits and next steps

- Done: streaming TTS for spoken phone turns, interrupting speech with the mic button or by talking (§1b).
- The car still fetches one clip per reply (`POST /api/audio/speak`, `MediaPlayer`); so do typed turns.
- Transcription is not streamed: the recording is uploaded after the user stops speaking.
- After an ambiguous mid-turn failure the app cannot tell whether the request was carried out; it only says that it may
  already have been sent (§1).
- Audio that arrives much faster than it plays is cut off at the 4 MiB queue limit (about 87 s at 24 kHz mono).
- A speech provider that fails after some audio still ends with `end`, so the app cannot tell and reports it as played.
- In-app alarms cannot be listed or cancelled in the app, and in-app timers follow the wall clock.
- Not done: screen context and camera input.
- To check on a device, in a car or on a live gateway: the wake word (threshold with real voices, false wakes, battery,
  background launch), voice barge-in (echo levels, echo canceller, recording during
  playback), phone actions with `voice.concise_responses` on and off, the Clock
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
