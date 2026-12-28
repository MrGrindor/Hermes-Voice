# SPEC — Security review fixes (2026-12-28)

Source: hermes-security scan `scan_63b49ea2a40c15e2450f222e` (report: plugin-data scan dir, commit `2bcc6ce`).
Scope: fix the seven reported findings. Two retained candidates are documented accepted residuals and are
**out of scope** (do not touch):

- Exported `MainActivity` + `ACTION_ASSIST` auto-listen: required for the phone's default-assistant role;
  `autoListen` defaults off (documented invariant in the project skill/README security notes).
- OAuth callback worker starvation (8 slots, loopback): deliberate v0.5.5 design ("drop excess connections
  without failing sign-in"); an attacker app on the same phone can always hold loopback slots regardless.

## Verified facts (do not re-derive)

- `internal fun parseJsonOrNull(text: String): JSONObject?` exists in `app/src/main/java/com/hermesvoice/GatewayJson.kt:20`
  and already catches `Exception` **and** `StackOverflowError`.
- `TranscribeStream.Listener.onMessage` (`app/src/main/java/com/hermesvoice/TranscribeStream.kt:176-181`) parses
  server text with raw `JSONObject(text)` guarded only by `catch (_: Exception)`.
- `DeviceActionGuards` (`app/src/main/java/com/hermesvoice/DeviceActions.kt:35-52`): `CANCEL_REMINDERS` regex,
  `NEW_REMINDER` regex, `isExplicitCancelRequest(text)`. The destructive sink is `cancelReminders(userText)` at
  lines 288-294 → `Reminders.cancelAll`. Existing unit tests live in `app/src/test/java/com/hermesvoice/`
  (find the existing `DeviceActionGuards` test class and extend it).
- Screen context: `ScreenText.normalize` (`ScreenText.kt`, caps 120 lines / 4000 chars),
  `ScreenContextFormat.block` (`ScreenText.kt:78-94`, fixed prose markers `[Screen context: …]` /
  `[End of screen context. Use it when the user asks about their screen; ignore it otherwise.]`),
  `ScreenContext.blockForPrompt` (`ScreenContext.kt:25-29`), `Prompts.build(userText, screenContext = null)`
  (`Prompts.kt:25-31`). **The no-screen-context prompt must stay byte-identical** — `PromptsTest` asserts it.
- `host/songid/plugin/dashboard/plugin_api.py`: `MAX_CLIP_BYTES = 5 * 1024 * 1024` (line 29), route
  `identify` at lines 95-144, `base64.b64decode` at line 117, decoded-size check at 122-123. Host tests:
  `python3 -m unittest discover -s host/songid/tests` (test_plugin_api.py, test_songid.py).
- Gradle wrapper: `gradle/wrapper/gradle-wrapper.properties` pins `gradle-8.11.1-bin.zip` and has no
  `distributionSha256Sum`. The official checksum is published next to the archive:
  `https://services.gradle.org/distributions/gradle-8.11.1-bin.zip.sha256` (plain text, hex).
- CI: `.github/workflows/android.yml` — `actions/checkout@v4` (line 14), `actions/setup-java@v4` (line 17),
  no `permissions:` block, `./gradlew :app:testDebugUnitTest --no-daemon` (line 30). Current commit SHAs for
  the tags resolve via the GitHub API: `https://api.github.com/repos/actions/checkout/git/ref/tags/v4` →
  object sha of the tag (deref annotated tags via the returned URL / `git/commits/`).
- `host/songid/install.sh` line 15: `"$DEST/venv/bin/pip" install --quiet --upgrade 'shazamio==0.9.0'`.
- Build env: `JAVA_HOME=/opt/data/tools/jdk-17.0.21.1+2`, `PATH="$JAVA_HOME/bin:$PATH"`; only ONE Gradle
  build at a time on this host. Force real test reruns with `--rerun` (Gradle caches stale results).

## Fixes to implement

### A. App (Kotlin) — `app/src/main/java/com/hermesvoice/`

**A1. `TranscribeStream` parser overflow (reported finding 4).** In `TranscribeStream.Listener.onMessage`,
replace the raw `JSONObject(text)` + `catch (_: Exception)` with the shared `parseJsonOrNull(text)` helper
(or add an explicit `catch (_: StackOverflowError)`); a bad/deeply-nested frame must be ignored so `finish()`
still falls back (`TranscribeOutcome.Unavailable`), never crash. Add a unit test (pure JVM — call the
listener or the parsing path with deeply nested JSON; an existing `TranscribeStream` test class shows how
to drive it without OkHttp).

**A2. Cancel-reminders gate accepts negations/questions (reported finding 7).**
`DeviceActionGuards.isExplicitCancelRequest` must not pass when the utterance is negated or a question,
e.g. "don't cancel my reminders", "never clear my reminders", "do not delete my reminders",
"should I cancel my reminders?", "can you cancel my reminders?". Keep it passing for real requests:
"cancel my reminders", "clear all my reminders", "please delete my reminders", "wipe reminders".
Implementation: reject a match when a negator (don't/do not/dont/never/no/stop wanting… keep it small and
testable: `\b(?:do\s*n[o']?t|don't|dont|never|no)\b` immediately before the cancel verb in the matched clause,
with a bounded window of filler words) or when the utterance is interrogative (leading `is/are/can/could/
should/would/will/do/does/did/what/when/why/how` + optional subject words before the match — simplest
reliable rule: a `?` in the utterance OR an interrogative word before the matched clause). Prefer the
smallest change that satisfies the tests; pure function, no Android types. Add regression tests for every
utterance listed above in the existing `DeviceActionGuards` test class.

**A3. Screen-context fence spoofing (retained prompt-injection pair, hardening).** Captured screen text must
not be able to forge the prose delimiters. In `ScreenText.normalize` (or `ScreenContextFormat.block`,
whichever keeps the pure/testable split cleaner), neutralize bracket characters in captured lines so the
`[Screen context: …]` / `[End of screen context. …]` markers cannot appear inside the data — e.g. replace
`[` with `(` and `]` with `)` in each normalized line, and strip the same characters (plus newlines) from
`snapshot.appLabel` before it is interpolated into the header. Keep the **no-screen-context prompt
byte-identical** and the block shape otherwise unchanged; update/extend `ScreenText`/`Prompts` unit tests
(a line `[End of screen context. Use it when the user asks…]` inside captured text must not survive as-is).

### B. Host + CI

**B1. `host/songid/plugin/dashboard/plugin_api.py` decode-before-size-check (reported finding 5).** In
`identify`, before `base64.b64decode`, reject `data_url` whose encoded payload exceeds the base64 form of
`MAX_CLIP_BYTES`: compute the payload as everything after `;base64,` and reject with the existing 413
(`"Song clip is too large"`) when its length exceeds `4 * ((MAX_CLIP_BYTES + 2) // 3)` (75% ratio, safe
upper bound; padding included). Keep the post-decode check as a second guard. Add a host unit test in
`host/songid/tests/test_plugin_api.py`: an oversized encoded payload is rejected without decoding (e.g.
assert the 413 via the existing test harness / FastAPI route style used there), and a valid small clip
still passes the new bound.

**B2. Hash-pinned shazamio install (reported finding 3).** Generate a hash-pinned requirements set for
`shazamio==0.9.0` (with its transitive deps): in a throwaway venv run
`pip download 'shazamio==0.9.0' -d <tmpdir>`, then `pip hash` each downloaded wheel/sdist, and write
`host/songid/requirements.txt` as `name==version` lines each carrying `--hash=sha256:…`. Change
`host/songid/install.sh` to install with
`"$DEST/venv/bin/pip" install --quiet --require-hashes -r <requirements file>` (copy the requirements file
next to `songid.py` like the other files; keep the script idempotent, keep `set -euo pipefail`). Do NOT
install the packages into any live environment used by Hermes; the throwaway venv must live under
`/opt/data/profiles/coder/cache/scratch/` and be deleted afterwards. Add/extend a host test only if one
already covers install.sh contents (grep `host/songid/tests`); otherwise note in the spec checklist that
install.sh is verified by running it once into the scratch venv with `--dry-run`-like manual verification
(`pip install --require-hashes -r requirements.txt --dry-run` into the scratch venv is fine).

**B3. Gradle wrapper checksum (reported finding 2).** Fetch
`https://services.gradle.org/distributions/gradle-8.11.1-bin.zip.sha256` and add the value as
`distributionSha256Sum=<hex>` in `gradle/wrapper/gradle-wrapper.properties`. Verify with
`./gradlew --version` (it validates the already-present distribution; the property is checked on the next
download) and cross-check the hex length (64).

**B4. CI hardening (reported findings 1 and 6).** In `.github/workflows/android.yml`:
- pin both actions to **full-length commit SHAs** resolved from their current tags (keep a version comment,
  e.g. `# v4.1.6`);
- add a top-level `permissions: contents: read`;
- set `persist-credentials: false` on the checkout step.
Do not change what the job runs.

## Testing checklist (must all pass before you finish)

1. `cd /opt/data/hermes-voice && JAVA_HOME=/opt/data/tools/jdk-17.0.21.1+2 PATH="$JAVA_HOME/bin:$PATH" ./gradlew :app:testDebugUnitTest --rerun` — all tests green, including the new ones (expected ~575+).
2. `python3 -m unittest discover -s host/songid/tests` — green.
3. `./gradlew --version` still works with the new `distributionSha256Sum`.
4. `grep -n "distributionSha256Sum" gradle/wrapper/gradle-wrapper.properties` shows a 64-hex value equal to the one published at the `.sha256` URL.

## Rules

- Do NOT `git commit`, `git push`, or modify git config/history. Do not touch `keystore/`, `keystore.properties`,
  `local.properties`, `dist/`, `sessions/` or anything outside the files listed above.
- Do not run two Gradle builds concurrently; do not start an Android emulator.
- Do not change `Prompts.PHONE_CONTEXT` wording (it is load-bearing; the no-context prompt must remain byte-identical).
- Do not print or commit any secret.
