# Hermes Voice — security hardening pass (SPEC-security)

Two independent security reviews (Claude Code + Gemini) of v0.2.1 found the same issues. Apply these fixes
exactly. No new dependencies; do not touch gradle files/git; do not start emulators. Keep all existing tests
green (update them where the spec changes behaviour) and add the tests named below.

## S1 — `prompt` intent extra must NOT auto-submit (was: exported MainActivity auto-runs a turn)
- `MainActivity`: `EXTRA_PROMPT` no longer triggers `viewModel.submitText(...)`. Instead it **prefills the text
  input** of the assistant card; the user must tap Send (or edit). Remove `pendingPromptState` auto-submit
  `LaunchedEffect`; pass a `prefill: String?` down to `AssistantOverlay` and apply it to `inputText` once
  (`LaunchedEffect(prefill) { if (!prefill.isNullOrBlank()) { inputText = prefill; onPrefillConsumed() } }` —
  or equivalent). A prefilled prompt must NOT start listening, must NOT auto-dismiss, and must NOT send.
- README: update the automation hook wording: `--es prompt "…"` **prefills** the prompt field; the user taps
  Send (state clearly that external text is never sent automatically).

## S2 — auto-listen defaults OFF
- `SettingsStore.autoListen` default becomes `false` (setting stays; the Settings toggle still works).
- README security section: "Listen automatically" is off by default because `ACTION_ASSIST` is exported and
  any app could start it; enable it in Settings if you want hands-free listening.

## S3 — CallbackServer: validate `state` before completing; bounded reads; bounded concurrency
- `CallbackServer.awaitCallback(timeoutMs: Long, expectedState: String): CallbackResult` (new required param;
  update `NativeAuthFlow` and all tests). Keep the 300 s default timeout param if useful.
- Worker handling of a request:
  - read the request line with a bounded reader (max line ~2 KB, max total header bytes ~8 KB; do not use
    unbounded `BufferedReader.readLine()` on attacker-length input; implement a small bounded line reader or
    read into a fixed buffer until CRLF/blank line/limit).
  - `CallbackParser.parse` null (wrong path/method) → 404 text/plain, keep waiting.
  - `parsed.state != expectedState` (compare constant-time: `MessageDigest.isEqual` on UTF-8 bytes) → respond
    `400 Bad Request` (`text/html`: "Invalid sign-in state.") and **keep waiting** — do NOT complete the flow
    and do NOT surface `error`/`errorDescription` from a mismatched request.
  - state matches and `error` present → respond 200 ERROR_HTML, complete with the result.
  - state matches and `code` blank → respond 400 ("Missing authorization code."), keep waiting.
  - state matches and code present → respond 200 SUCCESS_HTML, complete with the result.
- Bound concurrent workers: at most 8 simultaneous worker threads (e.g. `AtomicInteger`/`Semaphore`); if at cap,
  close the accepted connection immediately and continue accepting. Total accepted connections per await can
  also be capped (e.g. 256) before giving up with a failure — keep it simple.
- `NativeAuthFlow`: pass `expectedState` to `awaitCallback`; the state comparison now happens in the server.
  Keep a defensive constant-time check in the flow too (treat mismatch as failure; do not inspect `error` first).
  Do not render raw `errorDescription` into any notification; message is fine in the Settings status text
  ("Sign-in failed: …").
- Tests (`CallbackServerTest`):
  - update all existing calls to the new signature;
  - `mismatchedStateIsRejectedAndKeepsWaiting`: send `GET /callback?code=x&state=WRONG` → HTTP 400, then send the
    correct state → result returned (elapsed < 3 s);
  - `errorRequiresMatchingState`: wrong-state `?error=access_denied&error_description=…` → 400 and no completion;
    then matching-state `?error=access_denied&error_description=Denied` → result with error;
  - a valid callback still returns 200 + HTML.

## S4 — Device-action hardening (prompt-injection blast radius)
- `DeviceActions.execute(action, userText: String)` — add the `userText` parameter (the turn's user utterance:
  transcript or typed text) and update the call site in `VoiceViewModel` (pass the same text that was sent to
  Hermes, before the prompt hint).
- `cancel_reminders`: execute only when `userText` explicitly asks for it — case-insensitive check for any of:
  `cancel`, `clear`, `delete`, `remove`, `stop`, `wipe`, `reset`, `dismiss`, `forget` (word-boundary or simple
  `contains`; put it in a pure, testable helper e.g. `object DeviceActionGuards { fun isExplicitCancelRequest(text: String): Boolean }`).
  Otherwise do not clear anything and return `"Not cancelled — ask again to confirm"`.
- `web_search`: always open `https://duckduckgo.com/?q=<urlencoded query>` with `Intent.ACTION_VIEW` (drop the
  `ACTION_WEB_SEARCH` path) — predictable, encoded, no URL-like query navigation.
- `Reminders`: cap the stored list at 50 entries (refuse a new reminder when full with result
  `"Too many reminders — clear some first"`), and clamp reminder `text` to 200 characters.
- Tests: `DeviceActionGuardsTest` — explicit cancel phrases true ("cancel my reminders", "Clear all reminders",
  "delete reminders", "stop my reminders"); non-explicit false ("search how to cancel my gym membership" is
  allowed to be true or false — don't test ambiguous ones; use "what reminders do I have", "set a timer",
  "remind me to call mom"); case/whitespace tolerance.

## S5 — Cleartext policy: `http://` only for literal private LAN hosts
- `ServerUrl.isPrivateHost(host)`: true only for `localhost`, `127.*`, IPv4 `10.*`, `192.168.*`, `172.16.*`–`172.31.*`,
  IPv6 `::1`, `fc00::/7` (`fc`/`fd` prefix), `fe80::/10` (`fe8`–`feb` prefix). Remove `.local` and `.ts.net`
  from the private set (they are names, not private IP literals).
- Add `ServerUrl.requireSecureUrl(raw: String): String` = `normalizeBaseUrl(raw)` plus: if scheme is `http` and
  the host is not private → throw `IllegalArgumentException("Plain http:// is only allowed for private LAN
  addresses — use https:// for <host>")`. `SettingsStore.normalizedBaseUrl()` and
  `ServerUrl.toWebSocketBaseUrl()`/`normalizedBaseUrl` users that build requests should go through it (i.e.
  `SettingsStore.normalizedBaseUrl()` calls `requireSecureUrl`; `webSocketBaseUrl()` too). Settings' URL
  validation (`persistSettings(requireValidUrl = true)` / Save) uses it, so Connect/Save/Test refuse a public
  `http://` URL with that message.
- Update Settings helper copy: "Use https:// (e.g. Tailscale Serve). Plain http:// is accepted only for private
  LAN IPs." Keep the http warning for private http.
- Update `SettingsStoreUrlTest`: `.ts.net`/`.local` no longer private; add requireSecureUrl cases: https public
  OK; http private IP OK; http `example.com` / `foo.ts.net` rejected; ws derivation for https private etc.

## S6 — OkHttp: no automatic redirects (do not re-POST bodies / downgrade)
- In `HermesClient`'s `baseHttpClient` builder add `.followRedirects(false).followSslRedirects(false)` (the audio
  and WS clients derive from it). A 3xx then surfaces as an HTTP error message through the existing error
  handling — acceptable.

## S7 — Backup / device-transfer exclusion
- Add `app/src/main/res/xml/data_extraction_rules.xml`:
  ```xml
  <?xml version="1.0" encoding="utf-8"?>
  <data-extraction-rules>
      <cloud-backup><exclude domain="root" path="." /><exclude domain="sharedpref" path="." /><exclude domain="database" path="." /><exclude domain="file" path="." /></cloud-backup>
      <device-transfer><exclude domain="root" path="." /><exclude domain="sharedpref" path="." /><exclude domain="database" path="." /><exclude domain="file" path="." /></device-transfer>
  </data-extraction-rules>
  ```
  Manifest `<application … android:dataExtractionRules="@xml/data_extraction_rules" …>` (keep allowBackup=false).

## S8 — Privacy hygiene
- Notifications: for the reminder notification (`Reminders.kt`) and the sign-in result notification
  (`AuthCallbackService.postResultNotification`), set `.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)`
  and a generic `.setPublicVersion(...)` (a NotificationCompat.Builder on the same channel with the app icon,
  title "Hermes Voice", text "Reminder" / "Sign-in updated", no personal text).
- `NativeAuthFlow`: do not log the account label/email — log `"signed in"` / `"sign-in failed"`. Logs
  record only the state/reason class, never the server's or OAuth provider's message. Notification text may still include the label (now private visibility).
- TTS temp file: delete the `tts_*.ext` file when playback completes or errors (`MediaPlayer` onCompletion /
  onError) — in `VoiceViewModel.playAudioFile`; keep the existing stale-file cleanup at start.

## S9 — README
- Security & privacy section: update for S1 (prefill only), S2 (auto-listen off by default + why), S5 (http only
  for private LAN IPs), S6/S7 (no redirects, data excluded from backup/transfer), tokens unencrypted in
  app-private SharedPreferences (accepted; sandboxed, backup/transfer excluded), Disconnect removes tokens from
  the device only (the gateway has no revoke endpoint for native tokens — they expire on their own TTL), and the
  residual prompt-injection risk (device actions capped at 5, deduped, cancel_reminders keyword-guarded, call is
  dialer-only, web_search is a fixed encoded DuckDuckGo URL; other actions still auto-run).

## S10 — Sign-in state is atomic and refreshes are guarded (v0.5.0)
- One `RefreshGate` serialises token refreshes for the whole process, however many `HermesClient`s exist.
- Server URL, tokens, account label and session id change in single `SharedPreferences` edits under one lock
  (`SettingsStore.saveTokens` / `clearAuth` / `changeServer`) and are read as one `AuthSnapshot`.
- A refresh result is stored, or a rejected refresh signs out, only while server and tokens are still the ones the
  refresh used. A late response therefore cannot undo Disconnect, reach a new server or erase a newer sign-in.
- Each request takes server and token from the same snapshot, so a token never goes to a server that did not issue it.
- Sign-in: the browser is resolved before anything starts; the result notification is posted directly from
  `NativeAuthFlow`. `AuthCallbackService` and `CarMicService` are stopped by a command that queues behind their start
  (`stopService()` before `startForeground()` crashes the app), and the Car mic switch follows
  `CarMicService.activeState`.

## Report
Changed/added files, exact test counts from `app/build/test-results/testDebugUnitTest/*.xml`, anything not done.
Do not commit, do not bump versions.
