"""Run a DEX entry point on Stone's rebuilt Android ART on macOS."""

import argparse
from contextlib import contextmanager
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
from xml.etree import ElementTree as xml
from zipfile import ZipFile

sys.dont_write_bytecode = True
from build_art import RUNTIME_LIBRARIES


BOOT_JARS = (
    "/apex/com.android.art/javalib/core-oj.jar",
    "/apex/com.android.art/javalib/core-libart.jar",
    "/apex/com.android.art/javalib/okhttp.jar",
    "/apex/com.android.art/javalib/bouncycastle.jar",
    "/apex/com.android.art/javalib/apache-xml.jar",
    "/apex/com.android.i18n/javalib/core-icu4j.jar",
)


def protobuf_fields(data):
    cursor = 0

    def varint():
        nonlocal cursor
        value = 0
        for shift in range(0, 64, 7):
            if cursor == len(data):
                break
            byte = data[cursor]
            cursor += 1
            value |= (byte & 127) << shift
            if byte < 128:
                return value
        raise ValueError("truncated or oversized protobuf varint")

    while cursor < len(data):
        key = varint()
        field, wire = divmod(key, 8)
        if wire == 0:
            value = varint()
        elif wire == 2:
            size = varint()
            value = data[cursor:cursor + size]
            cursor += size
        elif wire in (1, 5):
            cursor += 8 if wire == 1 else 4
            value = None
        else:
            raise ValueError(f"unsupported protobuf wire type {wire}")
        if cursor > len(data):
            raise ValueError("truncated protobuf field")
        if value is not None:
            yield field, value


def read_manifest(data):
    """Read the module name, version code and version name from ApexManifest."""
    fields = dict(protobuf_fields(data))
    return fields[1].decode(), fields.get(2, 0), fields.get(5, b"").decode()


def write_apex_info(image, path):
    packages = {}
    for partition in ("system", "system_ext", "product", "vendor", "odm"):
        for file in sorted((image / partition / "apex").glob("*apex")):
            if file.is_file():
                with ZipFile(file) as package:
                    name, version, _ = read_manifest(package.read("apex_manifest.pb"))
                packages.setdefault((name, version), ("/" + file.relative_to(image).as_posix(), partition.upper()))

    document = xml.Element("apex-info-list")
    for manifest in sorted((image / "apex").glob("*/apex_manifest.pb")):
        name, version, label = read_manifest(manifest.read_bytes())
        module_path, partition = packages.get((name, version), ("/apex/" + manifest.parent.name, "SYSTEM"))
        xml.SubElement(document, "apex-info", moduleName=name, modulePath=module_path,
                       preinstalledModulePath=module_path, versionCode=str(version), versionName=label,
                       isFactory="true", isActive="true", provideSharedApexLibs="false", partition=partition)
    xml.ElementTree(document).write(path, encoding="utf-8", xml_declaration=True)


@contextmanager
def art_session(args):
    image = args.image.resolve(strict=True)
    runner = args.loader.resolve(strict=True)
    if not os.access(runner.with_name("aim-lock-holder"), os.X_OK):
        raise ValueError("build aim-lock-holder and place it beside linux-run")
    libraries = args.art.resolve(strict=True) / "lib64"
    for guest_path in (*BOOT_JARS, "/apex/com.android.art/bin/dalvikvm64"):
        if not (image / guest_path.lstrip("/")).is_file():
            raise ValueError(f"extracted Android image is missing {guest_path}")
    overlays = [(f"/apex/com.android.art/lib64/{name}", (libraries / name).resolve(strict=True))
                for name in RUNTIME_LIBRARIES]
    scratch = args.scratch.resolve()
    scratch.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="stone-art-", dir=scratch) as temporary:
        root = Path(temporary)
        entries = [("root", "/", image)]
        for name in ("dev", "data", "metadata", "cache", "linkerconfig", "tmp", "mnt", "storage", "config",
                     "data_mirror", "bootstrap-apex"):
            host = root / name
            host.mkdir()
            entries.append(("rw", f"/{name}", host))
        for name in ("proc", "sys"):
            host = root / "kernfs" / name
            host.mkdir(parents=True)
            entries.append(("kernfs", f"/{name}", host))
        (root / "dev/socket").mkdir()
        (root / "dev/__properties__").mkdir()
        (root / "data/local/tmp").mkdir(parents=True)
        apex_info = root / "apex-info-list.xml"
        write_apex_info(image, apex_info)
        entries.append(("ro", "/apex/apex-info-list.xml", apex_info))
        entries.extend(("ro", guest, host) for guest, host in overlays)
        path_map = root / "path-map"
        path_map.write_text("".join(f"{kind}\t{guest}\t{host}\n" for kind, guest, host in entries))
        command = [runner, "--path-map", path_map, "--cache", root / "translated"]
        # The PID namespace and lock controller keep their credentials in
        # host TMPDIR. Android's /tmp is a separate, guest-writable directory.
        host_tmp = root / "host-tmp"
        host_tmp.mkdir()
        environment = dict(os.environ, TMPDIR=str(host_tmp))
        subprocess.run([*command, "/apex/com.android.runtime/bin/linkerconfig", "--target", "/linkerconfig"],
                       env=environment, cwd=root, check=True)
        if not (root / "linkerconfig/ld.config.txt").is_file():
            raise ValueError("Android linkerconfig did not generate ld.config.txt")
        yield root, command, environment


def run_art(args):
    dex = args.dex.resolve(strict=True)
    with art_session(args) as (root, command, environment):
        shutil.copyfile(dex, root / "data/local/tmp/classes.dex")
        classpath = ":".join(BOOT_JARS)
        return subprocess.run([
            *command, "/apex/com.android.art/bin/dalvikvm64",
            f"-Xbootclasspath:{classpath}", f"-Xbootclasspath-locations:{classpath}",
            "-Ximage:/nonexistent/boot.art", "-Xnoimage-dex2oat", "-Xint",
            "-cp", "/data/local/tmp/classes.dex", args.main,
        ], env=environment, cwd=root).returncode


def add_session_arguments(parser):
    parser.add_argument("--loader", type=Path, required=True)
    parser.add_argument("--image", type=Path, required=True, help="extracted Android image root")
    parser.add_argument("--art", type=Path, required=True, help="Stone ART build directory")
    parser.add_argument("--scratch", type=Path, required=True, help="parent for private guest state")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_session_arguments(parser)
    parser.add_argument("--dex", type=Path, required=True)
    parser.add_argument("--main", required=True, help="class with public static void main(String[])")
    return run_art(parser.parse_args())


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"Stone ART runner: {error}")
