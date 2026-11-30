# ART and system images

Stone uses a prepared Android 16 ARM64 16 KiB image and a rebuilt ART. The system libraries, Android framework, fonts, and configuration come from the image. The runtime runs ARM64 Android code in a macOS process on Apple silicon. See the [source build](../development/build.md) for the image revision, checksum, and preparation commands.

## ARM64 execution

ART uses 32-bit object references. Stock ART expects a heap below 4 GiB, an address range reserved by the macOS Mach-O loader. The [AIM patch series](../../oss/aim-art/README.stone.md) encodes heap references as offsets in a 4 GiB window based at `0x0000010000000000`. The native probe checks the address range and an encoded reference. [ART object references](https://android.googlesource.com/platform/art/+/refs/tags/android-14.0.0_r2/runtime/mirror/object_reference.h) · [ART heap](https://android.googlesource.com/platform/art/+/refs/tags/android-14.0.0_r2/runtime/gc/heap.cc) · [XNU Mach-O loader](https://github.com/apple-oss-distributions/xnu/blob/main/bsd/kern/mach_loader.c#L3681).

The headless runner starts the image's `dalvikvm64` and linker with a private guest filesystem, then maps the rebuilt ART libraries into that filesystem. Both the DEX smoke test and APK launcher use the ART interpreter. [Headless smoke test](../development/diagnostics.md#headless-art-smoke-test).

## Opening an APK window on Apple silicon

The launcher reads the APK manifest and loads its main Activity from DEX. It extracts the APK's `arm64-v8a` libraries as read-only files under Android app data and passes their directory to the app's class loader. Android can use that directory for `System.loadLibrary` and ELF dependency resolution. An APK may also consist entirely of DEX. The library accepts standalone APK files.

Stone initializes per-process Android Mainline modules and launches the APK under its Android application UID. The window presents the foreground Activity and its dialogs using software-rendered Android widgets. AppKit fits and scales the frame and maps mouse input to Android touch coordinates. Copy and Paste exchange plain text with the focused Android editor.

The class loader receives Java shared libraries declared by the APK and found in the image. Launch fails when a required library is missing. Supported session services include Android clipboard access, per-app language, package storage statistics, media session state, and local `PendingIntent` and `Service` dispatch. App language persists with retained profiles.

`AlarmManager` and `JobScheduler` dispatch while the session is open. Jobs marked as persisted can resume when the same retained profile is reopened. Closing the APK window ends its session. Timers cannot wake the Mac or start a closed APK. The host samples battery, low-power mode, and thermal pressure for the session.

## macOS App Library

`Stone.app` opens to the APK library. The library keeps imported APKs, profiles, and launch logs and uses the same runtime as the terminal runner. See the [App Library instructions](../usage.md#app-library) for import, launch, and isolated testing.

## Graphics and WebView

The optional Android GLES driver and macOS ARM64 ANGLE implementation support GPU rendering. Stone offers a Binder Gralloc5 allocator and a mapper for shared graphics buffers. WebView uses a provider and its static shared library APKs from the image. Supported isolated WebView components run in separate ART processes. [Graphics and WebView configuration](../development/build.md#graphics-and-webview) · [Process boundaries](../architecture/native-layers.md#webview-processes).

## Network and service limits

Android DNS queries go to the macOS system resolver through a session-local proxy. Android's active-network and validation flags can be absent even when sockets connect. Stone returns `UNSUPPORTED` for interface and UID traffic accounting and reports zero cellular traffic.

Android apps can manage notification channels. macOS notification delivery is unavailable. Permission requests the host cannot fulfill return a denial through Android's permission result callback. Stone exposes an empty sensor list and reports no bound `AppWidgetManager` IDs. Widget pinning, location fixes, audio output and capture, Android Keystore, system accounts, document selection and URI grants, launcher shortcut pinning, spell checking, and system screenshot callbacks are unavailable.

Stone provides compatibility services for individual sessions. It does not provide a complete Android sandbox. Guest subprocesses honor close-on-exec for kqueue-backed descriptors. Inheritable kqueue-backed descriptors cannot currently be reconstructed across guest exec.
