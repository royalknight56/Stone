"""Build the patched AOSP Android 16 ART ELF libraries for Stone on macOS."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory


VENDOR = Path(__file__).resolve().parents[2] / "oss" / "aim-art"
AOSP = "https://android.googlesource.com"
RUNTIME_LIBRARIES = (
    "libartbase.so",
    "libdexfile.so",
    "libprofile.so",
    "libart.so",
    "libopenjdkjvm.so",
)


def run(*command, **kwargs):
    subprocess.run(command, check=True, **kwargs)


def file_hash(path):
    result = sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            result.update(block)
    return result.hexdigest()


def tree_hash(root):
    entries = sorted(
        (path.relative_to(root).as_posix().encode(), path)
        for path in root.rglob("*")
        if path.is_file() and not path.is_symlink()
    )
    result = sha256()
    for name, path in entries:
        result.update(file_hash(path).encode() + b"  ./" + name + b"\n")
    return result.hexdigest()


def matches(path, digest, is_file):
    if is_file:
        return path.is_file() and file_hash(path) == digest
    return path.is_dir() and tree_hash(path) == digest


def download(url, path):
    run("curl", "-fLsS", "--connect-timeout", "12", "--retry", "2", "--max-time", "75", url, "-o", path)


def fetch_project(root, project, revision, entries):
    """Fetch locked subtrees. Git's protocol also serves trees Gitiles refuses."""
    with TemporaryDirectory(prefix=".art-source-", dir=root) as temporary:
        work = Path(temporary)
        mirror = work / "git"
        for relative, digest, is_file in entries:
            destination = root / project.removeprefix("platform/") / relative
            if matches(destination, digest, is_file):
                continue
            archive = work / "input"
            extracted = work / "content"
            extracted.mkdir()
            candidate = extracted / "file" if is_file else extracted
            subpath = f"/{relative}" if relative else ""
            try:
                if is_file:
                    download(f"{AOSP}/{project}/+/{revision}{subpath}?format=TEXT", archive)
                    with candidate.open("wb") as output:
                        run("base64", "-D", "-i", archive, stdout=output)
                else:
                    download(f"{AOSP}/{project}/+archive/{revision}{subpath}.tar.gz", archive)
                    run("tar", "-xf", archive, "-C", extracted)
            except subprocess.CalledProcessError:
                if not mirror.exists():
                    run("git", "init", "-q", "--bare", mirror)
                    run("git", "-C", mirror, "fetch", "-q", "--depth=1", f"{AOSP}/{project}", revision)
                if is_file:
                    with candidate.open("wb") as output:
                        run("git", "-C", mirror, "show", f"FETCH_HEAD:{relative}", stdout=output)
                else:
                    tree = f"FETCH_HEAD:{relative}" if relative else "FETCH_HEAD"
                    run("git", "-C", mirror, "archive", "-o", archive.with_suffix(".tar"), tree)
                    run("tar", "-xf", archive.with_suffix(".tar"), "-C", extracted)
            if not matches(candidate, digest, is_file):
                raise ValueError(f"source hash mismatch for {project}/{relative}")
            destination.parent.mkdir(parents=True, exist_ok=True)
            if destination.is_dir():
                shutil.rmtree(destination)
            candidate.replace(destination)
            if is_file:
                extracted.rmdir()
        print(f"Verified {project}", flush=True)


def fetch_sources(root):
    root.mkdir(parents=True, exist_ok=True)
    lock = (VENDOR / "sources.lock").read_text()
    tag = re.search(r"^AOSP_TAG=(\S+)", lock, re.M)[1]
    projects = {}
    for section in ("SOURCE_TREES", "SOURCE_FILES"):
        body = re.search(rf"^{section}=\(\n(.*?)^\)", lock, re.M | re.S)[1]
        for entry in re.findall(r'^\s+"([^"\n]+)"', body, re.M):
            project, relative, digest, *pin = entry.split("|")
            if project == "platform/art":
                continue  # prepare_art.py supplies the entire pinned ART tree.
            revision = pin[0] if pin else f"refs/tags/{tag}"
            projects.setdefault((project, revision), []).append((relative, digest, section == "SOURCE_FILES"))
    with ThreadPoolExecutor(max_workers=8) as pool:
        tasks = [pool.submit(fetch_project, root, *source, entries) for source, entries in projects.items()]
        for task in tasks:
            task.result()


def build_xsdc(out, jdk):
    pins = dict(line.split("=", 1) for line in (VENDOR / "xsdc.lock").read_text().splitlines())
    jar = out / "xsdc.jar"
    cli = out / "commons-cli-1.2.jar"
    if jar.is_file() and matches(cli, pins["COMMONS_CLI_SHA256"], True):
        return
    out.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix=".xsdc-", dir=out) as temporary:
        root = Path(temporary)
        src = root / "src"
        classes = root / "classes"
        classes.mkdir()
        download("https://repo.maven.apache.org/maven2/commons-cli/commons-cli/1.2/commons-cli-1.2.jar", root / cli.name)
        if not matches(root / cli.name, pins["COMMONS_CLI_SHA256"], True):
            raise ValueError("commons-cli-1.2.jar hash mismatch")
        run("git", "init", "-q", src)
        run("git", "-C", src, "fetch", "-q", "--depth=1", f"{AOSP}/platform/system/tools/xsdc", pins["XSDC_REVISION"])
        run("git", "-C", src, "checkout", "-q", "--detach", "FETCH_HEAD")
        sources = sorted((src / "src/main/java").rglob("*.java"))
        run(jdk / "bin/javac", "--release", "17", "-cp", root / cli.name, "-d", classes, *sources)
        run(jdk / "bin/jar", "--create", "--file", root / jar.name,
            "--main-class", "com.android.xsdc.Main", "-C", classes, ".")
        (root / cli.name).replace(cli)
        (root / jar.name).replace(jar)


def build(args):
    output = args.output.resolve()
    source = output / "src"
    fetch_sources(source)
    art = source / "art"
    if not art.is_symlink():
        art.symlink_to(args.art.resolve(), target_is_directory=True)
    if art.resolve() != args.art.resolve():
        raise ValueError(f"{art} points at a different ART tree")
    jdk = args.jdk.resolve()
    xsdc = output / "xsdc"
    build_xsdc(xsdc, jdk)
    run(sys.executable, VENDOR / "build-tools/gen_build.py", "--art", art, "--image", args.image.resolve(),
        "--ndk", args.ndk.resolve(), "--out", output, "--xsdc", xsdc, "--java", jdk / "bin/java",
        "--apex-xsd", source / "system/apex/apexd/ApexInfoList.xsd")
    targets = [output / "lib64" / name for name in RUNTIME_LIBRARIES]
    run(args.ninja, "-C", output, "-j", str(args.jobs), *targets)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subcommands = parser.add_subparsers(dest="command", required=True)
    sources = subcommands.add_parser("fetch-sources")
    sources.add_argument("output", type=Path)
    compile_art = subcommands.add_parser("build")
    compile_art.add_argument("--art", type=Path, required=True)
    compile_art.add_argument("--image", type=Path, required=True)
    compile_art.add_argument("--ndk", type=Path, required=True)
    compile_art.add_argument("--jdk", type=Path, required=True)
    compile_art.add_argument("--output", type=Path, required=True)
    compile_art.add_argument("--ninja", default="ninja")
    compile_art.add_argument("--jobs", type=int, default=min(os.cpu_count() or 1, 8))
    args = parser.parse_args()
    if args.command == "fetch-sources":
        fetch_sources(args.output.resolve())
    else:
        build(args)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"Stone ART build: {error}")
