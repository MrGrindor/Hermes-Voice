# SPEC — Voice media control and Plexamp playlists (phone actions)

Goal: let Hermes Voice control what is playing on the phone by voice, and play a named
playlist (or song/artist) in **Plexamp** by voice. Implemented as two new `hermes-device`
phone actions; no new permissions, no new dependencies, no host change.

Out of scope: car-screen prompt/UI changes, host-side Plex API / Plex tokens, any app
other than Plexamp, changes to flows/lockscreen, the existing actions' behaviour.

## Verified facts (probed on a test phone, Plexamp 4.75.1)

- Plexamp is installed: package `tv.plex.labs.plexamp`, version 4.75.1, launcher activity
  `tv.plex.labs.plexamp/.MainActivity`.
- Plexamp's MainActivity has an intent filter for
  `android.media.action.MEDIA_PLAY_FROM_SEARCH` (also `MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`).
  It reads the string extra **`query`** (`SearchManager.QUERY`) and performs a Plexamp
  search/play. Verified intents:
  `am start -a android.media.action.MEDIA_PLAY_FROM_SEARCH -p tv.plex.labs.plexamp --es query "<text>"`
  - `query = "Example Playlist - Spotify"` plays that playlist.
  - `query = "Example Playlist B - Spotify"` plays that playlist; `query = "Example Playlist C - Spotify"` plays that playlist.
  - `query = "Example Playlist"` plays a track named "Example Playlist"; `query = "playlist Example"` does
    nothing. Plexamp picks by name, so pass the playlist/song name **as the user said it,
    without the word "playlist"**.
  - Without `-p`, Android shows a chooser (Plexamp, other media apps, …); **always target the
    Plexamp package** so no chooser appears.
- The intent is delivered to `onNewIntent` when Plexamp is already running (no restart, no
  double start). The result screen is the normal Plexamp player.
- Media transport keys work on the active session with plain `AudioManager` media key
  dispatch: `input keyevent KEYCODE_MEDIA_PAUSE` paused Plexamp, and the media session
  (`dumpsys media_session`, package `tv.plex.labs.plexamp`) reported PLAYING/PAUSED.

## 1. New action: `media_control`

`{"type":"media_control","action":"play"}` — transport control for whatever is playing
on the phone.

- Allowed `action` values (normalise with `trim().lowercase(Locale.US)`; accept any case):
  - `play` → `KeyEvent.KEYCODE_MEDIA_PLAY`
  - `pause` → `KeyEvent.KEYCODE_MEDIA_PAUSE`
  - `toggle` → `KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE`
  - `next` → `KeyEvent.KEYCODE_MEDIA_NEXT`
  - `previous` → `KeyEvent.KEYCODE_MEDIA_PREVIOUS`
  - `stop` → `KeyEvent.KEYCODE_MEDIA_STOP`
- Send the key with `AudioManager.dispatchMediaKeyEvent`, one `KeyEvent(ACTION_DOWN, code)`
  and one `KeyEvent(ACTION_UP, code)` (both, in that order). Get the manager with
  `appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager`.
- Result chips (done = true): `Playing`, `Paused`, `Play/pause`, `Next track`,
  `Previous track`, `Stopped`.
- Missing or unknown `action` → `notDone("Unsupported: media_control")`.
- A null `AudioManager` or any exception from dispatch → `notDone("Couldn't control media")`
  (never throw out of `execute`).
- Do not try to inspect or query the media session; `dispatchMediaKeyEvent` is enough and
  needs no permission.

Put the pure part in a new file `app/src/main/java/com/hermesvoice/MediaControl.kt`
(unit-testable without Android framework): a command enum (`PLAY`, `PAUSE`, `TOGGLE`,
`NEXT`, `PREVIOUS`, `STOP`), `parse(raw: String?): Command?`, `keyCode(command): Int`
(returns the `KeyEvent.KEYCODE_MEDIA_*` constants) and `label(command): String`. Android
`KeyEvent` constants are compile-time ints so this is fine in JVM unit tests.

## 2. New action: `play_playlist`

`{"type":"play_playlist","name":"Example Playlist - Spotify"}` — pick a playlist (or song/artist)
in Plexamp by voice.

- Read `name` with the existing `clampedArg(action, "name")` (200-char clamp, same as
  other actions). Empty → `notDone("Unsupported: play_playlist")`.
- Build:
  ```kotlin
  val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
      .setPackage("tv.plex.labs.plexamp")
      .putExtra(SearchManager.QUERY, name)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  ```
  `SearchManager.QUERY` is the literal `"query"` Plexamp reads. No `EXTRA_MEDIA_FOCUS`
  (Plexamp ignores unknown focus values and it must not change the search behaviour).
- Launch through the existing `ActivityLaunch.run(...)` so phone foreground, background
  tap-to-run notification and the "notifications off" message behave exactly like
  `open_app`/`web_search`:
  - `LaunchTexts(task = "play \"$name\" in Plexamp", done = "Playing $name · Plexamp", failed = "Plexamp isn't installed")`
- Plexamp package constant `tv.plex.labs.plexamp` in one place (e.g. companion object).
- If Plexamp is not installed the intent does not resolve and `ActivityLaunch.run` returns
  the failed text above (`notDone`).
- Do not report success before the launcher ran, and do not attempt to start Plexamp when
  the launch is blocked (that is what `ActivityLaunch` is for).

### Manifest — package visibility

Android 11+ hides other packages unless they are declared. Add to the existing `<queries>`
block in `app/src/main/AndroidManifest.xml`:
```xml
<intent>
    <action android:name="android.media.action.MEDIA_PLAY_FROM_SEARCH" />
</intent>
```
Without it `resolveActivity` can return null on Android 11+ and the action would claim
Plexamp is not installed. (The existing MAIN+LAUNCHER query is not a substitute for
resolving this action.) No new permissions.

## 3. Prompt (`Prompts.kt`) — change the phone context

Extend `PHONE_CONTEXT` by adding the two actions to the `Actions:` list and one
`Music:` sentence after `Else short/plain.`. The full prompt build must be exactly:

```
[Hermes Voice Android phone; reply aloud: 1-2 sentences, plain text, no markdown lists.]
Phone action? include exactly:
```hermes-device
{"actions":[{"type":"set_timer","seconds":300,"label":"Pasta"}]}
```
Actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders, media_control{action:play|pause|next|previous|stop|toggle}, play_playlist{name}. Omit block if no phone action. Block is app-read, never spoken; include whenever phone action requested, even if told no code blocks/markdown. Else short/plain. Music: play/pause/skip/stop -> media_control; Plexamp playlist/song -> play_playlist{name} with exact name user said, without the word playlist. Lyrics question (quoted/sung/misheard): call identify_song with words said; answer title/artist returned; if nothing/unavailable, say couldn't identify it; never guess.
```

This wording was verified against the live agent on 2026-12-26 (OpenAI-compatible API
server): pause / next / previous / stop / toggle → `media_control` with the right
`action`; "Play the Example Playlist - Spotify playlist in Plexamp" → `play_playlist{name:"Example Playlist - Spotify"}`;
"Play the song Example Song on Plexamp" → `play_playlist{name:"Example Song"}`;
"Play some music" → `media_control{action:"play"}`; plus the existing timer/alarm/reminder/
flashlight/open_app/web_search/lyrics/plain cases still produce valid blocks and short
visible replies. Keep the wording verbatim — do not reword or re-compress it.

Update `PromptsTest.kt`:
- `legacyPrompt` snapshot is now the string above + `\n\nUser said: "Set a 5 minute pasta timer"`.
- the `expectedActions` list includes `media_control` and `play_playlist`.
- keep/update the existing assertions (`never spoken`, `even if told no code blocks/markdown`,
  `call identify_song with words said`, `never guess`, screen-context substrings).

## 4. Docs

- `docs/SPEC.md` §6: replace the prompt block with the one above and add a short note that
  the media actions were verified with the live agent the same way.
- `docs/SPEC.md` §8: add table rows for `media_control` and `play_playlist` (args, behaviour,
  results) and mention `play_playlist` goes through `ActivityLaunch` (same background rules
  as `open_app`). Mention the new `<queries>` entry in §10.
- `docs/SPEC.md` §11a / test list: add the new test class name to the Actions bullet.
- `README.md`: add `media_control` and `play_playlist` rows to the actions table, with
  examples ("Pause the music", "Next track", "Play the Example Playlist - Spotify playlist in Plexamp").

## 5. Tests (JVM unit tests; no new dependencies)

- New `app/src/test/java/com/hermesvoice/MediaControlTest.kt`:
  - `parse` accepts all six actions (including whitespace/case variants) and rejects
    null/blank/unknown values;
  - `keyCode` maps every command to the matching `KeyEvent.KEYCODE_MEDIA_*` constant;
  - `label` returns the six result strings above.
- Update `PromptsTest.kt` as in §3.
- Add a parser test if helpful, e.g. `DeviceActionParserTest` round-trips
  `{"actions":[{"type":"media_control","action":"pause"},{"type":"play_playlist","name":"Example Playlist - Spotify"}]}`.
- All existing tests must keep passing.

## 6. Verification

- JVM unit tests (`MediaControlTest`, `PromptsTest`, `DeviceActionParserTest`) and the
  existing suite pass.
- On-device: transport keys affect the active media session; `play_playlist` opens Plexamp
  and plays the named playlist/song, with no chooser because the package is pinned.
