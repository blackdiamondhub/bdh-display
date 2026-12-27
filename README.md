# BDH Display

Android kiosk app for UniFi Connect displays (`com.blackdiamondlodge.display`, Android 9 / API 28).
It shows the BlackDiamondHub UI full-screen in a WebView, finds the hub over mDNS (`_bdh-hub._tcp`),
bridges doorbell talk-back (`TalkSession`), recovers from renderer crashes and hangs, and serves a
debug HTTP API on port 8787.

## Build

CI (`.github/workflows/build.yml`) builds every PR and push. A push to `main` creates GitHub
release `v<VERSION_NAME>` with the APK attached, but only if that tag doesn't exist yet. To ship a
change, bump `VERSION_CODE` and `VERSION_NAME` in `version.properties`. PR CI fails if app files
changed and the version is already released.

Local build (no Gradle; the SDK is cached in a docker volume):

```
docker run --rm -v android-sdk:/opt/sdk -v "$PWD":/src -e DEBUG_TOKEN_SHA256=<hex> \
  eclipse-temurin:17-jdk bash /src/build.sh      # -> out/bdh-display.apk
```

`build.sh` also runs the plain-JVM unit tests in `test/` (no Android APIs; a failure
fails the build).

Signing: Connect only upgrades an installed app if the new APK is signed with the same key. That
key is stored in the `KEYSTORE_B64` repo secret, and release builds fail without it. Never commit
`*.jks`. Repo secrets:

- `KEYSTORE_B64`: base64 of the keystore (alias `key`, passwords `android`).
- `DEBUG_TOKEN_SHA256`: SHA-256 hex of the debug token. Without it, the POST control endpoints
  are disabled.

## Install

1. Download the APK from the release.
2. In the UniFi Connect UI, upload it under **Manage Apps**.
3. Launch the app on the display (it must be in **app** mode, not web mode).

## Debug API (port 8787, private networks only)

```
GET  /status                 app/webview/memory state, lifetime counters, last_unclean_exit, mem_history
GET  /logs?since=SEQ&n=500   app log (ring buffer)
GET  /logs/file?kb=256       persisted log incl. previous runs
GET  /logcat?n=500           this process's logcat
GET  /screenshot?scale=0.5   JPEG of the window
GET  /discover?secs=6        browse mDNS for hubs
POST /eval /reload /navigate?url= /hub?url=    need the X-Debug-Token header
POST /debug/stall?ms=N       [token] block the main thread N ms (1..60000, once per process)
POST /debug/wave?mode=cycle  [token] test-only assistant overlay injector (see below)
```

Since 1.22, the value of any secret-looking query parameter is
replaced by `[redacted]` in every log line (logcat, `/logs`, `bdh.log`) and in every text or JSON
response (`/status`, `/logs/file`, `/logcat`, errors), so the listen URL reads
`...&screen=[redacted]`. A name is matched exactly (`screen`, `sig`, `code`, `pin`, `otp`,
`session`, `ticket`, `token`, `key`, `secret`, ...) or by one of its words, split on `_ - . ~ +`
and camelCase (`api_key`, `X-Amz-Signature`; not `keyboard` or `author`). Where the name sits
doesn't matter (query, fragment, hash route, nested redirect target, raw or `%`-encoded): it
counts after a boundary (start, whitespace, `? & # ; / ! " ' ( , =` or `%3F %26 %23 %2F %3B`) and
before `=` or `%3D`. A value runs to a raw `&`, `#`, whitespace, `"`, `'`, `<`, `>` or the end
(after `%3D` also `%26`, `%23`); a `;`, `?` or backslash inside it is part of it. JSON responses
are redacted before they are serialized, then again per string value on the way out (so they stay
valid JSON; `/eval` results included). Limit: a secret value containing a raw `'` ends at it,
so the rest of that value is not masked. This is the same rule
as `bdh_sdk.logredact` (`LogRedact`), checked against the same vectors
(`test/fixtures/logredact_vectors.json`). On every start, before the debug server starts, 1.22
rewrites `bdh.log` and `bdh.log.1` redacted. It deletes them if it can't, and if that fails too
`/logs/file` withholds them. `/logs/file` serves whole lines only: a tail that starts mid-line
drops that line.

## Wake-word listening

If the hub has the `voice` container app, the display streams its mic to it nonstop for wake-word
detection on the hub (`ListenSession`). Every 5 min it asks `GET <hub>/display/api/kiosk/` for
`apps.voice` (the app's `http://host:port` origin) and connects a WebSocket to
`<origin>/voice/api/listen?display=<ip>&v=<version>`. It sends 20 ms frames of 16 kHz s16le mono
audio and gets JSON text frames back:

- `hello`: the wake words and the detection threshold; voice 0.2.0b5+ adds `ping` (seconds).
- `ping`: the voice app's keepalive (0.2.0b5+, every 15 s).
- `wake`: chime, a blue border flash, and a `bdh-wake` DOM event on the hub page.
- `config` with `listen:false`: disconnect, then retry in 5 min.

Without a voice app (no `voice` key) the display doesn't listen. A dropped connection retries with
a 1 s to 30 s backoff, reset after a connection that got its `hello` and lasted 30 s; it never gives
up. Because websocket pings only reach the hub's proxy, the display also checks the app itself
(`ListenLiveness`, every 5 s) and drops and reconnects a socket that got no `hello` within 15 s, or,
once the app has shown it pings, that heard nothing from the app for 3 intervals (45 s). Older voice
apps that never ping are held only to the `hello` rule (1.14). Listening stops while the activity is paused, and also during doorbell
talk-back, because Android 9 allows only one `AudioRecord`. A small green dot in the bottom-right
corner shows the mic is streaming. The mic source is `VOICE_COMMUNICATION` (on Connect displays
`VOICE_RECOGNITION` delivers only zeros); after 3 s of exact digital silence it falls back to
`MIC`, then `VOICE_RECOGNITION`. `/status` → `listen` shows state, source, level, failures and the
last wake; `listen.socket` shows `open`, `connects`/`reconnects`, `stale_drops` (liveness
reconnects), `hello`, `ping_s`, `idle_limit_s`, `since_rx_s` (seconds since the app last sent
anything), `messages` and `age_s`.

### Holding the mic quiet (1.15)

A page plays sound the mic shouldn't mistake for a wake word, such as the doorbell's audio in the
cameras pop-up. It calls `BDHDisplay.listenHold(reason, seconds)` while that sound plays, and the
listen socket gets silence instead of the mic until the hold ends. The display keeps the socket and
the mic open, so listening resumes at once.

- A hold lasts at most 60 s. The page renews it while the sound plays; one that goes away without
  releasing it can't keep the display deaf.
- `listenHold(reason, 0)` releases it.
- Starting, releasing and lapsing are logged (`listen: held (...)`), not each renewal.
- `/status` → `listen.hold` shows `reason`, `remaining_s` and `holds` (count).

### Voice assistant switch (1.16)

The hub has an on/off switch for the voice assistant (the home screen's "Voice assistant off" button,
Settings → Voice assistant, or apps such as stays). Off means the display opens no listen socket
and so never opens the mic for wake-word listening. It covers the assistant only: doorbell
talk-back (`talkStart`) opens the mic as before.

- The home page calls `BDHDisplay.assistantEnabled(on)`; off drops the listen socket and releases
  its mic at once, on listens again (rediscovering the voice app if needed).
- Discovery reads `assistant.enabled` from `/display/api/kiosk/` (the hub leaves the voice app out
  while off). Hubs without the switch: a listed voice app means on.
- The voice app (0.3.0b3+) answers a connect with `config` `listen:false` + `assistant_off:true`
  instead of `hello` while off. The display stops and stays off until the page or discovery says on.
- The mic is opened only after the app's `hello` (any app version): a refusal never opens it.
- `/status` → `listen.assistant_switch` is `on` or `off`; changes are logged
  (`listen: voice assistant off (page)`).

### Screen id (1.17)

The hub gives each page connection (`ws/hub/alerts/`) a signed screen id and the page hands it to
the display with `BDHDisplay.screenId(id)`. The display puts it on the listen URL (`&screen=<id>`)
and, when it changes on a live socket (the page reloaded), sends `{"type":"screen","id":...}`
(and again after each `hello`, in case it changed while connecting). The voice app passes it to the
hub when it opens the assistant's tool session, so a page the assistant shows ("show me the menu")
pops up on this screen and nowhere else. Displays before 1.17 send none; the hub then only binds
the assistant to a screen when exactly one display is connected from that address.

## Remote sign-in (1.18)

An admin can sign a wall screen in or out from the hub's Settings → Wall screens, and the hub can
sign every set-up screen in for an admin stay (`RemoteSignin`).

- **Set-up**: an admin signed in at the screen opens Settings → Wall screens there and taps
  *Set up remote sign-in*. The page gets a one-use code from the hub and sends
  `{t:"enrol", code, csrf}` on the sign-in port (below). The app makes a random 32-byte secret, posts it with
  the code, the WebView's session cookie and the page's CSRF token to `/wall-screens/device/enrol/`,
  and keeps it in the app's preferences, pinned to that hub's origin. Page script never sees it.
  Settings → *Remove* at the hub makes the next check-in get a 401; the app forgets the secret.
- **Check-in**: on every hub page load the app posts `/wall-screens/device/check-in/` with
  `Authorization: BDH-Screen <id>:<secret>` and the WebView's cookie. The hub ties that session to
  the screen and returns its CSRF token. If the session cookie changed, the page reconnects its
  alerts socket (`{t:"checkedIn"}` on the port).
- **Sign-in**: the hub sends a one-use grant (60 s) to that page's own socket; the page sends
  `{t:"redeem", grant}` on the port. The app posts it to `/wall-screens/device/redeem/` with the
  credential, the WebView's own session cookie and the CSRF token, installs the rotated session
  cookie for the hub origin only, and answers on the port (`{t:"result", r:{ok,name,reason}}`).
- **Only the top-level hub document**: when a hub page finishes loading, the app makes a message
  channel and posts one end with `WebView.postWebMessage` targeted at the hub's origin, which Chromium
  delivers to the main frame only, and only if its origin matches (`WallBridge`). An app's iframe (the
  app port, another origin) or another site never gets the port, and there's no `@JavascriptInterface`
  method that signs in or sets up. Each new document bumps a generation: messages on (and replies to)
  a port handed to an earlier document are dropped. The page never names a URL: every post goes to
  the configured hub's origin, and the credential only to the origin it was made for.
- Nothing logs grants, codes, secrets or cookies.

### Wall screen as a speaker (1.24)

Apps can pick a wall screen as an announcement speaker (hub #597). The hub sends the clip to the
screen's top-level hub page on its alerts socket; the page plays it. The app's part:

- **Speaker ticket**: a 1.24 hub adds `speaker` to the check-in reply, a signed value bound to this
  screen and the session the check-in left the WebView with. The app passes it to the page on the
  sign-in port as `{t:"speaker", ticket}` after every check-in, and again after a set-up or sign-in
  (the session changed). The page sends it on its own alerts socket; the hub then knows that socket
  is this screen's main frame. An app's iframe never gets the port, so it never gets a ticket. The
  ticket is checked for shape and never logged. An older hub sends none and nothing changes.
- **`BDHDisplay.audioBusy()`** returns `{"talk":bool,"conversation":bool}`: doorbell or camera
  talk-back, or a voice conversation, is using the speaker. Each change is also dispatched to the
  main frame as a `bdh-audio-busy` event (`detail` = the same object). The page doesn't start an
  announcement while either is true. Talk-back now also ends when the page navigates. Stopping it
  never blocks the UI thread: the busy flag clears at once, the socket is closed on another thread
  (that is what frees a mic writer stuck on a stalled go2rtc socket), and the session's own thread
  releases the mic (`TalkSession`, `TalkSlot`; `TalkSessionTest` stalls a fake go2rtc).
- **Logs**: every log line (logcat, the ring buffer, the file) goes through `LogRedact.line`: any
  speech clip path in it is cut to `/speech/clip/<12 chars>...` with its extension, `exp` and `sig`
  dropped, then the usual secret-name redaction runs. Navigation, mDNS, WebView error and console
  logs (message and source) also log URLs as scheme, host, port and path only (`LogRedact.url`).
  `DebugLogTest` checks the text each sink got for a failed clip.

### Voice assistant conversations (1.13)

The voice app (0.2+) holds a spoken conversation with the assistant after a wake on the same
socket. The display keeps streaming its mic throughout, which barge-in needs. Extra messages from
the app:

- binary frames: reply audio, 24 kHz s16le mono.
- `speak_start` / `speak_end`: bracket a reply's audio.
- `speak_stop`: the user interrupted; drop all queued and buffered audio now.
- `state` (`state`: `listening` / `thinking` / `speaking` / `idle`): drives the assistant overlay
  (below).
- `transcript` (`role`: `user` / `assistant`, `text`, `final`): the overlay's caption. Partial
  captions grow until the final one.
- `conversation_end` (`reason`, optional `message`, e.g. `not_configured`): the overlay ends.

The display sends `{"type":"end"}` to end a conversation. It does so when doorbell talk-back
takes the mic or the activity pauses.

`AssistantPlayer` plays the reply audio:

- on an `AudioTrack` in stream mode, with `USAGE_VOICE_COMMUNICATION` / `CONTENT_TYPE_SPEECH`,
  so the platform echo canceller on the `VOICE_COMMUNICATION` mic uses it as its reference;
- through a 30 s queue that drops audio beyond it, so the socket reader never blocks;
- with a 150 ms jitter buffer before each reply;
- flushing on `speak_stop`;
- after `speak_end`, letting the track play out what it holds (up to 1.5 s) before stopping;
- releasing the track at the end of the conversation.

The mic also enables `AcousticEchoCanceler` when the platform has it. Every assistant message is
also dispatched to the page as a `bdh-assistant` DOM event (`detail` = the message).

`/status` → `listen.assistant` shows:

- the state and conversation count;
- the last end reason, the last user text and the last reply;
- `mic_aec` and the voice-call stream volume;
- `playback`: received, played, queued, dropped and flushed ms, segments, flushes and underruns.

The assistant's volume follows the voice-call stream, not the media stream.

### Assistant overlay (1.23)

While the assistant is active the display shows a full-screen native overlay (`AssistantOverlay`,
issue #18) above the page: a flat dim layer, "JUNIPER" and a status line at about a third of the
height, a ribbon wave across 74 % of the width at mid-screen, and a caption card below it
(You / Juniper, 34 px, up to 3 lines, the start trimmed with "…"; hidden until there is text).
It replaces the old bottom pill and the wake border flash. Taps don't reach the page under it.

| Mode | When | Wave |
|---|---|---|
| wake | a `wake` on the listen socket | one swell (850 ms), "Getting ready…" |
| listening | wire `listening` | follows the mic, settles flat in silence |
| thinking | wire `thinking` | slow shallow ripple, not mic-driven |
| speaking | wire `speaking` | follows the reply as it plays |
| end | wire `idle` / `conversation_end` | settles; holds the last caption 900 ms, fades 350 ms |
| offline | `conversation_end` `not_configured` / `busy`, or the socket drops | still line, "Juniper is unavailable" + the app's message |
| error | any other `conversation_end` with a `message` | still line, "Juniper couldn't answer / Try asking again." |

- Wake with no answer from the app in 6 s (assistant off) ends quietly.
- While the reply is still audible, a `listening`, `thinking` or `idle` waits: the wave doesn't flip
  back to the mic while the reply drains. `speak_stop` and teardown clear the reply level at once.
- Pause and talk-back hide it at once (no fade).
- It yields (hides fully, no indicator, state kept; back as it is when the takeover closes) while a
  hub alert or a voice "show" screen is open (`bdh:alert-show` / `bdh:alert-close`,
  `BDHDisplay.assistantYield`; a new page load drops the old document's alert), and while a voice
  "open" screen is up: the hub navigates through `/hub/api/assist/<ticket>/?nav=1`, and a redeemed
  ticket redirects to the page with a `#bdh-assist` fragment (WebView reports only the redirect
  target to `onPageStarted`, fragment included). That marker is the only signal: a refused ticket
  (sent back to the referrer or `/`) and any load that supersedes the request carry none. The
  kiosk strips the marker after load (`history.replaceState`), and the overlay stays hidden on that
  page (reloads included) until the page goes elsewhere or the conversation is over
  (`OverlayYield`). Needs the hub's marker (BlackDiamondHub `hub/views.py` `assist_page`); without
  it a voice "open" doesn't hide the overlay. Other page loads (a reload, the screensaver going
  home, a hub self-reload) don't hide it.
- While it takes the taps it hides the page's own tap prompt (the screensaver's "Tap anywhere"):
  class `bdh-juniper-on` on the root element plus one injected style rule.
- Offline and error draw a flat line at once on entry, even when they replace a running frame loop
  (no ease from the moving wave, no frozen ribbon; `OverlayFrames`), then one timer
  starts the fade.
- Palette: day blush/lavender, night (18:00-06:00) dusty rose/soft gold.
- Reduced motion (animator duration scale 0): fixed shapes, no fade.

Levels: the mic meter runs only in wake and listening, from the same PCM the listen socket sends
(40 ms windows, 25 Hz; -50..-15 dBFS maps to 0..1). The reply meter reads the bytes `AudioTrack.write`
accepted in 20 ms blocks and looks up the block at the playback head, so the wave follows what is
heard, not what is queued. Both smooth with 70 ms attack and 190 ms release, and a level older
than 200 ms counts as silence. Each clear or (de)activation starts a new meter generation: a
partial window from the previous turn is dropped and a level computed before a clear is never
published after it. `speak_stop` is a segment boundary (`PlaybackEngine`): audio already taken
from the queue is dropped, nothing from the old reply is metered after the clear, and the next
reply starts with an emptied track, a fresh level history and a re-read playback head. A wire
`state` is applied against the playback state at that moment, not the last frame's.

Cost: only the wave strip is invalidated, on vsync, while it moves; the loop stops when hidden,
yielded, still or reduced. Two filled ribbons, one wide low-alpha halo stroke and the centre stroke
into reused paths: no per-frame allocation, shaders or blur.

`/status` → `listen.assistant.overlay` shows the mode, `yielded`, `reduced_motion` and, per mode,
frame pacing since the last reset: fps, vsync interval p50/p95/p99/max, janks (> 25 ms), hitches
(30-70 ms), FrameMetrics total p95/p99, and the overlay's own UI-thread work mean/p95/p99/max.

Test-only injector (token; off unless called; real assistant events are ignored while it runs):

```
POST /debug/wave?mode=cycle       loop every state with synthetic levels and sample captions
POST /debug/wave?state=speaking   hold one state (wake|listening|thinking|speaking|end|offline|error)
POST /debug/wave?mode=off         stop and hide
POST /debug/wave?stats=reset      clear the frame stats
POST /debug/wave?replay=barge     replay wake, a reply, barge-in, a second reply, drain and end through the
                                  real listen paths (messages + reply PCM; speaker muted, meters real)
POST /debug/wave?replay=listen    the same up to listening with a caption, then hold (alert / talk-back tests)
POST /debug/wave?palette=night    force the palette from the next show (night|day|auto)
```

`/status` → `listen.assistant.wave_replay` has the replay's step and a 50 ms trace
(`ms mode level audible`). Pausing the activity stops the injector and any replay.

## Crash diagnostics

Android 9 has no ApplicationExitInfo, and a native/GPU crash kills the process without running
Java code. So every 30 s the app rewrites `files/run.marker` (pid, boot id, version, memory, page
stats) and deletes it in `onDestroy`. A marker found at startup means the previous run ended
uncleanly. It is classified as `reboots`, `upgrades`, `bg_kills` or `process_deaths`. For
`process_deaths`, the dead pid's logcat (including `Fatal signal` lines) is recovered into the log
as `prev-logcat`. `/status` shows `lifetime` counters (persisted across runs), `last_unclean_exit`,
and `mem_history` (the last 20 samples, about 10 min). The history is also logged on a renderer
crash or hang and under memory pressure.

## Frozen screens (1.19 - 1.21)

- **Render telemetry.** Every 30 s the `render-tx` thread reads this app's own native log lines
  (`logcat -v threadtime -v epoch -v uid`, no READ_LOGS; at most 3 s and 512 KB per read, a hung
  `logcat` is killed) and counts graphics faults by an allowlist of tags (`Adreno-GSL`, `libEGL`,
  `OpenGLRenderer`, `SurfaceComposerClient`, `ComposerService`, and GPU-thread tombstones; never
  WebView or console lines). Rereads are deduplicated with a high-water mark on the logcat time.
  A fault counts only if it was logged in the last 45 s and while the screen was on and the kiosk in
  front (the cutoff and the sample's screen flags come from one eligibility snapshot; if the screen
  changes while the log is read, that sample sends 0 faults); older lines (a backlog after failed reads, lines from while the screen was off) are shown as
  `faults_stale` in `/status` and never sent as faults. Then one signed sample goes to the hub
  (`/wall-screens/device/render/`). The key is agreed once with ECDH P-256 using the screen's remote
  sign-in credential and is never sent. Each sample is HMAC-signed and echoes the `hub_nonce` from
  the last verified reply. Nothing is sent if the key or the sequence number can't be stored.
- **Stall watchdog.** The `stall-wd` thread pings the main looper. If it has been silent for 30 s
  while the screen is on and the kiosk is in front (started, resumed and focused, all tracked as
  events, so an off-then-on between two polls or an overlay still counts), the process is killed so
  that Connect starts a fresh one. Every screen, focus or lifecycle change and every suspend cancels
  the outstanding ping and restarts a 60 s grace. Other limits: a process at least 60 s old, no
  renderer recovery in the last 60 s, and at most 3 kills an hour per boot. Each kill is reserved in
  prefs first (no kill if that write fails); after the write the screen is read again and the kill
  goes ahead only if the very same ping is still unanswered, nothing changed and no renderer
  recovery has started (a recovery and the final check share one lock).
- **The kill needs the hub's go-ahead.** It runs only if the latest reply was signed by the hub,
  said `restart_frozen: true` ("Restart frozen screens" in Settings → Display) and was sent at most
  120 s ago. No reply, an unsigned or failed reply, or a hub without the render endpoint means no
  kill; the watchdog then only counts `would_kills` and logs them. The setting is never stored on
  the screen.
- **Recovery if the app doesn't come back.** Checked on the Mercer Island screen with 1.20: after a
  watchdog kill the app was running again about 8 s later with no intervention. Mercer Island's AppDaemon `unifi_screen_watchdog` (currently retired, `cycle_enabled: false`) PoE-cycles a
  screen whose hub heartbeat is stale for 5 minutes. Sun Peaks has no automatic recovery: a dead app
  stays dead until `connect.ps1 launch -Site bdl` or a reboot. Keep "Restart frozen screens" off at a
  site until it has been checked there.
- `/status` → `render` shows the post result (HTTP status and the hub's error code only, never reply
  text), key and nonce state, the effective `restart_frozen`, the watchdog decision, `would_kills`,
  `main_stall_s`, `frame_age_s`, `log_ok`, `log_status`, fault counts (`faults_seen`,
  `faults_stale`, `faults_unread`) and the last sample. `lifetime.ui_stalls` counts watchdog kills.
- `log_ok` is true only when the read completed (logcat exited 0; a non-zero exit is `log_status`
  `error`), at least one line parsed, and the probe line this app logs just before each read was
  found. Android 9 gives an ordinary app (no READ_LOGS, not in the log group) no uid: logd sends the
  uid only to privileged readers and `-v uid` prints six spaces instead
  (`... 1796606431.876        4245  4245 I BDHRender: probe 5`). 1.19 and 1.20 required a uid, so on
  the screen nothing parsed (1.21 fixes it). A blank uid is taken as ours, since logd already limits
  an unprivileged reader to its own uid's lines; a printed uid that isn't ours is rejected.
  `log_parse_fail` in `/status` → `render` counts lines of the last read that didn't parse.
  Test fixtures are generated by a port of the AOSP formatter (`test/.../AospLogcat.java`), never
  hand-written; its default reader is the one this app is (unprivileged), and a test asserts that.
- A read that didn't complete (non-zero exit, timeout, too big) is never fault evidence: the sample
  sends 0 fault lines and no kinds, and its fault lines only count in `faults_unread`.
- **Testing the kill path.** `POST :8787/debug/stall?ms=45000` with the X-Debug-Token blocks the
  main thread for up to 60 s, at most once per process: later calls get 409 until the app restarts. With "Restart frozen screens" on, the watchdog
  should kill the process after 30 s; put the Mercer Island screen watchdog in dry-run first.