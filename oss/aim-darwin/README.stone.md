# AIM Android ELF loader for Darwin

This workspace contains the production crate dependencies of `linux-run`,
`linux-translate`, `aim-lock-holder`, `aim-binderd` and `android-image-extract` from [AIM
`2f3f43ae687909eeabd3b721e4af608b0a50ee33`](https://github.com/hahnlee/aim/tree/2f3f43ae687909eeabd3b721e4af608b0a50ee33).
The manifests omit upstream development dependencies and standalone test
targets. Stone builds and invokes these executables from this workspace.
The separate `hal/gles` workspace uses the pinned AIM GLES driver and
graphics-buffer layout crate. Stone supplies the image's `libnativewindow.so`
to the Android linker and builds the driver with 16 KiB ELF alignment.
The driver uses the matching `aim-host-gpu` host module and takes separately
supplied host ANGLE libraries.
The same build produces the pinned AIM Gralloc5 mapper. Stone serves the
Android 16 IAllocator V2 interface in its session Binder host. The allocator
uses AIM's buffer layout and initializes its metadata in session-local shared
files. Binder passes an open file to the Android client, where the mapper
imports it. The mapper is mounted read-only at `/vendor/lib64/hw/mapper.aim.so`.
The `headless-art` extraction mode omits `/product/media`, which contains
audio filenames that differ only in case.
Nested guest file operations on one thread share the descriptor read lock so
file creation can finish while another thread is waiting to fork.
The private Binder registry and session socket-inode store let the APK host
exchange Binder objects and Unix socket rights with separately mounted and
sandboxed Android service processes.
The ELF translator keeps supported guest x18 operands in per-thread storage
on Darwin. It uses ELF function, mapping-symbol, and unwind ranges to avoid
rewriting plain data as code. The guest register is also carried through
Linux signal frames and fork. Anonymous generated code and unimplemented
x18 instruction forms are outside this coverage.

See `LICENSE`, `NOTICE`, [third-party notices for this source subset](THIRD_PARTY_NOTICES.md) and [AIM's third-party
notices](https://github.com/hahnlee/aim/blob/2f3f43ae687909eeabd3b721e4af608b0a50ee33/THIRD_PARTY_NOTICES.md).
Stone's macOS ART smoke test and APK window fixture are in `test/macos`.
