"""Build Stone's Android guest EGL/GLES driver and Gralloc5 mapper."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory


def build(args):
    root = Path(__file__).resolve().parents[2]
    workspace = root / "oss/aim-darwin"
    clang = args.android_clang.absolute()
    if not clang.is_file() or not os.access(clang, os.X_OK):
        raise ValueError("the Android NDK compiler must be executable")
    native_window = (args.image / "system/lib64/libnativewindow.so").resolve(strict=True)
    if not native_window.is_file():
        raise ValueError("the Android image must contain system/lib64/libnativewindow.so")

    work = args.build.resolve()
    link_dir = work / "native-libs"
    link_dir.mkdir(parents=True, exist_ok=True)
    link = link_dir / "libnativewindow.so"
    if link.exists() and not link.is_symlink():
        raise ValueError(f"build input path is not a symlink: {link}")
    if not link.is_symlink() or link.resolve() != native_window:
        with TemporaryDirectory(prefix=".stone-gles-link-", dir=link_dir) as staging:
            pending = Path(staging) / link.name
            pending.symlink_to(native_window)
            pending.replace(link)

    target = "aarch64-linux-android"
    cargo_output = work / "target"
    environment = dict(os.environ, STONE_ANDROID_IMAGE_LIB64=str(link_dir),
                       CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=str(clang))
    cargo = ["cargo", "build", "--locked", "--release", "--target", target,
             "--target-dir", cargo_output, "--manifest-path"]
    subprocess.run([*cargo, workspace / "hal/gles/Cargo.toml"], env=environment, check=True)
    subprocess.run([*cargo, workspace / "Cargo.toml", "-p", "mapper"], env=environment, check=True)

    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    libraries = {"libgles.so": "libGLES_aim.so", "libmapper.so": "mapper.aim.so"}
    with TemporaryDirectory(prefix=".stone-gles-", dir=output) as staging:
        for library, name in libraries.items():
            shutil.copy2(cargo_output / target / "release" / library, Path(staging) / name)
        for name in libraries.values():
            (Path(staging) / name).replace(output / name)
            print(f"Built {output / name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-clang", type=Path, required=True, help="NDK aarch64-linux-android35-clang")
    parser.add_argument("--image", type=Path, required=True, help="extracted Android image root")
    parser.add_argument("--build", type=Path, required=True, help="directory for Cargo work files")
    parser.add_argument("--output", type=Path, required=True, help="driver output directory")
    build(parser.parse_args())


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"Stone GLES build: {error}")
