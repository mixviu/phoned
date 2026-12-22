# phoned

Your Android phone, driven from a [MixViu](https://github.com/mixviu/mixviu)
desk over the Bus.

phoned is a MixViu component. It needs a MixViu desk and its Bus, and is no
use without them. The phone side is a small Java agent that runs over adb as
Android's `shell` user (no root, nothing installed on the phone). The desk side
is Mix scripts and launchers. The plan is a Bus service, `phone`, that turns
Android's own system services (Binder) into Bus commands an agent can discover
and call.

It lives in its own repository next to `mixviu/mixviu`, not inside it,
because the phone side has to be Java and Java is not a sanctioned MixViu
language (MixViu is Rust and Mix). The Java is confined to `android/`.
Everything on the desk is Mix.

**Status: lab.** It works end to end on a Pixel 9 Pro XL (Android 17), short
of the one test that needs a live call. Expect sharp edges.

## What works today

| Piece | What it does | How |
|---|---|---|
| Phone desk | Terminal and phone mirror side by side on the current workspace; one key | `desk/phone-desk.mix`, launcher `phoned-desk` |
| Plug watcher | Opens the phone desk when the phone is plugged in, or at login if it already is | `desk/phone-plug.mix`, launcher `phoned-plug` |
| Mirror | Screen, keyboard, mouse and two-way clipboard | scrcpy (`phoned-mirror`) |
| Call audio in | The caller's voice through the desk's speakers or headphones | scrcpy `--audio-source=voice-call-downlink` (`phoned-callaudio`) |
| Call mic out | The desk microphone in place of the phone's, on every call | the `phone` service runs `desk/call-mic.mix watch` (`call.mic.on`/`off`) |
| `phone` Bus service | The phone's actions on the Bus, for scripts, keys and agents | `desk/phone.mix` under `mix --serve` (`phoned-bus`) plus the agent |

## The `phone` Bus service

`desk/phone.mix` is an adapter in the sense of the Bus application contract
(§8). It follows the contract's `actions` and `execute`, so menus, keys,
scripts and AI agents (through mix-mcp's generic `app_actions` and
`app_execute`) can all use it with no adapter work of their own. On the first
request it pushes the agent to the phone, starts it over adb and forwards a
local port to it. Each request is one small HTTP exchange with the agent.

```
send phone "phone.actions"
send phone "phone.execute" id="device.info"
$req = {id: "sms.list", params: {limit: 5}}
send phone "phone.execute" body=$req
send phone "phone.status"
```

| Action | Class | What it does |
|---|---|---|
| `device.info` | query | Model, Android version, battery |
| `call.state` | query | idle, ringing or offhook, plus the audio mode |
| `call.dial` / `call.answer` / `call.end` | intent | Place, answer, hang up |
| `sms.list` / `sms.send` | query / intent | Read the inbox (or `sent`, `all`); send an SMS |
| `contacts.search` | query | Contacts and their numbers |
| `calls.list` | query | The call log |
| `notify.list` | query | The notifications showing on the phone, with their text |
| `clipboard.get` / `clipboard.set` | query / intent | The phone's clipboard |
| `apps.list` / `app.launch` / `url.open` | query / intent | Launchable apps; open one; open a URL |
| `location.get` | query | Last known location |
| `key.press` / `text.type` | input | Keys and typing |
| `binder.services` | query | Every Binder system service on the phone |
| `binder.describe` | query | A service's interface and methods, by reflection |
| `binder.call` | intent | Call any method that takes simple arguments |

The service adds actions of its own on the desk side:

| Action | Class | What it does |
|---|---|---|
| `call.mic.on` / `call.mic.off` | intent | Hook the desk mic into each call as it connects (`redirect`, `beep` options); on at start unless `PHONED_CALL_MIC=off`. Redirect is the default: Android switches the phone's own earpiece and mic off for the call, so the far end hears only the desk mic, with no echo from the phone hearing you in the room (`PHONED_CALL_MIC_REDIRECT=off` or `{redirect: false}` for plain). Redirect also bypasses Android's echo canceller, so a noise gate drops the mic 24 dB below -33 dBFS: it stops headphone leak returning to the caller as an echo. Every 30 s the watcher log (`journalctl --user -t phoned-callmic` on the desk; the phone's own logcat buffer can roll over in under a minute) shows the level, clipping, drift drops, starved waits and underruns |
| `call.mic.status` | query | Whether it's on |
| `toasts.on` / `toasts.off` | intent | Desk toasts for calls and SMS; on at start unless `PHONED_TOASTS=off` |
| `toasts.test` | intent | Show the toast for a sample `{type, data}` event; nothing happens on the phone until a button is pressed |
| `events.recent` | query | The last 50 events it published |

Intent, input and system actions are published on `phone.action.executed`
(contract §5).

### Events

What happens on the phone is published on the Bus:

| Topic | Body |
|---|---|
| `phone.call.changed` | `{state, previous, number?, name?}`: idle, ringing, offhook; the number and contact name when ringing |
| `phone.sms.received` | `{id, from, name?, date, text}`; or `{from, name?, text, via: "notification", key}` for RCS (see below) |
| `phone.notification.posted` | `{package, app, key, title, text}` |
| `phone.events.dropped` | `{counts}`: what the flood guard held back, at most once a minute |

A phone produces a lot of noise, so the flood guard sits at the source, in
the agent (`Events.java`):

- Only changes are reported, never the state found at start.
- Notifications: no ongoing ones, none without a title or text, no re-posts
  of unchanged content, and none from ignored packages. By default those are
  the system UI, Google Play services, and the SMS and phone apps, whose news
  already arrives as `sms.received` and `call.changed`. Set
  `PHONED_NOTIFY_IGNORE` (comma-separated packages) to change the list.
- RCS chats never reach Android's shared SMS store, so Messages
  notifications are the fallback: a new one (not ongoing, not a group
  summary) becomes `sms.received` with `via: "notification"`, unless the same
  text came through the store as a plain SMS in the last 5 minutes, in which
  case it was already reported. `from` is the title if it is a number, or the
  contact's only number, else empty (Reply then opens Messages).
- At most 4 events a minute per source (an app, or an SMS sender) and 30
  overall. Calls are never limited. Excess is counted, not queued.
- A bounded queue of 200, so a desk that stops collecting can't grow it.

The desk collects every second over the forwarded localhost port, which is not
Bus traffic, and caps what it publishes at 20 a minute. Tested with eight
notifications from one app inside a minute (one, then a burst of seven):
four were published, and the other four were counted into a single
`phone.events.dropped`.

### Toasts

Through the desk's `notify` service (toasts with buttons), the service
turns the events that need a person into toasts:

| Event | Toast | Buttons |
|---|---|---|
| Ringing | Incoming call: name or number (critical, 60 s) | Answer, Decline |
| Rang out, not declined from the desk | Missed call: name or number | Call back, Text |
| SMS | SMS from name or number, with the text | Reply, Copy |

The ringing toast is withdrawn as soon as the call is answered or ends,
wherever that happens. Text and Reply open the conversation in Messages on
the phone, which is on the desk in the mirror; Copy puts the SMS on the desk
clipboard, handy for one-time codes. Toasts are driven from the event stream
before the Bus cap, so a busy minute never hides a call. Notifications from
other apps stay Bus events only.

Tested on a Pixel 9 Pro XL (Android 17): every query, `clipboard.set`, and
`binder.call` (`audio.getMode`, `audio.getStreamVolume`,
`power.isInteractive`). Not yet tried on a live phone line: `call.dial`,
`call.answer`, `call.end`, `sms.send`.

Notes from building it:

- System managers take their caller identity from the context they are made
  on. The agent re-badges Android's system context as `com.android.shell`, or
  the clipboard refuses with "Package android does not belong to 2000".
- A `ContentResolver` can't work from `app_process` ("Unable to find app for
  caller"), so SMS, contacts and the call log go through the `content`
  command.
- The shell user lacks `ACCESS_NOTIFICATIONS`, so `notify.list` parses
  `dumpsys notification --noredact`, which it may run.
- `LocationManager` still reports the package as `android`, so
  `location.get` calls `ILocationManager.getLastLocation` directly.

The call mic is the new part. Android 13 added a call-audio interception
system API (`AudioManager.getCallUplinkInjectionAudioTrack()`, used for
features like call screening). Its permission, `CALL_AUDIO_INTERCEPTION`, is
granted to the adb `shell` user, so a program started over adb can play
audio into the outgoing side of a phone call. On the Pixel tested:

- `isPstnCallAudioInterceptable()` is true, and both telephony ports are present
- outside a call, opening the uplink track fails only on Android's mode check
  ("not available in mode MODE_NORMAL")
- the desk-to-phone audio pipe runs end to end

Still open: what the caller hears on a live call, whether the phone's own mic
is replaced or mixed in, and the latency. `redirect`
(`MODE_CALL_REDIRECT`) should take the phone's mic and earpiece out of the
call entirely.

## How a Java program runs on the phone without root

Every Android phone has `app_process`, the launcher that starts each app's
Java runtime. With USB debugging on, adb gives you the `shell` user, which
may run `app_process` on any dex jar it can read. The agent is pushed to
`/data/local/tmp` and runs with the shell user's permissions: screen capture,
input, logs, and call-audio interception. scrcpy's server runs the same way.

## Requirements

- A MixViu desk with an audio interface (PipeWire/PulseAudio), `adb`,
  `scrcpy` and `parec`
- An Android 13+ phone with USB debugging on, authorised for the desk
- To build: a JDK (17 or newer) and an Android SDK with build-tools and one
  platform (`ANDROID_HOME`, default `/opt/android-sdk`), plus `zip`

## Use

```
mix build.mix                    # build/phoned.jar
mix desk/install.mix             # launchers into the desk's apps folder
mix desk/call-mic.mix probe      # what the phone supports
mix desk/call-mic.mix watch      # hook the mic into every call as it connects
```

`call-mic.mix` pushes the jar to the phone on every start. The mic is
`PHONED_MIC_SOURCE` (see `pactl list short sources`), else the default
source. Phone-side log: `adb logcat -s phoned`.

To open the phone desk whenever the phone is plugged in, add
`phoned-plug.desktop` to the desk's `apps_startup.entries` setting.

Bind a key to the phone desk with an inputd row: action `apps.launch`, args
`{id: "phoned-desk"}`. MixViu leaves the function keys to the user, so
phoned binds nothing itself.

## Layout

```
android/src/phoned/   the phone-side agent (Java, run by app_process)
build.mix             javac + d8 -> build/phoned.jar
desk/phone.mix        the `phone` Bus service (mix --serve)
desk/call-mic.mix     desk mic -> phone call uplink
desk/phone-desk.mix   the phone desk window layout
desk/install.mix      install the launchers
desk/phone-plug.mix   open the phone desk when the phone is plugged in
desk/applications/    launcher templates (@REPO@ = this checkout)
```

## Where it's going

- Reply to an SMS from the desk itself (a text field in the toast or a small
  scene) instead of the Messages app in the mirror.
- Complex Binder argument types (Bundles, Intents, Parcelables) for
  `binder.call`, and per-service `.actions` generated from `binder.describe`.
- Wireless adb, so the phone stays on the Bus away from the cable.

Limits: the `shell` user's permissions are the ceiling, the phone is on the
Bus only while adb is connected, and hidden Android interfaces change between
releases.

## Licence

Dual-licensed under [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE), at
your option, the same as MixViu.
