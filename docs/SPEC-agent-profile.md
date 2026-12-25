# SPEC — Choose the agent (Hermes profile) in Hermes Voice (0.5.7)

## Goal

Let the user pick which Hermes **profile** ("agent": `default`, `work`, `home`, …) answers
their turns, from Hermes Voice Settings. Today every turn goes to the gateway's launch profile
(`default`). The gateway already multiplexes profiles; the client only has to name the profile.

## Verified wire protocol (probed against the live gateway, Hermes Agent on this host)

- `GET /api/profiles` with `Authorization: Bearer <access>` →
  `200 {"profiles": [{"name": "default", "display_name": "", "is_default": true, "model": "…", "provider": "…", "description": "…", "skill_count": 0, …}, …], "unfinished_deletes": […]}`
  (verified: returned default, work, other, home). Rows with blank `name` are skipped.
  `display_name` is often empty — fall back to `name`. The same bearer flow as
  `HermesClient.checkVoiceConfig()` (`executeAuthenticated`) works.
- Gateway WS JSON-RPC: `session.create`, `session.resume`, `prompt.submit` and
  `session.interrupt` accept an optional `"profile": "<name>"` string parameter
  (server contracts: `ProfileParams` / `SessionParams`). `prompt.cancel` does not declare
  `profile` in its contract, but the gateway strips a non-empty `profile` for it
  (`_PROFILE_IMPLICIT`), so sending it is accepted and harmless.
- A deleted/unserved profile answers `4001` with
  `{"message": "profile_mismatch", "data": {"reason": "profile_mismatch"}}` (canonical gateway) or
  `4064` (legacy sidecar).
- Verified live: `session.create` with `"profile": "work"` creates the session in the **work**
  profile's store (`ref.profile_id` = `profiles/<name>`); `prompt.submit` with
  `"profile": "work"` was answered by work's model (`deepseek…`) and `message.complete` came
  back in the normal shape.
- **Important:** after the socket is recreated, `session.resume` **without** `"profile"` on a
  non-default-profile session answers `4001 not_found`; with `"profile": "work"` it resumes
  fine. So the `profile` field must ride on `session.resume` too, not only on `session.create`.
- Omitting `profile` keeps today's behaviour (launch profile) — required for old gateways and
  single-profile hosts. Do not send `"profile": ""`.
- A session id belongs to one profile's store: resuming a session created on profile A while
  selecting profile B returns `not_found` (the app already forgets a not-found session).

## Behaviour

### Settings store (`SettingsStore`)

- New stored pref key `agent_profile` (`KEY_AGENT_PROFILE = "agent_profile"`), default `""`
  ("server default"). `var agentProfile: String`:
  - getter: stored string or `""`.
  - setter: trim; if the new value differs from the current one, also call `clearSession()`
    (a conversation belongs to the agent that ran it — switching agents starts a fresh session;
    the old conversation stays on the server). Store the value in the same locked edit.
- `changeServer()` (a different server URL) also removes `agent_profile` (profile names are
  per-server). Signing out (`clearAuth()`) on the same server **keeps** `agent_profile`.

### HermesClient

- `internal data class AgentProfile(val name: String, val displayName: String, val model: String, val isDefault: Boolean)`
  with `val label: String get() = displayName.trim().ifBlank { name }` (exact fields/visibility
  up to you; keep it in `HermesClient.kt` or `AgentProfile.kt`).
- `suspend fun listProfiles(): List<AgentProfile>` — authenticated `GET {base}/api/profiles`
  through `executeAuthenticated`; parse the `profiles` array; skip entries whose `name` is blank;
  `display_name`/`model` missing → `""`. Throw `HermesException` on non-JSON / missing array.
- `prepareTurn()` and `runTurn()` read `settings.agentProfile.trim()` and pass it to
  `GatewayTurnRunner.prepare(...)` / `GatewayTurnRunner.run(...)` as the new `profile` parameter.
  `TurnPreparation` / `PreparedTurn` flow unchanged otherwise (a `TurnPreparation` created for
  one profile must not be reused after the setting changed — `canReuse` below).

### GatewayTurnRunner / PreparedTurn / GatewayTurn

- `prepare(request, baseUrl, authGeneration, profile: String = "")` and
  `run(..., profile: String = "")`: the runner remembers the profile for that turn.
- `PreparedTurn` gains `val profile: String = ""`; `canReuse(prepared)` additionally requires
  `prepared.profile == profile` (switching agents while a turn is prepared discards the prepared
  socket and opens a fresh one).
- When `profile` is non-blank, always include `"profile": profile` in:
  - `session.create` params
  - `session.resume` params
  - `prompt.submit` params
  - the stop request params (`session.interrupt` / `prompt.cancel`, built in
    `GatewayTurn.stopRequest` — pass the profile in; when blank keep exactly today's frame)
- Older gateways: if `session.create` with `profile` answers `invalid_params` (`isInvalidParams`), the
  turn fails with `This server can't switch agents — update Hermes or choose Server default`. There
  is no silent fallback to the server's own agent. `session.resume` keeps `profile` on every attempt
  (only `omit_messages` is dropped); if all are refused, the following create raises that message.
- Any other RPC error (e.g. profile deleted → `4001 profile_mismatch`, or `4064` on the legacy
  sidecar) propagates as a normal `HermesException` — a turn failure the existing UI shows — with
  the gateway's message, except that `profile_mismatch` reads
  `Agent '<profile>' is not available on this server`.

### Settings UI (`SettingsActivity.kt`, Compose Material 3)

Add an **Agent** section on the Settings screen, between the connection/sign-in status block and
the `SwitchRow`s (same visual language as `ConnectionSection`/`ClockAppSection`):

- Row: title `Agent`, subtitle = current selection label: `Server default` when
  `settingsStore.agentProfile` is blank, else the matching profile's `label` (or the raw stored
  name if the list does not contain it). Tappable (whole row) to open the picker.
- Picker: `AlertDialog` with a `RadioButton` list:
  1. `Server default` (value `""`) — always first.
  2. One row per profile from `listProfiles()`: line 1 = `label`, line 2 (caption) = `name` +
     ` · ` + model when informative.
  - Selecting a row saves via `settingsStore.agentProfile = value`, closes the dialog, and
    updates the row label. If the new value differs from before, show a short neutral
    confirmation status (e.g. `Agent set to work — next message starts a new conversation`).
  - Data loading: fetch the list when the screen is connected (LaunchedEffect keyed on
    `isConnected` / `resumeSeq`) and again when the dialog opens if there is no list yet; show
    `Loading agents…` while in flight and an error line + `Retry` button when the fetch fails
    (dialog stays usable with `Server default` + previously loaded/stored value). Never crash or
    leave the dialog unclosable. Keep the dialog usable while the list is loading.
- No change to the main chat UI or the car screen is required; turns from every surface pick the
  setting up automatically through `HermesClient`.

### Docs / version

- Add a short "Choose the agent (profile)" subsection to `docs/SPEC.md` (protocol facts above,
  client behaviour) and mention the setting in `README.md`'s Settings list.
- Bump `versionCode` to `22` and `versionName` to `"0.5.7"` in `app/build.gradle.kts`.

## Tests (unit, no device)

Add/extend JVM tests (match existing style; `FakeGateway` + `FakePreferences` helpers exist):

1. `GatewayTurnRunnerTest`: with `profile = "work"` — `session.create`, `session.resume`,
   `prompt.submit` (spoken and typed) and the stop request all carry `"profile": "work"`;
   with `profile = ""` none of them contain a `profile` key at all.
2. Old gateway: `session.create` (and `session.resume`) answering `4001 invalid_params`
   when `profile` is present → the turn fails with the message above, never retried without it.
3. Prepared turn from profile A is not reused when the turn's profile is B (`canReuse`), and the
   fresh socket is opened instead.
4. `SettingsStore`: `agentProfile` defaults `""`; setting a different value clears the stored
   session id and bumps the session generation; setting the same value again does not clear the
   session; `changeServer` to a different URL clears `agentProfile`; `clearAuth()` keeps it.
5. `HermesClient.listProfiles()` parsing against a fake HTTP body (rows with blank `name`
   skipped, blank `display_name` falls back in `label`; malformed body → `HermesException`).
6. `HermesClient`/runner wiring: `runTurn` passes `settings.agentProfile` through (if a test
   seam exists without a network; otherwise cover via runner tests + a small pure helper).

## Build & verify (run these; required before reporting)

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Report: files changed, test count/result (`app/build/test-results/testDebugUnitTest/`), any
compiler warning you introduced, and anything you could not verify without a device.

## Constraints

- Do NOT commit, push, run any `adb`/device command, or build the release APK (`assembleRelease`
  — the parent does the release build and device test).
- One writer per tree: do not touch files outside this repository.
- Keep existing code style; do not refactor unrelated code; do not change the wire behaviour for
  the empty-profile case (byte-identical frames to today).
- Implement this spec as written; if something here conflicts with the code or the protocol,
  stop and flag it in your report rather than redesigning silently.
