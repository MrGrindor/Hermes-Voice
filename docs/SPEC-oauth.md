# Hermes Voice — browser OAuth (Nous Portal) connection (SPEC-oauth)

Replace the app's username/password + cookie login with a **"Connect" button that opens the system browser
for Hermes sign-in** (Nous Portal OAuth, or whatever provider the gateway shows), using Hermes's
gateway-brokered RFC 8252 native-app flow: PKCE + loopback redirect + one-time code → bearer tokens.
This was verified live against the gateway; implement it **exactly** as written.

Read `docs/SPEC.md` for the rest of the app (protocol + behaviour of turns, audio, device actions). Only the
auth layer + Settings screen change. Do not add dependencies, do not touch build files/gradle/git, do not
start emulators, do not redesign other parts.

## Why

Hermes is moving to "sign in with your Nous Portal account" for apps. The app must not store the user's
password. Instead: user enters the gateway URL, taps **Connect**, the system browser opens the gateway's
sign-in page (a provider chooser / Nous Portal login), and after sign-in Hermes redirects back to a
loopback listener inside the app; the app exchanges the one-time code for bearer tokens and stores only
those tokens.

## 1. Verified gateway contract (Hermes Agent v1.0.8)

The Webapp listener has a `webapp.public_url` (e.g. `https://<machine>.<tailnet>.ts.net`). Requests whose
`Host` doesn't match it get a 302 to the public URL for sign-in routes — so the app should be configured with
the public URL. (Everything below also works on a loopback/unified URL when no public_url is set.)

1. **Authorize (browser GET)** — open in the system browser:
   ```
   {base}/auth/native/authorize?code_challenge=<cc>&code_challenge_method=S256&redirect_uri=<urlenc http://127.0.0.1:PORT/callback>&state=<state>
   ```
   - Do **not** send a `provider` parameter. With no provider the gateway auto-selects its only interactive
     provider, or serves an HTML chooser listing its providers (e.g. "Nous Research" + "Username & Password")
     whose links re-enter the same route with `provider=…`; all parameters (challenge/state/redirect) are
     carried through. This gives the user the Nous Portal OAuth login in the browser.
   - `redirect_uri` must be a canonical loopback URL: scheme `http`, host IP literal `127.0.0.1`, no fragment,
     no userinfo, ASCII. `http://127.0.0.1:<port>/callback` passes validation. (`localhost` is rejected.)
   - The browser ends up signed in (Hermes-side session) and is redirected (302) to
     `http://127.0.0.1:<port>/callback?code=<one-time code>&state=<the app's state>`.
2. **Callback** (app's loopback HTTP server): receives `GET /callback?code=…&state=…` (or `?error=…`).
   Respond `200 OK` + tiny `text/html` page ("Signed in — you can close this tab and return to Hermes
   Voice."). Validate `state` equals the state the app generated; reject otherwise.
3. **Token exchange** (no auth header):
   `POST {base}/auth/native/token` JSON `{"code":"<code>","code_verifier":"<verifier>"}`
   → `200 {"access_token":"…","refresh_token":"…","token_type":"Bearer","expires_at":<unix seconds>,
   "provider":"basic"|"nous","user_id":"…"}`
   Errors: 400 `{"detail":"…"}` (bad/expired/replayed code, PKCE mismatch).
4. **Authenticated REST**: send `Authorization: Bearer <access_token>` on every `/api/*` call
   (`/api/audio/transcribe`, `/api/audio/speak`, `/api/audio/voice-config`, `/api/auth/me`,
   `/api/auth/ws-ticket`). No cookies anywhere. A presented-but-invalid/expired bearer returns
   `401 {"error":"unauthenticated",…}` (reason `invalid_or_expired_session`).
5. **WebSocket**: unchanged — `POST /api/auth/ws-ticket` with the bearer → `{"ticket":…}`, then
   `ws(s)://…/api/ws?ticket=…` as before.
6. **Refresh** (no auth header):
   `POST {base}/auth/native/refresh` JSON `{"refresh_token":"…","provider":"<provider>"}`
   → `200` with the same payload shape as step 3 (the refresh token **rotates** — always persist the new
   one). On an invalid/expired refresh token: `401 {"error":"session_expired","detail":"…"}`.
   Access-token TTL is 15 min on Nous Portal, 12 h on basic auth; `expires_at` is unix seconds.
7. **Account label**: `GET /api/auth/me` with bearer → `{"user_id","email","display_name","org_id","provider",
   "expires_at"}`. Use for "Connected as …".

## 2. SettingsStore — token storage (replace username/password/cookies)

Remove the `username`, `password`, `cookies` properties. Add (SharedPreferences names in quotes):
- `accessToken` ("access_token"), `refreshToken` ("refresh_token"), `tokenProvider` ("token_provider"),
  `tokenExpiresAt` ("token_expires_at", Long unix seconds; 0 = unknown), `accountLabel` ("account_label").
- `val hasAuth: Boolean` = accessToken or refreshToken non-blank.
- `isConfigured` = baseUrl non-blank **and** hasAuth.
- `clearAuth()`: empties all five auth fields + `clearSession()` (also clear legacy keys).
- `clearLegacyAuthKeys()`: remove `"username"`, `"password"`, `"cookies"` (call once from MainActivity /
  SettingsActivity start so upgrades don't leave the old password on disk). `clearSession()` stays.

## 3. New file `NativeAuth.kt`

- `object Pkce`:
  - `newVerifier(): String` — 40 random bytes from `SecureRandom`, base64url without padding (54 chars).
  - `challengeS256(verifier): String` — base64url-no-pad(SHA-256(ASCII verifier)).
  - both pure/testable.
- `data class CallbackResult(val code: String?, val state: String?, val error: String?, val errorDescription: String?)`
- `object CallbackParser`: `parse(requestLine: String): CallbackResult?` — accepts `GET /callback?… HTTP/1.1`
  (tolerate `HTTP/1.0` and trailing whitespace); returns `null` for any other method/path (e.g. `/`,
  `/favicon.ico`). URL-decode query values; read `code`, `state`, `error`, `error_description`; ignore other
  params. Pure, unit-tested.
- `object NativeAuthUrls`:
  - `buildRedirectUri(port: Int): String` = `"http://127.0.0.1:$port/callback"`.
  - `buildAuthorizeUrl(baseUrl: String, redirectUri: String, codeChallenge: String, state: String): String`
    = `"$baseUrl/auth/native/authorize?code_challenge=…&code_challenge_method=S256&redirect_uri=…&state=…"`
    (URL-encode values; **no** `provider` param).
- `class CallbackServer` (loopback HTTP listener; no Android deps so it is unit-testable):
  - `fun start(): Int` — `ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))`, returns the port.
  - `suspend fun awaitCallback(timeoutMs: Long = 300_000L): CallbackResult` (Dispatchers.IO): loop accepting
    connections until timeout (server socket `soTimeout` drives deadlines): read the request line; if
    `CallbackParser.parse` returns null → respond `404` and keep waiting (browsers ask for /favicon.ico);
    otherwise respond `200` HTML and return the result (also when `error` is present). On timeout throw
    `HermesException("Timed out waiting for browser sign-in — tap Connect to try again")` or return a
    failure — define one clear behaviour (prefer throwing a dedicated `AuthTimeoutException`).
  - `fun close()` — closes the server socket (must be safe to call from any thread and unblock the accept).
  - Writes `HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: …\r\nConnection: close\r\n\r\n…`.
- SettingsActivity keeps the server + verifier + state **in memory only**; never persist the verifier.

## 4. HermesClient changes

- Delete `login()`, all cookie handling, `extractCookieHeader`, and `HermesClientCookieTest.kt`. Keep the
  HTTP/1.1 clients and JSON helpers.
- Add a `Mutex` for refresh (single-flight: concurrent 401s must not double-refresh a rotating token).
- `suspend fun exchangeNativeCode(code: String, codeVerifier: String): TokenPayload`
  → POST `{base}/auth/native/token` (no auth header) → 200: `storeTokens(json)` then `fetchAccountLabel()`;
  non-2xx → `HermesException(detail)` (parse `detail` from JSON body or fall back to the HTTP status).
- `private fun storeTokens(json: JSONObject)` — write access_token, refresh_token (if the field is missing
  or blank keep the previous refresh token), provider, expires_at; account label is set separately from
  `/api/auth/me` (`email` if non-blank else `display_name` else `user_id`, plus `" · " + provider`) and kept
  if `/api/auth/me` fails.
- `suspend fun refreshAuth(): Boolean` — under the mutex: no refresh token → false; POST
  `{base}/auth/native/refresh` JSON `{"refresh_token":…,"provider": settings.tokenProvider}` (no auth header);
  200 → `storeTokens`, true; 400/401 → `settings.clearAuth()`, false; 503/IO → throw
  `HermesException("Could not reach server: …")` (keep tokens).
- `private suspend fun ensureFreshAccessToken()` — if `accessToken` is blank or `tokenExpiresAt` is within
  120 s of now → `refreshAuth()`; if that returns false or accessToken is still blank → throw
  `HermesException("Session expired — open Settings and tap Connect")` (message wording matters for the UI).
- `executeAuthenticated(...)`: add `Authorization: Bearer <accessToken>` (no Cookie). On HTTP 401: try ONE
  refresh (`refreshAuth()`), rebuild the request with the new token and retry once; still 401 → clearAuth()
  and throw the "Session expired — open Settings and tap Connect" error. A 401 for a **native** request is
  also worth one refresh (don't special-case paths).
- `testConnection()` → ensure fresh token, GET `/api/audio/voice-config` with bearer; return/throw so
  Settings can show "Connected as <accountLabel>" (use `/api/auth/me` to fill the label if blank).
- `transcribe`, `speak`, `fetchWsTicket`, `runTurn` keep their signatures/behaviour (they go through
  `executeAuthenticated` / `fetchWsTicket`, now bearer-authenticated).
- `fun connectionSummary(): String` = accountLabel if non-blank else "Connected".

## 5. SettingsActivity (Compose)

- Remove Username, Password fields (and the password visibility toggle).
- Keep the Server URL field + http:// warning text (adapt wording: "…your sign-in token is sent in clear
  text…").
- Connection section:
  - If connected (`settingsStore.hasAuth`): green line "Connected as <label>" + a **Disconnect** text button
    (clears auth + session, status "Not connected").
  - Else: "Not connected".
  - Primary button **Connect** (label "Reconnect" when already connected):
    1. Normalize + save the URL (show validation error if invalid; stay connected to the old tokens only if
       the URL didn't change — if the URL changes, clearAuth()).
    2. Run the flow in the composition's coroutine scope (activity-scoped so it survives the browser being
       in front): create `CallbackServer`, `start()`, `Pkce.newVerifier()`, challenge, random `state`
       (hex, 32 chars), build redirect URI + authorize URL; launch
       `Intent(Intent.ACTION_VIEW, Uri.parse(authorizeUrl))` — the **system browser** (no Custom Tabs dep);
       status "Waiting for sign-in in your browser…".
    3. Await callback; on `error` → status "Sign-in failed: <error>"; on state mismatch → "Sign-in failed
       (state mismatch)"; on timeout → the timeout message.
    4. On success: status "Signing in…", `hermesClient.exchangeNativeCode(code, verifier)` → status
       "Connected as <label>"; on `HermesException` → show its message. Always close the server in `finally`.
  - Disable Connect while a flow is in progress; show a small progress indicator.
  - If the activity is destroyed while waiting, close the server (no leak).
- Keep: Speak replies / Listen automatically switches, "New conversation", "App permissions" button, "Save".
  Include the URL + switches in "Save" as before. Remove "Save & test" (Connect replaces it) — or keep a
  small "Test connection" text button enabled when connected that calls `testConnection()` and shows the
  result; your call, keep it simple.
- On activity start call `settingsStore.clearLegacyAuthKeys()`.

## 6. VoiceViewModel / MainActivity strings

- Replace "Not configured" with "Not connected"; when not configured, MainActivity's empty-state text should
  read e.g. "Not connected — open Settings and tap Connect" with the existing "Open settings" button.
- Keep error display as-is: `HermesException.message` already surfaces ("Session expired — open Settings and
  tap Connect").
- `refreshConfiguration()` on resume already exists — make sure `isConfigured` (now URL + auth) flows through.

## 7. Tests

Delete `HermesClientCookieTest.kt`. Add (`app/src/test/java/com/hermesvoice/`):
- `PkceTest` — RFC 7636 Appendix B vector: verifier `dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk` →
  challenge `E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM`; `newVerifier()` is 43–128 chars of `[A-Za-z0-9-._~]`,
  two calls differ; challenge length 43, base64url no padding.
- `NativeAuthTest` — authorize URL has `code_challenge`, `code_challenge_method=S256`, encoded
  `redirect_uri`, `state`, and **no** `provider=`; redirect URI format `http://127.0.0.1:<port>/callback`.
- `CallbackParserTest` — `GET /callback?code=abc&state=xyz HTTP/1.1` → code/state; `?error=access_denied&
  error_description=Denied+by+user`; rejects `/`, `/favicon.ico`, `POST /callback…`; URL-encoded values;
  extra params ignored; `HTTP/1.0` accepted.
- `CallbackServerTest` — start server on loopback, `async { server.awaitCallback(5000) }`, connect with
  `java.net.HttpURLConnection` to `/callback?code=c1&state=s1`, assert the result and that the HTTP status is
  200 and the body is HTML; then a second server test: request `/favicon.ico` (404) followed by a valid
  callback (result returned). Use `kotlinx.coroutines.runBlocking` + `Dispatchers.IO` (real sockets); keep
  timeouts tight.
- Keep all other existing tests green (they don't touch auth).

## 8. Docs

- README: replace the username/password setup with: enter Server URL → **Connect** → system browser opens
  Hermes sign-in (Nous Portal OAuth or the gateway's chooser) → return to the app → "Connected as …". No
  password is stored in the app; tokens auto-refresh; Disconnect/Reconnect. Note the Server URL should be
  the gateway's public URL (e.g. `https://<machine>.<tailnet>.ts.net`) when one is configured.
- Add a short note at the top of `docs/SPEC.md` pointing to `docs/SPEC-oauth.md` for the auth layer; do not
  rewrite SPEC.md.

## 9. Report

Changed/added/deleted files, exact test summary counts from `app/build/test-results/testDebugUnitTest/*.xml`,
and anything ambiguous or not done. Do not commit, do not bump versions.
