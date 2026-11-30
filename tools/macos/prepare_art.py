"""Prepare a fresh Stone ART source tree from a pinned AOSP ART commit."""

import argparse
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aosp_art", type=Path, help="AOSP platform/art Git checkout")
    parser.add_argument("output", type=Path, help="new directory for the patched ART sources")
    args = parser.parse_args()
    patches = Path(__file__).resolve().parents[2] / "oss" / "aim-art"
    revision = (patches / "AOSP_ART_REVISION").read_text().strip()

    if args.output.exists() or args.output.is_symlink():
        parser.error(f"output already exists: {args.output}")
    commit = subprocess.run(
        ["git", "-C", str(args.aosp_art), "cat-file", "-e", f"{revision}^{{commit}}"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if commit.returncode != 0:
        parser.error(f"checkout must contain AOSP ART commit {revision}")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix=".stone-art-", dir=args.output.parent) as temporary:
        staging = Path(temporary).resolve()
        source = staging / "art"
        source.mkdir()
        archive = staging / "art.tar"
        subprocess.run(
            ["git", "-C", str(args.aosp_art), "archive", "-o", str(archive), revision], check=True
        )
        subprocess.run(["tar", "-xf", str(archive), "-C", str(source)], check=True)
        for line in (patches / "series").read_text().splitlines():
            name = line.strip()
            if name and not name.startswith("#"):
                subprocess.run(
                    ["patch", "-p1", "-F", "0", "-f", "-i", str(patches / name)],
                    cwd=source,
                    check=True,
                )
        if args.output.exists() or args.output.is_symlink():
            parser.error(f"output already exists: {args.output}")
        source.rename(args.output)
    print(f"Prepared AOSP ART {revision} in {args.output}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.CalledProcessError) as error:
        sys.exit(f"Could not prepare ART sources: {error}")
