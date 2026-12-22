# JT Control

Control a PC running **jtlabwc** from an Android phone over Wi-Fi: move the
pointer, click, scroll and type on the normal keyboard.

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

!!!NB TURN OFF WIFI POWER SAVING FOR NETWORK MANAGER

```
 Android app (JT Control)                 PC (one jtcontrold per machine)
 ┌──────────────────────────┐  Wi-Fi   ┌─────────────────────────────────┐
 │ touchpad / keys / text   │ ───────▶ │ jtcontrold  (TCP 4713)          │
 │ UDP discovery            │ ◀─────── │   │                             │
 │ gradient + accent style  │ greeting │   ▼                             │
 └──────────────────────────┘          │ $XDG_RUNTIME_DIR/jtlabwc-ctl.sock│
                                       │   │                             │
                                       │   ▼                             │
                                       │ jtlabwc (pointer + keyboard)    │
                                       └─────────────────────────────────┘
```

Every PC runs its own daemon and answers discovery with a stable id
(derived from `/etc/machine-id`) plus its hostname, so several PCs on the
same Wi-Fi never get mixed up: the app lists them and connects to the one
you pick.

## Components

| Path | What |
|---|---|
| `daemon/` | `jtcontrold`, the per-PC Wi-Fi bridge (`jtcontrold.c`) |
| `android/` | the Android app (Kotlin, plain framework views, no AndroidX UI) |
| `patches/` | diff of the jtlabwc changes (already applied to `~/jtupdate/repos/jtlabwc`) |

## 1. jtlabwc

The control socket of jtlabwc gained input injection commands. They run on
the compositor thread and go through the regular cursor/seat paths, so
focus, grabs, window move/resize and the keymap behave exactly as with a
physical mouse and keyboard.

```
pointer move DX DY             relative motion in layout coordinates
pointer abs X Y                warp to layout coordinates
pointer button BTN down|up|click
                               BTN = left, right, middle, back, forward
                                     or a numeric evdev code
pointer scroll DX DY [wheel|finger]
                               wheel axis, positive = down/right
key NAME down|up|tap           NAME is an xkb keysym name (Return, Tab, ...)
text STRING                    type UTF-8 text
```

Rebuild the compositor after pulling the change:

```sh
cd ~/jtupdate/repos/jtlabwc && make
```

Test without the phone (jtlabwc must be running):

```sh
jtlabwcctl raw pointer move 20 0
jtlabwcctl raw pointer click left
jtlabwcctl raw key tap Return
jtlabwcctl raw text hello world
```

## 2. The daemon (one per PC)

```sh
cd daemon && make
sudo make install            # /usr/local/bin/jtcontrold
jtcontrold                   # foreground; -d to daemonize
```

Options (`~/.config/jt/jtcontrold.conf` accepts `port`, `token`, `name`,
`bind`; command line flags override it):

```
-p PORT   TCP/UDP port (default 4713)
-t TOKEN  require clients to authenticate with AUTH TOKEN
-n NAME   machine name shown in the app (default: hostname)
-b ADDR   bind address (default 0.0.0.0)
-d        daemonize
```

A user service is included:

```sh
mkdir -p ~/.config/systemd/user
cp daemon/jtcontrold.service ~/.config/systemd/user/
systemctl --user enable --now jtcontrold
```

Discovery is a UDP broadcast, so keep the bind address at `0.0.0.0` unless
you always connect by IP.

The daemon reads the system accent from `/etc/jt/accent.conf` and the
rainbow flag from `/etc/jt/rainbow.conf` (the files JTLab writes) and sends
them to the app in the greeting, so the phone matches the desktop theme.
JTLab also pushes live changes to `$XDG_RUNTIME_DIR/jtcontrold-ctl.sock`
(`accent #RRGGBB`, `rainbow on|off`); the daemon caches them and relays
them to connected apps as `ACCENT`/`RAINBOW` lines.

The daemon only forwards input commands (`pointer`, `key`, `text`) to the
compositor; theme and reload commands of the local socket stay local.

## 3. The Android app

Open `android/` in Android Studio (AGP 8.5, Kotlin 1.9, minSdk 26) or build
with a local SDK:

On Arch, Debian/Ubuntu or Fedora, `android/install-deps.sh` installs the JDK,
unzip/curl, the Android SDK (platform 34, build-tools 34.0.0) and Gradle 8.7
in one go (`--check` reports what is missing without installing anything):

```sh
cd android && ./install-deps.sh
```

```sh
cd android && gradle wrapper --gradle-version 8.7 && ./gradlew assembleDebug
```

The APK lands in `android/app/build/outputs/apk/debug/`.

Features:

- **Connect screen** (only while disconnected) - discovered PCs are listed;
  tap one, or enter an address manually. It is replaced by the touchpad as
  soon as the connection is up.
- **Everything is the touchpad** - the whole screen is the touch surface:
  drag to move, tap = left click, long press = hold left button (drag),
  two-finger drag = scroll, two-finger tap = right click.
- **Keyboard icon** (bottom center) - toggles the phone keyboard. Typed
  characters, Backspace and Enter are streamed to the PC as they happen.
- **Auto-connect** - on launch the app scans and reconnects to the last PC
  used. Long-press the keyboard icon for the hidden menu: pick another PC,
  tune sensitivity/scroll speed, or set a token.
- **Rainbow** - if the PC's `/etc/jt/rainbow.conf` enables it, the accent
  cycles through the hue wheel (8 s period, 4 fps) automatically. No
  animation otherwise.
- **Fullscreen** - immersive mode, screen and Wi-Fi kept awake while
  connected.
- Input runs at 60 Hz with touchpad-style acceleration (slow moves stay
  precise, fast flicks cover ground), all over the reliable TCP channel.
  A one-second heartbeat detects dead links and the app reconnects on its
  own after a drop.
- Scroll is sent as a finger-sourced axis, so clients scroll smoothly
  instead of stepping like a wheel.

### Look

- Background: the jtsettings ramp, `#070708` at the top to `#030303` at the
  bottom, plus the faint radial accent glow (alpha 0.035). It is rendered
  **once** into a bitmap per size - the idle screen does not animate, so it
  does not drain the battery. Only an accent change invalidates the glow.
- Accent: the color reported by the PC (from JTLab), fallback `#E8A03C`,
  applied to the glow and the keyboard icon.

## Protocol

UTF-8, one command per line.

Client → daemon:

```
AUTH <token>
pointer move|abs|button|scroll ...
key <keysym> down|up|tap
text <utf-8 text>
PING
```

UDP motion fast path (optional, not used by the app; fire and forget,
after the greeting handed out the session id):

```
MOTION <session> <dx> <dy>
SCROLL <session> <dx> <dy>
PING <session>          -> daemon answers PONG <session>
```

Daemon → client:

```
JTCONTROL 1 <id> <name> <port> <accent> <auth> <rainbow> <session>  (on connect)
ACCENT #RRGGBB | RAINBOW on|off                                     (live JTLab pushes)
OK | ERR <reason> | PONG
```

Local feed (JTLab → daemon, `$XDG_RUNTIME_DIR/jtcontrold-ctl.sock`):

```
accent #RRGGBB
rainbow on|off
```

Discovery (UDP 4713): broadcast `JTCONTROL-DISCOVER 1`, each daemon replies
`JTCONTROL-HERE 1 <id> <name> <port> <accent> <rainbow>`.

## Security

Traffic is plain text on the local network and the daemon injects keyboard
input into your session. Only run it on a network you trust, and set a
token (`-t` / `token=` in the config, entered in the app) if other devices
share the Wi-Fi. The daemon never accepts anything but input commands.

## Releases

The repo only carries source; the APK is published on GitHub Releases.

One-time setup - add these repository secrets (Settings → Secrets and
variables → Actions):

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | `base64 -w0 android/jtcontrol-release.jks` |
| `KEYSTORE_PASSWORD` | from `android/keystore.properties` |
| `KEY_ALIAS` | from `android/keystore.properties` |
| `KEY_PASSWORD` | from `android/keystore.properties` |

Then tag a commit:

```sh
git tag v1.0.0
git push origin v1.0.0
```

The `Release` workflow (`.github/workflows/release.yml`) builds the signed
APK and creates the release with `app-release.apk` attached. GitHub adds
the source archives (zip / tar.gz) to the same release automatically, so
the APK and the source are separate downloads in the release tab.
