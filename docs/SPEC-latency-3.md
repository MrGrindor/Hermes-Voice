# SPEC — latency batch 3 (v0.5.4): streaming TTS for the phone path

Builds on batch 1+2 (timing log `TurnTiming`/`TurnMark`, `PreparedTurn`, `TurnPreparation`,
`fetchTtsFileSafely`/`playTtsFileSafely`, `Prompts`). Repo `hermes-voice` (0.5.3, 257 tests).

## Ground rules

Same as before: no commit/push, no device commands, no new dependencies, do not edit Gradle/build files
(version stays 0.5.3 for now), match existing style, never log reply/user text, transcripts or tokens.
Build+test:
```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## Goal (phone only this batch)

Speak the reply as it streams, instead of waiting for `message.complete` + one `POST /api/audio/speak`
clip + MediaPlayer. The gateway already implements `WS /api/audio/speak-stream` (verified in
`<hermes-install>/hermes_cli/web_routers/audio.py:678`):

- Auth: an ordinary unnamed ticket from `POST /api/auth/ws-ticket` opens it — connect to
  `{wsBase}/api/audio/speak-stream?ticket=<urlencoded>` (same ticket call as `/api/ws`, one ticket per
  socket). A 4401/4403 close, 404 or any open failure means fall back.
- Client → server text frames: `{"text":"<chunk>"}` (incremental), `{"done":true}` when the reply is
  complete, `{"stop":true}` for barge-in.
- Server → client: `{"type":"start","sample_rate":N,"channels":1}` sent immediately before the first
  binary frame; binary frames are raw little-endian int16 mono PCM at `sample_rate`; then
  `{"type":"end"}`; or `{"type":"fallback","error":"..."}` when synthesis produced no audio. Server
  cuts sentences itself and strips markdown.

Car path (`CarVoiceController`) and typed text turns stay on the existing `POST /api/audio/speak` +
MediaPlayer path this batch — do not change them.

## 1. Pure filter: `SpeakableText` (`app/src/main/java/com/hermesvoice/SpeakableText.kt`)

A tiny pure Kotlin stateful filter that turns incremental reply deltas into text that is safe to send
to TTS: it must never send any part of a ```` ```hermes-device ```` block (or the fence itself).

- `fun feed(delta: String): String` — returns the new text that is safe to speak now.
- `fun finish(): String` — flushes anything still held when the reply ended (returns "" if suppressed).
- Rules:
  - Normal text passes through.
  - A backtick starts a hold: hold from the backtick while the held string is a prefix of
    `"```hermes-device"` (e.g. `` ` ``, `` `` ``, `` ```her ``, with the block's opening fence possibly
    split across deltas/blocks).
  - If the held string stops matching that prefix, it is ordinary text: return it and continue passing
    text through (watch for another backtick).
  - Once the held string matches `"```hermes-device"`, enter suppressed mode and emit nothing more for
    the rest of the reply (everything after a device block is not spoken).
  - `finish()`: in suppressed mode return ""; otherwise flush any held text that had not matched yet
    (a lone trailing "`" is ordinary text; no complete fence was seen).
- Add `SpeakableTextTest`: plain text; splits at every possible point of a full
  ```` ```hermes-device\n{"actions":[]}\n``` ```` block (all suppressed, text before/after handled);
  text after the block suppressed; regular backticks/inline code pass through; partial prefix at end
  flushed by finish; multiple chunks.

## 2. Streaming TTS client (`app/src/main/java/com/hermesvoice/SpeakStream.kt`)

A class that owns one `speak-stream` WebSocket and its `AudioTrack` playback. No new deps; use OkHttp
WebSocket on `HermesHttp.webSocket`, `android.media.AudioTrack` in `MODE_STREAM`, and
`FocusHold.forSpeech(context)` for audio focus (phone path — `USAGE_ASSISTANT` + speech, as today).

Suggested shape (adapt names as needed, keep it unit-testable and small):

```kotlin
internal enum class SpeakStreamResult { Played, Fallback, Stopped }

internal class SpeakStream(
    private val url: String,          // speak-stream URL with ticket
    private val context: Context,     // app context for audio focus
    private val webSockets: WebSocket.Factory = HermesHttp.webSocket,
) {
    fun start(onStarted: () -> Unit = {}): Boolean   // open socket; false on failure
    fun feed(text: String)                            // ignore empty; no-op after finish/stop
    fun finish()                                      // send {"done":true}
    fun stop()                                        // barge-in: {"stop":true}, cancel socket, stop track
    suspend fun awaitResult(): SpeakStreamResult      // waits until playback finished / fallback / stopped
}
```

Required behaviour:
- `start()` opens the WebSocket (returns whether `newWebSocket` was accepted; treat an immediate
  failure/close as Fallback).
- On `{"type":"start","sample_rate":N,"channels":1}` (defer building the AudioTrack until this frame):
  build AudioTrack (ENCODING_PCM_16BIT, CHANNEL_OUT_MONO, sample rate N, `MODE_STREAM`,
  buffer = `max(getMinBufferSize(...), N * 2 / 5)` ≈ 200 ms), acquire `FocusHold.forSpeech`, call
  `play()`, then `onStarted()`. Do not call `onStarted` more than once.
- Server binary frames: enqueue/write the bytes to the AudioTrack on a single writer (an IO thread/
  coroutine — never block the OkHttp callback thread with `write()` for long; a simple
  `LinkedBlockingQueue<ByteArray>` + dedicated writer thread/coroutine is fine). Never drop order.
- `{"type":"end"}` or socket close after audio: finish writes, let the queued audio drain (poll
  `playbackHeadPosition` against total frames written, bounded by the audio duration + ~2 s), then
  stop/release the AudioTrack and release audio focus; `awaitResult` = `Played` if any PCM was written.
- `{"type":"fallback",...}`, a 4401/4403/closed/failed socket before any PCM, or any error before PCM:
  clean up (release focus/track, close socket) and return `Fallback` — the caller then uses the
  existing `POST /api/audio/speak` path.
- A socket failure AFTER audio started counts as `Played` (never replay the reply twice).
- `stop()`: send `{"stop":true}` (best effort), cancel the socket, pause/flush/release the AudioTrack,
  release focus; `awaitResult` returns `Stopped` (if it had not already resolved).
- Clean up exactly once, safe from cancellation and repeated `stop()`. Never log text/audio.
- `HermesClient`: add `suspend fun openSpeakStream(): SpeakStream?` (IO) that fetches a ticket with
  the existing authenticated ticket call and returns a `SpeakStream` for
  `{wsBase}/api/audio/speak-stream?ticket=…`; null when ticket/auth fails (caller falls back). Refactor
  the ticket URL helper to take the socket path instead of duplicating `/api/ws` handling.

## 3. Wire it into the phone spoken turn (`VoiceViewModel`)

Only when `speakReplies` is on and the turn is spoken (`timing != null`). Typed turns unchanged.

- Before/alongside `hermesClient.runTurn(...)` in `runAgentTurn`, open a `SpeakableText` filter and
  start a `SpeakStream` (concurrently with the gateway turn; do not block submitting the prompt on
  opening the stream — if opening is slow/fails, just use the POST fallback).
- In `onDelta` (which still receives the accumulated text for the UI): take the new suffix since the
  last fed length, pass it through `SpeakableText.feed` and send the returned text to
  `SpeakStream.feed`.
- After `runTurn` returns: parse the reply as today (`DeviceActionParser.parse`), send
  `SpeakableText.finish()` to `SpeakStream.feed` if non-empty, call `SpeakStream.finish()`, then wait
  for `awaitResult()` while device actions execute concurrently (same concurrency rule as batch 2).
  - `Played`: audio already played; do not call `fetchTtsFileSafely`/`playTtsFileSafely`. Update
    `actionResults`, `replyText` and finish the turn as today.
  - `Fallback` (or `SpeakStream` null/never opened): run the batch-2 POST TTS path with
    `parsed.text` (parallel with actions, `fetchTtsFileSafely` + `playTtsFileSafely`).
  - `Stopped` (barge-in/cancel): do nothing further.
- `statusText`/phase: keep `Thinking` (e.g. `"Preparing speech…"`) until AudioTrack actually starts
  (`onStarted`) — then `phase = Speaking`, `statusText = "Speaking…"`, exactly as batch 2's honest
  state did for MediaPlayer. When the stream plays, `phase` returns to Idle when `awaitResult()`
  finishes (playback done).
- Timing hook: keep `TurnTiming` meaningful: mark `SpeakRequested` when the stream starts feeding (or at
  stream open), `SpeechFetched` on the first PCM/start frame, `PlaybackStarted` at AudioTrack `play()`.
  Log once via the existing `reportOnce()`. On the fallback path keep the existing marks.
- Cancellation/barge-in: store the active `SpeakStream` in the view model; `cancelActiveWork()` and
  `onCleared()` must call `stop()` on it, and the turn's `finally` must stop any un-finished stream.
  Make sure `newConversation()` and retry behave as before.
- Do not touch `CarVoiceController` or `HermesClient.speak`/`playTtsFileSafely` behaviour.

## 4. Docs

- `docs/SPEC.md` §3/§4 or §1: one short paragraph that spoken replies on the phone stream through
  `WS /api/audio/speak-stream` (incremental text → PCM → AudioTrack) with `POST /api/audio/speak` as
  fallback, and that the car/typed path still uses the POST endpoint.
- Keep it to a few sentences.

## Report

Files changed, test count before/after, build/test output, risks needing a device/car test (esp. live
gateway `speak-stream` behaviour with the configured TTS provider, AudioTrack focus, and barge-in).
