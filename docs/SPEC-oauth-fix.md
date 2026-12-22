# Hermes Voice — fix: OAuth callback lost while the browser is in front (SPEC-oauth-fix)

## What actually happened (diagnosis, from the gateway's auth log + code review)

On the phone (v0.2.0): the browser opened `/auth/native/authorize`, the user picked **Nous Research**, logged in
at Portal, and the gateway logged `login_success` + `native_code_issued` at 20:47:01 — i.e. it 302'd the browser
to `http://127.0.0.1:<port>/callback?code=…&state=…`. **No `native_token_success` followed**, so the app never
received the callback. The Settings activity's coroutine + `CallbackServer` live inside the activity's
composition scope, and while the browser is in the foreground the app process is a *cached* background process —
Android 12+ (the cached-app freezer, aggressive on GrapheneOS) freezes it after ~10–30 s, so its loopback
listener stops answering (the browser shows "127.0.0.1 … can't be reached / took too long"), and any activity
recreation closes the server (`onDestroy`). The basic-password path is fast enough not to hit the freeze; Nous
Portal login takes long enough to hit it.

Fix: move the whole pending sign-in (loopback server + state + code exchange) into an **application-scoped
flow** kept alive by a short-lived **foreground service** while waiting for the browser, so the process is not
frozen and activity recreation doesn't kill it. Also make the callback server robust to browsers' speculative
connections. Keep the loopback flow (Hermes requires `http://127.0.0.1:<port>/callback` for native apps — same
as Hermes Desktop); the API contract in `docs/SPEC-oauth.md` does not change.

Do not add dependencies, do not touch build files/gradle/git, do not start emulators. Keep all existing tests
green; add the tests listed below.

## 1. New `NativeAuthFlow.kt` — application-scoped sign-in state machine

```kotlin
sealed interface AuthFlowState {
    data object Idle : AuthFlowState
    data class Waiting(val port: Int) : AuthFlowState
    data object Exchanging : AuthFlowState
    data class Succeeded(val label: String) : AuthFlowState
    data class Failed(val message: String) : AuthFlowState
}

object NativeAuthFlow {
    val state: StateFlow<AuthFlowState>            // initial Idle
    fun isActive(): Boolean                        // Waiting or Exchanging
    fun begin(context: Context, baseUrl: String): String   // returns authorize URL to open in the browser
    fun cancel(context: Context)
    fun reset()                                    // terminal Succeeded/Failed -> Idle (UI consumed it)
}
```

- `begin`: cancel any in-flight flow first; create `CallbackServer` → `start()` (port); `Pkce.newVerifier()`,
  `challengeS256`, `Pkce.newState()`; `NativeAuthUrls.buildRedirectUri(port)` / `buildAuthorizeUrl(baseUrl, …)`;
  set `state = Waiting(port)`; start `AuthCallbackService.start(appContext)`; launch the wait+exchange in an
  **application-level** `CoroutineScope(SupervisorJob() + Dispatchers.IO)` owned by the object; return the
  authorize URL. Keep verifier + state in private fields only (memory only, never persisted, not logged).
- Coroutine: `server.awaitCallback(timeoutMs = 600_000)` → if `error` → `Failed("Sign-in failed: …")`; if
  `state != expected` → `Failed("Sign-in failed (state mismatch)")`; if code blank → `Failed("Sign-in failed
  (missing authorization code)")`; else state `Exchanging` → `HermesClient(SettingsStore(appContext))
  .exchangeNativeCode(code, verifier)` → `Succeeded(client.connectionSummary())` (label = `accountLabel`).
  Call `AuthCallbackService.finish(appContext, success, label)` on both outcomes. `finally`: `server.close()`,
  clear private verifier/state. Any exception → `Failed(message)` (keep AuthTimeoutException message).
  Cancellation (from `cancel()`) → no state overwrite beyond what cancel() sets.
- `cancel`: cancel job, close server, `state = Idle`, `AuthCallbackService.stop(appContext)`.
- `reset`: if state is Succeeded/Failed → Idle; otherwise no-op.
- Logging (helps device debugging): `Log.i("HermesVoice", …)` on begin ("sign-in started, port=…"), callback
  received ("callback received, state ok=true/false, error=…"), exchange start, success ("signed in as …") and
  failure (message). Never log code/verifier/tokens.

## 2. New `AuthCallbackService.kt` — foreground service that keeps the process unfrozen while waiting

- Manifest: add
  `<uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>` and
  `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC"/>`, and inside
  `<application>`: `<service android:name=".AuthCallbackService" android:exported="false"
  android:foregroundServiceType="dataSync" />`.
- `onStartCommand`:
  - `ACTION_START` (default): ensure notification channel `auth` ("Sign-in", IMPORTANCE_LOW, no sound);
    `startForeground(NOTIF_WAITING, notification)` — small icon `R.drawable.ic_stat_voice`, title
    "Hermes Voice", text "Waiting for sign-in in your browser…", ongoing, `setSilent(true)`, contentIntent →
    `SettingsActivity` (PendingIntent.getActivity, FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT). Must call
    `startForeground` unconditionally (wrap channel/notification creation in try/catch SecurityException).
    Return `START_NOT_STICKY`.
  - `ACTION_FINISH` (extras: `success: Boolean`, `label: String?`): if success → `stopForeground(STOP_FOREGROUND_REMOVE)`,
    then post a normal auto-cancel notification (channel `auth_result`, importance DEFAULT) "Signed in — tap to
    return to Hermes Voice" (or "Signed in as <label>") with contentIntent → SettingsActivity; then `stopSelf()`.
    If failure → `stopForeground(STOP_FOREGROUND_REMOVE)` + `stopSelf()` (no notification).
- Static helpers: `start(context)` → `ContextCompat.startForegroundService(context, Intent(context, …).setAction(ACTION_START))`;
  `finish(context, success, label)` → `context.startService(Intent(...).setAction(ACTION_FINISH)…)` (service is
  already running; wrap in try/catch IllegalStateException if it isn't); `stop(context)` → `context.stopService(...)`.
- Do not reference the flow in a way that leaks the activity; the singleton owns the flow.

## 3. `CallbackServer` (NativeAuth.kt) — must not stall on speculative connections

Current loop accepts one connection and reads it synchronously, so a browser preconnect (socket opened, nothing
sent) can delay the real callback by up to 5 s per connection, and multiple parallel Chrome connections are
serialized. Change `awaitCallback` to:
- overall deadline from `timeoutMs`; accept loop uses `soTimeout` to the deadline; for every accepted socket,
  handle it on its own worker thread (`kotlin.concurrent.thread` or an executor) — read the request line with a
  short per-connection read timeout (~3 s), drain headers, respond 404 for non-`/callback` requests and keep
  waiting; for a valid `/callback` request respond 200 HTML and complete a shared `CompletableDeferred<CallbackResult>`;
  the accept loop returns the deferred's value (or throws `AuthTimeoutException` / `CancellationException` on
  deadline/close). A silent/preconnect connection must not block other connections or the result. Close the
  socket for a completed flow. `close()` must unblock everything and be idempotent (worker threads must not
  crash on a closed socket).
- Improve `SUCCESS_HTML` copy: "Signed in — you can close this tab. Hermes Voice will finish connecting
  automatically." (and an `<h1>` heading is fine; keep it small inline HTML, no external resources).
- Tests (`CallbackServerTest`): add
  - `idleSpeculativeConnectionDoesNotBlockValidCallback`: open socket 1, send nothing; in parallel open socket 2
    and send `GET /callback?code=c2&state=s2 HTTP/1.1`; `awaitCallback(5000)` returns the c2/s2 result within a
    couple of seconds (assert elapsed < 3000 ms), status 200.
  - keep the existing tests green (adjust them if the response/flow changed).

## 4. `SettingsActivity` — use `NativeAuthFlow`, no activity-owned server

- Remove `activeCallbackServer`, `onRegisterServer`, `onDestroy` server close, and the local
  `CallbackServer`/PKCE/await/exchange code. `onOpenBrowser` stays (launch `Intent.ACTION_VIEW`).
- Collect `NativeAuthFlow.state` (`collectAsStateWithLifecycle`). Derive:
  - `connecting = state is Waiting || state is Exchanging`
  - status line: Waiting → "Waiting for sign-in in your browser…" with supporting text
    "Your browser will return to Hermes Voice automatically. Keep the app in the background until it finishes."
    (do not print 127.0.0.1/port in the UI copy); Exchanging → "Signing in…"; Succeeded → "Connected as <label>"
    (green) + `syncConnectionState()`; Failed → the failure message.
  - On entering the composition, if state is Succeeded or Failed from a previous run, show it once and call
    `NativeAuthFlow.reset()` after displaying (or simply derive final status; avoid getting stuck in Succeeded
    showing "Reconnect" disabled — `connecting` is false for terminal states so Connect is enabled again).
  - When `state` becomes Succeeded, clear the saved Hermes `session_id`? No — keep it (same gateway); just sync.
- Connect button: on tap → `persistSettings(requireValidUrl = true)`, then
  `val url = NativeAuthFlow.begin(applicationContext, settingsStore.baseUrl)` and
  `try { onOpenBrowser(url) } catch (ActivityNotFoundException) { NativeAuthFlow.cancel(applicationContext);
  status = "No browser app found to open sign-in" }`. Do not launch the browser again on recomposition/resume.
- While Waiting show a "Cancel sign-in" TextButton → `NativeAuthFlow.cancel(applicationContext)`.
- Disconnect: `NativeAuthFlow.cancel(applicationContext)` then existing clearAuth/session logic.
- Keep "Test connection" as is. Keep onResume sync.
- `Log.i("HermesVoice", …)` in Settings on connect tap and on state changes (no secrets).

## 5. README

- Settings/Connect section: mention the app shows a "Waiting for sign-in" notification while the browser is in
  front, and that after login the browser briefly visits `http://127.0.0.1:<port>/callback` — that page
  ("Signed in — you can close this tab…") is the hand-off back to Hermes Voice (Hermes requires a loopback
  redirect for native apps, same as Hermes Desktop); then the app signs in automatically.
- Troubleshooting: "If the browser ends on a 127.0.0.1 error page, the app was stopped/frozen — reopen Hermes
  Voice and tap Connect again, and don't swipe Hermes Voice away while signing in."

## 6. Report

Changed/added files, exact test counts from `app/build/test-results/testDebugUnitTest/*.xml`, and anything you
couldn't do. Do not commit; do not bump versions.
