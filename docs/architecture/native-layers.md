# Native compatibility layers

## ELF execution and isolation

The [AIM Darwin loader](../../oss/aim-darwin/) maps Android ELF files, applies relocations, and runs their ARM64 instructions in a macOS process. Its Linux ABI layer adapts system calls and the Android guest's use of the ARM64 `x18` register to Darwin. ART uses a [patched heap reference scheme](../../oss/aim-art/README.stone.md) in a 4 GiB window the process can reserve.

The runner maps system files from the prepared Android image as read-only. APKs use session-private data or a retained profile. Each session has a dedicated Binder socket and a private Android DNS socket. The resolver proxy uses macOS's configured name resolution.

## Framework and window

The Android bootstrap uses classes and libraries from the image and supplies session-level Android services where available. The AppKit process presents guest frames and translates input to the guest's frame coordinates. Frame and clipboard replies use a dedicated pipe, while Android output goes to the launch log.

The optional GLES driver forwards graphics calls to macOS ARM64 ANGLE. Gralloc5 uses the session's Binder service to exchange shared buffers with the mapper and ANGLE. See [graphics and WebView setup](../development/build.md#graphics-and-webview).

## WebView processes

The launcher reads WebView and static shared libraries from the prepared image. It checks declared dependency names, versions, and signing certificates. Supported isolated WebView components run in separate ART processes with isolated Android UIDs and a macOS sandbox limited to their runtime inputs and Binder channel. Ordinary APK sessions do not provide a complete Android sandbox.
