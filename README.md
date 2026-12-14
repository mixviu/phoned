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
| Mirror | Screen, keyboard, mouse and two-way clipboard | scrcpy (`phoned-mirror`) |
| Call audio in | The caller's voice through the desk's speakers or headphones | scrcpy `--audio-source=voice-call-downlink` (`phoned-callaudio`) |
| Call mic out | The desk microphone in place of the phone's, on every call | `desk/call-mic.mix watch` plus the phone agent (`phoned-callmic`) |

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

Bind a key to the phone desk with an inputd row: action `apps.launch`, args
`{id: "phoned-desk"}`. MixViu leaves the function keys to the user, so
phoned binds nothing itself.

## Layout

```
android/src/phoned/   the phone-side agent (Java, run by app_process)
build.mix             javac + d8 -> build/phoned.jar
desk/call-mic.mix     desk mic -> phone call uplink
desk/phone-desk.mix   the phone desk window layout
desk/install.mix      install the launchers
desk/applications/    launcher templates (@REPO@ = this checkout)
```

## Where it's going

Grow the agent into a `phone` Bus service: a Mix `--serve` citizen on the
desk that drives the agent over `adb shell -T` with JSON on stdio. For
example: `phone.call.state`, `phone.call.mic`, `phone.clipboard.set`,
`phone.notify.list`, `phone.app.launch`. Binder interfaces don't describe
themselves, but the agent runs inside Android's Java runtime, so it can
reflect on any system service's interface and offer those methods as
generated `.actions`.

Limits: the `shell` user's permissions are the ceiling, the phone is on the
Bus only while adb is connected, and hidden Android interfaces change between
releases.

## Licence

Dual-licensed under [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE), at
your option, the same as MixViu.
