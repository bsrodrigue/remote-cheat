# remote-cheat Android client

Native Android app (Kotlin, no libraries) for the remote-cheat daemon. It does what the terminal client
does: list processes, attach, scan, narrow, and write values.

## Requirements

- JDK 17 or newer
- Android SDK with platform 35, found through `ANDROID_HOME` (Android Studio installs both)
- Android 7.0 or newer and a PC running the daemon, connected over USB or a trusted network

## Build and install

```sh
cd mobile
./gradlew assembleDebug       # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug        # or build and install on a phone connected with USB debugging
```

You can also copy `app-debug.apk` to the phone and open it there, after allowing installs from unknown sources.
The APK is signed with the debug key: fine for your own devices, not for the Play Store.

### Signed release

From `mobile/`, use the existing private PKCS12 keystore at `.signing/remote-cheat.p12`
with alias `release`. Keep a secure backup outside this checkout. The password is prompted
by `apksigner`. These commands use Android Build Tools 36.0.0 and Info-ZIP.

```sh
set -e
./gradlew assembleRelease lintRelease
tools="$ANDROID_HOME/build-tools/36.0.0"
release=app/build/outputs/apk/release
work=app/build/optimized
mkdir -p "$work"
"$tools/aapt2" optimize --collapse-resource-names --deduplicate-entry-values \
    -o "$work/compact.apk" "$release/app-release-unsigned.apk"
zip -q -d "$work/compact.apk" META-INF/com/android/build/gradle/app-metadata.properties \
    META-INF/version-control-info.textproto kotlin-tooling-metadata.json
"$tools/zipalign" -f -z 4 "$work/compact.apk" "$work/aligned.apk"
"$tools/apksigner" sign --ks .signing/remote-cheat.p12 --ks-key-alias release \
    --v1-signing-enabled false --v4-signing-enabled false --debuggable-apk-permitted false \
    --out "$release/app-release.apk" "$work/aligned.apk"
"$tools/apksigner" verify --verbose --print-certs "$release/app-release.apk"
"$tools/zipalign" -c 4 "$release/app-release.apk"
```

The installable file is `app/build/outputs/apk/release/app-release.apk`. Debug and
release builds have different signing keys and cannot update each other in place.

## Connect over USB

1. On your PC run `python3 -m remote_cheat.daemon --practice-only` from the project root.
2. Enable USB debugging on your phone, connect it and run `adb reverse tcp:7777 tcp:7777`.
3. Tap **Connect to PC**, keep `127.0.0.1` and port `7777`, enter the printed session token and tap **Connect**.
   The app remembers your host, port and filter. A successful connection clears any previously saved token.
4. Tap **Start practice**. Find and pin health, coins and speed in as few scans as possible.
   Try searching for 100, tapping **Hit** and then **Decreased**. Tap the bookmark on the remaining result.

For a local game you control, start the daemon with `--pid PID` in place of `--practice-only`.
Add `--read-only` to disable writes and freezes. The menu lists the available processes.

For Wi-Fi, the daemon needs a network listener (e.g. `--host 0.0.0.0`) and the phone needs the PC’s LAN address.
Traffic, including the token, is unencrypted. Use USB or a trusted network.

## Use

- **Search** accepts a value, `10..20` for a range or `1.5~0.1` for a tolerance. Tap the type selector
  before starting. **Unknown value** snapshots writable memory. Change something in the game and
  submit a new value, or swipe the filter row for comparisons and **Changed by**.
- **Cancel** keeps the last completed search. **Undo** restores the previous candidate set when available.
  It does not revert writes. Results appear automatically for 20 or fewer candidates. For larger sets
  tap **Show first 20**, then use the controls at the bottom to page through matches.
- Tap a value to edit it, its lock to freeze or release it, or the bookmark to name it.
  The header lock lists all frozen values and includes **Unfreeze all**.
- **Watchlist** plots recent samples while the tab is visible. Tap **Pause** to stop live sampling.
  Tap a bookmark to rename or remove it. Removing a bookmark leaves its freeze active.
- **+** clears the current search and preserves pins and freezes. **History** keeps up to 100 steps
  for the current target. **Save profile** stores notes, names, types and the last ten search steps
  on the phone under the target name. Reusing a profile selects a type only. Find addresses again each session.
- The connection survives rotation. Switching targets, detaching or disconnecting clears live state.
  Reopen the menu to reconnect after a dropped connection.

## Code

| File | Role |
| --- | --- |
| `app/src/main/java/dev/remotecheat/DaemonClient.kt` | Blocking protocol client: one socket, one JSON line out, one line back |
| `app/src/main/java/dev/remotecheat/MainActivity.kt` | Search, watchlist, profiles, practice and navigation |
| `app/src/main/java/dev/remotecheat/Session.kt` | Retained connection, scan lifecycle, history and samples |
| `app/src/main/java/dev/remotecheat/Ui.kt` | Palette and small view builders (no XML layouts, no libraries) |
| `app/src/main/res/` | Dark theme, colors and vector icons |

Every request runs on a single background thread, because Android forbids network calls on the main thread
and the protocol allows one request at a time per connection. Results are posted back to the main thread,
the only one allowed to update the screen. The protocol is in [PROTOCOL.md](../PROTOCOL.md).
