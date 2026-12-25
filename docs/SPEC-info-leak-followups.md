# SPEC — info-leak fixes, follow-ups (0.5.7, batch 4)

Small follow-ups after batch 3 (docs/SPEC-info-leak-fixes.md) landed. Same constraints: tests +
`assembleDebug`; no commit, no adb, no `assembleRelease`.

## 1. Phone-action notifications must not overwrite each other

`ActivityLaunch`: the batch-3 fix moved to a constant `NOTIFICATION_TAG = "phone_action"`, so a
second background action replaces the first notification. Use an opaque per-notification tag that
still says nothing about the action: e.g. an `AtomicInteger` counter → `"phone_action_${n}"`
(fixed prefix, no text). Same `NOTIFICATION_ID` as today.

## 2. Resume refusal must not leave the old session id stuck

`GatewayTurnRunner.resumeSavedSession`: when a non-blank `profile` was sent and every
`invalid_params` combination fails, the function returns null but leaves the old
`savedSessionId` in the store. The follow-up `createSession` then cannot save the new id (its
compare-and-set expects `""`), so every turn starts another unsaved session.

Fix: in that branch, clear the saved id first — `if (session.isUnchanged)
session.replace(savedSessionId, "")` — then return null, so the created session is saved for the
next turn. Add a test: resume refused with `invalid_params` (chosen agent) → session.create
succeeds → the new session id is stored.

## 3. Car note for the "can't switch agents" error

`car/CarErrorNote.kt`: expose the can't-switch-agents message as a shared constant (e.g.
`HermesClient.SWITCH_AGENTS_MESSAGE`, used by `GatewayTurnRunner`) and map it in `carErrorNote` to a
fixed note: `"Can't switch agents on this server"`. Test it.

## 4. Remaining raw exception text on the car screen

`car/CarMicRecorder.kt:349`: `RecordingResult.Error("Recording failed: ${e.message ?: "error"}")` —
replace with the fixed `"Recording failed"` (the other `RecordingResult.Error` texts are already
fixed). Easy to check: no `e.message` should reach a car-visible note.

## 5. Failed-turn text must not dump JSON

`GatewayTurn.parseCompletion`: `error_surface.message`, `warning` and the failed-turn `text`
fallback still use `optNonNullString`, which stringifies objects/arrays. Use the string-only
`optStringValue` for those three (the successful `Reply` text keeps `optRawString`). Same in
`GatewayTurn.handle`'s `run.failed`/`run.cancelled` message: `payload.optNonNullString("message")`
→ `optStringValue`. `reportsError` must still treat a non-string `error` as an error (it already
checks presence) — keep the turn a failure, just without showing the value. Add tests: structured
`error_surface`/`warning`/`text` → generic message, no JSON text in the result.

## 6. Other log lines with `${e.message}`

Move `describeForLog(e: Throwable)` from `car/CarMicDiagnostics.kt` to a shared file in
`com.hermesvoice` (same behaviour: class simple name + optional `HTTP nnn`, never the message) and
use it for the remaining exception logs that print `${e.message}`:
`AuthCallbackService.kt`, `CarMicService.kt`, `Reminders.kt`, `ClockAlarms.kt`, `ActivityLaunch.kt`
(and `FocusHold.kt` if it only logs an exception message). Keep log wording otherwise; update the
`car` imports and the test that calls `describeForLog` (a shared import).

## 7. Doc

`docs/SPEC-car.md` (~line 166): the catch-all error note is now `carErrorNote(e)` (fixed text:
"Sign in again on your phone" / "Request failed (HTTP nnn)" / "Request failed" /
"Can't switch agents on this server"), not `message ?: "Request failed"`.

## Report

Changed files, test totals, anything left.
