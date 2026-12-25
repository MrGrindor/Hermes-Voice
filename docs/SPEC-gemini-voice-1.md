# SPEC — Gemini-parity voice features, batch 1: Conversation mode (continuous listening)

Goal: bring the Gemini app's signature voice-assistant behaviour to Hermes Voice, keeping the
current Hermes gateway / models. This batch adds **Conversation mode**: after a spoken reply the
assistant listens again automatically, so the user can keep talking without tapping the mic, and
the loop ends when the user says an end phrase, taps Stop, or simply says nothing.

Out of scope for this batch (later batches): voice barge-in while TTS is playing (interrupting by
speaking), wake word, screen context, camera/vision. Do not add those now. The car screen
(`car/`) path is also out of scope: Conversation mode applies to the phone overlay only.

Read first: `docs/SPEC.md`, `README.md`, `app/src/main/java/com/hermesvoice/VoiceViewModel.kt`,
`MainActivity.kt`, `SettingsStore.kt`, `SettingsActivity.kt`, `RecordingControl.kt`, and the
existing tests under `app/src/test/java/com/hermesvoice/`.

## 1. Setting

- `SettingsStore`: add `var continuousConversation: Boolean by booleanPref(KEY_CONTINUOUS_CONVERSATION, false)`
  with `KEY_CONTINUOUS_CONVERSATION = "continuous_conversation"` (never rename existing keys; this
  is a new key, default **off**).
- `SettingsActivity`: add a `SwitchRow` directly after "Listen automatically":
  - title: `Conversation mode`
  - subtitle: `Keep listening after each spoken reply — say “stop” or tap Stop to end`
  - checked from `settingsStore.continuousConversation`; auto-saves on toggle (same pattern as the
    other switches: local `var` + write to `settingsStore.continuousConversation` immediately);
    also assigned in `persistSettings`'s `apply()` like `autoListen` so Save keeps it.

## 2. When the loop continues

After the agent turn finishes normally (no error, no `TurnDrop`, not cancelled), the app starts
another listening pass **instead of settling in Idle** when ALL of these hold:

1. `settingsStore.continuousConversation` is true;
2. the turn was a **spoken** turn (came from the mic, i.e. `timing != null`; typed turns never
   auto-listen);
3. the turn completed — it produced a reply or phone-action result and the speech playback (if
   any) has finished. A turn that was dropped (`TurnDrop.SignedOut` / `TurnDrop.NewConversation`),
   failed, or was cancelled must NOT continue.

The loop must also continue after a spoken turn where the reply was not spoken aloud
(`speakReplies` off) or TTS failed silently — the user still gets another turn. Do not continue
after `RecordingResult.NoSpeech`, a blank transcript, `RecordingResult.Cancelled`, a
`RecordingResult.Error`, or `showError`.

`completedExchangeSeq` still increments once per completed exchange as today, so the existing
`UiState` semantics and auto-dismiss effects stay intact.

## 3. How the next listening pass starts

- Starting the follow-up recording must behave exactly like the mic button's `startListening()`
  (same state transitions, permissions already granted, prepared-socket warmup, stop token).
- **Cancellation hazard:** the follow-up must not be launched from the turn job in a way that the
  ending turn job's cancellation / `finally` cleanup cancels it. `startListening()` itself calls
  `cancelActiveWork()`, which cancels `activeJob` — which is the job currently finishing. Structure
  the continuation so the new turn is a fresh `activeJob` that survives the old turn's completion
  (e.g. decide `continueListening` in the turn, finish/close the turn's resources, then launch the
  next pass on `viewModelScope` after the old job ends, or have `startListening` not cancel itself
  when called internally). Verify by reading the code path; explain in the report how you avoided
  the self-cancel.
- State must not flash `Idle` between the reply and the follow-up `Listening`: set the next
  `Listening` state before yielding to the main looper, so the auto-dismiss in `MainActivity`
  (6 s after `Idle` for an assist launch) never fires between turns.
- `MainActivity`'s `onStop` cancels Listening as today, which ends the loop.

## 4. Ending the loop

The loop ends, returning to normal behaviour, on any of:

- **Voice end phrase:** in Conversation mode, after a spoken transcription comes back, before
  sending it to the gateway, check whether the whole utterance is an end phrase
  (case-insensitive, trimmed, trailing `.`/`!`/`?`/`,` stripped, internal whitespace collapsed):
  exact matches only of:
  `stop`, `stop listening`, `end conversation`, `end the conversation`, `that's all`, `that's it`,
  `goodbye`, `good bye`, `bye`, `never mind`, `nevermind`.
  When matched: do **not** call the gateway, do **not** run device actions, end the loop and set
  `phase = Idle`, `statusText = "Conversation ended"`. Anything else (e.g. "stop the timer",
  "set a timer for 5 minutes") is a normal turn. Put the matcher in a small pure Kotlin helper
  (e.g. `ConversationLoop.isEndPhrase(text: String): Boolean` in its own file) so it is unit-tested.
- Tapping the mic while `Listening` (existing `stopToken.request()` → `Cancelled` → `showIdle`).
- `NoSpeech` ("Didn't hear anything"), blank transcript ("Didn't catch that — try again"), any
  error, `newConversation()`, dismiss/close, or `onStop`.
- Car path unchanged.

No new hard timeout is needed: the existing endpointer's no-speech timeout ends the loop when the
user stays silent. The status text while listening stays `Listening…`.

## 5. Tests

Add unit tests (JUnit, same style as the existing tests; no Android framework dependencies in the
new pure helper):

- `ConversationLoopTest`: end-phrase matching — exact matches pass after trimming/lowercasing/
  punctuation/whitespace normalization; near misses do NOT match (`stop the timer`,
  `set a timer for 5 minutes`, `don't stop`, `stop listening to music`, empty string, etc.).
- Any pure decision helper you introduce (e.g. `shouldContinueAfterTurn(...)`) gets tests for
  every rule in section 2/3 (typed vs spoken, disabled, error/drop/cancelled, etc.).
- `SettingsStore` default for `continuousConversation` is `false` (see existing SettingsStore tests
  using `FakePreferences`).

Do not weaken or delete existing tests. Total test count in the report must match the actual run.

## 6. Docs

- `README.md`: under "What it does", add a short bullet for **Conversation mode** describing the
  setting and end phrases.
- `docs/SPEC.md`: add a brief section for the setting, its behaviour and the end-phrase list.

## 7. Build & verify (must run and report the real result)

Environment (not inherited by your shell — export it first):

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

If a Gradle daemon OOMs, re-run once. Report the exact test totals from
`app/build/test-results/testDebugUnitTest/` (XML `tests=` sums, failures/errors/skipped).

## 8. Rules

- Do NOT commit, push, change git state, run ads/emulators/device commands, or edit
  `keystore.properties`, build outputs (`dist/`, `app/build/`), `app/build.gradle.kts` version
  numbers, or any file outside what this spec requires.
- Do not add dependencies or change Gradle configuration.
- Follow existing code style (comments explain *why*, no new logging of user content; logs must
  never contain a raw exception, server body or OAuth message).
- Implement this spec as written. If you disagree with a detail, implement the spec and flag the
  disagreement in your report rather than redesigning silently.
- Report at the end: files changed, how the follow-up pass avoids self-cancellation, test totals,
  build result, and any risks that only a real device can prove (focus/AudioRecord lifecycle
  edges).
