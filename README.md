# Stone

Stone runs Android APKs in separate macOS windows on Apple silicon. It uses Android Runtime (ART), the Android framework, and system libraries from a prepared ARM64 Android image. APKs run in native macOS processes without a system virtual machine or ADB.

## Quick start

1. Follow the [source build guide](docs/development/build.md) to prepare the Android 16 image, build ART, and build Stone.
2. Open `bin/macos-arm64/Debug/Stone.app`. Stone opens directly to the APK library.
3. Search the **App Market** and click **Download & Import**, or choose **Import APK** to add a local APK. Click **Open** on its row to launch it.

The build guide includes a signed click counter APK for checking that the Android window opens and responds to input. For direct launches, use the [command-line runner](docs/usage.md#run-an-apk-from-terminal).

Stone is experimental. Compatibility depends on the Android APIs and native libraries each APK uses. APKs with native libraries need an `arm64-v8a` build. Use APKs from trusted sources. [Runtime capabilities and limits](docs/runtime/art.md).

## Documentation

- [App Library and command-line usage](docs/usage.md)
- [Build instructions](docs/development/build.md) and [diagnostics](docs/development/diagnostics.md)
- [Architecture](docs/architecture/overview.md) and [native compatibility layers](docs/architecture/native-layers.md)
- [Documentation index](docs/README.md)

## Contributing

See the [contribution guide](CONTRIBUTING.md) and [repository guidelines](AGENTS.md) for source organization and validation. Stone is licensed under the [GNU AGPL v3](LICENSE). See the [third-party notices](docs/third-party/THIRD_PARTY_NOTICES.txt) for retained components.
