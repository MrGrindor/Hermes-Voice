# Hermes Voice

An Android voice-assistant app that makes your **Hermes Agent** the phone's **default digital assistant**.

It targets **GrapheneOS** (AOSP, no Google Play Services, no Google STT/TTS): the app is a thin voice client,
and all intelligence, speech-to-text, text-to-speech and memory stay on your Hermes gateway.

![Hermes Voice assistant card](docs/screenshots/assistant-card.png)
![Hermes Voice settings](docs/screenshots/settings.png)

## What it does

- **Assistant role**: implements `android.intent.action.ASSIST`; selectable in
  **Settings → Apps → Default apps → Digital assistant app** (GrapheneOS/AOSP).
- **Voice in**: records with `AudioRecord`, energy-based end-pointing (auto-stop on silence), uploads WAV to the
  Hermes gateway's `/api/audio/transcribe` (whatever STT the gateway is configured with — e.g. local whisper).
- **Brain**: drives the real Hermes agent over the gateway WebSocket JSON-RPC protocol
  (`session.create` / `session.resume` → `prompt.submit` → `message.delta` / `message.complete`), so the
  assistant has your agent's memory, skills, tools and session history. A `hermes-voice` conversation persists
  across turns (shared with Hermes Desktop/Webapp).
- **Voice out**: `/api/audio/speak` (gateway TTS) played with `MediaPlayer`. Can be turned off in Settings.
- **Phone actions**: Hermes emits a fenced ```` ```hermes-device ```` JSON block; the app parses and executes it
  natively. A system prompt hint in every turn tells the agent which actions exist and to keep replies short.

| Action | Example utterance | What happens |
|---|---|---|
| `set_timer` | "Set a timer for 5 minutes for pasta" | In-app timer (since v0.5.2): countdown notification with Cancel, rings with the alarm sound until stopped (10 min at most) |
| `set_alarm` | "Set an alarm for 7:30" | In-app alarm (since v0.5.2) at the next 7:30, via `AlarmManager.setAlarmClock`; rings like a timer |
| `set_reminder` | "Remind me in 20 minutes to check the oven" | In-app `AlarmManager` (exact, Doze-safe) → high-priority notification |
| `cancel_reminders` | "Cancel all my reminders" | Clears pending in-app reminders |
| `open_app` | "Open Spotify" | Launches the matching launcher activity |
| `web_search` | "Search for the weather tomorrow" | Opens DuckDuckGo (`https://duckduckgo.com/?q=…`) in the browser |
| `call` | "Call 555-1234" / "Call Mom" | Opens the dialer (`ACTION_DIAL`). Contact names need Contacts permission |
| `flashlight` | "Turn on the flashlight" | `CameraManager.setTorchMode` |

Timers and alarms no longer use the system Clock app: it can only be reached by launching an activity, which
Android silently blocks while Hermes Voice is in the background (e.g. a request from the car screen). For the same
reason `open_app`, `web_search` and `call` launch directly only while Hermes Voice is on the phone's screen;
otherwise they post a notification to tap and say so ("Open the phone and tap the notification to open Spotify").
Timers, alarms, reminders and these taps all need the **Notifications** permission.

Other abilities come from Hermes itself (questions, research, calendar/email tools, notes, cron, …) — anything
the agent can do, it can answer aloud.

Text input is always available too ("Type instead…"), and an automation hook lets you **prefill** the prompt
field (the user must still tap Send — external text is never sent automatically):

```bash
adb shell am start -n com.hermesvoice/.MainActivity --es prompt "set a timer for 5 minutes"
```

## Requirements

- A reachable **Hermes Agent** gateway (v1.0.x) with the **Webapp** listener enabled (configured with Nous
  Portal OAuth or another interactive sign-in provider). Check on the Hermes host:
  ```bash
  hermes webapp --status        # e.g. "Serving at http://127.0.0.1:30629"
  ```
  The app uses these gateway endpoints (verified against Hermes Agent v1.0.8):
  `GET /auth/native/authorize` · `POST /auth/native/token` · `POST /auth/native/refresh` · `GET /api/auth/me` ·
  `POST /api/auth/ws-ticket` · `WS /api/ws` (JSON-RPC) · `POST /api/audio/transcribe` ·
  `POST /api/audio/speak` · `GET /api/audio/voice-config`.
- A way for the phone to reach that listener. When the gateway has `webapp.public_url` configured (e.g.
  `https://<machine>.<tailnet>.ts.net`), use that public URL as the app's **Server URL** so browser sign-in
  redirects work cleanly. The listener binds loopback by default, so pick one:
  - **Tailscale Serve (recommended)**: put the phone and the Hermes host on the same tailnet and run
    `tailscale serve --bg <webapp-port>` on the Hermes host (or a container that can see it). The app then uses
    `https://<machine>.<tailnet>.ts.net` — real TLS, private to your tailnet. Never use `tailscale funnel`
    (public) for this.
  - **Cloudflare Tunnel** to the Webapp port (gives an `https://…` URL without a VPN app).
  - **LAN only** (not recommended away from home): make the Webapp reachable on your LAN, e.g.
    `hermes config set webapp.host 0.0.0.0` (and optionally `hermes config set webapp.port 9120`) then restart
    the gateway; use `http://<hermes-host-ip>:<port>`. Plain `http://` is accepted only for literal private
    LAN IPs (and `localhost`), and your sign-in token travels unencrypted — Settings warns about this.
- Android 9+ (GrapheneOS on a Pixel is the target).

## Install on GrapheneOS

1. Build or take the signed APK: `dist/hermes-voice-0.2.0.apk` (or run `./gradlew :app:assembleRelease`).
2. Install it — either
   ```bash
   adb install -r dist/hermes-voice-0.2.0.apk
   ```
   or copy the APK to the phone and open it (GrapheneOS lets you install sideloaded APKs from Files).
3. Make it the default assistant: **Settings → Apps → Default apps → Digital assistant app → Hermes Voice**.
   (The long-press-home / assistant gesture and the power-button assistant shortcut will now open it.)
4. Grant permissions when asked: **Microphone** (voice input), **Notifications** (timers, alarms, reminders, tap-to-run actions), **Contacts**
   (optional, for "call <name>").
5. Open **Hermes Voice** (or the assistant gesture) → gear icon → enter **Server URL** (use the gateway's
   public URL, e.g. `https://<machine>.<tailnet>.ts.net`, when one is configured) → tap **Connect**. The
   system browser opens Hermes sign-in (Nous Portal OAuth or the gateway's provider chooser). While the
   browser is in front, Hermes Voice shows a **"Waiting for sign-in"** notification to keep the app awake in
   the background. After login, the browser briefly visits `http://127.0.0.1:<port>/callback` — that page
   (*"Signed in — you can close this tab. Hermes Voice will finish connecting automatically."*) is the
   hand-off back to Hermes Voice (Hermes requires a loopback redirect for native apps, same as Hermes
   Desktop); the app then signs in automatically and shows **Connected as …**. Tokens refresh automatically,
   and you can **Disconnect** or **Reconnect** from Settings at any time.

### Troubleshooting

- If the browser ends on a `127.0.0.1` error page, the app was stopped/frozen — reopen Hermes Voice and tap
  **Connect** again, and don't swipe Hermes Voice away while signing in.

## Usage

Trigger the assistant (long-press home / assistant gesture) and tap the mic button to speak (or enable
**Listen automatically** in Settings for hands-free listening). Speak, then pause — the
reply appears and is read aloud (if "Speak replies" is on), and requested phone actions run and show as chips.
Tap the mic to stop recording early, type instead, or tap the refresh icon for a new conversation. The card
closes automatically 6 s after an exchange that finished since you opened it with the assistant gesture.

Examples: *"Set a timer for 10 minutes"*, *"Set an alarm for 6:45 am"*, *"Remind me in an hour to call the
dentist"*, *"Open Spotify"*, *"Search for a recipe for lentil soup"*, *"Turn off the flashlight"*.

## Car (AARE / Gearslip / myCar / Android Auto)

Starting in **v0.4.0**, Hermes Voice includes a Car App Library templated tile (**Hermes**) so you can talk
to Hermes from the car screen.

- **AARE (v0.4.2, recommended)**: [AARE](https://github.com/prototux/AARE) hosts template apps and serves
  the **car microphone** to any `CarAudioRecord` app, and its **Voice assistant** setting can pick **Hermes**
  ("On the car screen, with the car's microphone"). The steering-wheel voice button (or the rail's mic
  button) then launches the Hermes tile with `Intent.ACTION_VOICE_COMMAND`, which makes the tile **start
  listening immediately** (`HermesCarSession.onCreateScreen` / `onNewIntent`): one button press → car mic →
  Hermes → spoken reply, plus phone timers/reminders. No patch, no Settings toggle. AARE's in-app **Preview
  car screen** gives hosted apps the phone's microphone, so the whole flow can be tried without a car.
  Verified on a test phone (AARE 1.6.0 preview): the rail mic button opened the tile in *Listening…*, a spoken
  phrase was transcribed correctly and answered, with the Car mic switch off.
- **Where to find it**: open the car launcher (e.g. **AARE → Apps → Hermes**, **Gearslip → Apps → Hermes**,
  or **myCar**). With AARE the voice button also opens it directly (see above).
- **Voice input**: tap **Talk** to record (and **Stop** to finish early, or **Talk** while Hermes is speaking
  to barge in), or **New chat** to start a fresh conversation.
  - **Car microphone (preferred, v0.4.1)**: when the Car App host lends the car's own microphone through
    the Car App Library (`CarAudioRecord` → `IAppHost.openMicrophone`), the tile records from it — no phone
    microphone, no Settings toggle. Gearslip does once patched with `docs/gearslip-openmicrophone.patch`
    (upstream Gearslip currently returns `null` from `openMicrophone`; the patch pipes its `CarMic` 16 kHz
    PCM to the app). Google's Android Auto supports the same API natively (for Play-installed apps).
  - **Phone microphone (fallback)**: a host that offers no car microphone falls back to the phone's
    microphone (same 16 kHz VAD recorder as the phone app). Android 11+ only lets a background app record
    when a microphone-type foreground service is already running, so in that case turn on **Car mic** in
    **Hermes Voice → Settings** before driving (a notification appears; tap **Stop** or switch it off when
    done). Without it the tile shows *Car mic off* when you tap Talk. The toggle only matters for this
    fallback path.
  - **"No sound from the car mic"**: the host's microphone stream carried only silence. In a real car
    with AARE (seen in a real car) this most likely means the car refused AARE's mic request and AARE fell back to
    the phone's mic, which Android mutes while AARE runs in the background: look for
    `AareMic: car microphone refused, using the phone's` and AARE's `no microphone foreground type` in
    `adb logcat -s AareMic AareCarApp HermesVoice`; Hermes logs one `car mic: …` summary line per attempt
    (bytes, peak, outcome). Details in `docs/SPEC-car.md` → *AARE car microphone in a real car*.
  - **Quiet car microphones (v0.4.7)**: speech detection on the car microphone adapts to the stream's noise
    floor, so quiet car mics are heard too; steady road noise alone does not count as speech. Since v0.4.8
    the phone recorder (phone app and phone-mic fallback) picks up quiet speech the same way.
- **Connection & replies**: reuses the phone app's Hermes connection (same OAuth tokens and session). Connect
  once in **Hermes Voice → Settings → Connect** on the phone and grant Microphone permission there first.
  Replies are always read aloud in the car.
- **Car audio**: hosts like AARE (without root/Shizuku) and Gearslip copy the phone's **media** audio to the
  car, so the reply plays as media speech (it ducks music while speaking and follows the car's media volume).
  If the reply is silent, check that the host's car audio is set up (AARE → **Car audio**: screen-capture
  consent or Shizuku/root). Failures are logged under the `HermesVoice` log tag.
- **Look & live captions (v0.4.3)**: on car API 7+ the screen has a header with the app icon, and
  Talk/Stop/New chat have their own icons (Stop turns red while listening). While Hermes speaks the reply,
  the Hermes row shows the words as they are spoken (word-by-word captions synced to the TTS audio,
  refreshed only when the text changes, scrolling up line by line in long replies). The three-row layout (status, You, Hermes) stays within an
  800×480 pane without scrolling.
- **Phone actions**: device actions requested by Hermes (timers, reminders, alarms, etc.) execute on the phone
  and are summarized on the car screen as a second line on the Hermes row (`✓ Timer set · Pasta · 2:00`). Only actions that
  really happened get the ✓; opening apps, searches and calls need a tap on the phone's notification instead.
- **Host allowlist**: release builds accept only the verified release signing certificates for **AARE**
  (`net.prototux.aare`, v1.6.0), **Gearslip** (`app.seb3thehacker.gearslip`) and **myCar**
  (`io.github.sirionero.mycar`) plus Google's Android Auto / Android Automotive hosts (from the Car App
  Library's sample allowlist) listed in `app/src/main/res/values/arrays.xml`. Debug builds accept all Car
  App hosts (`HostValidator.ALLOW_ALL_HOSTS_VALIDATOR`) for development and test harnesses.
  *Note*: AARE, Gearslip and myCar all declare `android.car.permission.TEMPLATE_RENDERER`, so Android
  refuses to install two of them side by side on one phone (`INSTALL_FAILED_DUPLICATE_PERMISSION`) — pick
  one host per phone.

## Security & privacy

- No Google Play Services, no Firebase, no telemetry, no analytics. No INTERNET traffic except to your Hermes URL.
- **No auto-submit from external intents**: `--es prompt "…"` only **prefills** the text input field — the user
  must tap Send (external text is never sent automatically, and a prefilled prompt never starts listening or
  auto-dismisses).
- **Listen automatically defaults OFF**: because `ACTION_ASSIST` is exported so the system can launch it, any
  app on the phone could start the activity explicitly. "Listen automatically" is off by default for this
  reason; enable it in Settings if you want hands-free listening.
- **Transport security**: use `https://` (Tailscale Serve / Cloudflare Tunnel). Plain `http://` is accepted
  only for literal private LAN IP addresses (and `localhost`) — public hosts and hostnames such as `.ts.net`
  or `.local` require `https://`. OkHttp automatic redirects (`followRedirects` and `followSslRedirects`) are
  disabled so requests are never silently downgraded or re-POSTed.
- **Token storage & disconnect**: no password is stored in the app. OAuth bearer access/refresh tokens,
  account label, saved conversation id and pending reminders, timers and alarms are stored unencrypted in the app's private
  `SharedPreferences` (accepted; sandboxed by Android, `android:allowBackup="false"`, and excluded from cloud
  backup and device-to-device transfer via `data_extraction_rules.xml`). Tokens refresh automatically.
  **Disconnect** removes tokens from the device only — the gateway has no revoke endpoint for native tokens,
  so previously issued tokens expire on their own TTL.
- **Lock-screen & temp-file hygiene**: reminder, timer, alarm, phone-action and sign-in notifications use `VISIBILITY_PRIVATE` with
  generic public lock-screen text; account labels/emails are not written to logs; TTS audio temp files are
  deleted when playback finishes or errors.
- **Prompt-injection & device-action limits**: model-emitted `hermes-device` actions are validated and bounded
  (at most 5 actions per reply, duplicates dropped, numeric ranges clamped, reminders, and timers plus alarms, capped at 50 entries and
  200 characters, unknown types ignored). `cancel_reminders` only runs when the user's actual utterance asks to
  cancel reminders ("remind me to cancel my gym membership" does not), `call` only opens the dialer (never places a call), and `web_search` always opens a fixed
  URL-encoded DuckDuckGo URL. Other device actions (timers, alarms, reminders, opening apps, flashlight) still
  auto-run on the assistant's reply — keep this residual prompt-injection risk in mind when using Hermes with
  untrusted external content.

## Development

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

- Kotlin + Jetpack Compose, minSdk 28, target/compileSdk 35. Dependencies: Compose (BOM), OkHttp, coroutines;
  JSON via `org.json` on device and a tiny pure-Kotlin parser for the device-action blocks (so the parser is
  unit-testable on the JVM).
- `docs/SPEC.md` — full wire-protocol and behaviour spec (verified live against Hermes Agent 1.0.8).
  `docs/SPEC-oauth.md` — browser OAuth (PKCE + loopback callback + bearer tokens) auth layer spec.
  `docs/SPEC-oauth-fix.md` — application-scoped sign-in flow, `AuthCallbackService` foreground service, and
  concurrent callback server fix.
  `docs/SPEC-fixes.md` — the code-review fix pass.
  `docs/SPEC-security.md` — the security hardening pass (S1–S9).
- Source layout (`app/src/main/java/com/hermesvoice/`): `MainActivity` (assist overlay UI), `VoiceViewModel`
  (state machine), `SettingsActivity`, `NativeAuth` (PKCE + loopback OAuth callback server), `NativeAuthFlow`
  (application-scoped OAuth state machine), `AuthCallbackService` (`dataSync` foreground service keeping the
  process awake during browser sign-in), `AuthSession`
  (token refresh), `HermesHttp` (shared OkHttp clients), `HermesClient` (sign-in + audio HTTP), `GatewayTurnRunner` / `GatewayTurn` (one agent turn over the WebSocket JSON-RPC),
  `VoiceRecorder` / `RecordingControl` / `FocusHold` / `VoiceEndpointer` / `PcmFrameAssembler` / `WavEncoder`
  (audio), `Prompts`, `DeviceActionParser`, `DeviceActions`, `ActivityLaunch` (launch or tap-to-run notification),
  `ClockAlarms` (+ `ClockReceiver`) and `ClockStore` (timers and alarms), `Reminders` (+ `ReminderReceiver`,
  `BootReceiver`), `ReminderStore`, `SettingsStore`.
- Tests: JVM unit tests covering PKCE / authorize URLs / loopback callback parsing & server (incl. state
  validation), device-action guards and parser (blocks, cap/dedupe, malformed/deep JSON, CRLF, unclosed
  fences), WAV header, VAD end-pointing (incl. scattered noise), PCM frame assembly for short reads, URL
  normalisation/cleartext policy, prompt contents, token refresh races, the reminder and timer/alarm stores, alarm times, recording stop/hand-over
  and audio focus bookkeeping.
- Release signing: configure your own release keystore in `keystore.properties` (gitignored — never commit the keystore or passwords). Keep it safe — losing it means future updates cannot install over yours.
- Emulator notes (for headless CI-like testing): use an AOSP `default;x86_64` image. Without KVM, run
  `ANDROID_I_WANT_MY_TCG=yes emulator -avd hv_phone -accel off -gpu swiftshader_indirect -no-window -no-audio`;
  it is slow (minutes to boot) and the virtual network may not come up — `adb reverse tcp:30629 tcp:30629` plus
  `http://127.0.0.1:30629` works as the base URL in that case. `adb root` +
  `cmd role add-role-holder android.app.role.ASSISTANT com.hermesvoice` reproduces the default-assistant role.

## Limitations / ideas

- No wake word and no on-device STT: the gateway must be reachable for each turn (reminder *delivery* is
  local and works offline once set).
- Device actions depend on the agent emitting the `hermes-device` block; occasionally a model may phrase a
  confirmation without emitting it (the reply still appears).
- Reminders, timers and alarms are stored in the app (not synced to a calendar or shown in the Clock app); they
  survive reboot via `BootReceiver`, but only ring once the phone has been unlocked after the reboot.
- A pending alarm cannot be listed or cancelled in the app yet (a running timer can, from its notification), and it
  keeps its moment in time when the phone changes time zone.
- Voice output is one clip per reply (not sentence-streamed); there is no barge-in while speaking.
- Opening an app or the dialer moves the phone away from the assistant card; press Back to return to it.
