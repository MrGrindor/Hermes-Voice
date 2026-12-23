# SPEC — latency batch 2 (v0.5.4): overlap setup with listening + honest states + parallel actions

Follows batch 1 (`docs/SPEC-latency-1.md`: timing log, `voice_turn`, `omit_messages`, 750/900 ms hangover,
PcmTrim, StopToken.onStop, cached car-mic-unavailable).

## Ground rules

Same as batch 1: repo `hermes-voice`, no commit/push, no device commands, no new deps/build edits;
build+test with
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
Never log user/reply text, transcripts, tokens or audio.

## 1. Prepare the gateway socket while the user is speaking

Goal: by the time STT returns, the WebSocket is already open, `gateway.ready` received,
`client.capabilities` sent and `session.resume`/`session.create` done, so `prompt.submit` goes out with no
setup wait. Also refreshes an expiring OAuth token and warms DNS/TLS/HTTP while listening.

- `HermesClient`:
  - Add `suspend fun warmConnection()`: runs `session.fresh()` inside `Dispatchers.IO` (proactive token
    refresh + connection warm-up). It is best-effort from the caller's view; let errors propagate so the
    caller can ignore them.
  - Add a prepared-connection type owned by the client/runner: `internal class PreparedTurn` (or similar)
    that holds the open `GatewayConnection`, the resumed/created `sessionId`, and a flag whether
    `session.create` was used. It must have a suspend/blocking `close()` and `cancel()` that are safe to
    call multiple times and from any thread. Closing an unused prepared socket is a graceful `close(1000)`;
    cancel is `socket.cancel()`.
    **Only resume an existing saved session id during prepare.** Do NOT create a new session in prepare
    (an unused prepare must not leave empty sessions); if no saved session id exists, prepare can still
    connect + await ready + send capabilities, and `session.create` happens at submit.
  - Add `suspend fun prepareTurn(): PreparedTurn` (on IO): fetch the ws-ticket and open the socket, await
    ready, send capabilities, resume the saved session (with the batch-1 `omit_messages` + fallback
    behaviour). On any failure close/cancel what was opened and throw.
  - `runTurn(...)` gains an optional `prepared: PreparedTurn? = null`. When a prepared turn is provided and
    still usable, submit on it without reconnecting/resuming; if it is missing, already closed/failed, or
    its saved session id no longer matches the store's current `sessionId` (e.g. New conversation or sign
    out during listening), fall back to the existing fresh-connection path. Ownership of `prepared` passes
    to `runTurn` (it is always closed/cancelled by the end of the turn). Keep the batch-1 behaviour when
    `prepared == null`.
- **Timing log:** with a prepared turn, call the `onConnected` callback immediately before the submit
  (so the batch-1 `ws=` field of `TurnTiming` is ~0 ms, showing the setup was overlapped). Without a
  prepared turn, keep calling `onConnected` right after resume/create as in batch 1.
- **Batch-1 code is in the tree** (`TurnTiming.kt`, `PcmTrim.kt`, `StopToken.onStop`, `GatewayTurnRunner`
  with `voiceTurn`/`onConnected`, `omit_messages` fallbacks) — build on it, do not revert or rename it.
- `GatewayTurnRunner`: refactor so the socket/ready/capabilities/resume-or-create sequence is reusable by
  prepare and by the normal `run`. Keep `run(request, promptText, onDelta, onStatus, onConnected)` working
  for existing tests/callers (it may internally call prepare + submit). All batch-1 behaviour
  (`voice_turn`, `omit_messages`, their invalid_params fallbacks, admission filtering, stopTurn, socket
  close/cancel, timeouts) must remain exactly as before.
- `VoiceViewModel.startListening()`:
  - on a configured app, start preparation concurrently with `voiceRecorder.record(...)`:
    launch an IO coroutine that calls `hermesClient.warmConnection()` then `hermesClient.prepareTurn()`,
    storing the result/cancellation in the active job scope. Never let a preparation error fail the
    speaking turn — it is simply ignored and `runTurn` connects normally.
  - when recording ends with `NoSpeech`, `Cancelled` or `Error`, cancel the preparation and close any
    prepared socket.
  - pass the prepared turn (or null on failure) into the transcript → `runAgentTurn` → `runTurn`.
  - `cancelActiveWork()`, `newConversation()` and a barge-in (`onMicTapped` while speaking) must cancel/close
    any prepared turn.
- `CarVoiceController`: same overlap in `startListening()` (prepare started when listening begins /
  recording starts; closed on NoSpeech/Cancelled/Error/cancel/close; passed to `runTurn`).
- Unit tests (FakeGateway): a prepared turn submits without a second `session.resume`; a closed/cancelled
  prepared turn makes `runTurn` fall back to a fresh connection; a prepared socket whose saved session id
  was cleared falls back; preparation failure doesn't break the turn.

## 2. Honest "Speaking…" state (phone + car)

Today both paths set `Speaking…`/`CarPhase.SPEAKING` before the TTS network request, and the phone hides
its progress bar while silent for the whole TTS fetch.

- Phone (`VoiceViewModel`): after the agent reply, while TTS is being fetched keep `phase = Thinking` and set
  `statusText = "Preparing speech…"` (progress bar keeps animating). Switch to `phase = Speaking`,
  `statusText = "Speaking…"` only when playback actually starts (`MediaPlayer.start()` in
  `setOnPreparedListener`). If TTS fails silently, the turn returns to Idle as today.
- Car (`CarVoiceController`): keep `CarPhase.THINKING` while TTS is fetched (the reply text is already on
  screen); set `CarPhase.SPEAKING` only at `mp.start()`. Set `spokenText = ""` at the same moment.
  Everything after playback (Idle transition, captions) stays as is.
- Adjust the existing timing log hook (`play` stage) to reuse the same playback-start signal.
- No unit tests required beyond keeping existing tests green; note in the report what was verified.

## 3. Run device actions in parallel with the TTS fetch

- Phone (`VoiceViewModel.runAgentTurn`) and car (`CarVoiceController.runAgentTurn`): once the reply is parsed
  (`DeviceActionParser.parse`), when there is reply text to speak and `speakReplies` is on, start the
  `hermesClient.speak(text)` fetch and the device actions concurrently (e.g. `coroutineScope { async ... }`),
  then wait for both. Actions results (`actionResults` / `actionText`) and reply text are applied exactly as
  today, and playback still starts as soon as possible after both the audio is ready and actions are done
  (or audio alone is ready — choose the simpler order that never drops an action result; do not start
  playback before actions finish if that would break the existing chip/timing expectations).
  - Cancellation must still cancel the in-flight `speak` call (`CancellableCalls` semantics preserved)
    and not leak an unhandled exception from either branch.
  - If TTS fails, actions still execute and the reply text stays (same as today).
- Keep the existing behaviour unchanged when there are no actions or speakReplies is off.
- Update/extend tests only where pure logic exists; report anything not unit-testable.

## 4. Docs

- `docs/SPEC.md` §4 or §1: one sentence that listening prepares the gateway connection and OAuth token early
  (failures fall back to connecting at submit), and that TTS/action work overlaps where safe.
- Keep doc edits minimal.

## Report

Files changed, test count before/after, build/test result, risks needing a device/car test.
