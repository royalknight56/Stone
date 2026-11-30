# Stone documentation

Stone runs Android APKs in native macOS processes on Apple silicon. Start with the [source build](development/build.md) and [usage guide](usage.md).

## Documentation standards

Describe the current behavior, prerequisites, and feature limits. Keep each procedure in one primary location and link to it from related pages. Check commands and local links against the current source and build rules. Put one-off debugging transcripts and test output in issues or pull requests. Preserve third-party source identities, licenses, and adaptation notes.

## Usage and development

- [App Library and command-line usage](usage.md)
- [Building from source](development/build.md)
- [Logging and diagnostics](development/diagnostics.md)

## Architecture and runtime

- [Architecture and source responsibilities](architecture/overview.md)
- [Native compatibility layers](architecture/native-layers.md)
- [ART and system images](runtime/art.md)

## Third-party components

- [Third-party notices](third-party/THIRD_PARTY_NOTICES.txt)
- [AIM ART patch provenance](../oss/aim-art/README.stone.md)
- [AIM Darwin loader provenance](../oss/aim-darwin/README.stone.md)
- [Optional macOS ANGLE runtime](third-party/angle.md)
- [miniz provenance](../oss/miniz/README.stone.md)
