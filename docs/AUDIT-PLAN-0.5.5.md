# Security, bug and quality audit plan — Hermes Voice 0.5.5

You are auditing the Android app **Hermes Voice** (`hermes-voice`, package `com.hermesvoice`) at
its current working tree: version 0.5.5, which includes uncommitted latency work (0.5.3–0.5.4: streaming
TTS, prepared WebSocket, VAD/trim, timing log, auth/session guards) and the Clock-app timers change
(0.5.5). The gateway side lives read-only in `<hermes-install>` (Hermes Agent; verified wire protocol in
`docs/SPEC.md`, auth in `docs/SPEC-oauth.md`, car in `docs/SPEC-car.md`).

**Read-only audit of the repository.** Do not edit, build, install or commit anything in
`hermes-voice`. The **only** file you may write is your report:
`<audit-report>` (you may write helper notes in that directory).
No device/adb commands, no network calls. Read the code; use `git diff HEAD`, `git log`, `rg`, `sed`/`cat`
for inspection only. Verify protocol claims against `<hermes-install>` sources instead of assuming.

## 0. Read first (context)

1. `docs/SPEC.md`, `docs/SPEC-oauth.md`, `docs/SPEC-car.md`, `README.md`, and the new specs
   `docs/SPEC-latency-1.md` … `docs/SPEC-latency-4.md`, `docs/SPEC-clock-app.md`.
2. `app/src/main/AndroidManifest.xml`, `app/build.gradle.kts`, `app/src/main/res/xml/*`.
3. The full uncommitted diff (`git diff HEAD`) and the new files: `PcmTrim.kt`, `TurnTiming.kt`,
   `SpeakableText.kt`, `SpeakStream.kt` (+ their tests).
4. All of `app/src/main/java/com/hermesvoice/**` (≈8k LOC). Skim tests in `app/src/test/**`.
5. Gateway references: `hermes_cli/web_routers/audio.py` (`/api/audio/*`, `speak-stream`),
   `gateway/session_controls.py` (`prompt.submit` params, `session.resume` `omit_messages`),
   `gateway/session_surface.py`, `agent/voice_turn_route.py`, `hermes_cli/web_server_chat.py`
   (`_ws_auth_ok`), `hermes_cli/dashboard_auth/routes.py` (`/api/auth/ws-ticket`),
   `hermes_cli/web_session_sockets.py` (ticket_refusal).

## 1. Security & privacy

- **Auth/token handling:** native OAuth PKCE + loopback callback server (state check, timeout, worker
  bounds, silent preconnects), token storage in private prefs, refresh rotation + single-flight
  `RefreshGate`, stale-refresh/`sameLoginAs` isolation, auth generation guard on prepared sockets
  (`SettingsStore.authGeneration`, `saveTokensForNewSignIn`), logout/`changeServer`/session expiry,
  expired-session UX. Look for races between logout/login/refresh/prepare/turn.
- **Network trust:** `ServerUrl.requireSecureUrl` (http only for literal private hosts; `.ts.net`/`.local`
  rejected), redirects off, HTTPS defaults, ws ticket URL construction/encoding, ticket/bearer reuse
  across hosts, headers on redirects, timeouts, TLS errors; any secret in URLs/logs/errors.
- **Data at rest & leakage:** SharedPreferences contents, `dataExtractionRules` / `allowBackup`,
  notification `VISIBILITY_PRIVATE`/public versions (lock-screen text leaks: reply text, labels, contacts,
  numbers), every `Log.*` call (no reply/user text, transcripts, tokens, audio, contact details),
  exception messages surfaced to UI or logs, temp TTS/clock files, cache dir usage.
- **Exported surface / intents:** `MainActivity` (exported, ACTION_ASSIST / launcher, `prompt` extra
  prefill-only, auto-listen defaults), `HermesCarAppService` (exported, HostValidator allowlist,
  debug ALLOW_ALL?), `BootReceiver` (exported), non-exported receivers/services, PendingIntent
  flags/mutability and request codes, any implicit intents to third-party apps (open_app, web_search,
  call, AlarmClock set_timer/set_alarm), `SYSTEM_ALERT_WINDOW` grant and why it is only used as a BAL gate,
  `SET_ALARM`, exact alarm permissions, FGS types and start restrictions (Android 12–16).
- **Prompt-injection / device actions:** untrusted web/tool output can induce `hermes-device` actions;
  action caps (5), dedupe, `cancel_reminders` keyword guard, validation/clamps (`open_app`, `call`,
  `web_search`, `set_timer`, `set_alarm`, reminders), no arbitrary URLs/intents, destructive actions,
  actions executed when app backgrounded/from car, BAL honesty (never report success for a silently
  blocked launch). Check the new clock-app launch does not leak an implicit-intent hijack or report
  success when blocked/failed.
- **WebSocket/server boundary:** server→client requests rejected (-32601), malformed/huge/odd JSON frames
  (DoS/memory), base64 audio decode blowups, `SpeakableText` must never leak a partial/downloading
  `hermes-device` block or speak device JSON; `message.complete` failure parsing; untrusted `error`
  text shown/logged.

## 2. Correctness, races & resource lifecycles

- **Gateway layer:** `GatewayTurnRunner`, `GatewayConnection`, `PreparedTurn`, `TurnPreparation`,
  `GatewayTurn`, `GatewayJson`, `HermesClient` — state machine, locking, idempotent close/cancel, event
  admission filtering, `voice_turn`/`omit_messages` fallbacks (only on `4001 invalid_params`), retry
  submission_id handling, prepared-socket reuse checks (session id + base URL + auth generation), socket
  failure/timeout/cancel paths at every await, `stopTurn` bounds, leaks of sockets/coroutines.
- **Auth/session:** `AuthSession`, `RefreshGate`, `SettingsStore` locks, `compareAndSetSession`,
  clearing/changing session while a resume is in flight, late responses.
- **Audio/VAD/TTS phone path:** `VoiceRecorder` (read loop, stop/cancel/focus-loss, MicGate),
  `AdaptiveSpeechLevel` + `VoiceEndpointer` (quiet speech, noise, short commands, 15 s cap, false
  triggers/cutoffs), `PcmTrim` (pre/post-roll, all-quiet, partial frames), `WavEncoder`,
  `SpeakableText` (all split points, unclosed fence, inline code, fence not first, case), `SpeakStream`
  (protocol frames, odd-length PCM carry, AudioTrack create/play/write/drain/endOfStream/stop, focus
  loss, thread cleanup, short replies/Bluetooth, sample rates/channels, buffer sizing, `Played` vs
  `Fallback` vs `Stopped`), `SpeakStreamSession` (open race, late open, early deltas, fallback, stop),
  `VoiceViewModel` phase/status/action-chip state machine, cancellation at each await, double-speak risk,
  timing log (`TurnTiming` locking/field order, no content).
- **Car path:** `CarVoiceController`, `CarMicRecorder` (watchdog, `CarAudioRecord` EOF, StopToken
  listener, AdaptiveSpeechLevel, cache of `Unavailable`), phone-mic fallback FGS rule, MediaPlayer
  captions, `USAGE_MEDIA` requirement, BAL clock launch gating, onNewIntent/barge-in, template constraints.
- **Device actions & clock/reminders:** `DeviceActionParser` (malformed JSON, multiple blocks, huge
  input, unclosed fence), `DeviceActions` (clock-intent extras/SKIP_UI, fallback + hint, SecurityException,
  label clamps, contacts query, launcher intents, flashlight), `ClockAlarms`, `ClockStore`,
  `ClockReceiver`, `Reminders`, `ReminderReceiver`, `BootReceiver`, `ReminderStore`, `ActivityLaunch`,
  `launchOrOffer`, notification channels/IDs/tags, exact-alarm behavior, boot re-arm.
- **UI/lifecycle:** `MainActivity` (ASSIST lifecycle, auto-dismiss, prefill, permission flows, edge
  cases), `SettingsActivity` (Connect flow, browser launch, overlay permission row/resume refresh,
  coroutine scopes), `NativeAuthFlow`, `AuthCallbackService`, `CarMicService`.

## 3. Platform, build, tests, docs

- **Platform:** API 28–35/36 (Android 16 and GrapheneOS test devices, no GMS/Play Services), permission
  model changes, FGS background start limits, notification permission, exact alarms, BAL/overlay,
  `usesCleartextTraffic`, predictive back/edge-to-edge, 16 KB pages (no native code), car hosts
  (AARE/Gearslip) constraints and allowed-host fingerprints.
- **Build/config:** dependencies (no GMS/Firebase), release minification/signing config, lint config,
  manifest/application class (`HermesVoiceApp`), data extraction rules, resources for every screen.
- **Tests:** coverage gaps for the risky code above (ViewModel, CarVoiceController, DeviceActions,
  ClockAlarms, SettingsActivity, AudioTrack/WebSocket integration); fake fidelity vs real gateway;
  flaky/time-dependent tests.
- **Docs:** `README.md` and `docs/SPEC*.md` claims vs code (latency behaviour, timing log format, clock
  app vs in-app fallback, overlay permission requirement, security invariants, "accepted residuals").
- **Performance/battery:** main-thread work, idle prepared/WS sockets per press, per-delta work,
  AudioTrack/thread churn, polling loops, notification churn, large allocations.

## 4. Scenario red-team (walk the code for each)

1. Malicious/compromised gateway: huge frames, odd JSON, `text: null`, repeated `message.complete`,
   `fallback` mid-stream, socket close mid-reply, `speak-stream` with `start`/`end` no PCM, sample rate 0.
2. Malicious local app: ACTION_ASSIST / ASSIST launches, exported activity extras, forged broadcasts to
   exported receiver, car host binding, pending intents.
3. Prompt injection: reply text with `hermes-device` block inside markdown/other fence, multiple blocks,
   action-only reply, device action while streaming speech is active, `voice_turn` reply shapes.
4. Races: cancel at each await; barge-in while streaming; focus loss mid-reply; token refresh during
   prepare/STT/turn; logout or server change during prepare; New conversation during resume; resume
   redirect vs clearSession; boot with pending clocks/reminders; double Stop tap; rapid Talk.
5. Limits: max 15 s recording, 5 actions, 50 reminders/clock entries, huge labels, unicode, long replies.

## 5. Report format (write to `<audit-report>`)

- Header: audited tree state (HEAD + uncommitted summary), scope, method (static review, no build/device).
- **Findings table** sorted by severity (Critical / High / Medium / Low / Info) and likelihood, then
  detailed entries. For each finding:
  - ID, severity, category (Security / Correctness / Lifecycle / Crash / Privacy / Car / UX / Build /
    Docs / Tests / Perf)
  - Title
  - Exact location `path:line` (current working tree; verify line numbers)
  - Root cause / evidence (short code quote where useful)
  - Trigger / attack scenario and preconditions; real impact
  - Minimal, concrete fix (and whether it needs a test / device test)
  - Effort (S/M/L), confidence (high/med/low), verified-by-reading vs unverified
- **"Ruled out / checked and fine"** list (1 line each, so fixes aren't re-litigated).
- **"Needs device/car verification"** list.
- **Docs/test gaps** list.
- Keep it evidence-based: no speculative findings without a code path; mark uncertainty explicitly.
- Final chat response: short summary with the top findings and the report path.

Be adversarial but fair — report real bugs and security weaknesses in priority order; avoid style nits,
and do not propose rewrites. Also flag anything that contradicts the documented security invariants.
