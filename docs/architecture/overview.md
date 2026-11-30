# Stone architecture

`Stone.app` and the CLI use the same runner on Apple silicon. The app opens to the APK library, which stores APK copies and metadata and passes the selected APK, profile root, and runtime paths to the runner. CLI users supply the runtime paths as arguments and point to the window helper bundled in `Stone.app`.

| Component | Responsibility |
| --- | --- |
| [Stone app](../../src/macos/app-library/) | AppKit library UI, APK metadata and storage, and launch status |
| [Session runner](../../tools/macos/run_apk.py) | Private guest filesystem, Android image mounts, Binder and resolver startup, and guest and window lifetime |
| [Android guest bootstrap](../../src/macos/apk-window/) | ART startup, APK class loading, Android application components, and software-rendered Android frames |
| [AppKit window](../../src/macos/apk-window/Window.swift) | Presents Android frames and sends mouse, text, and clipboard events to the guest |
| [AIM Darwin](../../oss/aim-darwin/) | Maps Android ARM64 ELF, adapts the Linux ABI to Darwin, and hosts Binder and optional graphics bridges |
| [ART and APK fixtures](../../test/macos/) | Smoke checks for DEX execution and APK window input |

The launcher runs ART inside a macOS child process. The AppKit window is a separate process and receives frame and clipboard replies through a dedicated pipe. The runner monitors both processes and tears down the guest when the window exits. Some WebView components may run in additional isolated ART processes.

See the [native compatibility layers](native-layers.md) for execution, filesystem, and graphics responsibilities.
