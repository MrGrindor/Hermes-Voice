# SPEC — latency batch 1 (v0.5.3): telemetry + protocol params + VAD/trim + car stop

Implied by two read-only latency reviews (Claude Opus + Gemini) and cross-checked against the gateway
(`<hermes-install>`). Implement **exactly** as written; if something is ambiguous or looks wrong, implement the
closest safe reading and flag it in your report instead of redesigning.

## Ground rules

- Repo `hermes-voice` (v0.5.2, 231 unit tests). Do **not** commit or push, do not run device/adb
  commands, do not touch files outside the repo, do not add dependencies or edit Gradle/build files.
- Build + test command (must be green before reporting, run from a clean shell):
  ```bash
  export JAVA_HOME=/path/to/jdk-17
  export PATH="$JAVA_HOME/bin:$PATH"
  cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
  ```
  Force a real run if needed: `./gradlew :app:cleanTestDebugUnitTest :app:testDebugUnitTest --no-build-cache`.
  Report the test count (was 231).
- Code style: match existing files (small direct Kotlin, comments only for non-obvious reasons, no new deps).
- Never log reply/user text, transcripts, tokens or audio — timing numbers only.
- Update the two short docs notes named in item 6.

## 1. One-line per-turn timing log (phone + car)

Purpose: make each stage visible in `logcat -s HermesVoice` without user content.

- `GatewayTurnRunner.run(...)` and `HermesClient.runTurn(...)`: add an optional callback
  `onConnected: () -> Unit = {}`. Call it **once**, right after the session has been resumed or created
  (before `turn.submitting(sessionId)`). Existing callers/tests must keep compiling (default no-op).
- Phone (`VoiceViewModel`), spoken turns only (`transcribeAndRespond` → `runAgentTurn`): build one `Log.i`
  line per spoken turn with the tag `"HermesVoice"` and exactly this shape (all values integer ms,
  `-1` when a stage did not happen):
  `turn timing: rec=<ms> stt=<ms> ws=<ms> agent=<ms> tts=<ms> play=<ms> total=<ms>`
  - `rec` = `startListening()` entry → `voiceRecorder.record(...)` returned
  - `stt` = record returned → `hermesClient.transcribe(wavBytes)` returned
  - `ws` = `runTurn` call → `onConnected`
  - `agent` = `onConnected` → `runTurn` returned
  - `tts` = start of `hermesClient.speak(text)` → audio returned (0/first byte-equivalent; -1 if no speech)
  - `play` = TTS fetched → playback actually started (MediaPlayer `start()` in `setOnPreparedListener`)
  - `total` = `startListening()` entry → playback started (or turn finished without speech)
  - Use `android.os.SystemClock.elapsedRealtime()`. Keep a small holder in the coroutine scope; no Android
    types in the logger beyond the clock if easy to isolate, but a private helper in the file is fine.
  - If there is no reply text / speech is off, log the line when the turn finishes with `tts=-1 play=-1`
    and `total` = turn finish.
  - `submitText` (typed) turns are not logged.
- Car (`CarVoiceController`): same line prefixed `car ` (`car turn timing: ...`) for the spoken car turn
  (`startListening()` entry → recording returned → transcribe → runTurn/onConnected → TTS → `mp.start()`),
  using the same `-1` rules. `onDelta`/`onStatus` unchanged.
- If a turn fails/cancels before finishing, log nothing or log only completed stages; do not throw.

## 2. Mark spoken turns as voice turns (`voice_turn: true`)

- `HermesClient.runTurn` gains `voiceTurn: Boolean = false`; `VoiceViewModel` passes `true` from the
  speech path (`transcribeAndRespond` → `runAgentTurn`), `false` from `submitText`. `CarVoiceController`
  always passes `true` (spoken).
- `GatewayTurnRunner.submitParams(...)`: when `voiceTurn` is true add `.put("voice_turn", true)` to the
  `prompt.submit` params (alongside `session_id`, `text`, `submission_id`).
- Gateway facts (verified): the current gateway accepts `voice_turn: bool` on `prompt.submit`; an older
  gateway rejects unknown params with JSON-RPC error code `4001` and message/reason `invalid_params`.
  On that specific rejection of a `prompt.submit` that carried `voice_turn`:
  - retry **once** with a fresh `submission_id` and without the `voice_turn` field, and remember for the
    lifetime of this `GatewayTurnRunner` instance not to send `voice_turn` again (it must also stay off
    for later turns on the same runner);
  - other errors and all normal failures behave as before;
  - do not fail the turn on the fallback path, and make sure the retried submit's admission/events still
    work (the first prompt was never admitted; a fresh admission is waited for; streamed text from the
    rejected attempt must not leak into the reply).
- Add unit tests in `GatewayTurnRunnerTest` (FakeGateway):
  - spoken turn: `prompt.submit` params contain `"voice_turn": true`;
  - typed turn: no `voice_turn` key;
  - gateway answers `invalid_params` (code 4001, message `invalid_params`) to the first submit → runner
    retries without the field, completes, and a second turn on the same runner also omits it.

## 3. Ask `session.resume` to omit the transcript (`omit_messages: true`)

- `resumeSavedSession`: send `{"session_id": "<id>", "omit_messages": true}`.
- The app only reads `result.session_id`. If the gateway rejects `omit_messages` with `invalid_params`
  (same detection as §2), retry `session.resume` once without the field and remember for this runner.
- Unit tests in `GatewayTurnRunnerTest`:
  - `session.resume` params contain `"omit_messages": true` when a saved id exists;
  - gateway returns `invalid_params` for the resume with the flag → retried without it, turn still succeeds,
    and later turns on the runner omit the flag.
- Do not change the not-found / other-error handling of `session.resume`.

## 4. Shorter end-of-speech hold

- `VoiceEndpointer`'s class default stays `silenceToStopMs = 1200L` (existing tests/spec rely on it).
- `VoiceRecorder`: construct `VoiceEndpointer(adaptiveLevel = level, silenceToStopMs = 750L)` (name the
  constant `SILENCE_TO_STOP_MS = 750L` in its companion; reuse the same `AdaptiveSpeechLevel` instance for
  the endpointer and for the trim in §5).
- `CarMicRecorder`: `VoiceEndpointer(adaptiveLevel = diag.level, silenceToStopMs = 900L)` (same constant
  name in its companion).
- No other VAD thresholds change. Existing `VoiceEndpointerTest` must pass unchanged.

## 5. Trim leading/trailing non-speech before upload

- New pure file `app/src/main/java/com/hermesvoice/PcmTrim.kt`:
  ```kotlin
  internal object PcmTrim {
      /** Trim leading/trailing frames quieter than [thresholdRms], keeping [preRollFrames]/[postRollFrames]. */
      fun trimFrames(frames: List<ShortArray>, thresholdRms: Double, preRollFrames: Int = 3, postRollFrames: Int = 3): List<ShortArray>
  }
  ```
  Behaviour: compute each frame's RMS with `VoiceEndpointer.computeRms`; find the first and last frame with
  RMS >= threshold; if none, return `frames` unchanged; else return the sublist from
  `max(0, first - preRoll)` through `min(size - 1, last + postRoll)` inclusive. Empty list → empty list.
  Never mutate the input. (Frames are the existing 100 ms chunks, so 3 frames ≈ 300 ms.)
- `VoiceRecorder`: on the `Decision.DONE` path (only when speech was detected), apply
  `PcmTrim.trimFrames(chunks, level.releaseThresholdRms)` before flattening. Leave the manual-Stop path
  (`finishOnStopRequest`) and all other paths untrimmed. Keep `flushRemainder()` before trimming.
- `CarMicRecorder`: on `Decision.DONE` and on the host-ended-stream path where `endpointer.speechDetected`
  is true, apply `PcmTrim.trimFrames(chunks, diag.level.releaseThresholdRms)` before flattening; other
  paths untrimmed. Keep `flushRemainder()` before trimming.
- Add `PcmTrimTest`: trims leading+trailing quiet frames; exact pre/post-roll retention; all-below
  threshold returns all frames; empty list; input not modified.

## 6. Car Stop reacts immediately + no repeated car-mic probing

- `StopToken` (`RecordingControl.kt`): allow registering listeners, thread-safe:
  - `fun onStop(action: () -> Unit)` — adds `action`; if stop was already requested, invokes `action`
    immediately (on the calling thread). `request()` invokes each registered action once, only on the
    transition to requested, and must not let a listener exception escape to the caller (catch and
    ignore/log-free). Repeated `request()` calls invoke nothing more.
  - Keep `isRequested` exactly as before.
  - Add tests in `RecordingControlTest`: listener called on `request()`; listened-after-request called
    immediately; registering twice/requesting twice doesn't double-fire unexpectedly (define: each
    registration fires at most once).
- `CarMicRecorder`: register `stop.onStop { stopOnce() }` so a Stop tap unblocks a blocked read
  immediately instead of relying on the 250 ms × 2 watchdog ticks. Keep the watchdog/`stopSeen` logic as
  a fallback; do not break the existing cancel (`stopOnCancel`) path.
- `CarVoiceController`: once `CarMicOutcome.Unavailable` is seen, remember it for the rest of this
  controller's lifetime (`private var carMicUnavailable = false`) and skip calling the car recorder on
  later turns (fall straight to the phone-mic/FGS check path). Reset only when the controller is closed.
  Do not log anything new per turn.

## 7. Docs

- `docs/SPEC.md` §4 step 5: mention `omit_messages: true` on `session.resume` (with old-gateway fallback).
- `docs/SPEC.md` §4 step 6: note `voice_turn: true` for spoken turns (with old-gateway fallback), and that
  `text` + `submission_id` are otherwise the only params.
- `docs/SPEC.md` §5: note the recorders use 750 ms (phone) / 900 ms (car) silence-to-stop while the pure
  class default stays 1200 ms, and that leading/trailing non-speech is trimmed (300 ms pre/post-roll)
  before upload.
- Keep edits to those sentences; do not rewrite the docs.

## Report

Reply with: files changed, test count before/after, the exact test command output result, and any
behaviour or platform risk that only a device/car test can settle.
