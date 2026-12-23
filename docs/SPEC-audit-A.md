# SPEC — audit fixes, batch A: gateway/protocol/parser/security hardening

Implements audit findings **A-04, A-05, A-09, A-10, A-14, A-15, A-16, A-17, A-21, A-23, I-02, I-05, I-06,
I-08** from `<audit-report>`. Read that report's detailed entries
for these IDs before starting. Repo `hermes-voice` (0.5.5, 299 tests, uncommitted).
Ground rules as usual: no commit/push, no device/network commands, no new deps, no Gradle edits.
Build+test:
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
Keep all existing tests green (update tests only where the spec intentionally changes behaviour). Never
log user/reply text, transcripts, tokens or audio.

## 1. Tolerant, shared device-block parsing + nested-fence rejection (A-05, A-16, I-06)

Current pieces disagree: `DeviceActionParser` only accepts a fence alone on its line
(`^\s*```hermes-device\s*$`), while `SpeakableText` and `showPartialReply` cut at the literal marker
anywhere, and the parser ignores outer code fences (a `hermes-device` block quoted inside another fenced
block still runs).

- Add one pure scanner (in `DeviceActionParser.kt` or a new `HermesDeviceBlocks.kt`) used by all three:
  - A **fence** is a run of >= 3 backticks. It opens a block whose info string is the text after the run,
    trimmed; it closes at the next run of >= the same length of backticks. Fences may start anywhere in
    the text (so `Done. ```hermes-device {"actions":[...]}``` ` works), not only at line start.
  - A fence is a **device block** when its info string equals `hermes-device` ignoring case and
    surrounding whitespace (allow spaces right after the backticks, e.g. ```` ``` hermes-device ````).
    Its body is everything up to the closing fence.
  - Any other fence is an **outer code block**: its whole content is skipped, so a `hermes-device` fence
    nested inside it is NOT a device block (A-16).
  - An unterminated device fence counts as a device marker with an empty/unparseable body.
- `DeviceActionParser.parse(raw)`:
  - Scan with the rules above; extract actions (same JSON parser, max 5, dedupe) from each top-level
    device block body; remove all top-level device blocks from the displayed text (keep other text,
    including ordinary code fences, unchanged); collapse 3+ newlines and trim as today.
  - `ParsedReply` gains `val unreadableDeviceBlock: Boolean = false`: true when at least one top-level
    device marker/block was found but produced no actions (bad/empty JSON, unterminated). Keep
    `text`/`actions` otherwise behaviour-compatible.
  - Existing parser tests stay green; add `DeviceActionParserTest` cases: same-line `Done. ```hermes-device
    {...}``` ` sets the timer and leaves `Done.`; case/space variants (```` ``` HERMES-DEVICE ````,
    ```` ``` hermes-device ````); unterminated block → `unreadableDeviceBlock`, marker removed from text;
    nested inside a triple-backtick outer fence and a quadruple-backtick outer fence → no actions;
    malformed JSON inside a top-level block → `unreadableDeviceBlock` and block stripped.
- `SpeakableText` (A-05/A-16): rewrite its small state machine to suppress **every** backtick-fence block
  (device blocks and ordinary code blocks) from opening backticks through the matching closing run, and
  resume passing text after the closing fence. Keep holding partial backtick runs and partial info
  (` `` ``, ```` ```her ````, case-insensitive, optional spaces after the backticks) until they can be
  decided; a non-fence backtick run (e.g. inline `` `code` `` or a run that never reaches 3) is passed
  through on `finish()`/as soon as it cannot be a fence. Update `SpeakableTextTest`: text before AND after
  an inline device block is spoken, the block itself never; outer fence containing a hermes-device fence
  is fully suppressed; split points, spacing/case variants, partial prefix at finish; ordinary code block
  suppressed.
- `VoiceViewModel.showPartialReply` (I-06): replace `substringBefore("```hermes-device")` with a shared
  helper (e.g. `DeviceActionParser.visibleReply(accumulated)`) that removes complete top-level device
  blocks and hides any in-progress/unterminated top-level device fence (including a partial opening run
  like "``" or "```herm") while leaving ordinary markdown/code fences visible. Add unit tests for the
  helper (including quoted blocks inside outer fences staying visible).
- Surface an unreadable block honestly (phone + car): when `parsed.unreadableDeviceBlock` is true and no
  action ran, add the chip `"Couldn't read the phone action"` (`ActionResult`-style: phone
  `actionResults += ...`, car `actionText`/note) — use a small string constant; tests not needed for UI.

## 2. Streaming speech: stall timeout + interrupted playback (A-04, A-09)

- `SpeakStream`:
  - Add `stallTimeoutMs: Long = 15_000L` and `endReceived` tracking. `finish()` sends `{"done":true}` and
    starts a watchdog (daemon thread, cancelled when the writer reaches a terminal state) that waits
    `stallTimeoutMs` (use the injectable `sleepMs`/`clockMs` so tests can drive it without real waits);
    on timeout while the stream is still open it enqueues `WriterCommand.End` (so partial audio drains
    and resolves; no audio resolves as `Fallback`).
  - New result value `SpeakStreamResult.Interrupted`: audio was played but the stream ended without a
    server `{"type":"end"}` frame (socket close/failure mid-reply, or the stall watchdog firing after
    audio). A clean server `end` → `Played`; nothing played → `Fallback` (still triggers the POST
    fallback). `stop()` → `Stopped`.
  - `isAlreadyFallback` stays true only for `Fallback`; `hasActiveStream` / VM logic must treat
    `Interrupted` like `Played` (no POST replay — never speak the reply twice).
- `VoiceViewModel`: on `Interrupted`, complete the turn normally but finish with
  `statusText = "Speech was interrupted"` instead of `STATUS_READY` (next user action resets it as today).
  `CarVoiceController`: on `Interrupted` set `note = "Speech was interrupted"` in the final Idle state.
- Tests in `SpeakStreamTest`: server never answers after `done` → `Fallback` once the fake clock passes
  `stallTimeoutMs` (no real sleep); PCM then stall → `Interrupted` and queued audio drained; socket close
  after PCM without `end` → `Interrupted`; clean `end` remains `Played`.

## 3. Prepared socket liveness + session/auth generation guards (A-10, A-14, A-15)

- **A-10:** Before `prompt.submit` on a **reused prepared** socket, send JSON-RPC `gateway.ping` with
  params `{}` and await its response with a 2 s timeout (`GatewayTimeouts.pingMs = 2_000L`). The gateway
  answers `{"jsonrpc":"2.0","result":{"ok":true},"id":…}` directly (`<hermes-install>/tui_gateway/ws.py:1056`).
  If the ping fails/times out, discard the prepared socket (cancel it), open a fresh connection and do
  the normal setup + submit. Never resubmit after a failed submit (only ping before submit). Make the
  default `FakeGateway` answer `gateway.ping` with `{"ok":true}` unless the test overrides it; add tests:
  healthy prepared socket → no extra connection and one ping; silent prepared socket → run falls back to
  a fresh connection and succeeds.
- **A-14/A-15 generation guards:**
  - `SettingsStore`: add a conversation-generation counter (`sessionGeneration(): Long`) bumped whenever
    `clearSession()` changes the stored id and whenever `compareAndSetSession` actually changes it (under
    `authLock`). Extend `SessionIdStore` with `fun sessionGeneration(): Long`; update test fakes.
  - `GatewayTurnRunner.resumeSavedSession(savedSessionId, startGen)`: capture the stored id and
    `sessionGeneration()` at start. After the response:
    * not-found → `compareAndSetSession(saved, "")` and return null (as today).
    * redirected id → only `compareAndSetSession(saved, resumedId)`; return the id only when the CAS
      succeeded **and** generation is unchanged, else return null (fresh session, nothing resurrected).
    * unchanged id → return it only if generation is unchanged and the stored id still equals it; else
      return null.
  - `createSession`: persist the new id only when `sessionGeneration()` is still `startGen` and the stored
    id is empty (`compareAndSetSession("", sessionId)`); the turn still uses the new id in memory either
    way.
  - `VoiceViewModel` / `CarVoiceController`: capture `settings.authGeneration()` and
    `settings.sessionGeneration()` when a turn begins (before `runTurn`). After the reply and before
    executing device actions or speaking, if either changed: abort the turn without running actions or
    speaking — phone: auth changed → `showError("Signed out — reply dropped", canRetry = false)`, session
    changed → `showIdle("New conversation started — reply dropped")`; car: `CarPhase.ERROR`/`IDLE` with
    `note` `"Signed out — reply dropped"` / `"New conversation started — reply dropped"`.
  - Tests: `SettingsStoreAuthTest` (generation bumps on clearSession/CAS, not on plain reads or failed CAS);
    `GatewayTurnRunnerTest`: session cleared during `session.create` → new id not persisted; cleared
    during resume (redirected and unchanged cases) → returns null and no id resurrected.

## 4. Bounded inputs (A-17)

- `GatewayJson.parseJsonOrNull`: also catch `StackOverflowError` → null (deep JSON).
- `GatewayConnection.onMessage(text)`: reject frames larger than `MAX_FRAME_CHARS = 4 * 1024 * 1024`
  characters — log a warning without content and fail the connection (`HermesException("Gateway frame too large")`).
- `GatewayTurn.heldEvents`: cap at 256 (drop oldest beyond that).
- `StreamedText.append`: cap accumulated text at 200_000 chars (ignore further chunks; keep UI/state intact).
- `CancellableCalls`: cap HTTP response bodies at 8 MiB (read at most limit+1 bytes; over limit →
  `HermesException("Response too large")`). Keep the call cancellable.
- `SpeakStream`: cap queued PCM bytes at 4 MiB (`MAX_QUEUED_PCM_BYTES`): if the listener would exceed it,
  stop enqueueing/close the socket and enqueue `End` so the writer drains and finishes (no unbounded RAM).
- Tests (pure/JVM units where possible): `GatewayJson` deep nesting returns null; held-events cap (emit
  >256 held events then result); `StreamedText` cap; `SpeakStream` queued-bytes cap returns a bounded
  result; HTTP body limit if testable with the existing fake call machinery.

## 5. Cancellation leaks + hung preparation (A-21, A-23)

- **A-21:** In `HermesClient.prepareTurn()` (or `GatewayTurnRunner.prepare`), after a `PreparedTurn` is
  produced, check `currentCoroutineContext().ensureActive()` before returning it from the `withContext`
  block; if the coroutine is cancelled/`withContext` throws while dispatching the result, cancel/close the
  prepared turn (`prepared.cancel()`) instead of leaking the socket. Add a focused test if feasible with
  the existing fakes (e.g. a cancelled caller around prepare); otherwise document why not.
- **A-23:** `TurnPreparation.awaitAndTake(timeoutMs: Long = 3_000L)`: wait at most `timeoutMs` for the
  preparation job (`withTimeoutOrNull`). On timeout call `close()` (cancels the job, closes any stored
  prepared socket) and return null so the turn connects fresh. Normal cancellation still rethrows after
  `close()`. Add a test with a never-finishing `prepare` and a short timeout (constructor/method param)
  returning null and closing.

## 6. Small correctness fixes (I-02, I-05, I-08)

- **I-02:** In `GatewayTurnRunner`, clear `sendVoiceTurn` / `sendOmitMessages` only when the retry without
  the field did not itself fail with `invalid_params` (the field is what the old gateway rejected). If the
  retry also fails with `invalid_params`, keep the flag enabled for future turns. Tests for both paths.
- **I-05:** `StreamedText` gains `segmentBreak()`: append `" "` only when the buffer is non-empty and its
  last char is not whitespace. In `GatewayTurn`, when a `message.delta` payload has `text: null` call
  `streamedText.segmentBreak()` (missing field/empty string unchanged). Test: `"new"` + null + `"text"`
  → `"new text"`; existing `"new "` + null + `" text"` stays `"new  text"`.
- **I-08:** `ServerUrl.requireSecureUrl` (SettingsStore.kt): reject URLs with user-info (`user@host`), a
  query (`?…`), a fragment (`#…`), or IPv4 octets with leading zeros (e.g. `010.0.0.1`), keeping all
  currently-valid forms working (scheme http/https, host, optional port, optional path). Add tests to
  `SettingsStoreUrlTest`.

## Report

Files changed, test count before/after, build/test result, and any finding that needs a device test.
Do not touch the clock-app/action files (`DeviceActions.kt`, `ActivityLaunch.kt`, `SettingsActivity.kt`,
`VoiceRecorder.kt`, `CarMicRecorder.kt`, `PcmTrim.kt`, `VoiceEndpointer.kt`, `Reminders.kt`,
`MainActivity.kt`, `NativeAuth.kt`, `Prompts.kt`) — batch B covers those.
