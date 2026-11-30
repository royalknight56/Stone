# Logging and diagnostics

The App Library keeps the latest `launch.log` beside each managed APK under `~/Library/Application Support/Stone/App Library/packages/`. If an app row reports **Launch failed**, open it to see the error and open the log when available. CLI runs send Android output and runner diagnostics to the terminal. Redirect standard output and error to a file to retain both. The dedicated window frame pipe carries frame and clipboard data.

When reporting an issue, include `sw_vers`, the Mac chip, the commit, the image revision and ABI, and the APK package and version. Record whether the profile was fresh or reused, whether the first Android frame appeared, and the failing action. Include the first error and nearby lines. Remove credentials and private data from shared logs.

## APK window smoke test

Build the signed click counter using the [build guide](build.md). Import `bin/macos-arm64/Debug/test/apk-window/click-counter.apk` in an [isolated library](../usage.md#app-library) or start it with the [CLI command](../usage.md#run-an-apk-from-terminal).

The APK opens in a separate window. Click **Add one** and confirm **Clicks** increases. The log contains `ClickCounterActivity.onClick` and the new count. Close the window to end the ART session.

## Headless ART smoke test

After [preparing the runtime](build.md#prepare-the-system-image-and-art), run the smoke test to check DEX execution without a window. Use the same `jdk` and `build_tools` from the build guide.

```sh
mac_build="$PWD/build/macos-arm64"
art_test="$PWD/bin/macos-arm64/Debug/test/art-probe"
mkdir -p "$art_test/dex"
"$jdk/bin/javac" --release 11 -d "$art_test/dex" test/macos/art/ArtSmoke.java
JAVA_HOME="$jdk" "$build_tools/d8" --min-api 35 --output "$art_test/dex" \
  "$art_test/dex/com/trebledot/stone/probe/ArtSmoke.class"
python3 tools/macos/run_art.py --loader "$mac_build/loader/release/linux-run" \
  --image "$mac_build/android16-art" --art "$mac_build/art-runtime" \
  --dex "$art_test/dex/classes.dex" --main com.trebledot.stone.probe.ArtSmoke \
  --scratch "$art_test"
```

The smoke test prints `Stone ART DEX smoke result: 42` after a managed thread writes to an array and the main thread reads it.

## ELF and heap probes

After [configuring the source build](build.md#build-stone-and-the-android-bootstrap), build `StoneMacArtProbe` explicitly to test the ELF loader and address space. The probe extracts the stock ARM64 `libart.so` from Android SDK image `system-images;android-34;default;arm64-v8a` revision 2, verifies its hash, maps its ELF segments, and calls `JNI_GetCreatedJavaVMs`. It also tries to reserve a page below 4 GiB.

```sh
cmake --build --preset macos-arm64 --target StoneMacArtProbe
bin/macos-arm64/Debug/StoneMacArtProbe \
  "$sdk/system-images/android-34/default/arm64-v8a/system.img"
bin/macos-arm64/Debug/StoneMacArtProbe --heap-window
```

Exit status `2` from the stock-library probe means the JNI query succeeded and macOS refused the low-address allocation. Status `0` means both checks passed. Status `1` means the input or another probe step failed. The `--heap-window` probe checks the alternate address range used by [patched ART](../runtime/art.md#arm64-execution).
