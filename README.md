<p align="center">
  <img src="docs/banner.png" alt="Hermes Voice" width="820">
</p>

# Hermes Voice

> [!NOTE]
> **This is a fork** of [chopperbro1/Hermes-Voice](https://github.com/chopperbro1/Hermes-Voice), maintained by
> [MrGrindor](https://github.com/MrGrindor) for personal use. All credit for the app goes to the original author;
> it stays under the original [MIT license](LICENSE). Changes in this fork are listed under
> [Fork changes](#fork-changes). Please report bugs that also exist upstream there, not here.
>
> This fork is signed with a different key than upstream releases, so uninstall the upstream app before installing a
> build from here.


An Android voice-assistant app that makes your **[Hermes Agent](https://github.com/NousResearch/hermes-agent)** the phone's **default digital assistant**.

It targets **GrapheneOS** (AOSP, no Google Play Services, no Google STT/TTS): the app is a thin voice client,
and all intelligence, speech-to-text, text-to-speech and memory stay on your Hermes gateway.

![Hermes Voice assistant card — mic and song-ID buttons, an example reply and a "Timer set · Pasta · 5:00" chip](docs/screenshots/assistant-card.png)
![Hermes Voice settings — Speak replies, Listen automatically, Conversation mode, Screen context, Car mic, Wake word, Train wake word, Timers in Clock app, Save / New conversation](docs/screenshots/settings.png)

## What it does

**Latest additions**

- **New in 0.6.4 — security review fixes** — pinned GitHub Actions SHAs with least-privilege
  workflow permissions (`contents: read`, no credential persistence); pinned Gradle wrapper
  SHA-256 checksum; hash-pinned `songid` plugin requirements; a safer `cancel_reminders`
  confirmation gate (negations and questions rejected); screen-context delimiter hardening;
  a pre-decode size limit on the songid `/identify` route; and a fix for a deep-nesting JSON
  crash in the transcribe stream.
- **Playlist names that collide with song titles (0.6.3)** — `play_playlist` now asks Plexamp's
  media library for the playlist with the exact name and plays it directly, so "play my playlist
  named general" plays your General playlist instead of the track "The General Lee"; the old search
  is kept as fallback.
- **Plexamp from the car without a tap (0.6.2)** — `play_playlist` now launches Plexamp directly
  from the car screen when **Display over other apps** is allowed for Hermes Voice (the same permission
  used for Clock launches); without it, the tap-to-run notification fallback remains.
- **Live speech-to-text (0.6.1)** — spoken turns stream 16 kHz mono audio to the gateway's
  `/api/audio/transcribe-stream` while you talk, so the transcript is ready when you stop. Needs a
  gateway STT provider with a live wire (for example the OpenRouter realtime provider); otherwise
  the app falls back to uploading the clip to `/api/audio/transcribe`. In testing this cut the
  transcription stage from around 0.7 s to under 0.1 s.
- **Nextcloud Notes lists (host plugin `nextcloud_notes`)** — create grocery, shopping and to-do
  lists in Nextcloud Notes by voice, add items, check items off, remove them and read the list back.
  See **Host plugins** below for setup and examples.
- **Voice media control (0.6.0)** — "play", "pause", "next track", "previous track" and "stop"
  control whatever is playing on the phone (`media_control`), and `play_playlist` opens Plexamp and
  plays a named playlist or song through Plexamp's own search.
- **Smart lights (host plugin `lights`)** — on/off, toggle, brightness, colour temperature and
  colour for Roku Smart Home, TP-Link Kasa and (optionally) Home Assistant devices.
- **Song identification (0.5.9)** — identify music by sound (Shazam on the host) or by lyrics
  (Genius/Deezer), with the song-ID card and spoken title/artist.

**Also built in:** conversation mode, voice barge-in, the on-device "Hey Hermes" wake word, opt-in
screen context, quick phone actions (timers, alarms, reminders, open app, web search, dialer,
flashlight), and a car tile for AARE, Gearslip, myCar and Android Auto. See `docs/` for the detailed
specs behind these features.

- **Assistant role**: implements `android.intent.action.ASSIST`; selectable in
  **Settings → Apps → Default apps → Digital assistant app** (GrapheneOS/AOSP).
- **Voice in**: records with `AudioRecord` and energy-based end-pointing (auto-stop on silence). While you
  speak, the app streams 16 kHz mono PCM to the gateway's `/api/audio/transcribe-stream?purpose=conversation`
  when its STT provider supports live transcription, so the transcript is ready when you stop. If that
  route is unavailable or fails, it uploads the recorded WAV to `/api/audio/transcribe` (whatever STT the
  gateway is configured with — e.g. local Whisper).
- **Brain**: drives the real Hermes agent over the gateway WebSocket JSON-RPC protocol
  (`session.create` / `session.resume` → `prompt.submit` → `message.delta` / `message.complete`), so the
  assistant has your agent's memory, skills, tools and session history. A `hermes-voice` conversation persists
  across turns (shared with Hermes Desktop/Webapp).
- **Voice out** (gateway TTS; can be turned off in Settings):
  - Spoken turns on the phone are read aloud **while the reply is still being written**: the `message.delta` text,
    with action and code blocks filtered out (`SpeakableText`), goes over the WebSocket `/api/audio/speak-stream`,
    and the PCM that comes back plays through `AudioTrack`.
  - `POST /api/audio/speak` + `MediaPlayer` (one clip per reply) is the fallback when the stream cannot be opened or
    ends without any audio. Typed turns and the car always use it.
  - Tapping the mic while Hermes speaks stops the speech and starts listening. If the stream breaks off after part of
    the reply was heard, the card says "Speech was interrupted" and does not start over; the text stays.
- **Interrupt by talking**: while the reply to a spoken turn is read aloud on the phone, just start talking. The speech
  stops, what you say is recorded from its first word and answered as the next spoken turn. This needs the microphone
  permission and keeps the microphone open while Hermes speaks (Android shows its microphone indicator). It needs the
  phone's echo canceller; if that is unavailable, barge-in stays off. How well echo cancellation works differs per
  device. Typed turns and the car do not use it. In this fork it is a setting (**Settings → Interrupt by talking**),
  off by default.
- **Conversation mode** (off by default; **Settings → Conversation mode**): after the reply to a spoken turn the phone
  listens again by itself, so you can keep talking without tapping the mic. To end it, say just "stop", "stop
  listening", "end (the) conversation", "that's all", "that's it", "goodbye" / "good bye", "bye" or "never mind", tap
  Stop, or say nothing. Typed turns and the car do not use it.
- **Wake word** (off by default; **Settings → Wake word**): say "Hey Hermes" and the assistant opens and listens. You
  first record it three times in Settings (**Train wake word**). While it is on, a microphone foreground service listens
  in the background, with a notification and Android's microphone indicator. Your voice is compared on the phone with
  those three samples (DTW over MFCC features): no cloud STT, no Google services. It listens only while no Hermes Voice
  screen is showing. With "Display over other apps" allowed (**Settings → Timers in Clock app**) the assistant opens by
  itself, otherwise you get a notification to tap. Turn it on again after a reboot or an update.
- **Screen context** (off by default; **Settings → Screen context**): needs **screen access** enabled for Hermes Voice in
  Android's **Settings → Accessibility**. Hermes then gets the **text of the last screen you were on** (not its own UI)
  with each request, so you can ask "what's on my screen?", "read this" or "summarise this page". No screenshots or
  images, ever; the text goes only from the app to your gateway; password fields are skipped; the snapshot is used only
  within 2 minutes of capture and is dropped when the service disconnects or the setting is turned off; Hermes Voice's
  own UI, the system UI and keyboards are never read.
- **Phone actions**: Hermes emits a fenced ```` ```hermes-device ```` JSON block; the app parses and executes it
  natively. A prompt hint in every turn tells the agent which actions exist and to keep replies short.
- **Song identification** ("what song is this?"): the song button (music-note icon next to the mic) or saying
  "what song is this?" records a 12 s clip of the music playing (from the phone's own speakers or around it — the app
  does not pause playback to record) and sends it as a 16 kHz mono WAV to
  the gateway's `songid` Hermes plugin, which identifies it with Shazam **on the host**; the card shows
  "Title — Artist" (plus album/year when known) and speaks it. Asking which song has certain lyrics goes through the
  agent's `identify_song` tool instead (Genius/Deezer lyric search on the host). The clip goes only to your own
  gateway (which queries Shazam); no new app permissions and no API keys in the app. Needs the `songid` plugin
  enabled on the gateway — see *Host plugins* below.
- **Voice media control**: `media_control{action}` sends media keys to whatever is playing on the phone
  (`play` / `pause` / `toggle` / `next` / `previous` / `stop`). `play_playlist{name}` opens Plexamp and plays a
  playlist or song by name through Plexamp's own search; say the name as Plexamp knows it, without the word
  "playlist" ("play the Example Playlist in Plexamp"). Plexamp is the only app targeted; see the
  action table below.
- **Smart lights** (host plugin `lights`): "turn on the lights", "turn off the desk lamp", "dim the desk lamp to
  40%", "set the desk lamp to warm white". The `lights` Hermes plugin gives the agent `list_lights` and
  `control_lights` tools for **Roku Smart Home** (cloud), **TP-Link Kasa** (LAN) and optionally **Home Assistant**
  (other brands). It must be enabled in the agent profile the app uses (the app's **Agent profile** setting; it
  may not be the default profile) — see **Host plugins** below.
- **Nextcloud Notes lists** (host plugin `nextcloud_notes`): "make a grocery list in Nextcloud Notes with
  milk, eggs and bread", "add butter to my grocery list", "check off the milk on my grocery list",
  "remove the bread from my grocery list", "what's on my grocery list?". The `nextcloud_notes` plugin
  gives the agent tools to create/read notes and manage Markdown checklist lists (add items, mark items
  done, remove items) in your Nextcloud Notes account. It must be enabled in the agent profile the app
  uses — see **Host plugins** below.
- **Car tile (AARE / Gearslip / myCar / Android Auto)**: a Car App Library tile so you can talk to Hermes from
  the car screen, with the car's own microphone where the host offers it — see **Car (AARE / Gearslip / myCar /
  Android Auto)** below.

| Action | Example utterance | What happens |
|---|---|---|
| `set_timer` | "Set a timer for 5 minutes for pasta" | Set in the system Clock app; in-app timer as the fallback (see below) |
| `set_alarm` | "Set an alarm for 7:30" | Set in the system Clock app; in-app alarm at the next 7:30 as the fallback |
| `set_reminder` | "Remind me in 20 minutes to check the oven" | In-app `AlarmManager` (exact, Doze-safe) → high-priority notification |
| `cancel_reminders` | "Cancel all my reminders" | Clears pending in-app reminders |
| `open_app` | "Open Spotify" | Launches the matching launcher activity |
| `web_search` | "Search for the weather tomorrow" | Opens DuckDuckGo (`https://duckduckgo.com/?q=…`) in the browser |
| `call` | "Call 555-1234" / "Call Mom" | Opens the dialer (`ACTION_DIAL`). Contact names need Contacts permission |
| `flashlight` | "Turn on the flashlight" | `CameraManager.setTorchMode` |
| `media_control` | "Pause the music" / "Next track" | Sends the matching media key (`play`/`pause`/`toggle`/`next`/`previous`/`stop`) to whatever is playing |
| `play_playlist` | "Play the Example Playlist in Plexamp" | Plexamp search-and-play (`MEDIA_PLAY_FROM_SEARCH` + `query` = the name as said, without "playlist"); result `Playing <name> · Plexamp` |

**Timers and alarms** go to the system Clock app first. Hermes Voice keeps its own timer or alarm instead when

- the Clock app may not be launched: Android silently blocks launching another app while Hermes Voice is in the
  background, e.g. for a request from the car screen. **Settings → Timers in Clock app** shows whether "Display over
  other apps" is granted to Hermes Voice, which lifts that block for the Clock app and for
  `play_playlist`, and has a button to allow it. Without it the Clock result
  says `allow "Display over other apps" to use Clock`; or
- no single app handles the request: there is no Clock app, or there are several and no default (Android would only
  open its chooser).

An in-app timer shows a countdown notification with Cancel; in-app timers and alarms ring with the alarm sound until
stopped (10 min at most). In-app timers follow the phone's wall clock, so changing the phone's time shifts them. The app
hands a timer or alarm to the Clock app but gets no confirmation back: "Timer set" then means that the Clock app was
launched with it.

`open_app`, `web_search`, `call` and `play_playlist` launch directly while Hermes Voice is on the phone's
screen. From the car, `play_playlist` also launches Plexamp directly when **"Display over other apps"** is
allowed for Hermes Voice (**Settings → Timers in Clock app**), the same permission used for Clock launches;
without it — and for `open_app`, `web_search` and `call` from the car — they post a notification to tap
("Open the phone and tap the notification to open Spotify"). In-app timers and alarms, reminders and these
taps all need the **Notifications** permission; without it the result ends in "notifications off".

Other abilities come from Hermes itself (questions, research, calendar/email tools, notes, cron, …) — anything
the agent can do, it can answer aloud.

Text input is always available too ("Type instead…"), and an automation hook lets you **prefill** the prompt
field (the user must still tap Send — external text is never sent automatically):

```bash
adb shell am start -n com.hermesvoice/.MainActivity --es prompt "set a timer for 5 minutes"
```

## Requirements

- A reachable **Hermes Agent** gateway (v1.0.x) with the **Webapp** listener enabled (configured with Nous
  Portal OAuth or another interactive sign-in provider). Check on the Hermes host:
  ```bash
  hermes webapp --status        # e.g. "Serving at http://127.0.0.1:30629"
  ```
  The app uses these gateway endpoints (verified against Hermes Agent v1.0.8):
  `GET /auth/native/authorize` · `POST /auth/native/token` · `POST /auth/native/refresh` · `GET /api/auth/me` ·
  `POST /api/auth/ws-ticket` · `WS /api/ws` (JSON-RPC) · `POST /api/audio/transcribe` ·
  `WS /api/audio/transcribe-stream` (optional live STT; falls back to the upload when unavailable) ·
  `POST /api/audio/speak` · `WS /api/audio/speak-stream` · `GET /api/audio/voice-config`. Each WebSocket is opened
  with its own one-time ticket from `/api/auth/ws-ticket`. (`speak-stream` was checked against the gateway's source, not
  as part of that live check.)
- **Recommended gateway setting for phone actions**: `voice.concise_responses: false`. Spoken turns are sent with
  `voice_turn: true`, and by default the gateway then tells the model not to use code blocks, while phone actions need
  the fenced `hermes-device` block. The app's prompt says that the block is required anyway, but how reliably models
  follow that with the setting left on has not been measured.
- A way for the phone to reach that listener. When the gateway has `webapp.public_url` configured (e.g.
  `https://<machine>.<tailnet>.ts.net`), use that public URL as the app's **Server URL** so browser sign-in
  redirects work cleanly. The listener binds loopback by default, so pick one:
  - **Tailscale Serve (recommended)**: put the phone and the Hermes host on the same tailnet and run
    `tailscale serve --bg <webapp-port>` on the Hermes host (or a container that can see it). The app then uses
    `https://<machine>.<tailnet>.ts.net` — real TLS, private to your tailnet. Never use `tailscale funnel`
    (public) for this.
  - **Cloudflare Tunnel** to the Webapp port (gives an `https://…` URL without a VPN app).
  - **LAN only** (not recommended away from home): make the Webapp reachable on your LAN, e.g.
    `hermes config set webapp.host 0.0.0.0` (and optionally `hermes config set webapp.port 9120`) then restart
    the gateway; use `http://<hermes-host-ip>:<port>`. Plain `http://` is accepted only for literal private
    LAN IPs (and `localhost`), and your sign-in token travels unencrypted — Settings warns about this.
- Android 9+ (GrapheneOS on a Pixel is the target).

## Host plugins

The app is a thin client: extra abilities come from **Hermes gateway plugins** on the host (agent tools, and for
song ID a Webapp route). They add no app permissions and no API keys in the app. Enable each plugin in every agent
profile the app uses — the **default** profile and the profile selected in the app's **Agent profile** setting
(which may not be the default profile).

| Plugin | What it adds | Tools / routes |
|---|---|---|
| `songid` | song identification (sound via Shazam; lyrics via Genius/Deezer) | `identify_song`, `POST /api/plugins/songid/identify` |
| `lights` | smart lights and plugs (Roku Smart Home, TP-Link Kasa, Home Assistant) | `list_lights`, `control_lights`, `GET/POST /api/plugins/lights/setup` |
| `nextcloud_notes` | grocery, shopping and to-do lists in Nextcloud Notes | `list_nextcloud_notes`, `get_nextcloud_note`, `create_nextcloud_note`, `add_to_nextcloud_list`, `check_off_nextcloud_list`, `remove_from_nextcloud_list` |

### `songid` — song identification

Song identification needs the `songid` Hermes plugin on the gateway host:

1. On the host, run `host/songid/install.sh` from this repo. It installs `/opt/data/tools/songid` (its own venv with
   `shazamio==0.9.0` plus the `songid.py` helper) and copies the plugin to `/opt/data/plugins/songid`. Idempotent;
   it does not touch Hermes itself or any running service.
2. Add `- songid` to `plugins.enabled` in the gateway's `config.yaml` (default profile; add it to the profile the
   phone app uses as well when that is not the default).
3. That's it: the running Webapp listener hot-mounts `POST /api/plugins/songid/identify` (and `GET …/health`) on the
   first request — check the webapp log for `Mounted plugin API routes: /api/plugins/songid/`; restart the gateway
   if it still 404s.

Without the plugin the app says "Song recognition isn't set up on this server". Details in `docs/SPEC-song-id.md`
and `docs/SPEC.md` §1e.

### `lights` — smart lights and plugs

Voice control for lights through the agent (works from Hermes Voice, the car app, Desktop or Telegram).

- **Tools**: `list_lights` lists devices with state and capabilities; `control_lights{device, action, value}` does
  `on`, `off`, `toggle`, `brightness` (0-100), `color_temp` (kelvin, e.g. 2700 warm to 6500 cool) and `color`
  (`#rrggbb` or a name). `device` is the name the user said (partial names and Roku room groups match); `all` is
  every light, sent to all of them at the same time (each light is still independent, so an offline or
  unresponsive bulb does not block the rest); `everything` adds plugs.
- **Backends**:
  - **Roku Smart Home** (cloud, via the `roku-smarthome` package): needs a one-time my.roku.com/smarthome session
    cookie. Roku returns grouped bulbs inside the room group; the plugin lists the group and the individual bulbs
    inside it (e.g. a room group such as **Living Room** plus its bulbs).
  - **TP-Link Kasa** (LAN, via `python-kasa`): no account; scans the configured subnet for Kasa plugs/bulbs.
  - **Home Assistant** (optional REST `home_assistant.url` + `token`): covers Hue, LIFX, WiZ, Tuya and other brands.
- **Install / enable**: the plugin lives at `/opt/data/plugins/lights` with its helper `/opt/data/tools/lights`
  (venv: `roku-smarthome`, `python-kasa`, `requests`), config and docs in `/opt/data/lights/README.md`. Enable it
  for the default profile with `hermes plugins enable lights`. If Hermes Voice uses another profile (check its
  **Agent profile** setting), copy the plugin to `/opt/data/profiles/<profile>/plugins/lights` and run
  `HERMES_HOME=/opt/data/profiles/<profile> hermes plugins enable lights`. Then tap **New conversation** once in
  Hermes Voice — an already-open conversation keeps its cached agent (without the new tools) until you do.
- **Roku sign-in**: open `/api/plugins/lights/setup` in the same browser as Hermes (e.g.
  `https://<gateway>/api/plugins/lights/setup`) and paste a Cookie header / **Copy as cURL** of the `leaves`
  request from my.roku.com/smarthome, `ks.session=...`, or a cookie-editor JSON export. Roku rotates the session
  cookie on every request; sign in in a Private tab with **Stay signed in**, close the Roku tab before pasting,
  and don't reopen my.roku.com in regular Safari afterwards. If Roku returns "session expired", import a fresh
  cookie the same way.
- **Config**: `/opt/data/lights/config.json` (Roku cookie path, Kasa `lan_cidr`/`hosts`, optional Home Assistant
  URL/token); the cookie is saved mode 600 at `/opt/data/lights/roku-cookies.json`. Full notes:
  `/opt/data/lights/README.md`.

### `nextcloud_notes` — lists in Nextcloud Notes

Voice management of grocery lists, shopping lists, to-do lists and other Markdown notes in
[Nextcloud Notes](https://apps.nextcloud.com/apps/notes) (works from Hermes Voice, the car app, Desktop
or Telegram).

- **Tools**:
  - `add_to_nextcloud_list{note, items}` — adds items to a checklist note, creating the note if no note
    with that exact title exists. Items become `- [ ] item` lines; items already on the list are skipped.
  - `check_off_nextcloud_list{note, items}` — marks matching items done (`- [x] item`); reports items that
    were already checked.
  - `remove_from_nextcloud_list{note, items}` — removes matching items from the list.
  - `list_nextcloud_notes{query?}` / `get_nextcloud_note{note}` — find and read notes.
  - `create_nextcloud_note{title, content, category?}` — create a non-list Markdown note (refuses to
    duplicate an existing title).
- **Matching**: note titles match case-insensitively; items match case-insensitively, exact first and
  then by a unique whole-word match with singular/plural tolerance (so "egg" finds "eggs (2)", while
  "milk" does not match "milkshake"). If an item matches several different lines, nothing is changed
  and the candidates are returned so the agent can ask which one; missing items are reported. Only
  checklist/bullet lines are managed; checking off a plain bullet converts it to a checked checkbox.
- **Nextcloud setup**:
  1. Enable the **Notes** app in Nextcloud (Settings → Apps → Notes, or the app store).
  2. Create a dedicated **app password** for Hermes in Nextcloud (Settings → Security → Devices &
     sessions) — don't put your account password on the gateway host.
  3. On the gateway host, write `/opt/data/notes/config.json` (mode `600`):
     ```json
     {"base_url": "https://cloud.example.com", "username": "<nextcloud-user>", "app_password": "<app-password>", "timeout": 15}
     ```
     Use your real Nextcloud base URL; `https://` is recommended (a literal private LAN IP over `http://`
     also works on a trusted network). The plugin reads this file and never prints the password in tool
     results.
- **Install / enable**: the plugin lives at `/opt/data/plugins/nextcloud_notes`. Enable it for the default
  profile with `hermes plugins enable nextcloud_notes`. If Hermes Voice uses another profile (check its
  **Agent profile** setting), copy the plugin to `/opt/data/profiles/<profile>/plugins/nextcloud_notes`,
  run `HERMES_HOME=/opt/data/profiles/<profile> hermes plugins enable nextcloud_notes`, and reload the
  gateway. Then tap **New conversation** once in Hermes Voice so the open conversation picks up the new
  tools.
- **Notes app**: items are ordinary Markdown checkboxes, so you can keep using the Notes app on your phone
  or web to view and tick them as well.
- **Turn it off / rotate**: disable the plugin with `hermes plugins disable nextcloud_notes`, or revoke the
  app password in Nextcloud → Settings → Security.

## Install on GrapheneOS

1. Build or take the signed APK: `dist/hermes-voice-0.6.4.apk` (named `dist/hermes-voice-<version>.apk`; or run
   `./gradlew :app:assembleRelease`).
2. Install it — either
   ```bash
   adb install -r dist/hermes-voice-0.6.4.apk
   ```
   or copy the APK to the phone and open it (GrapheneOS lets you install sideloaded APKs from Files).
3. Make it the default assistant: **Settings → Apps → Default apps → Digital assistant app → Hermes Voice**.
   (The long-press-home / assistant gesture and the power-button assistant shortcut will now open it.)
4. Grant permissions when asked: **Microphone** (voice input), **Notifications** (timers, alarms, reminders, tap-to-run actions), **Contacts**
   (optional, for "call <name>").
5. Open **Hermes Voice** (or the assistant gesture) → gear icon → enter **Server URL** (use the gateway's
   public URL, e.g. `https://<machine>.<tailnet>.ts.net`, when one is configured) → tap **Connect**. The
   system browser opens Hermes sign-in (Nous Portal OAuth or the gateway's provider chooser). While the
   browser is in front, Hermes Voice shows a **"Waiting for sign-in"** notification to keep the app awake in
   the background. After login, the browser briefly visits `http://127.0.0.1:<port>/callback` — that page
   (*"Signed in — you can close this tab. Hermes Voice will finish connecting automatically."*) is the
   hand-off back to Hermes Voice (Hermes requires a loopback redirect for native apps, same as Hermes
   Desktop); the app then signs in automatically and shows **Connected as …**. Tokens refresh automatically,
   and you can **Disconnect** or **Reconnect** from Settings at any time.

### Troubleshooting

- If the browser ends on a `127.0.0.1` error page, the app was stopped/frozen — reopen Hermes Voice and tap
  **Connect** again, and don't swipe Hermes Voice away while signing in.

## Usage

Trigger the assistant (long-press home / assistant gesture) and tap the mic button to speak (or enable
**Listen automatically** in Settings for hands-free listening). Speak, then pause — the
reply appears and is read aloud (if "Speak replies" is on), and requested phone actions run and show as chips.
Tap the mic to stop recording early or to interrupt a spoken reply, type instead, or tap the refresh icon for a new
conversation. The card closes automatically 6 s after an exchange that finished since you opened it with the assistant
gesture, but not while the text field has the focus or holds a draft.

Examples: *"Set a timer for 10 minutes"*, *"Set an alarm for 6:45 am"*, *"Remind me in an hour to call the
dentist"*, *"Open Spotify"*, *"Search for a recipe for lentil soup"*, *"Turn off the flashlight"*,
*"Play the Example Playlist in Plexamp"*, *"Turn off the desk lamp"*, *"Make a grocery list in
Nextcloud Notes with milk, eggs and bread"*, *"Check off the milk on my grocery list"*, *"Remove
the bread from my grocery list"*.

In Settings, "Speak replies", "Listen automatically" and "Conversation mode" are saved as soon as you switch them. Changing the server URL
signs you out, so the app asks first.

**Agent** chooses which Hermes profile answers (e.g. `default` or `work`), from the list your gateway reports; **Server
default** leaves it to the gateway. It applies to the phone and the car. Switching agents starts a new conversation; the
old one stays on the server.

### Response time

What keeps the wait short:

- While you speak, the app refreshes the sign-in if needed, opens the gateway connection and resumes the conversation.
  The prepared connection is checked with a `gateway.ping` (2 s limit) before use; if it is dead, or not ready 3 s
  after transcription, the turn connects afresh.
- Recording ends 750 ms (phone) or 900 ms (car) after you stop speaking, and the silence around your words is cut off
  before the upload (not after a manual Stop).
- Spoken turns are marked `voice_turn`, and resuming skips the transcript (`omit_messages`). A gateway too old to know
  either field is asked again without it.
- Phone replies are spoken as they stream in (see *Voice out*).
- Live speech-to-text (0.6.1) transcribes while you talk instead of after you stop: with a gateway
  provider that supports live STT the transcription stage measured under 0.1 s per turn, around 0.6 s
  faster than the WAV upload; servers without a live provider still use the upload fallback.

Each spoken turn that finishes logs one line with stage durations in ms and no content (`adb logcat -s HermesVoice`;
the car's line starts with `car turn timing:`, `-1` = the stage did not happen):
`turn timing: rec=… stt=… ws=… agent=… tts=… play=… total=…`

## Car (AARE / Gearslip / myCar / Android Auto)

Starting in **v0.4.0**, Hermes Voice includes a Car App Library templated tile (**Hermes**) so you can talk
to Hermes from the car screen.

The two screenshots below are from the AARE car screen (AARE's desktop head-unit emulator; AARE is an
independent project licensed GPL-3.0, and the Plexamp icon shown in its rail is a Plex trademark): left,
the Hermes tile in *Listening…* with the red **Stop** action while the rail mic is active; right, *Ready*
after a spoken turn — the **You** row, the **Hermes** reply with its `✓ Timer set · Pasta · 5:00`
phone-action line, and **Talk**. The bullets below explain how each state is reached.

<table>
  <tr>
    <td><img src="docs/screenshots/car-listening.png" alt="AARE car screen, Hermes tile in Listening… with the red Stop action and the rail mic active" width="400"></td>
    <td><img src="docs/screenshots/car-reply.png" alt="AARE car screen, Hermes tile Ready after a spoken turn: You and Hermes rows with the ✓ Timer set · Pasta · 5:00 action line, Talk button" width="400"></td>
  </tr>
</table>

- **AARE (v0.4.2, recommended)**: [AARE](https://github.com/prototux/AARE) hosts template apps and serves
  the **car microphone** to any `CarAudioRecord` app, and its **Voice assistant** setting can pick **Hermes**
  ("On the car screen, with the car's microphone"). The steering-wheel voice button (or the rail's mic
  button) then launches the Hermes tile with `Intent.ACTION_VOICE_COMMAND`, which makes the tile **start
  listening immediately** (`HermesCarSession.onCreateScreen` / `onNewIntent`): one button press → car mic →
  Hermes → spoken reply, plus phone timers/reminders. No patch, no Settings toggle. AARE's in-app **Preview
  car screen** gives hosted apps the phone's microphone, so the whole flow can be tried without a car.
  Verified on a test phone (AARE 1.6.0 preview): the rail mic button opened the tile in *Listening…*, a spoken
  phrase was transcribed correctly and answered, with the Car mic switch off.
- **Where to find it**: open the car launcher (e.g. **AARE → Apps → Hermes**,
  **[Gearslip](https://github.com/twinksoftware/Gearslip) → Apps → Hermes**, or
  **[myCar](https://github.com/SirioNero/MyCar)**). With AARE the voice button also opens it directly
  (see above).
- **Voice input**: tap **Talk** to record (and **Stop** to finish early, or **Talk** while Hermes is speaking
  to barge in; while it is thinking, **Stop** cancels the request but keeps the conversation), or **New chat** to start a fresh conversation.
  - **Car microphone (preferred, v0.4.1)**: when the Car App host lends the car's own microphone through
    the Car App Library (`CarAudioRecord` → `IAppHost.openMicrophone`), the tile records from it — no phone
    microphone, no Settings toggle. Gearslip does once patched with `docs/gearslip-openmicrophone.patch`
    (upstream Gearslip currently returns `null` from `openMicrophone`; the patch pipes its `CarMic` 16 kHz
    PCM to the app; the patch alone is AGPL-3.0-only — see **License**). Google's Android Auto supports the
    same API natively (for Play-installed apps).
    A host may refuse once, so the app gives up on the car microphone only after two failed attempts in a row, and
    then until the tile is reopened.
  - **Phone microphone (fallback)**: a host that offers no car microphone falls back to the phone's
    microphone (same 16 kHz VAD recorder as the phone app). Android 11+ only lets a background app record
    when a microphone-type foreground service is already running, so in that case turn on **Car mic** in
    **Hermes Voice → Settings** before driving (a notification appears; tap **Stop** or switch it off when
    done). Without it the tile shows *Car mic off* when you tap Talk. The toggle only matters for this
    fallback path.
  - **"No sound from the car mic"**: the host's microphone stream carried only silence. In a real car
    with AARE (seen in a real car) this most likely means the car refused AARE's mic request and AARE fell back to
    the phone's mic, which Android mutes while AARE runs in the background: look for
    `AareMic: car microphone refused, using the phone's` and AARE's `no microphone foreground type` in
    `adb logcat -s AareMic AareCarApp HermesVoice`; Hermes logs one `car mic: …` summary line per attempt
    (bytes, peak, outcome). Details in `docs/SPEC-car.md` → *AARE car microphone in a real car*.
  - **Quiet car microphones (v0.4.7)**: speech detection on the car microphone adapts to the stream's noise
    floor, so quiet car mics are heard too; steady road noise alone does not count as speech. Since v0.4.8
    the phone recorder (phone app and phone-mic fallback) picks up quiet speech the same way.
- **Connection & replies**: reuses the phone app's Hermes connection (same OAuth tokens and session). Connect
  once in **Hermes Voice → Settings → Connect** on the phone and grant Microphone permission there first.
  Replies are always read aloud in the car, as one clip after the reply is complete (`POST /api/audio/speak`; the
  car does not use the streaming path).
- **Car audio**: hosts like AARE (without root/Shizuku) and Gearslip copy the phone's **media** audio to the
  car, so the reply plays as media speech (it ducks music while speaking and follows the car's media volume).
  If the reply is silent, check that the host's car audio is set up (AARE → **Car audio**: screen-capture
  consent or Shizuku/root). Failures are logged under the `HermesVoice` log tag.
- **Look & live captions (v0.4.3)**: on car API 7+ the screen has a header with the app icon, and
  Talk/Stop/New chat have their own icons (Stop is red). While Hermes speaks the reply,
  the Hermes row shows the words as they are spoken (word-by-word captions synced to the TTS audio,
  refreshed only when the text changes, scrolling up line by line in long replies). The three-row layout (status, You, Hermes) stays within an
  800×480 pane without scrolling.
- **Phone actions**: device actions requested by Hermes (timers, reminders, alarms, etc.) execute on the phone
  and are summarized on the car screen as a second line on the Hermes row (`✓ Timer set · Pasta · 2:00`). Only
  completed actions get the ✓; opening apps, searches and calls need a tap on the phone's notification instead.
  Timers and alarms reach the phone's Clock app only with "Display over other apps" granted to Hermes Voice
  (**Settings → Timers in Clock app**); otherwise they are set in-app.
- **Host allowlist**: release builds accept only the verified release signing certificates for **AARE**
  (`net.prototux.aare`, v1.6.0), **Gearslip** (`app.seb3thehacker.gearslip`) and **myCar**
  (`io.github.sirionero.mycar`) plus Google's Android Auto / Android Automotive hosts (from the Car App
  Library's sample allowlist) listed in `app/src/main/res/values/arrays.xml`. Debug builds accept all Car
  App hosts (`HostValidator.ALLOW_ALL_HOSTS_VALIDATOR`) for development and test harnesses.
  *Note*: AARE, Gearslip and myCar all declare `android.car.permission.TEMPLATE_RENDERER`, so Android
  refuses to install two of them side by side on one phone (`INSTALL_FAILED_DUPLICATE_PERMISSION`) — pick
  one host per phone.

## Security & privacy

- No Google Play Services, no Firebase, no telemetry, no analytics. No INTERNET traffic except to your Hermes URL.
- **No auto-submit from external intents**: `--es prompt "…"` only **prefills** the text input field — the user
  must tap Send (external text is never sent automatically, and a prefilled prompt never starts listening or
  auto-dismisses).
- **Listen automatically defaults OFF**: because `ACTION_ASSIST` is exported so the system can launch it, any
  app on the phone could start the activity explicitly. "Listen automatically" is off by default for this
  reason; enable it in Settings if you want hands-free listening.
- **Wake word**: the background service compares audio in memory and never stores, uploads or logs it; only the features of
  the three training samples are kept, in an app-private file. Opening the assistant with the microphone on takes a
  one-time random number that only the app itself knows, so another app sending the same intent just opens the card.
- **Transport security**: use `https://` (Tailscale Serve / Cloudflare Tunnel). Plain `http://` is accepted
  only for literal private LAN IP addresses (and `localhost`) — public hosts and hostnames such as `.ts.net`
  or `.local` require `https://`. URLs with a user name or password, `?`, `#` or an IP address with leading zeros are
  rejected. OkHttp automatic redirects (`followRedirects` and `followSslRedirects`) are
  disabled so requests are never silently downgraded or re-POSTed.
- **Token storage & disconnect**: no password is stored in the app. OAuth bearer access/refresh tokens,
  account label, saved conversation id and pending reminders, timers and alarms are stored unencrypted in the app's private
  `SharedPreferences` (accepted; sandboxed by Android, `android:allowBackup="false"`, and excluded from cloud
  backup and device-to-device transfer via `data_extraction_rules.xml`). Tokens refresh automatically.
  **Disconnect** removes tokens from the device only — the gateway has no revoke endpoint for native tokens,
  so previously issued tokens expire on their own TTL.
- **Lock-screen & temp-file hygiene**: reminder, timer, alarm, phone-action and sign-in notifications use `VISIBILITY_PRIVATE` with
  generic public lock-screen text; account labels/emails are not written to logs; TTS audio temp files are
  deleted when playback finishes, errors or is cancelled, and leftovers of an earlier run at app start. Streamed
  speech is never written to a file.
- **Prompt-injection & device-action limits**: model-emitted `hermes-device` actions are validated and bounded
  (at most 5 actions per reply, duplicates dropped, out-of-range numbers and unknown types refused, reminders, and
  timers plus alarms, capped at 50 entries each; reminder texts, labels, app names, searches and call targets cut to
  200 characters). The block is recognised tolerantly (in the middle of a line, in any case, with spaces after the
  backticks), but one quoted **inside another code block is not executed**. A block that cannot be read is removed and
  reported as "Couldn't read the phone action". `cancel_reminders` only runs when the user's actual utterance asks to
  cancel reminders ("remind me to cancel my gym membership" does not), `call` only opens the dialer (never places a
  call), and `web_search` always opens a fixed URL-encoded DuckDuckGo URL. Other device actions (timers, alarms,
  reminders, opening apps, flashlight) still auto-run on the assistant's reply — keep this residual prompt-injection
  risk in mind when using Hermes with untrusted external content.
- **Stale replies**: if you sign out, change the server or start a new conversation while a turn is running, its phone
  actions do not run and the rest of its reply is not spoken. The turn has already run on the gateway by then.
- **Bounded input**: gateway frames (4 M characters), HTTP responses (8 MiB), streamed replies (200,000 characters) and
  queued speech audio (4 MiB) are capped. During sign-in the loopback listener serves at most 8 connections at a time
  and drops the excess, so another app cannot end the sign-in by opening many.

## Development

```bash
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

- Kotlin + Jetpack Compose, minSdk 28, target/compileSdk 35. Dependencies: Compose (BOM), OkHttp, coroutines,
  Car App Library (`app` and `app-projected` 1.8.0);
  JSON via `org.json` on device and a tiny pure-Kotlin parser for the device-action blocks (so the parser is
  unit-testable on the JVM).
- `docs/SPEC.md` — full wire-protocol and behaviour spec (verified live against Hermes Agent 1.0.8).
  `docs/SPEC-media-voice.md` — voice media control and Plexamp playlists (`media_control`, `play_playlist`).
  `docs/SPEC-oauth.md` — browser OAuth (PKCE + loopback callback + bearer tokens) auth layer spec.
  `docs/SPEC-oauth-fix.md` — application-scoped sign-in flow, `AuthCallbackService` foreground service, and
  concurrent callback server fix.
  `docs/SPEC-fixes.md` — the code-review fix pass.
  `docs/SPEC-security.md` — the security hardening pass (S1–S10).
  `docs/SPEC-car.md` — the car tile. `docs/SPEC-clock-app.md` — timers and alarms in the Clock app.
  `docs/SPEC-latency-1.md` … `-4.md` — the latency work. `docs/SPEC-audit-A.md` / `-B.md` — the fixes from the
  0.5.5 audit.
- Source layout (`app/src/main/java/com/hermesvoice/`):
  - UI and state: `MainActivity` (assist overlay UI), `VoiceViewModel` (state machine), `ConversationLoop`
    (Conversation mode rules), `SettingsActivity`,
    `SettingsStore`, `AppSupport` (shared helpers), `HermesVoiceApp` (in `ActivityLaunch.kt`).
  - Sign-in and HTTP: `NativeAuth` (PKCE + loopback OAuth callback server), `NativeAuthFlow` (application-scoped OAuth
    state machine), `AuthCallbackService` (`dataSync` foreground service keeping the process awake during browser
    sign-in), `AuthSession` (token refresh), `HermesHttp` (shared OkHttp clients), `CancellableCalls`, `HermesClient`
    (sign-in, audio HTTP, agent list, turn preparation), `AgentProfile` (the agents to choose from).
  - Agent turn: `GatewayTurnRunner` / `GatewayTurn` (one agent turn over the WebSocket JSON-RPC), `GatewayJson`,
    `StreamedText`, `TurnGuard` (drops replies of a signed-out or cleared conversation), `TurnTiming` (timing log),
    `Prompts`.
  - Audio in: `VoiceRecorder`, `TranscribeStream` (live transcription WebSocket and the coordinator
    that buffers audio while it opens), `BargeInRecorder` / `BargeInCapture` / `BargeInDetector` (interrupting a reply by
    talking), `RecordingControl`, `FocusHold`, `VoiceEndpointer`, `AdaptiveSpeechLevel`,
    `PcmFrameAssembler`, `PcmTrim` (cuts off silence), `WavEncoder`, `CarMicService`.
  - Wake word: `WakeWordService` (background listening), `WakeWordCapture`, `WakeWordFeatures` (MFCC), `WakeWordMatcher`
    (DTW and its threshold), `WakeWordStore` (training samples), `WakeWordTraining` (the dialog), `WakeDispatch` (one-time
    wake token).
  - Speech out: `SpeakStream` (streaming TTS), `SpeakableText` (what may be spoken), `SpeechFiles` (fetched clips).
  - Phone actions: `HermesDeviceBlocks` (fence rules shared by parser, speech and display), `DeviceActionParser`,
    `DeviceActions`, `ActivityLaunch` (launch or tap-to-run notification), `ClockAlarms` (+ `ClockReceiver`) and
    `ClockStore` (in-app timers and alarms), `Reminders` (+ `ReminderReceiver`, `BootReceiver`), `ReminderStore`.
  - Car (`car/`): `HermesCarAppService`, `HermesCarSession`, `HermesCarScreen`, `CarVoiceController`,
    `CarMicRecorder`, `CarMicRetry`, `CarMicDiagnostics`, `CarTexts`.
- Tests (`app/src/test/java/com/hermesvoice/`): JVM unit tests covering
  - sign-in: PKCE, authorize URLs, loopback callback parsing and server (state validation, excess connections), token
    refresh races, session and auth generations, URL normalisation/cleartext policy;
  - turns: gateway protocol incl. prepared connections and ping (`GatewayTurnRunnerTest`, `GatewayTurnTest`), response
    size limit (`CancellableCallsTest`), choosing the agent (`AgentProfileTest`), `StreamedTextTest`, `TurnGuardTest`, `TurnTimingTest`, prompt contents;
  - speech: `SpeakStreamTest`, `TranscribeStreamTest`, `SpeakableTextTest`, `SpeechFilesTest`;
  - audio: WAV header, VAD end-pointing and adaptive level, PCM frame assembly, `PcmTrimTest`, voice barge-in
    (`BargeInDetectorTest`, `BargeInCaptureTest`), recording stop/hand-over, audio focus bookkeeping;
  - wake word: `WakeWordFeaturesTest`, `WakeWordMatcherTest`, `WakeWordCaptureTest`, `WakeWordStoreTest`, `WakeDispatchTest`
    (synthetic signals, no real voices);
  - actions: parser incl. the fence rules (`DeviceActionParserTest`), guards, execution order (`DeviceActionsRunTest`),
    launch rules (`ActivityLaunchTest`), reminder and timer/alarm stores, alarm and reminder times;
  - car: `CarTextsTest`, `CarMicDiagnosticsTest`, `CarMicRetryTest`.

  The view model, the car controller and screen, the Settings screen and the real `AudioTrack` output have no unit tests.
- Release signing: configure your own release keystore in `keystore.properties` (gitignored — never commit the keystore or passwords). Keep it safe — losing it means future updates cannot install over yours.
- Emulator notes (for headless CI-like testing): use an AOSP `default;x86_64` image. Without KVM, run
  `ANDROID_I_WANT_MY_TCG=yes emulator -avd hv_phone -accel off -gpu swiftshader_indirect -no-window -no-audio`;
  it is slow (minutes to boot) and the virtual network may not come up — `adb reverse tcp:30629 tcp:30629` plus
  `http://127.0.0.1:30629` works as the base URL in that case. `adb root` +
  `cmd role add-role-holder android.app.role.ASSISTANT com.hermesvoice` reproduces the default-assistant role.

## Limitations / ideas

- The wake word only knows the voice and pronunciation it was trained with, and needs the background microphone, which
  costs battery. It is off after a reboot, an app update or Stop until you switch it on again.
- No camera input. Screen context (above) is text-only: it reads the accessibility tree, not pixels, so sparse trees
  (some WebView/Compose apps) mean less text.
- No on-device STT: the gateway must be reachable for each turn (reminder *delivery* is
  local and works offline once set).
- Device actions depend on the agent emitting the `hermes-device` block; occasionally a model may phrase a
  confirmation without emitting it (the reply still appears). See the `voice.concise_responses` setting under
  *Requirements*.
- Reminders, and timers and alarms set in-app, are stored in the app (not synced to a calendar or shown in the Clock app); they
  survive reboot via `BootReceiver`, but only ring once the phone has been unlocked after the reboot.
- A pending in-app alarm cannot be listed or cancelled in the app yet (a running in-app timer can, from its notification), and it
  keeps its moment in time when the phone changes time zone.
- Speech input streams to the gateway (`/api/audio/transcribe-stream`) when its STT provider supports
  live transcription; otherwise the recorded clip is uploaded and transcribed after you stop speaking. Only
  spoken turns on the phone use live streaming STT and streamed, barge-in-capable replies; typed turns and
  the car use the clip upload and one clip per reply (no barge-in).
- Nextcloud Notes tools manage checklists and bullet lines in the Notes app; they do not expose other
  Nextcloud apps. Ambiguous list item names are returned for clarification instead of guessed.
- **Retry** appears only when the request did not reach the agent. If the connection is lost later, Hermes says that the
  request may already have been sent; asking again may carry it out twice.
- In-app timers follow the phone's wall clock; changing the phone's time shifts them.
- Opening an app or the dialer moves the phone away from the assistant card; press Back to return to it.

## Credits and trademarks

- **[Hermes Agent](https://github.com/NousResearch/hermes-agent)** — Nous Research. Hermes Voice is an
  independent project and is not affiliated with or endorsed by Nous Research, Plex, Nextcloud, Google,
  or the car-host projects named here.
- **Car hosts** — [AARE](https://github.com/prototux/AARE) (GPL-3.0; the README car screenshots show its
  UI), [Gearslip](https://github.com/twinksoftware/Gearslip) (AGPL-3.0; see the patch note under
  **License**), and [myCar](https://github.com/SirioNero/MyCar) (AGPL-3.0).
- **Media and notes** — [Plexamp](https://www.plex.tv/plexamp/) and Plex are trademarks of Plex, Inc.;
  Nextcloud and Nextcloud Notes are trademarks of Nextcloud GmbH. Shazam, Genius, Deezer and Spotify are
  names of their respective owners.
- **Platforms and services** — Android is a trademark of Google LLC. GrapheneOS, Tailscale, Cloudflare,
  OpenRouter and other names mentioned here belong to their respective owners; no endorsement or
  affiliation is implied.

Third-party library and icon credits are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); the
Apache-2.0 license text is at [`docs/licenses/Apache-2.0.txt`](docs/licenses/Apache-2.0.txt).

## License

Hermes Voice is MIT-licensed — see [LICENSE](LICENSE) for the full text (copyright (c) 2026 Hermes Voice contributors).

**Exception — `docs/gearslip-openmicrophone.patch`:** this patch modifies the AGPL-3.0-licensed
[Gearslip](https://github.com/twinksoftware/Gearslip) project and is licensed under the
**GNU Affero General Public License v3.0 only (AGPL-3.0-only)**, with upstream copyright
© 2026 Twink Software LLC and contributors. The full license text is in
[`docs/licenses/AGPL-3.0.txt`](docs/licenses/AGPL-3.0.txt); see
[`docs/licenses/README.md`](docs/licenses/README.md) for the scope of the exception. Everything
else in this repository remains MIT-licensed.

Third-party components are credited in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Fork changes

Changes made in this fork, relative to upstream
[chopperbro1/Hermes-Voice](https://github.com/chopperbro1/Hermes-Voice):

- **Interrupt by talking is a setting, off by default** (`0.6.4-grindor.1`). Upstream always keeps the microphone open
  while a spoken reply plays. On phones whose echo canceller lets the reply through (especially at high volume),
  Hermes hears its own voice and answers itself. The new switch in Settings turns barge-in on for phones where the echo
  canceller is good enough; tapping the mic still stops a reply either way.
