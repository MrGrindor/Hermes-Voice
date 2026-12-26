# SPEC — Song identification: "What song is this?" (by sound or by lyrics)

Goal: Hermes Voice can answer "what song is this?" two ways:

1. **By sound** — the phone records a short clip of music playing and gets back Title / Artist
   (Shazam on the gateway host). Triggered by a new **Identify song** button or by saying
   "what song is this?" (the app matches the intent on the STT transcript; the agent is not
   involved, so it is fast and cannot hallucinate a title).
2. **By lyrics** — the user asks in a normal voice/typed turn ("what song has the lyrics
   '…'?"); the agent calls a new `identify_song` tool (Genius lyric search, Deezer fallback)
   that the gateway's `songid` Hermes plugin registers, and answers from its result.

Status: **implemented and shipped in 0.5.9** (Batch A host side + Batch B app side run with Vibe CLI,
Batch C verified on a test phone; visualizer meter tuned afterwards — see `docs/SPEC.md` §1e, which
supersedes the meter details here; the Deezer fallback gained an evidence check as noted in A1).
This file is kept as the implementation record and plan.

Tree state: `hermes-voice` is the Android app repo; the 0.5.8 work is **uncommitted**
in the working tree — build on it, do not revert it. The Hermes gateway is an installed tree (**not** a git checkout — never edit it),
its web listener runs locally (`hermes webapp --status`), and outbound network access is
needed to PyPI / Shazam / Genius / Deezer. The host needs Python 3.12+ and `ffmpeg` installed.

## How it works

```
Phone (Hermes Voice)                                    Gateway host (/opt/data)
  [Identify song] button, or "what song is this?"         POST /api/plugins/songid/identify
      record 12 s mic -> WAV 16 kHz mono  ──────────────▶   Hermes plugin `songid` -> songid.py --audio <tmp.wav> --json
      card + spoken "Title — Artist"     ◀──────────────   shazamio 0.9.0 -> Shazam -> {ok, match:{...}}

  "what song has the lyrics ..." (normal voice/typed turn)
      STT -> prompt (phone context)  ───────────────────▶   agent -> identify_song tool -> songid.py --lyrics-stdin --json (words on stdin)
      reply spoken/streamed as usual ◀───────────────────   Genius lyric search, Deezer fallback -> {ok, match:{...}}
```

Decisions already made — do not redesign:

- **Sound ID goes through a Hermes plugin endpoint on the gateway**, not a third-party API from
  the phone. The app already sends bearer-authenticated `/api/audio/*` calls to the Webapp
  listener; the plugin is the supported extension point for a new route, keeps API keys and the
  Shazam protocol on the host, and keeps the phone talking only to its own gateway.
- **Lyrics ID goes through the agent** with a plugin tool, so any phrasing works in voice,
  typed and desktop chat. The app prompt names the tool.
- **Do not use LRCLIB**: its `q` search does not match lyric bodies (probed: a lyric line
  returned `[]`). Genius's public JSON search matches lyrics and needs no token; Deezer search
  is the fallback.
- **Never edit `<hermes-install>`** (overwritten by updates) and **never edit `/opt/data/config.yaml`**
  in this task (default profile; the one-line enable is reported for the user/parent to apply).

Out of scope: car screen; album art / links / history; adding to Spotify; background recording;
wake word; any change to `hermes-device` actions, conversation mode, barge-in, the existing
audio endpoints, settings UI; paid APIs / API keys; editing Hermes core or the default
profile's skills; other devices.

## Verified facts (probed on this host, 2026-12-25)

**Shazam via `shazamio` (PyPI, version 0.9.0):**
- `from shazamio import Shazam`; `sh = Shazam(); out = await sh.recognize(path_or_bytes); await sh.close()`.
  The method is `recognize` — there is **no** `recognize_song` in 0.9.0. `close()` avoids
  "Unclosed client session" noise on stderr (harmless but noisy).
- Hit: `out["matches"]` is a non-empty list and `out["track"]` is a dict with `title` (str),
  `subtitle` (artist, str), `url`, `key`, `isrc`, `sections` — album/year live in the first
  section of `type == "SONG"`: `sections[].metadata` = list of `{"title": "Album", "text": "Example Album"}`,
  `{"title": "Released", "text": "1978"}`, … (read by `title` key; missing → null).
- No match: `out` has `matches: []`, **no** `track`, plus `retryms` — treat as no match, not an
  error.
- Verified with a **12 s, 16 kHz, mono, 16-bit WAV** cut from a track (even at 20 % volume):
  correct hit, ~0.9 s including Python start-up. Whole files work too. No key/login needed;
  `amp.shazam.com` is reachable from this host.

**Lyrics (Genius, no token):**
- `GET https://genius.com/api/search/multi?q=<urlencoded>` with an ordinary `User-Agent` →
  `response.sections[].hits[]`; each hit: `index` (`"lyric"` = matched lyric text, `"song"` =
  title/artist match), `type`, `matched_words` (int), `result.full_title` (`"Title by Artist"`,
  words joined by U+00A0 nbsp, `" by "` between title and artist), `result.title`,
  `result.primary_artist.name`, `result.url`.
- Probed: exact and garbled lyric lines ("at first I was a fraid I was petrafied …") returned
  the right song among `index: "lyric"` hits; a short/ambiguous fragment ("yeah baby light my
  fire") ranked a wrong song first with `matched_words: 5` — so short fragments stay a best
  effort (see A1 rules), never certainty. "example song example artist" returns `index: "song"`
  hits with the right song first.
- `GET https://api.deezer.com/search?q=<urlencoded>&limit=3` (no key) → `data[].title`,
  `data[].artist.name`; matched some lyric lines, not all → fallback only.

**Hermes plugin surface (read from the installed gateway tree):**
- A user plugin in `/opt/data/plugins/<name>/` whose `dashboard/manifest.json` has
  `"api": "<file>.py"` (relative path inside `dashboard/`) is imported by the web server; that
  file must expose `router = APIRouter()` (FastAPI). Routes are mounted under
  `/api/plugins/<name>/`. (`hermes_cli/web_server_dashboard.py`: `_mount_one_plugin_api`,
  `_plugin_api_mount_skip_reason`; see an existing plugin for a working sample.)
- User plugins' Python is only imported when `<name>` is in `plugins.enabled` of the delivery
  profile's config (`/opt/data/config.yaml`; the `enabled:` list sits under
  the `plugins:` block, after the "Model Configuration" comment lines).
- The running listener has a hot-mount fallback (`_plugin_api_hot_mount`): a newly enabled
  plugin mounts on the first request to `/api/plugins/<name>/...` — no restart needed. If the
  first request still 404s, restart the listener.
- **Auth**: `/api/plugins/*` goes through the same `gated_auth_middleware` as `/api/audio/*`; the
  app's native OAuth bearer token is accepted (probed without a token: `/api/plugins/...` and
  `/api/audio/voice-config` return the identical 401 envelope).
- **Agent tools**: `def register(ctx)` in the plugin's `__init__.py`, then
  `ctx.register_tool(name=..., toolset=..., schema={"name","description","parameters"}, handler=..., is_async=True, check_fn=..., description=...)`.
  The handler receives the arguments dict plus `**kwargs` and returns a string. Tools of a new
  toolset are enabled on every platform by default. The tool is visible to the agent after the
  plugin loads / on a new session.
- On hosts where the gateway uses a different auth provider, the `hermes-voice` skill's
  `scripts/probe_voice_api.py` (basic provider) can no longer mint host-side bearer tokens —
  verify the mount from the app or in the webapp log (`Mounted plugin API routes: /api/plugins/songid/`).

**App plumbing to reuse (read these before coding):** `HermesClient.kt` (`transcribe`,
`executeAuthenticated`, `jsonRequest`, `parseOkResponse`, `parseJsonOrNull`, `extractError`,
`HermesHttp.audio` read timeout 60 s), `GatewayJson.kt` (`optStringValue` — strings only),
`VoiceRecorder.kt` (`record(stop, onLevel)`, `RecordingResult`, `VoiceRecorder.micGate`,
`SAMPLE_RATE` = 16000, `CHUNK_SAMPLES` = 1600 (100 ms), `levelOf(frame)`, `stopOnCancel`,
`stopQuietly`, `FocusHold.forRecording`), `RecordingControl.kt` (`StopToken`), `WavEncoder.encode`,
`VoiceViewModel.kt` (`VoicePhase`, `UiState`, `launchTurn`, `cancelActiveWork`, `stopToken`,
`showIdle`, `showError`, `showMicLevel`, `fetchTtsFileSafely`, `playTtsFileSafely`,
`completedExchangeSeq`), `MainActivity.kt` (`InputRow`, `PhaseProgress`, `Conversation`,
`micPermissionLauncher`, `hasMicPermission`), `Prompts.build`.

---

## Batch A — host side (repo dir `host/songid/`)

Everything here lives in this repo under `host/songid/` and is installed by its installer.
Do not edit `<hermes-install>` or `/opt/data/config.yaml`.

### A1. `host/songid/songid.py` — one helper CLI for both lookups

```
songid.py --audio FILE --json        # WAV / OGG / MP3 / … clip
songid.py --lyrics TEXT --json       # lyric words on the command line (manual use)
songid.py --lyrics-stdin --json      # lyric words on stdin, so they never appear in argv
```

- argparse: `--audio` | `--lyrics` | `--lyrics-stdin` (mutually exclusive, exactly one required), `--json`
  (accepted; stdout is always the same single JSON object).
- stdout = **one JSON object on the last line** (anything else goes to stderr):
  - hit:     `{"ok": true, "match": {"title": "Example Song", "artist": "Example Artist", "album": "Example Album", "year": "1978", "source": "shazam"}}`
  - no match: `{"ok": true, "match": null}`
  - failure:  `{"ok": false, "error": "<fixed short words, no audio/lyrics text, no URLs>"}` + exit code 1.
  - `source` ∈ `shazam` | `genius` | `deezer`; `album` / `year` may be `null`; every string field
    whitespace-collapsed, nbsp → space, capped at 200 chars.
- Import `shazamio` lazily inside the audio path so `--lyrics` and the unit tests run on plain
  `python3`.
- `--audio`: `asyncio.wait_for(sh.recognize(path), 20)` then `await sh.close()`; on
  timeout/exception → `{"ok": false, "error": "recognition failed"}`. Match only when
  `out["matches"]` is non-empty **and** `track.title` is a non-empty string. Album / year: from
  the first section with `type == "SONG"` (else `sections[0]`), metadata entries titled
  `Album` / `Released`. `artist = track.subtitle`.
- `--lyrics`:
  1. Normalise the query (collapse whitespace, strip surrounding quotes).
  2. Genius `search/multi` → consider hits with `type == "song"`, in returned order:
     - first hit with `index == "lyric"` and `matched_words >= 3` → return it (`source: genius`);
     - else first hit with `index == "song"` and `matched_words >= 2` → return it (`source: genius`);
     - else Deezer `search?q=…&limit=3`: the first of the top 3 tracks whose title/artist
       shares a content word (4+ chars, filler words like "song"/"lyric"/"that" dropped) with
       the query (`title`, `artist.name`), `source: deezer`; Deezer answers almost any query
       with something, so a candidate without that overlap is not a match — otherwise the next
       candidate is tried;
     - else `match: null`.
  3. Result fields: `artist = result.primary_artist.name` (fallback: the part after the last
     `" by "` in `full_title`); `title = result.title` (fallback: the part before that `" by "`).
     `album` / `year` = `null`. (A cover can rank first; return the top hit — best effort.)
- HTTP with stdlib `urllib` (timeout 15 s), `User-Agent: hermes-voice-songid/0.1`.

### A2. `host/songid/install.sh`

- `set -euo pipefail`, `HERE=$(cd "$(dirname "$0")" && pwd)`.
- `DEST=${SONGID_HOME:-/opt/data/tools/songid}`, `PLUGINS=${HERMES_PLUGINS_DIR:-/opt/data/plugins}`.
- Create `$DEST/venv` if missing (`python3 -m venv "$DEST/venv"`), install/refresh
  `"shazamio==0.9.0"` quietly (`"$DEST/venv/bin/pip" install --quiet --upgrade 'shazamio==0.9.0'`).
- Copy `songid.py` and `install.sh` into `$DEST` (executable), `rm -rf "$PLUGINS/songid"` then
  copy `plugin/` to `$PLUGINS/songid`.
- Idempotent. Must **not** touch `<hermes-install>`, `/opt/data/config.yaml`, or any service.
- Last line prints the change it did not apply: add `- songid` to `plugins.enabled` in
  `/opt/data/config.yaml` (default profile — needs the user's OK), then the listener hot-mounts
  `/api/plugins/songid/` on the first request.

### A3. `host/songid/plugin/` — the Hermes plugin `songid`

```
plugin/plugin.yaml
plugin/__init__.py
plugin/dashboard/manifest.json
plugin/dashboard/plugin_api.py
```

- `plugin.yaml`:
  ```yaml
  name: songid
  label: Song ID
  version: "0.1.0"
  manifest_version: 2
  requires_hermes: ">=0.23.6"
  description: "Identify a song from a short audio clip or from lyric words (Shazam via shazamio; Genius/Deezer lyric search)."
  provides_tools:
    - identify_song
  ```
  No `python_dependencies`: the plugin shells out to the songid venv, so the gateway process
  needs no new packages. (Use `>=0.23.6` like the installed sample; do not pin the gateway's
  reported version.)
- `dashboard/manifest.json`:
  ```json
  {"name": "songid", "label": "Song ID", "description": "Identify a song from a clip or lyrics",
   "version": "0.1.0", "icon": "MusicNote", "tab": {"hidden": true}, "api": "plugin_api.py"}
  ```
- `dashboard/plugin_api.py` — imports only stdlib + fastapi (+ pydantic via fastapi):
  - `SONGID_HOME = os.environ.get("SONGID_HOME", "/opt/data/tools/songid")` read at call time;
    `PY = <home>/venv/bin/python`, `SCRIPT = <home>/songid.py`.
  - `GET /health` → `{"ok": true, "audio": os.path.exists(PY) and os.path.exists(SCRIPT), "lyrics": os.path.exists(SCRIPT)}`.
  - `POST /identify` — JSON body model (`data_url: str | None = None`, `mime_type: str | None = None`,
    `lyrics: str | None = None`, extra ignored):
    - exactly one of `data_url` / `lyrics` non-empty → else `HTTPException(400, "Invalid song identification request")`.
    - `lyrics`: ≤ 500 chars (else 400), run `songid.py --lyrics-stdin --json` with the words on the
      child's stdin (never in argv).
    - `data_url`: must start `data:` and contain `;base64,` (else 400); decoded bytes ≤ 5 MB (else
      413 `"Song clip is too large"`); `mime_type` must be one of `audio/wav`, `audio/x-wav`,
      `audio/wave` (else 400). Write to `tempfile.NamedTemporaryFile(suffix=".wav", delete=False)`,
      run `songid.py --audio <path> --json`, unlink in `finally` on every path.
    - Run via one module coroutine `async def _run_songid(args: list[str]) -> dict` that does
      `await asyncio.to_thread(subprocess.run, [PY, SCRIPT, *args, "--json"], capture_output=True, text=True, timeout=30)`
      → parse the **last non-empty stdout line** with `json.loads`; return it. Let a
      `TimeoutExpired` propagate (mapped to 504); non-zero exit / unparsable / not a dict →
      treat as failure (502).
    - Responses: 200 with the script's JSON as-is (`{"ok": true, "match": {... | null}}`); timeout →
      504 `"Song recognition timed out"`; failure → 502 `"Song recognition failed"` (never echo
      stderr, body or exception text).
    - Log one `logging.getLogger("songid")` info line per request: path, outcome, source, ms,
      bytes — no clip bytes, no lyrics, no titles, no raw exceptions.
- `plugin/__init__.py`:
  - `def register(ctx):` registers tool `identify_song` (toolset `songid`, `is_async=True`):
    - schema: one property `lyrics` (string, required): "the lyric words the user said or sang,
      verbatim if possible"; `additionalProperties: false`.
    - description: identify a song from lyric words; call it whenever the user asks what song
      certain lyrics are from (quoted, sung or misheard); do not answer from memory; `no match`
      means unknown; finish the user's request in words from the returned title/artist.
    - handler: clamp `lyrics` to 500 chars (empty → `{"ok": false, "error": "no lyrics"}`);
      run the same subprocess helper as the route (share it by importing the sibling
      `dashboard/plugin_api.py` the way an existing plugin loads siblings, or keep a
      tiny copy — pick one, keep it small); return `json.dumps(result, ensure_ascii=False)`;
      any failure → `{"ok": false, "error": "unavailable"}` JSON.
    - `check_fn`: venv python + script exist (same check as `/health` `audio`).
  - **Lyrics only** — never accept a file path from the agent (an LLM must not make the host
    read arbitrary files into a third party).

### A4. Host tests — `host/songid/tests/` (`unittest`; pytest is not installed)

Run: `python3 -m unittest discover -s host/songid/tests -v` (system Python has fastapi + httpx;
`songid.py` imports shazamio lazily, so no extra deps). Fixtures are small synthetic dicts
matching the shapes above — no real song files.

- `test_songid.py`: `parse_shazam(out)` — hit fixture (album/year, nbsp in strings, long string
  capped), no-match fixture `{"matches": [], "retryms": 12000}` → `{"ok": true, "match": null}`,
  missing metadata → nulls; `parse_genius` / `parse_deezer` — lyric hit preferred over song hit;
  song-only query; low `matched_words` falls through to Deezer; Genius empty → Deezer; nothing →
  match null; `full_title` parsing with nbsp; CLI rejects both/neither flag (exit 1 + `ok:false`).
- `test_plugin_api.py`: load `plugin/dashboard/plugin_api.py` via `importlib`, mount its
  `router` on a fresh `FastAPI()`, use `fastapi.testclient.TestClient`, monkeypatch
  `_run_songid`:
  - `POST /identify {"lyrics": …}` → 200 with the match JSON;
  - `POST /identify {"data_url": …, "mime_type": "audio/wav"}` → 200, the runner received
    `--audio <path>` that existed, and the temp file is gone afterwards;
  - both / neither field → 400; > 5 MB payload → 413; wrong mime → 400; runner timeout → 504;
    runner `{"ok": false}` or garbage → 502;
  - `GET /health` → `audio`/`lyrics` booleans track `SONGID_HOME` contents (point `SONGID_HOME`
    at a temp dir via `os.environ`);
  - `identify_song({"lyrics": …})` returns the JSON string; > 500 chars clamped; empty → `ok:false`.

### A5. Batch A acceptance

1. `./host/songid/install.sh` succeeds and is idempotent (run twice).
2. `--lyrics "at first I was afraid I was petrified" --json` → `ok: true`, match
   `Example Song` / `Example Artist` (source `genius`).
3. Audio live check: make a 12 s 16 kHz mono WAV from any music file on the box
   (`ffmpeg -ss 60 -t 12 -i <music> -ac 1 -ar 16000 -sample_fmt s16 clip.wav`; a probe sample is
   at `<audio-sample>` — "Example Song" at 60 s) → match
   with source `shazam`; a sine/silence WAV → `{"ok": true, "match": null}`.
4. Unit tests pass; report the real counts.
5. `/opt/data/plugins/songid/{plugin.yaml,__init__.py,dashboard/manifest.json,dashboard/plugin_api.py}`
   exist.
6. `/opt/data/config.yaml` is **unchanged**; report the exact one-line change (`- songid` under
   `plugins.enabled`) and stop.

---

## Batch B — app side (`app/src/main/java/com/hermesvoice/`, tests, docs)

### B1. `HermesClient.identifySong` + `SongId.kt`

- New file `SongId.kt`: `sealed class SongIdResult { data class Match(title, artist, album: String?, year: String?, source: String = "") ; data object NoMatch }`
  plus a pure `parseSongIdBody(body: String): SongIdResult` (unit-testable) that reads
  `match` as an object or JSON null, uses `optStringValue` for every string, empty strings →
  `null` for album/year, caps at 200 chars, and throws `HermesException("Invalid song recognition response")`
  on unparsable JSON / missing `match` key.
- `HermesClient.suspend fun identifySong(wavBytes: ByteArray): SongIdResult` (`withContext(Dispatchers.IO)`):
  POST `"$base/api/plugins/songid/identify"` with
  `{"data_url": "data:audio/wav;base64,<Base64.NO_WRAP>", "mime_type": "audio/wav"}` via
  `executeAuthenticated(HermesHttp.audio) { base, token -> jsonRequest("$base$SONG_ID_PATH", payload, token) }`
  (401 refresh/retry comes for free); then `parseSongIdBody(body)`.
- Add an optional `notFoundMessage: String? = null` parameter to `executeAuthenticated`: when
  `response.code == 404` and the message is set, throw `HermesException(notFoundMessage)`
  (existing callers pass nothing → unchanged). Other non-2xx keep `extractError(response.code, response.body, "Song recognition failed")`.
- `HermesClient.companion`: `const val SONG_ID_PATH = "/api/plugins/songid/identify"`,
  `const val SONG_ID_UNAVAILABLE_MESSAGE = "Song recognition isn't set up on this server"`.

### B2. `SongRecorder.kt`

- `class SongRecorder(private val context: Context)` with
  `suspend fun record(stop: StopToken, onLevel: (Float) -> Unit = {}): RecordingResult`
  (reuse `RecordingResult` from `VoiceRecorder.kt`), modelled directly on `VoiceRecorder.record` /
  `capture`:
  - `VoiceRecorder.micGate.hold(busy = { RecordingResult.Error("Microphone is still busy — try again") })`,
    `FocusHold.forRecording(context)` (focus lost → `Cancelled`), `coroutineScope` +
    `stopOnCancel(recorder::stopQuietly)`, `finally { stopQuietly(); release(); onLevel(0f) }`.
  - 16 kHz mono PCM16 (`VoiceRecorder.SAMPLE_RATE`), 100 ms chunks (local `CHUNK_SAMPLES = 1600`),
    `onLevel(VoiceRecorder.levelOf(frame))`, collect full chunks/remainder.
  - Audio source: try in order `MediaRecorder.AudioSource.UNPROCESSED` (API 24+, skip on
    failure), `VOICE_RECOGNITION`, `MIC` — first one that initialises (`state == STATE_INITIALIZED`);
    release and continue otherwise. **No** AEC/NS (keep the music as-is).
  - Capture until `stop.isRequested` (keeps what was captured) or `MAX_SECONDS = 12`
    (12 * SAMPLE_RATE samples). **No VAD, no trimming.**
  - Results: `Recorded(pcm)` when capture ends with ≥ 3 s (`3 * SAMPLE_RATE` samples);
    `NoSpeech` when the 12 s cap/stop produced < 3 s (caller says "too short"); `Cancelled` when
    the job is cancelled / focus lost; `Error("…")` for mic failures (mirror `VoiceRecorder`'s
    fixed strings).

### B3. `SongIdIntent` (in `SongId.kt`, pure)

`fun isSongRequest(transcript: String): Boolean` — lowercase, strip punctuation, strip leading
`hey hermes` / `hermes` / `ok hermes`, strip optional trailing `please`, `right now`,
`playing right now`, `playing`, then true **only** for exactly:

`what song is this`, `what's this song`, `what is this song`, `what song is playing`,
`what song is that`, `what's that song`, `what's playing`, `what is playing`, `name this song`,
`identify this song`, `identify the song`, `shazam this`, `recognize this song`,
`what song is this playing` (after stripping `playing right now` / `right now` / `please`).

Must stay false for: `what song was number one in 1990`, `play a song`, `what song should i play`,
`what's this song about`, `what song is this by`, `what song is playing at the party tonight`.
Unit tests cover all of these (case/punctuation/wake-word variants too).

### B4. `VoiceViewModel` wiring

- `VoicePhase`: add `SongListening`, `Identifying` (after `Error`). Grep every `when` over
  `VoicePhase` and update each deliberately (`MainActivity.PhaseProgress`, `InputRow` args, etc.).
- `private val songRecorder = SongRecorder(application)`.
- `fun identifySongNow()` (song button): if `!settingsStore.isConfigured` → `refreshConfiguration()`; return.
  Else `cancelActiveWork(); conversationEnded = false; launchTurn { runSongId("What song is this?") }`.
- In `transcribeAndRespond`, after the blank-transcript and end-phrase checks, before
  `runAgentTurn`: `if (SongIdIntent.isSongRequest(transcript)) { preparation.close(); return runSongId(transcript) }`.
- `private suspend fun runSongId(userUtterance: String): Boolean`:
  1. State: `phase = SongListening`, `statusText = "Listening for music…"`, `userText = userUtterance`,
     `replyText = ""`, `partialReply = ""`, `actionResults = emptyList()`, `error = null`,
     `canRetry = false`, `needsMicPermission = false`.
  2. `val stop = StopToken()`; assign to the VM's `stopToken` field (main thread, like
     `showListening`); `onMicTapped` while `SongListening` → `stopToken.request()` (ends the clip
     and identifies — like Listening's early stop); while `Identifying` → cancel and
     `startListening()` (like the `Speaking` branch).
  3. `songRecorder.record(stop, onLevel = ::showMicLevel)`. `showMicLevel` must update
     `_micLevel` while the phase is `Listening` **or** `SongListening`.
  4. `Cancelled` → `showIdle("Cancelled")`; `NoSpeech` → `showIdle("That was too short — play the song and try again")`;
     `Error(msg)` → `showError(msg, canRetry = false)`; each returns false.
  5. `Recorded(pcm)`: set `phase = Identifying`, `statusText = "Identifying song…"`;
     `WavEncoder.encode(pcm, VoiceRecorder.SAMPLE_RATE)` on `Dispatchers.Default`;
     `hermesClient.identifySong(wav)`. On `HermesException` → `showError(e.message ?: "Song recognition failed — try again", canRetry = false)`
     (404 already reads `SONG_ID_UNAVAILABLE_MESSAGE`); other non-cancellation exceptions →
     `showError("Song recognition failed — try again", canRetry = false)`. Return false.
  6. `Match`:
     - display line: `"${title} — ${artist}"`, plus a second line from album/year when present
       (`album`, and ` (year)` after it when year present).
     - spoken line: `That's "$title" by $artist` (+ `, from $album` when album present) + `.`.
     - update state: `phase = Idle`, `statusText = "Identified"`, `replyText = display`,
       `error = null`, `completedExchangeSeq = completedExchangeSeq + 1` (so an ASSIST-launched
       window still auto-dismisses).
     - if `settingsStore.speakReplies`: speak the spoken line via the existing typed-turn helpers
       (`fetchTtsFileSafely` + `playTtsFileSafely(timing = null, turn = currentCoroutineContext().job)`);
       the phase goes `Speaking` / `STATUS_SPEAKING` while audible and ends `Idle` / `"Identified"`;
       a TTS failure is silent (text stays). No speak-stream, no barge-in, no Conversation-mode
       re-listen (return false). Delete the temp speech file as the existing helpers do.
  7. `NoMatch` → `showIdle("Couldn't recognise that song — try again with the music playing")`,
     clear `replyText`, return false.
- Ensure `cancelActiveWork()` (and the overlay's close/Stop) ends a running song capture cleanly
  (the job cancellation path of `SongRecorder` must release the mic — check that the
  `stopOnCancel` pattern covers it as in `VoiceRecorder`).
- Log once: `Log.i("HermesVoice", "song id: listen=..ms identify=..ms source=.. bytes=..")` —
  numbers and fixed words only (no title/artist, no clip bytes, no lyrics, no raw exception).

### B5. `MainActivity`

- New `res/drawable/ic_song_id.xml`: 24dp vector, music note, same tint/format as the existing
  `ic_car_*.xml` drawables (do **not** add `material-icons-extended`).
- `InputRow`: add `onSongClick: () -> Unit` and an `IconButton` (between the mic button and the
  text field) showing `ic_song_id`, contentDescription `"Identify song"`, disabled while
  `SongListening`/`Identifying`. Overlay wiring: `onSongClick = userAction { if (hasMicPermission()) { viewModel.onMicPermissionGranted(); viewModel.identifySongNow() } else micPermissionLauncher.launch(RECORD_AUDIO) }`.
- Mic button: `isListening` = phase `Listening` or `SongListening` (shows the stop icon);
  contentDescription `"Stop listening"` / `"Stop"` respectively.
- `PhaseProgress`: `SongListening` → level bar reading `micLevel` (same block as `Listening`);
  `Identifying` → indeterminate bar (same as `Transcribing`/`Thinking`).
- Scrim dismiss rule and `Conversation` rendering stay as-is (new phases are not Idle/Error;
  the result fills `userText`/`replyText`, which `Conversation` already shows).
- Auto-dismiss comes from `completedExchangeSeq` + `Idle` (bumped in `runSongId`).

### B6. Prompt + docs

- `Prompts.kt`: append one sentence to the phone-context block (static string; no new
  parameters; keep the rest byte-identical):
  `If the user asks which song has certain lyrics (they quote, sing or mishear lines), call the identify_song tool with the words they said and answer with the title and artist it returns; if it finds nothing or the tool is unavailable, say you couldn't identify it and never guess.`
  Update any prompt test that asserts exact text.
- `README.md`: "What it does" bullet **Song identification** (song button / "what song is this?"
  → 12 s clip → Shazam on the gateway host; lyrics questions → `identify_song` tool; the clip
  goes to your gateway, the gateway host queries Shazam; no new app permissions or keys;
  needs the `songid` Hermes plugin enabled), plus a short **Host setup (songid)** section:
  run `host/songid/install.sh`, add `- songid` to `plugins.enabled` in the gateway's
  `config.yaml`, that's it.
- `docs/SPEC.md`: new section `## 1e. Song identification` — both flows, endpoint contract
  (`POST /api/plugins/songid/identify`, `/health`, payloads, caps, status codes, `identify_song`
  tool), clip format (16 kHz mono PCM16 WAV, 3–12 s), privacy (clip to gateway → Shazam; lyrics
  to Genius/Deezer; nothing in logs), limits (short lyric fragments can misidentify; Shazam
  needs ~5–12 s of clear audio; needs the plugin enabled).
- No version bump in this batch (release step does 0.5.9 / versionCode 24).

### B7. App tests (`app/src/test/java/com/hermesvoice/`)

- `SongIdIntentTest.kt` — B3 positives/negatives.
- `SongIdParsingTest.kt` — `parseSongIdBody`: full match; missing album/year (absent and JSON
  null); `match: null` → `NoMatch`; numbers/null strings (optStringValue safety); long strings
  capped; garbage / missing `match` → `HermesException`.
- Keep every existing test passing; report the real totals from
  `app/build/test-results/testDebugUnitTest/`.

### B8. Build & tests

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
cd hermes-voice
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

Never run two Gradle builds at once; re-run once if the daemon OOMs. Report counts, build
result and APK paths.

---

## Batch C — device verification (parent; not this task)

1. `host/songid/install.sh` ran; user OKs adding `- songid` to `plugins.enabled` in
   `/opt/data/config.yaml`; first request hot-mounts the plugin (check the webapp log for
   `Mounted plugin API routes: /api/plugins/songid/`; restart the gateway if it 404s).
2. Install the new release APK on the test phone (over wireless adb).
   Play a known track on another speaker next to the phone.
3. Say "what song is this?" (or tap the song button): "Listening for music…" (12 s) →
   "Identifying song…" → card `Title — Artist` + spoken line; `adb logcat -s HermesVoice` shows
   `song id: listen=..ms identify=..ms source=shazam bytes=..`.
4. Quiet room → "Couldn't recognise that song — try again with the music playing"; plugin not
   enabled → "Song recognition isn't set up on this server"; no crash.
5. Lyrics: ask "what song has the lyrics 'at first I was afraid, I was petrified'…" → reply
   names Example Song / Example Artist; check the gateway session log for the
   `identify_song` tool call.
6. Regression: normal voice turn, typed turn, a timer action, an unrelated prompt.

---

## Rules

- Do NOT commit, push, change git state, touch devices/emulators, or edit `keystore.properties`,
  build outputs, version numbers, Gradle config, `car/` files, `<hermes-install>`, or
  `/opt/data/config.yaml`.
- No new Gradle dependencies. Host Python deps: only `shazamio==0.9.0` inside
  `/opt/data/tools/songid/venv`.
- Keep the security/privacy invariants: logs carry fixed words/numbers only (no audio bytes, no
  lyrics, no titles, no raw exceptions); server strings only via `optStringValue`; bearer auth
  only; temp files deleted in `finally`; hard size caps and subprocess timeouts.
- Implement the spec as written; flag disagreements or improvements in the final report instead
  of silently redesigning.
- Report: files added/changed, exact commands run with real output (test totals, build result),
  the `plugins.enabled` line to apply, and anything that still needs device checking.
