# Stone Repository Guidelines

Before making changes, read [CONTRIBUTING.md](CONTRIBUTING.md) and the documentation for the affected feature. Follow the [macOS build instructions](docs/development/build.md) and the current CMake and Cargo rules.

## Project and source layout

Stone runs standalone Android APKs using native ARM64 ART on Apple silicon. The macOS App Library and APK window use AppKit. The guest bootstrap uses Android C and Java, and the Darwin/Linux ABI layer is in the vendored AIM Rust workspace.

| Directory | Responsibility |
| --- | --- |
| `src/macos/app-library/` | APK import, library state, and starting the runner |
| `src/macos/apk-window/` | AppKit APK window, guest entry point, and Android session services |
| `src/macos/art-probe/` | Native ELF and Android image probes |
| `src/android/runtime/` | Java framework adaptation and compile-only declarations shared with the Mac bootstrap |
| `tools/macos/` | Image and ART preparation, build scripts, and runner orchestration |
| `test/macos/` | ART smoke test and APK fixture |
| `oss/` | Vendored source with upstream provenance and licenses |
| `build/`, `bin/` | Local build products, images, and test outputs. Keep them out of commits. |

See the [architecture overview](docs/architecture/overview.md) for process boundaries.

## Implementation

- Check the working tree before editing and preserve existing changes. Search source directories first to avoid scanning image and build caches.
- Keep changes focused. Use the affected component's naming, formatting, resource ownership, and error handling conventions.
- Update the relevant CMake or Cargo rules, scripts, and documentation when moving or adding source. Check Java package names, JNI signatures, reflection, and resource paths together. Project-owned Java packages use `com.trebledot.stone`.
- Preserve the Android ABI, symbol scopes, process and thread identity, and failure cleanup. Unsupported operations should report the appropriate error or Android fallback.
- Update both endpoints and relevant checks for changes to IPC or the frame protocol. Review failure paths for changes involving package identity, file access, executable memory, profiles, or cache formats.
- Use a prepared read-only Android image in the guest. Keep third-party versions, licenses, and provenance intact. Update the [third-party notices](docs/third-party/THIRD_PARTY_NOTICES.txt) when dependencies change.

## Validation

- Use the [build guide](docs/development/build.md) to build the relevant target and [diagnostics](docs/development/diagnostics.md) to choose a focused smoke check.
- Run test sessions with an isolated scratch and data root under `bin/macos-arm64/Debug/test/`. Use `--library-root` for the App Library and `--scratch` plus an optional separate `--app-data` for CLI launches.
- For application compatibility, record the image/API/ABI, APK identity, render path, and whether the test used a fresh or retained profile. Check the expected frame, input or callback, and exit behavior relevant to the change.
- For documentation-only changes, check commands, paths, links, and the diff. Run `git diff --check` before delivery.
- Keep local APKs, images, profiles, logs, and credentials out of commits. Use the format `<type>: <short English description>` for commit messages.
