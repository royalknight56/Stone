"""Open a standalone APK Activity in Stone's macOS software window."""

import argparse
from contextlib import ExitStack
import fcntl
import gzip
import hashlib
import os
from pathlib import Path
from select import select
import shutil
import signal
from struct import pack
import subprocess
import sys
from tempfile import TemporaryDirectory
from uuid import uuid4
from zipfile import ZipFile

sys.dont_write_bytecode = True
from dns_proxy import android_dns_proxy
from host_device_state import battery_snapshot, thermal_snapshot
from isolated_process import isolated_processes
from run_art import add_session_arguments, art_session, protobuf_fields


def read_boot_properties(image):
    properties = {}
    for fragment in ("system/build.prop", "system_ext/etc/build.prop",
                     "vendor/build.prop", "product/etc/build.prop"):
        for line in (image / fragment).read_text().splitlines():
            name, separator, value = line.strip().partition("=")
            if separator and name.startswith("ro."):
                properties[name] = value
    if properties.get("ro.build.version.sdk") != "36" or properties.get("ro.product.cpu.abi") != "arm64-v8a":
        raise ValueError("the APK window requires the Android 16 ARM64 image")
    # init normally derives the ABI list from the partition properties.
    properties.update({
        "ro.product.cpu.abilist": "arm64-v8a",
        "ro.product.cpu.abilist64": "arm64-v8a",
        "ro.product.cpu.abilist32": "",
        "debug.choreographer.vsync": "false",
        # The APK host has no HIDL services. Use Android's built-in fallback.
        "hwservicemanager.disabled": "true",
    })
    return properties


def boot_classpath(image):
    name = "etc/classpaths/bootclasspath.pb"
    art = image / "apex/com.android.art" / name
    fragments = [art, image / "system" / name]
    fragments.extend(path for path in sorted((image / "apex").glob("*/" + name)) if path != art)
    jars = {}
    for fragment in fragments:
        for tag, record in protobuf_fields(fragment.read_bytes()):
            if tag != 1:
                continue
            fields = dict(protobuf_fields(record))
            if fields.get(2) != 1:  # BOOTCLASSPATH
                continue
            minimum = int(fields.get(3, b"0").split(b".")[0])
            maximum = int(fields.get(4, b"36").split(b".")[0])
            if minimum <= 36 <= maximum:
                path = "/" + fields[1].decode().lstrip("/")
                if not (image / path[1:]).is_file():
                    raise ValueError(f"extracted Android image is missing {path}")
                jars[path] = None
    return ":".join(jars)


def property_info():
    """Encode a property_info trie with a single default context for the private guest."""
    context = b"u:object_r:default_prop:s0\0"
    context += b"\0" * (-len(context) % 4)
    value_type = b"string\0\0"
    context_table = 24
    type_table = context_table + 8 + len(context)
    root_node = type_table + 8 + len(value_type)
    root_entry = root_node + 28
    root_name = root_entry + 16
    return b"".join((
        pack("<6I", 1, 1, root_name + 8, context_table, type_table, root_node),
        pack("<2I", 1, context_table + 8), context,
        pack("<2I", 1, type_table + 8), value_type,
        pack("<7I", root_entry, 0, 0, 0, 0, 0, 0),
        pack("<4I", root_name, 4, 0, 0), b"root\0\0\0\0",
    ))


def wait_for_binder(process):
    with process.stdout as ready:
        if not select([ready], [], [], 5)[0] or ready.read(1) != b"\x01":
            raise ValueError("Stone Binder context manager did not become ready")


def mount_image_packages(image, root, provider, dependencies):
    if provider is None:
        if dependencies:
            raise ValueError("--image-package requires --webview-provider")
        return
    guest_paths = []
    mount_paths = set()
    for index, path in enumerate((provider, *dependencies)):
        image_path = image / path
        if (path.is_absolute() or ".." in path.parts or len(path.parts) < 3
                or path.parts[0] not in ("system", "system_ext", "product", "vendor", "odm", "oem")
                or any(character in str(path) for character in "\n\r\t:")):
            raise ValueError(f"image APK must be relative to an Android system partition: {path}")
        if not image_path.is_file() or not image_path.resolve().is_relative_to(image):
            raise ValueError(f"image APK does not exist inside the Android image: {path}")
        name = path.name.removesuffix(".gz")
        if not name.endswith(".apk"):
            raise ValueError(f"expected an .apk or .apk.gz image package: {path}")
        # Keep the APK in its original partition for Android linker namespaces.
        mount_path = "/" + (path.parent / ("." + name + ".stone")).as_posix()
        if mount_path in mount_paths:
            raise ValueError(f"duplicate image APK: {path}")
        mount_paths.add(mount_path)
        directory = root / "image-apps" / str(index)
        libraries = directory / "lib/arm64"
        libraries.mkdir(parents=True)
        archive = directory / name
        open_image = gzip.open if path.suffix == ".gz" else open
        with open_image(image_path, "rb") as source, archive.open("wb") as target:
            shutil.copyfileobj(source, target)
        with ZipFile(archive) as apk:
            for entry in apk.infolist():
                parts = entry.filename.split("/")
                if len(parts) == 3 and parts[:2] == ["lib", "arm64-v8a"] and parts[2].endswith(".so"):
                    with apk.open(entry) as source, (libraries / parts[2]).open("xb") as target:
                        shutil.copyfileobj(source, target)
        with (root / "path-map").open("a") as mounts:
            mounts.write(f"ro\t{mount_path}\t{directory}\n")
        guest_paths.append(f"{mount_path}/{name}")
    configuration = root / "image-packages"
    configuration.write_text("".join(f"{path}\n" for path in guest_paths), encoding="utf-8")
    with (root / "path-map").open("a") as mounts:
        mounts.write(f"ro\t/data/local/tmp/image-packages\t{configuration}\n")


def stop(process):
    if process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=3)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


def stop_guest(process):
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        pass
    try:
        process.wait(timeout=3)
    except subprocess.TimeoutExpired:
        pass
    try:
        # Even a stopped renderer can keep the frame pipes and session files open.
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait()


def wait_for_window(viewer, guest):
    while True:
        try:
            return viewer.wait(timeout=0.25), None
        except subprocess.TimeoutExpired:
            status = guest.poll()
            if status is not None:
                # A guest descendant can still hold the output pipe open after ART exits.
                stop(viewer)
                return None, status


def run_apk(args):
    image = args.image.resolve(strict=True)
    properties = read_boot_properties(image)
    if bool(args.guest_gles) != bool(args.angle_dir):
        raise ValueError("--guest-gles and --angle-dir must be supplied together")
    if args.webview_provider and not args.guest_gles:
        raise ValueError("WebView requires --guest-gles and --angle-dir for native macOS graphics")
    gpu_dir = args.angle_dir.resolve(strict=True) if args.angle_dir else None
    guest_driver = args.guest_gles.resolve(strict=True) if args.guest_gles else None
    guest_mapper = args.guest_gralloc_mapper.resolve(strict=True) if args.guest_gralloc_mapper else None
    if guest_mapper and (not guest_mapper.is_file() or any(char in str(guest_mapper) for char in "\t\n\r")):
        raise ValueError("invalid guest gralloc mapper path")
    if gpu_dir:
        for name in ("libEGL.dylib", "libGLESv2.dylib"):
            if not (gpu_dir / name).is_file():
                raise ValueError(f"ANGLE directory is missing {name}")
        if not guest_driver.is_file() or any(char in str(guest_driver) for char in "\t\n\r"):
            raise ValueError("invalid guest GLES library path")
        properties["ro.hardware.egl"] = "aim"
    classpath = boot_classpath(image)
    guest_loader = args.guest.resolve(strict=True)
    bootstrap_dex = args.bootstrap_dex.resolve(strict=True)
    apk = args.apk.resolve(strict=True)
    window = args.window.resolve(strict=True)
    binderd = args.loader.resolve(strict=True).with_name("aim-binderd")
    if not os.access(binderd, os.X_OK):
        raise ValueError("build aim-binderd and place it beside linux-run")

    with art_session(args) as (root, command, environment), ExitStack() as processes:
        if gpu_dir:
            command.extend(("--gpu", gpu_dir))
            with (root / "path-map").open("a") as mounts:
                mounts.write(f"ro\t/vendor/lib64/egl/libGLES_aim.so\t{guest_driver}\n")
        if guest_mapper:
            with (root / "path-map").open("a") as mounts:
                mounts.write(f"ro\t/vendor/lib64/hw/mapper.aim.so\t{guest_mapper}\n")
                # Android's legacy linker configuration searches the flat vendor directory.
                mounts.write(f"ro\t/vendor/lib64/mapper.aim.so\t{guest_mapper}\n")
        mount_image_packages(image, root, args.webview_provider, args.image_package)
        (root / "data/user/0").mkdir(parents=True)
        (root / "storage/emulated/0").mkdir(parents=True)
        if args.app_data:
            identity = hashlib.sha256()
            with apk.open("rb") as source:
                for chunk in iter(lambda: source.read(1024 * 1024), b""):
                    identity.update(chunk)
            profile = (args.app_data.resolve() / identity.hexdigest() / "user-0").resolve()
            renderer_roots = (image, gpu_dir) if gpu_dir else (image,)
            if args.webview_provider and any(profile.is_relative_to(path) for path in renderer_roots):
                raise ValueError("application data must be outside all renderer input directories")
            if any(char in str(profile) for char in "\n\r\t"):
                raise ValueError("application data path contains an invalid character")
            profile.mkdir(mode=0o700, parents=True, exist_ok=True)
            # Each retained APK profile owns one scheduler and one writable data session.
            lease = processes.enter_context((profile.parent / "session.lock").open("ab"))
            try:
                fcntl.flock(lease.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as error:
                raise ValueError("another Stone window is using this APK profile") from error
            with (root / "path-map").open("a") as mounts:
                mounts.write(f"rw\t/data/user/0\t{profile}\n")
        data = root / "data/local/tmp"
        shutil.copy2(guest_loader, data / "stone-apk-guest")
        shutil.copyfile(bootstrap_dex, data / "bootstrap.dex")
        shutil.copyfile(apk, data / "application.apk")
        (data / "application.apk").chmod(0o444)
        property_index = root / "dev/__properties__/property_info"
        property_index.write_bytes(property_info())
        property_index.chmod(0o444)

        binder_name = "com.trebledot.stone.binder." + uuid4().hex
        # Darwin limits UNIX socket paths to 103 bytes. Use short aliases for
        # the private Binder and DNS sockets under the run directory.
        sockets = root / "binder-sockets"
        sockets.mkdir()
        if args.webview_provider:
            # Transferred Unix sockets retain their Linux inode attributes across the separate guest roots.
            socket_inodes = root / "ipc-socket-inodes"
            socket_inodes.mkdir(mode=0o700)
            command.extend(("--socket-inodes", socket_inodes))
        prefix = processes.enter_context(TemporaryDirectory(prefix="stone-", dir="/tmp"))
        short_path = Path(prefix) / "ipc"
        short_path.symlink_to(sockets, target_is_directory=True)
        dns_socket_dir = Path(prefix) / "dns"
        dns_socket_dir.symlink_to(root / "dev/socket", target_is_directory=True)
        processes.enter_context(android_dns_proxy(dns_socket_dir / "dnsproxyd"))
        broker_command = [binderd, "--service", binder_name, "--stone-isolated-registry"]
        if guest_mapper:
            broker_command.append("--stone-graphics-allocator")
        broker = subprocess.Popen(broker_command, cwd=root, env=dict(environment, TMPDIR=str(short_path)),
                                  stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
        processes.callback(stop, broker)
        wait_for_binder(broker)
        properties["servicemanager.ready"] = "true"
        (data / "boot.properties").write_text("".join(f"{name}={value}\n" for name, value in properties.items()))
        guest_command = [
            *command, "--binder", binder_name, "--inherit-env", "/data/local/tmp/stone-apk-guest",
            f"-Xbootclasspath:{classpath}", f"-Xbootclasspath-locations:{classpath}",
            "-Djava.class.path=/data/local/tmp/bootstrap.dex", "-Xhidden-api-policy:disabled",
            "-Ximage:/nonexistent/boot.art", "-Xnoimage-dex2oat", "-Xint",
        ]
        guest_environment = {
            "TMPDIR": environment["TMPDIR"],
            "ANDROID_ROOT": "/system",
            "ANDROID_DATA": "/data",
            "ANDROID_ART_ROOT": "/apex/com.android.art",
            "ANDROID_I18N_ROOT": "/apex/com.android.i18n",
            "ANDROID_TZDATA_ROOT": "/apex/com.android.tzdata",
            "STONE_BATTERY_SNAPSHOT": battery_snapshot(),
            "STONE_THERMAL_SNAPSHOT": thermal_snapshot(),
        }
        if args.webview_provider:
            processes.enter_context(isolated_processes(dns_socket_dir / "stone_isolated", root, guest_command,
                guest_environment, binder_name, sockets, socket_inodes, stop_guest, (gpu_dir,)))
            guest_environment = dict(guest_environment, STONE_ISOLATED_BROWSER="1")
        frame_input, frame_output = os.pipe()
        with os.fdopen(frame_input, "rb") as frames, os.fdopen(frame_output, "wb") as writer:
            guest_environment["STONE_FRAME_FD"] = str(frame_output)
            guest = subprocess.Popen(guest_command, cwd=root, stdin=subprocess.PIPE, stdout=sys.stderr,
                                     pass_fds=(frame_output,), start_new_session=True, env=guest_environment)
            processes.callback(stop_guest, guest)
            writer.close()
            with guest.stdin:
                viewer = subprocess.Popen([window, args.title or apk.stem], stdin=frames, stdout=guest.stdin)
        processes.callback(stop, viewer)
        result, guest_status = wait_for_window(viewer, guest)
        if guest_status is not None:
            print(f"Stone ART guest exited with status {guest_status}", file=sys.stderr)
            return guest_status
        if result != 0:
            return guest.poll() or result
        try:
            return guest.wait(timeout=5)
        except subprocess.TimeoutExpired:
            # The viewer closed normally, but the APK can leave workers active.
            # Reap the guest before removing the mounts and socket for the session.
            stop_guest(guest)
            return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_session_arguments(parser)
    parser.add_argument("--guest", type=Path, required=True, help="Android ELF bootstrap")
    parser.add_argument("--bootstrap-dex", type=Path, required=True)
    parser.add_argument("--window", type=Path, required=True, help="StoneMacApkWindow executable")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--app-data", type=Path, help="retain private Android app data across runs of the same APK")
    parser.add_argument("--webview-provider", type=Path, help="WebView provider APK or APK.gz relative to --image")
    parser.add_argument("--image-package", type=Path, action="append", default=[],
                        help="static library APK or APK.gz relative to --image (repeatable)")
    parser.add_argument("--guest-gles", type=Path, help="Android arm64 libGLES_aim.so")
    parser.add_argument("--guest-gralloc-mapper", type=Path, help="Android arm64 Gralloc5 mapper.aim.so")
    parser.add_argument("--angle-dir", type=Path, help="directory of macOS arm64 ANGLE dylibs")
    parser.add_argument("--title")
    return run_apk(parser.parse_args())


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"Stone APK runner: {error}")
