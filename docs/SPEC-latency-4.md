# SPEC — latency batch 4 (v0.5.4 fix-ups): review findings on batches 1–3

Gemini's read-only review of batches 1–3 (`<latency-review-log>`) found
the issues below. Fix them in `hermes-voice` exactly as written; keep every existing test green
and add/adjust unit tests. Same ground rules as before (no commit/push, no device commands, no new deps,
no Gradle edits — the version bump to 0.5.3 already in the tree is intentional and stays).

Build+test command:
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## 1. `TurnTiming` thread-safety + mark order (review #1)

- `TurnTiming` is written/read from the main thread, `Dispatchers.IO` and the speak-stream writer thread.
  Make `mark()` and `reportOnce()` (and anything else touching `marks`/`reported`) `@Synchronized`.
  Keep the log line format unchanged.
- `SpeakStreamSession`: call `onFirstFeed()` **before** the first `feed(...)` is sent (both in the open
  path and in `onAccumulatedDelta`/`finishAndAwait`) so `tts=` can never go negative.
- Streaming turns must not lose `agent=`: do **not** call `logTiming(timing)` from the streaming
  `onStarted` callback (it can fire before `runTurn` returns, leaving `Replied` unmarked). Keep marking
  `TurnMark.PlaybackStarted` there; the existing `logTiming(timing)` after the turn's playback/fallback
  handling still logs once with `total = PlaybackStarted - Started` when playback started (or
  `now - Started` when it never did). The MediaPlayer fallback path keeps its `logTiming` in
  `onStarted` (Replied is already marked there).

## 2. `AudioTrack` end-of-stream + monotonic clock (review #2)

- Add `fun endOfStream()` to `StreamAudioSink` (implemented by `AndroidAudioTrackSink`): under its
  lock, if not released and not stopped, call `track.stop()` **without** `pause()`/`flush()` — in
  `MODE_STREAM` `stop()` is the end-of-stream signal that lets AudioFlinger render the remaining
  buffered audio. Mark it so a later `stopImmediate()`/`release()` stays safe.
- In `SpeakStream` `WriterCommand.End` (when bytes were written): measure the remaining queued frames
  **before** calling `sink.endOfStream()` (`remaining = (totalFrames - sink.playbackHeadFrames).coerceAtLeast(0)`),
  call `endOfStream()`, then wait about `remaining * 1000 / sampleRate` ms + a small margin (~150 ms),
  bounded and interruptible (poll/sleep via the injectable `sleepMs`/`clockMs`, stop-aware). Do not
  rely on `playbackHeadPosition` after `stop()` (Android resets it). With the existing JVM test sink
  keep this testable (update `SpeakStreamTest`: e.g. a short reply drains in about its audio duration,
  not the full 2 s grace; a stopped stream returns `Stopped` promptly).
- Change `clockMs` default from `System::currentTimeMillis` to a monotonic source
  (`{ System.nanoTime() / 1_000_000L }`).

## 3. Defer AudioTrack / focus / `onStarted` until the first PCM frame (review #3)

- The server can send `{"type":"start"}` then `{"type":"end"}` with zero binary frames (silent
  synthesis). Change the writer so `WriterCommand.StartAudio` only records `sampleRate`/`channels`;
  create the sink, acquire focus, call `play()`, fire `onStartFrame`, and fire `onStarted` only when the
  first non-empty `WriterCommand.Pcm` arrives. If `End`/`Fallback` arrives with no PCM: never create a
  sink/focus and never call `onStarted`; resolve to `Fallback`.
- `VoiceViewModel`: in the `else` branch of the speak-stream decision (where the POST fallback path
  runs), when `shouldSpeak` is true and the phase is still `Speaking`, reset `phase = Thinking`,
  `statusText = STATUS_PREPARING_SPEECH` before fetching TTS (mirror the `if`/Fallback branch). This
  restores the honest-state invariant when the stream ended with zero audio before `runTurn` returned.
- Add/extend a `SpeakStreamTest` case: `start` + `end` with no PCM → `Fallback`, `onStarted` never
  called, no sink/focus created.

## 4. Auth generation guard for reused prepared sockets (review #4)

- `SettingsStore`: add an auth generation counter (`private var` under `authLock`):
  - `fun authGeneration(): Long` — current value;
  - bump it whenever `clearAuth(...)` actually clears (including `clearAuth()` and the sign-out done by
    `changeServer`), and add `fun noteNewSignIn()` that bumps it and call it from
    `HermesClient.exchangeNativeCode` after tokens are saved successfully. Token refresh (`saveTokens`
    from `AuthSession`) must NOT bump it.
- `PreparedTurn`: stamp the generation at prepare time (pass it into `GatewayTurnRunner.prepare` /
  `PreparedTurn` or store it on `PreparedTurn` from `HermesClient.prepareTurn`).
- `HermesClient.isPreparedForCurrentAuth`: also reject the prepared turn when the current
  `settings.authGeneration()` differs from the stamped generation. (Fix the sign-out → sign-in as a
  different account on the same server with an empty session id hole.)
- Add a unit test for the generation helper / SettingsStore behaviour if feasible without Android
  (use `FakePreferences` like the existing `SettingsStoreAuthTest`).

## 5. `session.resume` must not overwrite a session cleared/changed meanwhile (review #5)

- Extend `SessionIdStore` with a compare-and-set:
  `fun compareAndSetSession(expected: String, newValue: String): Boolean` (updates `sessionId` and
  returns true only when the stored value still equals `expected`).
- `SettingsStore`: implement it under `authLock` (and wrap `clearSession()`/`sessionId` writes that
  matter, at least `clearSession()`, in the same lock so it cannot interleave).
- `GatewayTurnRunner.resumeSavedSession`: use `compareAndSetSession(savedSessionId, resumedId)` for the
  redirected id and `compareAndSetSession(savedSessionId, "")` for the not-found case instead of the
  unconditional assignments. A late resume can then never resurrect a cleared conversation or clear a
  newer one.
- Update test fakes (`FakeSessions` in tests) with the new method and add a regression test: a saved
  session cleared while `session.resume` is in flight is not resurrected.

## 6. Action chips appear as soon as actions finish (review #6)

- `VoiceViewModel` streaming branch: do not await `actionsDeferred` and `streamDeferred` together and
  then update. Await the actions first and update `actionResults` immediately (or in a small helper),
  while the stream/playback continues; then await the stream result. Keep cancellation/exception
  propagation correct (`coroutineScope`/`async` so a cancelled job cancels both).

## 7. Small car/UI fixes (review #8, #9)

- `CarVoiceController.startListening`: if `(carMicUnavailable || carMicRecorder == null) &&
  !CarMicService.active`, do not start `TurnPreparation` (the turn errors immediately anyway) — avoid
  the wasted token refresh / ws-ticket request. Keep the existing error state exactly as now.
- Focus loss while streaming before `runTurn` returns leaves the phone on `"Speaking…"`: add an
  optional `onFocusLost: () -> Unit = {}` hook (e.g. `SpeakStream` constructor/callback and
  `SpeakStreamSession`), invoked when the audio focus loss stops the stream. In `VoiceViewModel`,
  when the turn is still active, move the UI back to `Thinking` / `STATUS_PREPARING_SPEECH` (and stop
  claiming speaking). Do not call it for ordinary `stop()`/barge-in/cancel.

## 8. Docs

- No doc changes needed unless a comment you touch becomes wrong. Keep the review log out of the repo.

## Report

Files changed, test count before/after, build/test output, and anything still unverified without a
device (especially AudioTrack drain timing on real hardware).
