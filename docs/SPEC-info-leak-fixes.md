# SPEC — info-leak fixes from the Claude security review (0.5.7, batch 3)

Read-only review of Hermes Voice found 0 High, 2 Medium, 5 Low. Apply the fixes below; each is a
real code reference. Run `:app:testDebugUnitTest :app:assembleDebug`; do not commit, do not use
adb, do not run `assembleRelease`.

## 1. [Medium] Sign-in failure logs must not carry the raw message

- `NativeAuthFlow.failFlow(flowId, appContext, message)`: keep `message` in
  `AuthFlowState.Failed(message)` (Settings shows it), but log a fixed line only:
  `Log.i(LOG_TAG, "sign-in failed")` — no `$message`.
- `NativeAuthFlow` callback log (`"callback received, state ok=$stateOk, error=..."`): log only
  whether an error was present (`error=${!callback.error.isNullOrBlank()}`), not the OAuth error
  code or description.
- `SettingsActivity` auth-state `Failed` branch: `Log.i(LOG_TAG, "Settings: auth state -> Failed")`
  without `${state.message}`.
- `docs/SPEC-security.md` S8: replace the "(`\"sign-in failed: <message>\"`, already fine)" claim —
  logs record only the state/reason class, never the server's or OAuth provider's message.

## 2. [Medium] Structured error detail must not be dumped as JSON

`optString` stringifies arrays/objects (a FastAPI 422 `detail` array echoes the rejected request
input, which can include tokens/codes/audio). In `GatewayJson.kt` add:

```kotlin
/** The key's value only when it is a JSON string; never an array/object dump. Capped. */
internal fun JSONObject.optStringValue(key: String, maxLength: Int = 200): String
```

(returns `""` when missing, null, or not a string; otherwise trimmed and `.take(maxLength)`).

Use it for the error text everywhere:
- `HermesClient.extractError` (`detail`, `error`, `message`)
- `GatewayJson.extractRpcError` (`message`, and `data`-derived text if it reads any)
- `GatewayTurn.kt` `errorText(payload)` (`error` object's `message` or string `error`)

When no string is found, keep the existing fallbacks (`"$fallback (HTTP $code)"`, etc.).
Tests: `detail` as array/object → fallback message; long string → capped at 200; plain string still
used; same for RPC error frames.

## 3. [Low] Phone-action notification tag must not contain the action text

`ActivityLaunch.kt`: `notify("launch:$text", NOTIFICATION_ID, notification)` — the tag can carry a
contact name / search text into `dumpsys notification`. Use a constant opaque tag (e.g.
`private const val NOTIFICATION_TAG = "phone_action"`), same id as today.

## 4. [Low] Browser-launch refusal log

`SettingsActivity.kt`: `Log.w(LOG_TAG, "Settings: browser refused to open: ${e.message}")` → log
the class name only: `e.javaClass.simpleName`.

## 5. [Low] Car screen error note must be a fixed message

`CarVoiceController.kt:275`: `note = e.message ?: "Request failed"` shows raw exception text
(hostnames, server bodies, the agent name) on the car display, and a failed run can leave partial
reply text in the message. Replace with a small internal helper (in the `car` package, unit
tested), e.g. `carErrorNote(e: Throwable): String`:

- `HermesException` whose message == `HermesClient.SESSION_EXPIRED_MESSAGE` →
  `"Sign in again on your phone"`
- message containing `HTTP <code>` (3 digits) → `"Request failed (HTTP <code>)"`
- otherwise `"Request failed"`

Never the exception's own message. Leave `RecordingResult.Error` fixed messages (e.g.
"Microphone permission needed") as they are.

## 6. [Low] "Invalid server URL" must not echo the URL

`SettingsStore.normalizeBaseUrl`: both `throw IllegalArgumentException("Invalid server URL: $raw")`
(bad input and URI parse failure) → `"Invalid server URL"` (no value). Update any test asserting
the old text.

## 7. [Low] No silent routing to another agent when the server refuses `profile`

Today, if the gateway answers `invalid_params` to a request carrying `profile`, the runner retries
without the field and the prompt silently goes to the gateway's own profile. Make it an explicit
failure instead:

- Remove the `sendProfile` flag and `profileToSend`: a non-blank `profile` is always sent on
  `session.create`, `session.resume`, `prompt.submit` and the stop requests.
- `createSession`: if a non-blank `profile` was sent and the response is `invalid_params`, do NOT
  retry without it — throw `HermesException("This server can't switch agents — update Hermes or
  choose Server default")`.
- `resumeSavedSession`: keep the `omit_messages` retry combinations but keep the profile on every
  attempt; if every attempt with a non-blank profile answers `invalid_params`, return null (the
  following create raises the message above). With a blank profile, keep today's behaviour
  (`omit_messages` fallback, remember `sendOmitMessages = false`).
- Stop requests: same profile as before (blank omitted).
- Tests: update the old-gateway tests that asserted the silent fallback — `session.create` with
  `invalid_params` for a chosen agent now fails with the message above and never creates a
  session without the field; `session.resume` with `invalid_params` + chosen agent never resumes
  without the profile and ends in that error; blank profile behaviour unchanged.
- Docs: `docs/SPEC.md` §4a and `docs/SPEC-agent-profile.md`: an older gateway that refuses the
  `profile` field fails the turn with that message (no silent fallback to the server's own agent).

## Report

Changed files, test totals from `app/build/test-results/testDebugUnitTest/*.xml`, spec conflicts,
anything not verified.
