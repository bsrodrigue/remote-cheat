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
3. In the app, fill in host, port and token, and tap **Connect**. They are saved for next time.

## Use

1. Type part of the game's name in the filter, tap **Processes**, then tap the game to attach.
2. Enter the value you see in the game, pick its type (`i32` for most counters), and tap **First scan**.
3. Change the value in the game, enter the new value, and tap **Next scan**. Repeat until a few results remain.
4. Tap a result to write a new value. **Refresh** reloads the live values.

The status line under the buttons shows every reply, including errors such as `permission_denied` (run the
daemon as root) or `not_attached`.

## Code

| File | Role |
| --- | --- |
| `app/src/main/java/dev/remotecheat/DaemonClient.kt` | Blocking protocol client: one socket, one JSON line out, one line back |
| `app/src/main/java/dev/remotecheat/MainActivity.kt` | Screen built in code, all network calls on one background thread |

Every request runs on a single background thread, because Android forbids network calls on the main thread
and the protocol allows one request at a time per connection. Results are posted back to the main thread,
the only one allowed to update the screen. The protocol is in [PROTOCOL.md](../PROTOCOL.md).
