"""Build the Android bootstrap and signed button fixture for Stone's macOS window."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile


def compile_dex(jdk, build_tools, android_jar, directory, sources, compile_api=None):
    classes = directory / "classes"
    dex = directory / "dex"
    classes.mkdir(parents=True)
    dex.mkdir()
    libraries = [android_jar] if compile_api is None else [android_jar, compile_api]
    subprocess.run([jdk / "bin/javac", "--release", "11", "-cp", os.pathsep.join(map(str, libraries)),
                    "-d", classes, *sources], check=True)
    subprocess.run([
        build_tools / "d8", "--min-api", "28", *[arg for lib in libraries for arg in ("--lib", lib)],
        "--output", dex, *sorted(classes.rglob("*.class")),
    ], env=dict(os.environ, JAVA_HOME=str(jdk)), check=True)
    return dex / "classes.dex"


def build_runtime_inputs(jdk, android_jar, runtime, staging):
    # Hidden framework signatures are compile-only; ART supplies their implementations.
    api = staging / "api"
    api.mkdir()
    subprocess.run([jdk / "bin/javac", "--release", "11", "-cp", android_jar, "-d", api,
                    *sorted((runtime / "compile").rglob("*.java"))], check=True)
    api_jar = staging / "api.jar"
    subprocess.run([jdk / "bin/jar", "--create", "--file", api_jar, "-C", api, "."], check=True)

    tables = {}
    for path in sorted((runtime / "res").glob("values*/strings.xml")):
        tag = path.parent.name.removeprefix("values").lstrip("-").replace("-r", "-") or "en"
        tables[tag] = {item.attrib["name"]: item.text for item in ET.parse(path).getroot().findall("string")}
    keys = list(tables["en"])
    fields = [f"static final int {name} = {index};" for index, name in enumerate(keys)]
    # Android resource escapes used by this string table are also Java escapes.
    rows = [", ".join('"' + table[key] + '"' if key in table else "null" for key in keys) for table in tables.values()]
    strings = staging / "ArtStrings.java"
    strings.write_text("package com.trebledot.stone.runtime;\nfinal class ArtStrings {\n" + "\n".join(fields)
                       + "\nstatic final String[] tags = {" + ", ".join(map(json.dumps, tables)) + "};\n"
                       + "static final String[][] values = {{" + "},\n{".join(rows) + "}};\n}\n")
    return [strings, *sorted((runtime / "java").rglob("*.java"))], api_jar


def build(args):
    stone = Path(__file__).resolve().parents[2]
    runtime = stone / "src/macos/apk-window"
    fixture = stone / "test/macos/apk-window"
    shared = stone / "src/android/runtime"
    jdk = args.jdk.resolve(strict=True)
    build_tools = args.build_tools.resolve(strict=True)
    android_jar = args.android_jar.resolve(strict=True)
    compiler = args.android_clang.resolve(strict=True)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)

    with TemporaryDirectory(prefix=".stone-apk-build-", dir=output) as staging:
        staging = Path(staging)
        guest = staging / "stone-apk-guest"
        subprocess.run([
            compiler, "--target=aarch64-linux-android35", "-Wall", "-Wextra", "-Werror",
            "-Wl,-z,max-page-size=16384", runtime / "Guest.c", "-o", guest, "-llog", "-ldl",
        ], check=True)
        sources, api = build_runtime_inputs(jdk, android_jar, shared, staging)
        bootstrap = compile_dex(jdk, build_tools, android_jar, staging / "bootstrap",
                                [*sorted((runtime / "java").glob("*.java")), *sources], api)
        dex = compile_dex(jdk, build_tools, android_jar, staging / "fixture", [fixture / "ClickCounterActivity.java"])

        unsigned = staging / "unsigned.apk"
        subprocess.run([
            build_tools / "aapt2", "link", "-I", android_jar, "--min-sdk-version", "28",
            "--target-sdk-version", "35", "--manifest", fixture / "AndroidManifest.xml", "-o", unsigned,
        ], check=True)
        with ZipFile(unsigned, "a", compression=ZIP_DEFLATED) as apk:
            apk.write(dex, arcname="classes.dex")
        aligned = staging / "aligned.apk"
        subprocess.run([build_tools / "zipalign", "-f", "4", unsigned, aligned], check=True)
        keystore = staging / "fixture.p12"
        subprocess.run([
            jdk / "bin/keytool", "-genkeypair", "-alias", "stone-fixture", "-keyalg", "RSA",
            "-keysize", "2048", "-validity", "3650", "-dname", "CN=Stone Test Fixture",
            "-keystore", keystore, "-storepass", "android", "-keypass", "android",
        ], check=True)
        signed = staging / "click-counter.apk"
        signing_environment = dict(os.environ, JAVA_HOME=str(jdk))
        subprocess.run([
            build_tools / "apksigner", "sign", "--ks", keystore, "--ks-pass", "pass:android",
            "--out", signed, aligned,
        ], env=signing_environment, check=True)
        subprocess.run([build_tools / "apksigner", "verify", signed], env=signing_environment, check=True)

        for source, name in ((guest, guest.name), (bootstrap, "bootstrap.dex"), (signed, signed.name)):
            source.replace(output / name)
    print(f"Built macOS APK bootstrap and signed fixture in {output}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-clang", type=Path, required=True, help="clang from the Android NDK")
    parser.add_argument("--android-jar", type=Path, required=True, help="Android SDK 36 platform android.jar")
    parser.add_argument("--build-tools", type=Path, required=True, help="Android SDK Build Tools directory")
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    build(parser.parse_args())


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"Stone APK build: {error}")
