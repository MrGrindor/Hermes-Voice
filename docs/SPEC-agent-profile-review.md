# SPEC — agent picker review follow-ups (0.5.7, batch 2)

A read-only Gemini review of the agent-picker change (docs/SPEC-agent-profile.md) found no
high-severity bugs. Apply the four small fixes below; leave the rest (see "Do not change").

## 1. Guard the saved-session resume against a concurrent session change (Medium)

`GatewayTurnRunner.resumeSavedSession` reads `session.savedId` only after the connection waits and
then, on a `not_found` answer, calls `session.replace(savedSessionId, "")`. If the session changed
in the meantime (agent switch / New conversation / another surface's turn stored a new id), that
`compareAndSetSession(savedSessionId, "")` can wipe the newer session id and bump the generation
(which makes `TurnGuard` drop the in-flight turn).

Fix, in `resumeSavedSession`:
- At the top, before reading `session.savedId`: `if (!session.isUnchanged) return null`.
- Before the `not_found` wipe (`session.replace(savedSessionId, "")`), also require
  `session.isUnchanged` (same for the `resumedId` change path: only adopt a changed id when
  `session.isUnchanged`; leave the existing CAS inside `TurnSession.replace`).

Add a test: while a `session.resume` RPC is in flight the store's session changes (bump generation
via `FakeGateway`'s session store / `clearSession()`), the resume answers `4001 not_found`, and the
test asserts the newer saved session id is still stored and the turn proceeds to `session.create`.

## 2. Agent picker when signed out (Low)

`SettingsActivity`: when `!isConnected`, opening the Agent picker currently shows
"Connect to the server to see its agents" in `MaterialTheme.colorScheme.error` and a `Retry`
button that does nothing (`agentsRequest++` re-runs the effect which exits on `!isConnected`).

Fix: show the disconnected notice as a plain hint (`onSurfaceVariant`, not error) and only render
the `Retry` button when connected (`canRetry = isConnected` passed into `AgentPickerDialog`, or an
equivalent explicit flag — keep the dialog's public signature reasonable).

## 3. Agents load effect should use the current auth state (Low)

`SettingsScreen` has `LaunchedEffect(resumeSeq) { syncConnectionState(); ... }` and
`LaunchedEffect(isConnected, resumeSeq, agentsRequest) { if (!isConnected) ... else listProfiles() }`.
Both start in the same composition pass on resume, so after an external sign-in/sign-out the
agents effect can make one doomed `listProfiles()` call (or clear the list) using the stale
`isConnected`.

Fix: inside the agents effect, call `syncConnectionState()` first and then branch on
`settingsStore.hasAuth` (and use that same freshly-read value for the connected/disconnected
message), or otherwise make the effect not act on a stale flag. Do not introduce duplicate calls
of `listProfiles()` when auth did not change.

## 4. Readable error for an unavailable agent + spec accuracy (Low)

The canonical gateway answers a deleted/unserved `profile` with JSON-RPC `4001` and
`{"message": "profile_mismatch", "data": {"reason": "profile_mismatch"}}` (not `4064`; `4064` is the
legacy sidecar only). Today the app shows the raw token `profile_mismatch` in the error banner.

Fix: when a session create/resume/submit fails with `profile_mismatch` (`extractRpcError` /
wherever the message is produced), surface `Agent '<profile>' is not available on this server`
(keep the raw message for every other error). Keep the existing no-retry / no-session-wipe
behaviour for `profile_mismatch` and `4064`. Add a test for a `4001 profile_mismatch` on
`session.create` and on `session.resume` asserting: the readable message, no retry without
`profile`, and the saved session id preserved.

Docs: in `docs/SPEC-agent-profile.md` and the `docs/SPEC.md` §4a paragraph, correct the protocol
notes — a deleted/unserved profile answers `4001 profile_mismatch` (canonical) or `4064`
(legacy); `prompt.cancel` does not declare `profile` in its contract but the gateway strips a
non-empty `profile` for it (`_PROFILE_IMPLICIT`), so sending it is accepted and harmless.

## Do not change (reviewed and accepted)

- `sendProfile = false` sticking until process restart after an old gateway (same design as
  `sendVoiceTurn` / `sendOmitMessages`; documented in SPEC.md).
- The microsecond race between `HermesClient` reading `settings.agentProfile` and
  `GatewayTurnRunner` constructing `TurnSession` (self-heals: the next turn's resume gets
  `not_found` and creates a fresh session).

## Tests / build

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Report changed files, test totals, anything unverified on a device. No commit, no adb, no
`assembleRelease`.
