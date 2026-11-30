# Using Stone

## App Library

After the [source build](development/build.md), open `bin/macos-arm64/Debug/Stone.app`. The APK library shows the number of imported apps and their package names and versions when available.

Choose **Import APK** and select one standalone APK with a launcher activity. Stone copies it into the library and reads its metadata with Android SDK Build Tools. Each package has one entry. A duplicate import leaves the existing entry in place. Click **Open** on an app's row and close its separate APK window to end the Android session.

Managed APKs, profiles, and the latest launch log for each app are under `~/Library/Application Support/Stone/App Library`. If an app fails to start, click **Launch failed** on its row to see the error and open the log when available. Start Stone with `--library-root` and an absolute path to use a separate library for testing.

```sh
mkdir -p "$PWD/bin/macos-arm64/Debug/test/app-library"
open -n "$PWD/bin/macos-arm64/Debug/Stone.app" --args \
  --library-root "$PWD/bin/macos-arm64/Debug/test/app-library"
```

The app bundle uses the runtime paths supplied at build time. For WebView and GPU setup, see the [optional graphics and WebView build](development/build.md#graphics-and-webview).

## Run an APK from Terminal

From the repository root, after [building Stone](development/build.md), run the button fixture with the window helper inside `Stone.app`. For another APK, change `--apk` and the window title.

```sh
mac_build="$PWD/build/macos-arm64"
mac_bin="$PWD/bin/macos-arm64/Debug"
apk_test="$mac_bin/test/apk-window"
python3 tools/macos/run_apk.py --loader "$mac_build/loader/release/linux-run" \
  --image "$mac_build/android16-art" --art "$mac_build/art-runtime" \
  --guest "$apk_test/stone-apk-guest" --bootstrap-dex "$apk_test/bootstrap.dex" \
  --apk "$apk_test/click-counter.apk" --title "Stone Click Counter" \
  --window "$mac_bin/Stone.app/Contents/Helpers/StoneMacApkWindow.app/Contents/MacOS/StoneMacApkWindow" \
  --scratch "$apk_test"
```

- `--scratch` is the parent of the temporary guest session. Point it at a dedicated directory.
- Add `--app-data /absolute/path` to retain private Android data. Stone keeps each APK hash in its own profile and allows one active session per profile. CLI profiles are independent from the library's default profiles.
- Run `python3 tools/macos/run_apk.py --help` for the current options.

The application window supports mouse input and plain-text clipboard exchange with the focused Android editor. See [runtime support and limits](runtime/art.md#opening-an-apk-window-on-apple-silicon) for app behavior.
