# remote-cheat Android client

Native Android app (Kotlin, no libraries) for the remote-cheat daemon. It does what the terminal client
does: list processes, attach, scan, narrow, and write values.

## Requirements

- JDK 17 or newer
- Android SDK with platform 35, found through `ANDROID_HOME` (Android Studio installs both)
- A phone with Android 7.0 or newer, on the same network as the PC running the daemon

## Build and install

```sh
cd mobile
./gradlew assembleDebug       # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug        # or build and install on a phone connected with USB debugging
```

You can also copy `app-debug.apk` to the phone and open it there, after allowing installs from unknown sources.
The APK is signed with the debug key: fine for your own devices, not for the Play Store.

## Connect

1. On the PC, start the daemon so it accepts network connections:
   `remote-cheat-daemon --host 0.0.0.0 --token pick-a-secret`
2. Find the PC's address on your network with `ip -4 addr` (for example `192.168.1.20`). If the PC runs a
   firewall, open port 7777 (Fedora: `sudo firewall-cmd --add-port=7777/tcp`).
3. In the app, tap the menu button (top left), fill in host, port and token, and tap **Connect**. They are
   saved for next time.

## Use

The screen works like a chat: what you send appears on the right, the daemon's answer below it.

1. In the menu, type part of the game's name in the filter and tap the game to attach.
2. Pick the type with the chip at the left of the input (`i32` for most counters, `f32` for decimals).
3. Send what you are looking for:
   - `100`: an exact value
   - `10..20`: a range
   - `1.5~0.1`: a value give or take a tolerance (use this for floats)
   - or tap **Unknown value** to snapshot memory when there is no number on screen (health bars, timers)
4. Change the value in the game, then send the new value or tap a filter chip: **Changed**, **Unchanged**,
   **Increased**, **Decreased**. Repeat until 50 or fewer matches remain: they are then listed.
5. Tap a result to write it, or its lock to freeze it (the daemon rewrites it every 50 ms). The **frozen** chip
   lists frozen values; tap one to unfreeze it.
6. **+** (top right) or **New scan** starts over.

Errors, such as `permission_denied` (run the daemon as root), show up as replies in red.

## Code

| File | Role |
| --- | --- |
| `app/src/main/java/dev/remotecheat/DaemonClient.kt` | Blocking protocol client: one socket, one JSON line out, one line back |
| `app/src/main/java/dev/remotecheat/MainActivity.kt` | Chat screen and side menu, all network calls on one background thread |
| `app/src/main/java/dev/remotecheat/Ui.kt` | Palette and small view builders (no XML layouts, no libraries) |
| `app/src/main/res/` | Dark theme, colors and vector icons |

Every request runs on a single background thread, because Android forbids network calls on the main thread
and the protocol allows one request at a time per connection. Results are posted back to the main thread,
the only one allowed to update the screen. The protocol is in [PROTOCOL.md](../PROTOCOL.md).
