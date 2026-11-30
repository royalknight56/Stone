# Third-party notices for the AIM source subset

The AIM source in this directory is pinned to [revision `2f3f43ae687909eeabd3b721e4af608b0a50ee33`](https://github.com/hahnlee/aim/tree/2f3f43ae687909eeabd3b721e4af608b0a50ee33). See the accompanying [Apache License 2.0](LICENSE) and [AIM notice](NOTICE) for AIM's own contributions.

The generated `hal/gles/src/thunks.rs` and `crates/aim-host-gpu/src/table.rs` use XML from the Khronos OpenGL Registry at `9cb90ca4902d588bef3c830fbb1da484893bd5fb` and the EGL Registry at `7dea2ed79187cd13f76183c4b9100159b9e3e071`. The Khronos Group Inc. licenses these inputs under [Apache License 2.0](LICENSE). These tables also use ANGLE's extension XML at `37c976ffba9d2940add977cad9945b23de14c150`, under the [ANGLE BSD 3-Clause license](licensing/angle-LICENSE).

The generated `crates/aim-host-vulkan/src/table.rs` draws on the Khronos Vulkan-Headers registry at `e3b1eec08173d6b825cd3ac88c885a63b621504a` ([Apache License 2.0](LICENSE) or [MIT](licensing/vulkan-headers-MIT.txt), with [upstream licensing notes](licensing/vulkan-headers-LICENSE.md)) and MoltenVK v1.4.2 ([license](licensing/moltenvk-LICENSE)).

The source pins and origins of the copied license text are recorded in [AIM's source inventory](https://github.com/hahnlee/aim/blob/2f3f43ae687909eeabd3b721e4af608b0a50ee33/licensing/upstream-sources.json).
