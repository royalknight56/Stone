# ANGLE on macOS

Stone's optional Android GLES bridge forwards graphics calls to a macOS ARM64 ANGLE build with Metal enabled. Supply a build directory containing `libEGL.dylib` and `libGLESv2.dylib`. Stone does not bundle these dylibs. [ANGLE upstream build guide](https://chromium.googlesource.com/angle/angle/+/main/doc/DevSetup.md).

Record the ANGLE revision and build options when reporting graphics problems. Preserve the licenses and notices from the actual ANGLE build and its dependencies when redistributing it. The vendored [AIM third-party notices](../../oss/aim-darwin/THIRD_PARTY_NOTICES.md) cover the materials included with the guest bridge.

See [the Stone graphics and WebView build](../development/build.md#graphics-and-webview) for how to configure the runner.
