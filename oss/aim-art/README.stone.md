# AIM ART patches

Stone uses the eight patches listed in `series` from [AIM commit
`2f3f43ae687909eeabd3b721e4af608b0a50ee33`](https://github.com/hahnlee/aim/tree/2f3f43ae687909eeabd3b721e4af608b0a50ee33/patches/art-android).
`AOSP_ART_REVISION` pins the base commit of [AOSP ART `android-16.0.0_r1`](https://android.googlesource.com/platform/art/+/ed6c006bd06ae060bd9698fd2cb25c4865512ec3).

`sources.lock`, `xsdc.lock`, `java-toolchain.lock` and `build-tools/` come
from the same AIM commit. Stone uses the lock files and the build generator
to compile the ART libraries against the platform libraries in the local
Android image.

The patches retain upstream headers and the Apache 2.0 terms described in
[AIM's licensing guide](https://github.com/hahnlee/aim/blob/2f3f43ae687909eeabd3b721e4af608b0a50ee33/LICENSING.md).
`LICENSE` and `NOTICE` come from the same AIM revision.

The macOS port uses `ART_HEAP_REFERENCE_BASE=0x0000010000000000` for the
patched ART build. The patch series and the host heap mapping must use the
same address so that 32-bit managed references resolve within the reserved
4 GiB window. See the [AIM heap reference design](https://github.com/hahnlee/aim/blob/2f3f43ae687909eeabd3b721e4af608b0a50ee33/docs/art-exception-patches.md#how-the-window-works).
