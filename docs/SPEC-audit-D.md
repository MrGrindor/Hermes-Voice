# SPEC — audit fix D: A-08 retry can run the same request twice

One remaining audit finding: **A-08** in `<audit-report>`
("Retry can run the same request twice"). Repo `hermes-voice` (0.5.5 + audit batches A/B/C,
369 tests). Ground rules: no commit/push, no device commands, no new deps, no Gradle edits. Build+test:
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
Keep all existing tests green.

## Problem
`VoiceViewModel.retry()` calls `submitText(last)`, which sends the same prompt again as a new submission
with a fresh `submission_id`. If the earlier failure happened **after** the gateway accepted the prompt
(socket dropped mid-turn, turn timeout, empty reply), the server turn may still run/have run, so retrying
repeats side effects (e.g. timers, messages, tool actions). The gateway does not deduplicate plain
`prompt.submit` by `submission_id` (verified: only staged-attachment choice is replayed), so the client
must not auto-retry ambiguous failures. Also a retried spoken prompt is currently sent as a typed turn
(`voiceTurn=false`, POST TTS) and is not timed.

## Fix
1. `HermesException` gains `val mayHaveRun: Boolean = false` (constructor default false; existing call
   sites unchanged). Set `mayHaveRun = true` only for failures that can happen after the prompt may have
   reached the gateway:
   - `GatewayTurnRunner`: timeout waiting for the `prompt.submit` response; WebSocket error/close/timeout
     after `prompt.submit` was sent (including during `turn.awaitReply()`); the overall
     `"Hermes took too long to answer"` timeout; `"Hermes returned an empty reply"`; a `message.complete`
     failure reported by the gateway (`Run cancelled`? keep `run.failed`/`run.cancelled`/failure outcome as
     mayHaveRun=true too, since the turn reached the gateway). Errors before submit (ticket, connect,
     `gateway.ready`, capabilities, resume/create, `invalid_params` refusal, rejected submission, stopTurn
     cleanup) keep `mayHaveRun = false`. Use one clear rule: once `turn.submitting()` has run / the submit
     frame was sent, any later failure is ambiguous (`mayHaveRun = true`), except a response that proves
     rejection (`hasRpcError`/invalid_params → false).
   - `HermesClient`/`TurnGuard`/`SpeakStream` failures outside the gateway turn keep false.
2. `VoiceViewModel`:
   - On a turn failure, `canRetry` is `!e.mayHaveRun` (only confirm-not-accepted failures get the Retry
     button). When `mayHaveRun` is true, append a short honest note to the shown error, e.g.
     `"${e.message} · may already have been sent — tap the mic to ask again"` and `canRetry = false`.
   - Remember whether the failed prompt was spoken (`lastPromptSpoken`): set true in the spoken path
     (`transcribeAndRespond` → `runAgentTurn` with a non-null `timing`), false for typed. `retry()` must
     preserve that: for a spoken retry, run `runAgentTurn(last, timing = TurnTiming(SystemClock::elapsedRealtime), preparation = null)`
     on the active job (so `voiceTurn = true`, phone speak-stream is used, timing logs with rec/stt = -1,
     total = turn time); for typed retry keep `submitText` behaviour (`timing = null`).
   - Note: `retry()` is only offered when `canRetry` is true (pre-submit failures), so no duplicate
     submission can occur; do not add a Retry path for `mayHaveRun` errors.
3. Tests (`GatewayTurnRunnerTest` with `FakeGateway`):
   - pre-submit failure (e.g. `session.resume` returns a non-not-found RPC error, or the socket fails
     before ready) → thrown `HermesException.mayHaveRun == false`;
   - failure after submit (e.g. `prompt.submit` answered, then socket dropped / turn timeout with short
     `GatewayTimeouts` / empty reply) → `mayHaveRun == true`;
   - a gateway error response to `prompt.submit` itself (`hasRpcError`) → `mayHaveRun == false`.
   If `VoiceViewModel` retry logic is not unit-testable, keep it simple and note it.
4. Docs: one sentence in `docs/SPEC.md` (turn/retry section): Retry is offered only for failures known to
   precede `prompt.submit`; ambiguous mid-turn failures are never auto-resubmitted.

## Report
Files changed, test count before/after, build/test result, risks.
