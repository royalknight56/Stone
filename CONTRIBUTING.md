# Contributing to Stone

See the [project introduction](README.md), [repository guidelines](AGENTS.md), and the [documentation for the affected feature](docs/README.md) before starting.

## Reporting issues

Search existing issues before filing a report. Add evidence to a matching issue when it covers the same behavior. A report should include the commit, macOS version and build, and Mac chip. Use `sw_vers` for the macOS version and build.

For APK or image issues, include the source, package name and APK version, image API and ABI, and file hashes when available. Describe the smallest steps to reproduce, the expected and actual outcome, and whether a fresh profile reproduces it. For build issues, include the configuration and build commands, the relevant tool versions, and the first error.

See [logging and diagnostics](docs/development/diagnostics.md) for the App Library and command-line log locations. Remove account details, credentials, and private application data from any shared output. Use publicly shareable samples or the repository's [test APK](test/macos/apk-window/).

## Proposing changes

Keep each change focused on an observable problem. Discuss substantial features, protocols, or persistent data changes in an issue so contributors can agree on scope, compatibility, and how to validate the result.

Retain third-party notices and source identities. When an Android API is missing, follow the Android error or fallback associated with that API. For source and test isolation guidelines, see [AGENTS.md](AGENTS.md).

## Build and test

Use the [macOS build instructions](docs/development/build.md) on Apple silicon. The desktop targets use Apple Clang and Swift. The guest build uses the Android NDK, Android SDK Build Tools, and a build-time JDK. Run Rust checks in the [vendored AIM workspace](oss/aim-darwin/) when changing that layer.

Choose a check that exercises the path being changed. The [headless ART smoke test](docs/development/diagnostics.md#headless-art-smoke-test) confirms DEX execution. The [click counter fixture](docs/development/diagnostics.md#apk-window-smoke-test) exercises native window creation and Android click handling. For App Library changes, use an isolated library root and verify import, reopening the library, and app launch.

## Submitting changes

Review the diff and run `git diff --check`. For a staged change, also run `git diff --cached --check`. Keep build outputs, local APKs, system images, logs, credentials, and unrelated edits out of commits.

A pull request should explain the problem, user-visible behavior, and validation actually performed. Include build and test commands, sample identities and launch options for compatibility changes, and screenshots or recordings for UI changes. Record any case left unverified that affects the result.
