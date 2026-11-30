# Build Stone on Apple silicon

Run the commands from the repository root on an Apple silicon Mac. You need Xcode command-line tools with Apple Clang and Swift, CMake 3.25 or newer, Ninja, Git, Python 3.9 or newer, a recent Rust toolchain, and JDK 17. Install Android SDK Platform 36, Build Tools 36, and NDK `28.2.13676358`. The native Rust build was tested with Rust 1.97.0.

The documented runtime uses the Android 16 ARM64 16 KiB Play Store image revision 7. Download the [system image archive](https://dl.google.com/android/repository/sys-img/google_apis_playstore/arm64-v8a-playstore-ps16k-36_r07.zip). Its SHA-256 is `182f51ad2b04bbb9cd9464d3e0396a81201db6d9659e1fde5951b6efc1e0a00e`.

## Set paths

Set `image_archive` to the downloaded ZIP. Adjust `sdk` and `build_tools` if your SDK uses a different directory or Build Tools 36 revision. Set `jdk` to your JDK 17 installation if `java_home` cannot find it.

```sh
sdk="$HOME/Library/Android/sdk"
ndk="$sdk/ndk/28.2.13676358"
ndk_bin="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin"
android_jar="$sdk/platforms/android-36/android.jar"
build_tools="$sdk/build-tools/36.0.0"
jdk="$(/usr/libexec/java_home -v 17)"
image_archive="$HOME/Downloads/arm64-v8a-playstore-ps16k-36_r07.zip"
mac_build="$PWD/build/macos-arm64"
mac_bin="$PWD/bin/macos-arm64/Debug"
apk_test="$mac_bin/test/apk-window"
mkdir -p "$mac_build" "$apk_test"
```

## Prepare the system image and ART

The image extractor's `headless-art` mode prepares the system partitions and APEX contents the runtime uses. It omits product media files with case-colliding names so preparation can run on case-insensitive Mac volumes. The ART build exports the pinned AOSP commit, applies the [AIM patches](../../oss/aim-art/README.stone.md), and builds Android ELF libraries with the NDK. The build script fetches additional pinned AOSP inputs with hash checks.

```sh
git clone --depth 1 --branch android-16.0.0_r1 \
  https://android.googlesource.com/platform/art build/aosp-art-android16
python3 tools/macos/prepare_art.py build/aosp-art-android16 "$mac_build/art-source"

cargo build --locked --release --manifest-path oss/aim-darwin/Cargo.toml \
  --target-dir "$mac_build/loader" -p aim-linux-abi -p aim-storage -p android-image-extract
cargo build --locked --release --manifest-path oss/aim-darwin/Cargo.toml \
  --target-dir "$mac_build/loader" -p aim-binder-host --bin aim-binderd
"$mac_build/loader/release/android-image-extract" headless-art \
  "$image_archive" "$mac_build/android16-art"
python3 tools/macos/build_art.py build --art "$mac_build/art-source" \
  --image "$mac_build/android16-art" --ndk "$ndk" --jdk "$jdk" \
  --output "$mac_build/art-runtime"
```

Use fresh directories for initial source export and extraction. Keep matching image and ART artifacts together for later launches.

## Build Stone and the Android bootstrap

The bootstrap build writes `stone-apk-guest`, `bootstrap.dex`, and the signed `click-counter.apk` fixture to `$apk_test`. The CMake preset builds the `Stone` target and embeds the APK window helper in `Stone.app`. The `aapt2` input lets the library read APK metadata.

```sh
python3 tools/macos/build_apk_window.py --android-clang "$ndk_bin/clang" \
  --android-jar "$android_jar" --build-tools "$build_tools" --jdk "$jdk" \
  --output "$apk_test"
cmake --preset macos-arm64 -DSTONE_APP_LIBRARY_AAPT2="$build_tools/aapt2"
cmake --build --preset macos-arm64
open "$mac_bin/Stone.app"
```

If `aapt2` is on `PATH`, `cmake --preset macos-arm64` finds it automatically.

CMake stores intermediates under `build/macos-arm64/native`. Stone opens to the APK library and references the prepared runtime files by their configured paths. Keep the checkout and build outputs in place. Set `STONE_APP_LIBRARY_RUNTIME_DIR` and `STONE_APP_LIBRARY_BIN_DIR` to use different runtime input directories, or set `STONE_APP_LIBRARY_IMAGE` and `STONE_APP_LIBRARY_ART` individually. Set `STONE_APP_LIBRARY_PYTHON` to select a specific Python executable.

See [using Stone](../usage.md) to import the fixture in the library or start it from Terminal.

## Graphics and WebView

For GPU rendering, supply a macOS ARM64 [ANGLE build](https://chromium.googlesource.com/angle/angle/+/main/doc/DevSetup.md) with Metal enabled. Set `angle_dir` to the directory containing `libEGL.dylib` and `libGLESv2.dylib`. Build the Android GLES driver and Gralloc5 mapper with the Android NDK and Rust's Android ARM64 target.

```sh
rustup target add aarch64-linux-android
gles="$mac_bin/graphics"
python3 tools/macos/build_gles_driver.py --android-clang "$ndk_bin/aarch64-linux-android35-clang" \
  --image "$mac_build/android16-art" --build "$mac_build/gles" --output "$gles"
```

Configure Stone to use the WebView provider and its static shared library from the documented Play Store image.

```sh
cmake --preset macos-arm64 \
  -DSTONE_APP_LIBRARY_AAPT2="$build_tools/aapt2" \
  -DSTONE_APP_LIBRARY_ANGLE_DIR="$angle_dir" \
  -DSTONE_APP_LIBRARY_WEBVIEW_PROVIDER=product/app/WebViewGoogle/WebViewGoogle.apk.gz \
  -DSTONE_APP_LIBRARY_IMAGE_PACKAGES=product/app/TrichromeLibrary/TrichromeLibrary.apk.gz
cmake --build --preset macos-arm64
```

For CLI launches, add the following arguments to the [APK runner command](../usage.md#run-an-apk-from-terminal). Provider and dependency paths are relative to `--image`. Pass `--image-package` once per dependency.

```sh
--webview-provider product/app/WebViewGoogle/WebViewGoogle.apk.gz \
--image-package product/app/TrichromeLibrary/TrichromeLibrary.apk.gz \
--guest-gralloc-mapper "$gles/mapper.aim.so" \
--guest-gles "$gles/libGLES_aim.so" --angle-dir "$angle_dir"
```
