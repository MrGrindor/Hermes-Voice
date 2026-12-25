# SPEC — Gemini-parity voice features, batch 2: Voice barge-in

Goal: while a spoken reply is playing on the phone, the user can just start talking to
interrupt it — like Gemini Live. No tap needed: playback stops immediately, the app listens to the
utterance that interrupted it (including its first words), answers it as a normal spoken turn, and
Conversation mode (batch 1) continues from there.

The tree already contains the uncommitted batch-1 work (Conversation mode: `ConversationLoop.kt`,
`beginListening`, `launchTurn`, `continuousConversation`). Build on it; do not revert it.

Out of scope: car screen (`car/`), wake word, screen context, camera, new settings, batch-1
behaviour changes. Do not add a setting for this batch: barge-in is active whenever a spoken reply
is audibly playing on the phone overlay with `speakReplies` on.

Read first: `docs/SPEC.md`, `README.md`, `VoiceViewModel.kt` (current, with batch 1),
`VoiceRecorder.kt`, `RecordingControl.kt`, `FocusHold.kt`, `VoiceEndpointer.kt`,
`AdaptiveSpeechLevel.kt`, `PcmTrim.kt`, `SpeakStream.kt` (outcomes/start callbacks), `MainActivity.kt`,
and the existing tests.

## 1. Behaviour

- **When armed:** only while a spoken reply is actually audible in the phone overlay
  (`VoicePhase.Speaking` after playback really started — both paths: streaming `SpeakStreamSession`
  `onStarted` and the MediaPlayer fallback `playAudioStarted`/`onStarted`). Needs
  `RECORD_AUDIO` permission; without it barge-in is silently skipped (no error UI).
- **Not armed:** typed turns, `speakReplies` off, `Thinking`/`Transcribing`/`Idle` (no TTS audio
  playing), the car screen, or when the assistant card is not on screen (`onStop` cancellations
  apply as today).
- **Trigger:** user speech over the playing TTS is detected → the TTS playback stops immediately
  (AudioTrack/MediaPlayer stopped and released, playback focus released), the agent turn in flight
  is cancelled like a mic-tap barge-in (cancellation reaches the gateway's `session.interrupt`
  path as today), the UI shows `VoicePhase.Listening` / `"Listening…"`, and the same microphone
  capture keeps recording to the end of the user's utterance. The captured PCM **must include the
  start of the utterance** (from the detected speech start, with the usual 5-frame pre-roll) so the
  first word is not lost. When the utterance ends (endpointer silence hangover 750 ms, max 15 s,
  or Stop tapped) the transcript is sent as a normal spoken turn (prepared socket warmup etc. may
  simply happen then). `TurnTiming` for that turn starts at the trigger; it is a spoken turn, so
  Conversation mode continues afterwards when enabled.
- **No trigger:** recording stops when playback ends / is stopped / the turn finishes / the user
  cancels; mic and any audio effects are released; nothing changes for the reply.
- **Tapping Stop while the barge-in recording is in progress:** same as tapping Stop while
  listening today — keep what was captured and answer it, and end the Conversation-mode loop.
- **Cancel/close/new conversation/onStop:** must cancel the barge-in recording promptly and
  release the microphone even while a blocking `AudioRecord.read` is running (`stopOnCancel`
  pattern from `VoiceRecorder`).
- If something in the barge-in path fails (no permission, mic busy/`MicGate` contention,
  `AudioRecord` init failure, effect unavailable): barge-in just doesn't happen for that reply —
  no error UI, no crash, at most one fixed-word `Log.i("HermesVoice", "barge-in: unavailable")`
  line (never exception text).

## 2. Audio capture + echo handling

Add a pure Kotlin detector plus a thin Android recorder (new files, e.g.
`BargeInDetector.kt` + `BargeInRecorder.kt`; it may share helpers with `VoiceRecorder` but do not
duplicate `flatten`/`PcmTrim` logic unnecessarily).

- `AudioRecord`: 16 kHz mono PCM16, source `MediaRecorder.AudioSource.VOICE_COMMUNICATION` so the
  platform echo canceller can work; attach `AcousticEchoCanceler.create(sessionId)` and
  `NoiseSuppressor.create(sessionId)` when non-null, enable them, and always release them in
  `finally`. **Deviation (after review):** `AcousticEchoCanceler` must be created and enabled —
  without it the reply's own voice would trigger barge-in, so the recorder returns an error and
  barge-in simply stays off for that reply (no plain-capture fallback). `NoiseSuppressor` is
  optional.
- Do **not** request audio focus in the barge-in recorder (playback holds focus; requesting
  exclusive focus would fight it). Serialize microphone access with the existing `MicGate`
  (expose it as internal, e.g. `VoiceRecorder.micGate` or move it in `RecordingControl.kt`).
- **Warm-up:** ignore the first 400 ms (4 frames of 100 ms) for triggering (AEC settle, playback
  start click) but feed them into the floor estimate.
- **Pure `BargeInDetector`** (no Android types): state machine fed one 100 ms frame RMS at a time,
  returns `IGNORE` / `LISTEN` / `TRIGGERED` (naming your choice, documented). Contract:
  - first `warmupFrames = 4` frames never trigger;
  - echo/noise floor = minimum RMS observed so far (including warm-up); after warm-up,
    `threshold = clamp(floor * 3.0, 250.0, 3000.0)`;
  - trigger needs `minSpeechFrames = 3` consecutive frames at or above `threshold` **and**
    syllable-like variation in that run (`max >= 1.5 * min`) — a steady loud tone/constant echo
    must not trigger;
  - frames below `threshold` reset the run;
  - floor keeps updating from non-triggering frames only after warm-up (use `min` with the
    observed non-run frames);
  - one-shot: after `TRIGGERED` it stays triggered; the recorder then switches to the existing
    `VoiceEndpointer(adaptiveLevel = AdaptiveSpeechLevel(), silenceToStopMs = 750)` for the rest
    of the utterance, with `PcmTrim.trimFrames` starting at the first frame of the triggering run
    (pre-roll 5 frames as in `VoiceRecorder`; trim the tail only when the utterance ended on
    silence) and max 15 s. The result is `RecordingResult.Recorded(pcm)` / `NoSpeech` /
    `Cancelled` / `Error` exactly like `VoiceRecorder`.
  - Expose the triggering frame index (`triggeredAtFrame` or similar) for trimming.
  - Put the thresholds as named constants/constructor defaults so device tuning is easy.
- The recorder's `onSpeechDetected` callback must fire **as soon as the trigger happens** (before
  the utterance finishes) on the main thread (`withContext(Dispatchers.Main)` or document the
  thread), so the owner stops playback at once.
- While barge-in recording is in progress the UI's mic level may update from the captured frames
  (optional; only when `phase == Listening`).

## 3. Ownership / cancellation (the critical part)

The barge-in recorder must survive cancellation of the agent turn it is interrupting, while still
being cancelled by user cancel/close/new conversation/onStop.

Suggested shape (adapt if you find a cleaner one, but keep the properties):

- The barge-in recording runs in its **own job** owned by `VoiceViewModel` (e.g. `bargeInJob`),
  not as a child of the turn job.
- Arm it from playback start (`onStarted` in both paths). It runs `bargeInRecorder.listen(...)`.
- On trigger: stop playback + cancel the in-flight turn **without** cancelling `bargeInJob`
  (e.g. a private `cancelTurnOnly()` or reuse `cancelActiveWork()` before the barge-in job is
  detached; be careful `cancelActiveWork()` as written also clears playback and Idle-ises
  Listening/Speaking state — set the new `Listening` state after it). Ensure the old turn's
  `finally` cannot stop the new recording or clobber the new `Listening` UI state.
- When the barge-in recorder finishes with `Recorded`, that job continues into
  `transcribeAndRespond(pcm, timing, preparation)` (fresh `TurnPreparation`, like
  `startListening`), and the resulting agent turn becomes the new `activeJob` via the existing
  `launchTurn`/`runAgentTurn` flow so Conversation mode works unchanged.
- `cancelActiveWork()`, `newConversation()`, `MainActivity.onStop` must cancel `bargeInJob` too.
- Verify with the batch-1 structure: `activeJob` is the turn; `cancelActiveWork()` cancels
  `activeJob` + playback; a barge-in-triggered cancel must not cancel the recorder job; a
  `NoSpeech`/error after trigger must leave the UI in the normal Idle/error state.

## 4. Tests

- `BargeInDetectorTest` (pure JUnit): trigger on speech after warm-up at the expected frame;
  no trigger during warm-up; steady loud echo (constant RMS above threshold) does not trigger;
  high echo floor raises the threshold (speech barely above echo does not trigger, clearly louder
  speech does); threshold clamps at 250/3000; run resets after a below-threshold frame;
  one-shot after trigger; `triggeredAtFrame` correct.
- Any pure helper you add (floor/threshold/run logic) is tested. Do not weaken existing tests.
- Report the real test total (count from `app/build/test-results/testDebugUnitTest/` XML).

## 5. Docs

- `README.md`: add a bullet under "What it does" for interrupting a spoken reply by talking.
- `docs/SPEC.md`: short section for voice barge-in (armed state, detection, cancel semantics,
  echo handling, known device limits).

## 6. Build & verify (run it for real)

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Re-run once if the Gradle daemon OOMs. Report the exact result + test totals.

## 7. Rules

- Do NOT commit/push/git-state-change, touch devices/emulators, or edit `keystore.properties`,
  build outputs, version numbers in `app/build.gradle.kts`, Gradle config, or `car/` files.
- No new dependencies. Follow existing style; logs never contain raw exceptions, PCM/transcripts,
  reply text or server bodies (`describeForLog`); fixed words only.
- Keep the info-leak invariants (see `docs/SPEC-info-leak-fixes.md`): no `e.message` into logs/UI
  beyond the existing patterns.
- Implement the spec as written; flag disagreements in the report instead of silently redesigning.
- Report: files changed, the detector constants chosen, how ownership/cancellation was solved,
  test totals, build result, and risks that only a real phone can prove (echo levels per device,
  AEC effectiveness, focus handover, AudioRecord+AudioTrack concurrency, mic reopen timing).
