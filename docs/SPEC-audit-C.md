# SPEC — audit fixes, batch C: documentation sync

Bring `README.md`, `docs/SPEC.md`, `docs/SPEC-car.md` in line with the code after 0.5.5 + audit batch A/B
(`docs/SPEC-audit-A.md`, `docs/SPEC-audit-B.md`). Facts from the audit report section 7
(`<audit-report>`). No source-code changes; docs only. No
commit/push. Read the current docs and the changed code so every statement matches the tree (version
references: say 0.5.6).

## README.md
- Voice/TTS architecture: phone spoken replies stream `message.delta` text (filtered by `SpeakableText`)
  over `WS /api/audio/speak-stream` and play PCM with `AudioTrack`; `POST /api/audio/speak` + MediaPlayer is
  the fallback (and still the path for typed turns and the car).
- API/endpoint notes: add `/api/audio/speak-stream` (WebSocket, ticket via `/api/auth/ws-ticket`).
- Remove/replace stale "Known limits": "TTS is one clip per reply (no barge-in)" is no longer true —
  tapping the mic while speaking now interrupts playback and starts listening; no streaming transcribe
  remains true. Keep other limits accurate.
- Source layout / tests list: add `SpeakStream.kt`, `SpeakableText.kt`, `PcmTrim.kt`, `TurnTiming.kt`,
  `HermesDeviceBlocks.kt` (or whatever batch A named it), `TurnGuard.kt`, and their test files.
- Version/APK references: replace the stale 0.2.0 APK mention with the current version/dist file name
  pattern (`dist/hermes-voice-0.5.6.apk`) and current version where stated.
- Timers/alarms section: keep the Clock-app-first description; state the in-app fallback clearly
  (used when the Clock app cannot be launched or no handler exists; in-app timers follow the wall clock, so
  changing the phone time shifts them) and that the car path needs "Display over other apps" for Hermes
  Voice. Mention the new Settings row.
- If README mentions `voice_turn`/latency features, make sure the final state is described (timing log
  line, 750/900 ms VAD hangover, silence trim, prepared WS, `voice_turn`/`omit_messages`, gateway
  `voice.concise_responses: false` requirement for voice_turn + hermes-device).
- Security invariants/action section: mention tolerant `hermes-device` fence parsing (inline/case
  variants accepted; nested blocks inside other code fences are not executed), action/strings clamps, and
  the audit-hardened limits if README lists such details.

## docs/SPEC.md
- Auto-listen defaults: currently says ON in §1/§2 — the code and `docs/SPEC-security.md` default OFF;
  fix to off.
- Action/`web_search`: replace any `ACTION_WEB_SEARCH` wording with the actual DuckDuckGo URL behavior.
- Password/cookie login in §1–§3: keep the historical note at the top; make sure it clearly says the current
  app uses native OAuth (`SPEC-oauth.md`) and these sections are historical.
- §10 permissions list: include every manifest permission now used: INTERNET, RECORD_AUDIO,
  POST_NOTIFICATIONS, READ_CONTACTS, SCHEDULE_EXACT_ALARM, USE_EXACT_ALARM, RECEIVE_BOOT_COMPLETED,
  VIBRATE, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, FOREGROUND_SERVICE_MICROPHONE,
  SYSTEM_ALERT_WINDOW, com.android.alarm.permission.SET_ALARM, plus the `<queries>` entries.
- §11 / source layout: refresh file list to match `app/src/main/java/com/hermesvoice/` (incl. new files and
  car/ subdir) and test list summary if present.
- Behaviour sections: update to final state — latency features (timing log `turn timing: …`, 750/900 ms
  hangover, `PcmTrim` rules, `voice_turn`/`omit_messages` with invalid_params fallback, prepared WS with
  `gateway.ping` liveness check, streaming TTS phone path + stall timeout/interrupted result, `SpeakableText`,
  bounded frames/bodies/queues, tolerant `DeviceBlock` parsing/nested-fence rejection); timers & alarms via
  Clock app (`AlarmClock` intents with `EXTRA_SKIP_UI`, explicit handler resolution, chooser/no-Clock
  fallback to in-app `ClockAlarms`, overlay-permission gate for car, hint text); auth/session generation
  guards (`TurnGuard`, `sessionGeneration`); car mic retry policy; callbacks/limits.
- Security invariants: add the new guard facts (SET_ALARM + queries, tolerant parser not executing nested
  blocks, action string clamps, limits, session generation, sign-in DoS handling that drops excess
  callbacks). Keep existing invariants.
- "Known limits / ideas" and "Next": mark streaming TTS (phone) done; car still POST/MediaPlayer; update
  remaining items honestly.

## docs/SPEC-car.md
- Remove/supersede the stale "no app-projected" statement (current dependency is
  `androidx.car.app:app-projected:1.8.0`).
- Car mic retry policy (two consecutive `Unavailable` before skipping for the session; any result resets).
- Car timers/alarms set in the Clock app now when "Display over other apps" is granted; otherwise in-app
  fallback with the hint; explicit handler/chooser fallback.
- Car TTS still uses POST `/api/audio/speak` + MediaPlayer `USAGE_MEDIA` (not speak-stream).

## Report
Files changed and any facts you could not confirm from the code.
