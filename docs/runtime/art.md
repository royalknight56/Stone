# ART and system images

By default, Stone directly executes an APK's original DEX using ART, the AOSP framework, and system libraries from the user-selected image. The application process does not depend on a Windows JVM, emulator, virtual machine, or ADB.

## Host and image architectures

| Windows host | Android image | Execution path |
| --- | --- | --- |
| x64 | x86_64 | Native x64 ART and ELF adaptation |
| x64 | arm64-v8a | Experimental ARM64 translation with ART Java JIT enabled automatically |
| ARM64 | Any | Native ART backend not implemented |

The backend is selected from the ELF architecture of image libart.so. The Java JIT option does not select an APK's native ABI. A Windows ARM64 cross-build does not establish that APK execution works.

## macOS native ART probe

`StoneMacArtProbe` is a separate command-line target for Apple silicon. It reads the Android SDK system image `system-images;android-34;default;arm64-v8a` revision 2 and extracts the original ARM64 `libart.so` from the ART APEX. After verifying the library's SHA-256, it maps the ELF load segments and calls `JNI_GetCreatedJavaVMs` in the macOS process. The validated code path reads ART's zero-initialized runtime pointer and expects a VM count of zero.

Build with CMake 3.25 or newer and Apple Clang. Use the installed SDK image as input from the repository root.

```sh
cmake -S src/macos/art-probe -B build/macos-arm64 -DCMAKE_BUILD_TYPE=Debug
cmake --build build/macos-arm64 --config Debug
bin/macos-arm64/Debug/StoneMacArtProbe \
  "$HOME/Library/Android/sdk/system-images/android-34/default/arm64-v8a/system.img"
```

The probe then attempts to allocate a page below 4 GiB. ART uses 32-bit object references and allocates its managed heap in that range. The Mach-O loader reserves the same range for ARM64 macOS processes. [ART object references](https://android.googlesource.com/platform/art/+/refs/tags/android-14.0.0_r2/runtime/mirror/object_reference.h) · [ART heap](https://android.googlesource.com/platform/art/+/refs/tags/android-14.0.0_r2/runtime/gc/heap.cc) · [XNU Mach-O loader](https://github.com/apple-oss-distributions/xnu/blob/main/bsd/kern/mach_loader.c#L3681)

An exit status of `2` means the JNI query succeeded and the host refused the low-address allocation. A status of `0` means both checks passed. Other input or execution errors return `1`. This probe stops before `JNI_CreateJavaVM` and DEX execution.

### Preparing the macOS ART port

The [AIM patch series](../../oss/aim-art/README.stone.md) changes ART's 32-bit object references to offsets within a 4 GiB window at `0x0000010000000000`. The macOS probe reserves that window, makes one page writable, and reads a value through an encoded reference.

```sh
bin/macos-arm64/Debug/StoneMacArtProbe --heap-window
git clone --depth 1 --branch android-16.0.0_r1 \
  https://android.googlesource.com/platform/art build/aosp-art-android16
python3 tools/macos/prepare_art.py build/aosp-art-android16 build/macos-arm64/art-source
```

The preparation tool exports the pinned AOSP commit from the local checkout to a fresh output directory and applies the eight patches there. A macOS ART build uses `-DART_HEAP_REFERENCE_BASE=0x0000010000000000`.

### Running DEX on Apple silicon

The headless launcher uses the Android 16 ARM64 16 KiB Play Store system image revision 7, SHA-256 `182f51ad2b04bbb9cd9464d3e0396a81201db6d9659e1fde5951b6efc1e0a00e`. Its extraction mode omits product media assets, which include names that collide on case-insensitive volumes. Get the archive from the [Android SDK repository](https://dl.google.com/android/repository/sys-img/google_apis_playstore/arm64-v8a-playstore-ps16k-36_r07.zip).

Use a recent Rust toolchain (tested with Rust 1.97.0), Python 3.9 or newer, Ninja, Xcode command-line tools, Android NDK `28.2.13676358`, JDK 17 and a D8 jar. Set `image_archive`, `ndk`, `jdk` and `d8_jar` to those inputs. Prepare `art-source` as above, then run from the repository root.

```sh
mac_build="$PWD/build/macos-arm64"
art_test="$PWD/bin/macos-arm64/Debug/test/art-probe"
cargo build --locked --release --manifest-path oss/aim-darwin/Cargo.toml \
  --target-dir "$mac_build/loader" -p aim-linux-abi -p aim-storage -p android-image-extract
"$mac_build/loader/release/android-image-extract" headless-art "$image_archive" "$mac_build/android16-art"
python3 tools/macos/build_art.py build --art "$mac_build/art-source" \
  --image "$mac_build/android16-art" --ndk "$ndk" --jdk "$jdk" \
  --output "$mac_build/art-runtime"

mkdir -p "$art_test/dex"
"$jdk/bin/javac" --release 11 -d "$art_test/dex" test/macos/art/ArtSmoke.java
"$jdk/bin/java" -cp "$d8_jar" com.android.tools.r8.D8 --min-api 35 \
  --output "$art_test/dex" "$art_test/dex/com/trebledot/stone/probe/ArtSmoke.class"
python3 tools/macos/run_art.py --loader "$mac_build/loader/release/linux-run" \
  --image "$mac_build/android16-art" --art "$mac_build/art-runtime" \
  --dex "$art_test/dex/classes.dex" --main com.trebledot.stone.probe.ArtSmoke \
  --scratch "$art_test"
```

The launcher uses the Android image's `dalvikvm64` and linker, generates linker configuration for a private guest filesystem, and maps the rebuilt ART libraries into that filesystem. ART starts in interpreter mode from the boot class path. The smoke test prints `Stone ART DEX smoke result: 42` after a managed thread writes to an array and the main thread reads the value. This entry point covers headless DEX execution.

### Opening an APK window on Apple silicon

The macOS prototype uses the Android 16 ARM64 image and rebuilt ART above. It reads the APK's manifest, loads the launcher Activity from its DEX, and draws its Android view hierarchy into a software bitmap. AppKit presents the bitmap in a separate window and sends mouse input back to the Activity as Android touch events. This path uses the ART interpreter and runs in a native macOS process without a system virtual machine.

Stone extracts APK libraries for `arm64-v8a` as read-only files in the session's Android data directory. It gives that directory to the application's class loader so Android can resolve `System.loadLibrary` calls and the libraries' ELF dependencies.

Stone initializes Android's per-process Mainline modules and runs the APK as an ordinary Android application UID. Before calling `Application.attachBaseContext`, it binds the launcher's process name to the application thread. The name defaults to the application's process name and then to its package name. `getApplicationContext()` is available in `Application.onCreate`.

The window presents the APK's foreground Activity and its dialogs with software-rendered Android widgets. AppKit fits the Android frame to the display and scales touch coordinates by the same ratio. Use the locally signed [click counter fixture](../../test/macos/apk-window) to check the initial frame and a button callback. By default each launch uses temporary application data. Pass `--app-data` to retain private data for repeated launches of the same APK. The launcher stores a separate profile for each APK's SHA-256.

Android's class loader receives the Java libraries declared by the APK and available in the read-only image's configuration. Missing required libraries cause the launch to fail. Optional libraries are used when present. The current macOS software host exposes an empty Android sensor list, so applications can handle unavailable sensors without waiting for a device service. `AppWidgetManager` is available and reports no bound widget IDs. Pinning widgets is unsupported.

Applications can manage Android notification channels in their data directory. macOS system notification delivery is unavailable. Requests for permissions unavailable on this host return a denial through Android's permission result callback.

The session supports application-local Android clipboard access, app language changes, package storage statistics, media session state, and local `PendingIntent` and `Service` dispatch. App language changes persist with the APK profile. The Mac's Copy and Paste commands exchange plain text with the focused Android text editor.

`AlarmManager` delivers alarms while the APK session is running. `JobScheduler` runs local `JobService` components while the session is open. Jobs marked as persisted resume when the same retained APK profile is reopened. One window can use each retained profile at a time. These timers cannot wake the Mac or start an APK after its window closes. The window host samples battery, low-power mode, and thermal pressure at startup.

The runtime provides Android capability queries for a window session. Features that need a separate host integration include location fixes, audio output and capture, system accounts and credentials, document selection and URI grants, launcher shortcut pinning, spell checking, and system screenshot callbacks. Android Keystore requires a trusted key service and caller isolation. This launcher currently has neither.

The APK session uses a private Unix socket for Android name lookups. The DNS proxy delegates to the macOS system resolver, including its current network configuration. Android's active network and validation flags can be absent while sockets still connect. Stone initializes Android's `TrafficStats` during application binding. Total, interface, and UID counters return `UNSUPPORTED` because this launcher has no Android traffic accounting. Android reports zero cellular traffic because the session has no cellular interfaces.

In addition to the tools for running DEX, use the Android SDK 36 platform, Android SDK Build Tools 36, and CMake with the Ninja generator. Set `android_jar` and `build_tools` to the SDK's platform JAR and build-tools directory. Set `android_clang` to the NDK's `bin/clang`.

```sh
mac_build="$PWD/build/macos-arm64"
mac_bin="$PWD/bin/macos-arm64/Debug"
apk_test="$mac_bin/test/apk-window"
cargo build --locked --release --manifest-path oss/aim-darwin/Cargo.toml \
  --target-dir "$mac_build/loader" -p aim-binder-host --bin aim-binderd
cmake -S src/macos/apk-window -B "$mac_build/apk-window" -G Ninja -DCMAKE_BUILD_TYPE=Debug
cmake --build "$mac_build/apk-window"
python3 tools/macos/build_apk_window.py --android-clang "$android_clang" \
  --android-jar "$android_jar" --build-tools "$build_tools" --jdk "$jdk" --output "$apk_test"
python3 tools/macos/run_apk.py --loader "$mac_build/loader/release/linux-run" \
  --image "$mac_build/android16-art" --art "$mac_build/art-runtime" \
  --guest "$apk_test/stone-apk-guest" --bootstrap-dex "$apk_test/bootstrap.dex" \
  --apk "$apk_test/click-counter.apk" --title "Stone Click Counter" \
  --window "$mac_bin/StoneMacApkWindow.app/Contents/MacOS/StoneMacApkWindow" --scratch "$apk_test"
```

Click **Add one** to increment **Clicks**. The APK prints `ClickCounterActivity.onClick` with the new count to the terminal. Closing the AppKit window ends its ART session.

The window receives frames and clipboard replies on a dedicated pipe. APK and native standard output goes to the terminal log.

To configure WebView, select the provider from the trusted Android image with `--webview-provider`. Supply each static shared library APK it requires with a separate `--image-package`. Paths are relative to `--image` and can point to APK or APK.gz files. Stone mounts these packages read-only and resolves the dependency declarations by library name, version, and signing certificates.

Build the Android GLES driver and Gralloc5 mapper with the Android NDK and the Rust `aarch64-linux-android` target. Set `ndk_bin` to the NDK LLVM toolchain's `bin` directory. Supply a macOS ARM64 [ANGLE build](https://chromium.googlesource.com/angle/angle/+/main/doc/DevSetup.md) with Metal enabled. Its directory must contain `libEGL.dylib` and `libGLESv2.dylib`.

```sh
gles="$mac_bin/graphics"
python3 tools/macos/build_gles_driver.py --android-clang "$ndk_bin/aarch64-linux-android35-clang" \
  --image "$mac_build/android16-art" --build "$mac_build/gles" --output "$gles"
```

For the Android 16 Google APIs image, add these arguments to the launch command.

```sh
--webview-provider product/app/WebViewGoogle/WebViewGoogle.apk.gz \
--image-package product/app/TrichromeLibrary/TrichromeLibrary.apk.gz \
--guest-gralloc-mapper "$gles/mapper.aim.so" \
--guest-gles "$gles/libGLES_aim.so" --angle-dir "$angle_dir"
```

The launcher starts isolation-eligible WebView components in separate ART processes with isolated Android UIDs. Each process receives its own guest data directory and a macOS sandbox restricted to its runtime inputs and the session's Binder channel.

The launcher brings up the session's Binder context manager before ART starts. When `--guest-gralloc-mapper` is supplied, the session publishes the Android 16 Gralloc5 allocator and mounts the mapper read-only under `/vendor`. The allocator passes real shared buffers over Binder, which the Android mapper and ANGLE Metal can both access. Native lookups return the Android reply for unavailable services, and Android uses its standard fallback for the absent vendor HIDL manager. The software window skips Android's optional hardware buffer allocator prewarm.

Guest subprocesses honor close-on-exec for descriptors backed by kqueue. The host re-exec path still needs support for reconstructing inheritable kqueue-backed descriptors.

## Image preparation and resources

StoneSettings can download the official stable AOSP API 37.0 x86_64 system image from its welcome and System pages. Downloads default to `%LOCALAPPDATA%\Trebledot Productions\Stone\System Images`; see [settings downloads](../windows/settings.md#downloading-an-android-image) for licensing, verification, and selection. Android data and preparation caches default to the sibling `User Data` directory, with application logs under `Logs`.

Supported formats include ext4 and the EROFS layouts used by the corresponding Android images. The standalone C++ `StoneImageTool.exe` prepares boot JARs, ART and native dependencies, framework-res.apk, fonts, configuration, and system CAs. Cache identity includes the image and preparation tool; caches cannot be shared across images or architectures.

The system image is a read-only resource source, while application data uses separate writable mounts. Cold preparation and execution require no Windows JDK/JVM or installed .NET runtime. On-demand access to all resources in a complete image is not fully connected. Fonts and Canvas use image resources and libhwui.

### WebView image resources

Image preparation examines the immediate package subdirectories under `app` and `priv-app`. It selects directories whose names contain `webview` or `trichrome` (case insensitive) and copies regular files ending in `.apk` directly inside them. Other application APKs and providers stored under different directory names are not copied.

It reads `system`, `product`, and `system_ext` partitions from GPT/super images, including `_a` slots and sparse containers. For `product` and `system_ext`, each partition is resolved independently: a separate partition takes precedence; if it is absent, the corresponding directory embedded in the system filesystem is used instead. A separate partition and its embedded counterpart are not merged.

Copied APKs retain their original bytes and guest paths. Provider libraries under each package's `lib/<architecture>/` directory are preserved too. Library symlinks must resolve inside the selected image's system, product, or system_ext partitions; cycles and escaping links are rejected. The image's optional `libwebviewchromium_plat_support.so` and its dependencies are also prepared. The sorted candidate APK paths are published in `/system/etc/stone-webview-apks.list` after all copies succeed. Successful preparation without candidates produces an empty list.

Some Google Play images contain only small `WebViewGoogle-Stub` and `TrichromeLibrary-Stub` APKs with no WebView engine. Copying or verifying those packages does not supply one. A complete provider, its shared-library dependencies, and native loading/rendering support are still required.

## Execution and compilation

For x86_64 images, Java JIT is not proactively enabled by default; explicit `--enable-jit` enables it for one launch. ARM64 images enable Java JIT automatically. The interpreter path defaults to warmup=100 and optimization=1000; the experimental native block path uses 1000/10000. Explicit parameters take precedence.

`--enable-aot` uses image dex2oat to generate persistent OAT/VDEX for the actual APK; see [APK AOT](art-aot.md). ARM64-to-x64 native blocks and disk caching are independent of ART Java JIT; see [translation caching](arm64-translation-cache.md).

ELF/TLS, calling conventions, JNI, signal recovery, and Windows executable-page adaptation are managed by the [native compatibility layers](../architecture/native-layers.md). Application native class-loader namespaces remain limited; complete static imports do not establish JNI application compatibility.

## WebView provider selection and loading

The in-process `webviewupdate` service reads the image's `config_webview_packages` resource and provides independent copies of its configured/default provider descriptions. At application startup, it checks the prepared candidate paths and uses the image's manifest parser and full-content APK signature verifier. It requires WebView library metadata, DEX code, and an embedded or adjacent native library for the active ABI. Image resource overlays and installed provider updates are not applied.

Automatic selection requires a matching configured package name, any configured signer certificates, and `availableByDefault=true` in the provider configuration. The loader currently requires the Chromium factory class `com.android.webview.chromium.WebViewChromiumFactoryProviderForT`; providers with other factory implementations are unsupported.

On native x64, an eligible provider receives its own reserved image-package UID and a retained image-code context. Its native libraries are hashed and sealed in the running application's code cache, and loaded through ART with a registered provider ClassLoader. Only after native loading succeeds is the provider exposed by current-package queries and `FEATURE_WEBVIEW`. The update response then reports missing shared RELRO, rather than claiming RELRO preparation succeeded. Failed loading leaves no selected provider and no advertised feature. Privileged provider administration and installed updates are rejected. Discovery and loading results are logged under `StoneWebView`.

Native loading alone does not prove page compatibility. Renderer process launch and page rendering remain experimental; Android isolated renderer services are not connected. A debuggable Chromium provider can read `/data/local/tmp/webview-command-line` from the chosen profile's `data/local/tmp/` directory, including Chromium's `--single-process` option for experiments with the in-process renderer. This does not provide Android renderer isolation.

See [WebView provider and rendering checks](../development/build.md#webview-provider-and-rendering-checks) for test prerequisites, invocation, and coverage.

## Compatibility limits

Stone bridges Android and Windows semantics individually; it does not implement a complete Linux kernel or all Android system services. General fork/exec, full remote Binder, complete hardware Surface/HardwareBuffer interoperability, the main WebView flow, and Windows ARM64 native ART remain incomplete.

Image versions, ABI, and private JNI layouts affect compatibility. Documented support applies only to the corresponding path, not every APK, system image, GPU, device, or system CA scenario. See the grouped [Android feature documentation](../README.md#android-features) for specific limits.
