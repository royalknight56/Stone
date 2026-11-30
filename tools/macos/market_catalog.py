"""Project the signed F-Droid repository into Stone's macOS application catalog."""

import argparse
import base64
import fcntl
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
from tempfile import NamedTemporaryFile, TemporaryDirectory
import time
import urllib.request
from zipfile import BadZipFile, ZIP_DEFLATED, ZIP_STORED, ZipFile


# The repository certificate fingerprint is published in F-Droid's fdroiddata/config.yml.
REPO_SIGNER = "43238d512c1e5eb2d6569f4a3afbf5523418b82e0a3ed1552770abb9a9c9ccab"
REPO = "https://f-droid.org/repo/"
PACKAGES = "https://f-droid.org/packages/"
API_LEVEL = 36
ABI = "arm64-v8a"
ENTRY_LIMIT = 256 * 1024
INDEX_LIMIT = 128 * 1024 * 1024
CACHE_LIMIT = 16 * 1024 * 1024
APK_LIMIT = 1024 * 1024 * 1024
CACHE_TTL = 6 * 60 * 60
CACHE_SCHEMA = 1
PACKAGE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
APK_NAME = re.compile(r"/[A-Za-z0-9][A-Za-z0-9._+-]{0,239}\.apk")
SHA256 = re.compile(r"[0-9a-f]{64}")
SIGNATURE = re.compile(r"META-INF/([A-Z0-9_-]+)\.(RSA|EC|DSA)")


class CatalogError(ValueError):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, url):
        raise CatalogError("Unexpected redirect from the official F-Droid repository")


def download(name, limit):
    request = urllib.request.Request(REPO + name, headers={"User-Agent": "Stone App Market"})
    with urllib.request.build_opener(NoRedirect()).open(request, timeout=30) as response:
        content = response.read(limit + 1)
    if len(content) > limit:
        raise CatalogError("F-Droid download exceeds its expected size")
    return content


def manifest_sections(data):
    sections = [{}]
    active = None
    for line in data.splitlines():
        fields = sections[-1]
        if not line:
            if fields:
                sections.append({})
            active = None
        elif line.startswith(b" ") and active is not None:
            fields[active] += line[1:]
        else:
            key, separator, value = line.partition(b": ")
            active = key.lower()
            if not key or not separator or active in fields:
                raise CatalogError("Invalid JAR manifest attributes")
            fields[active] = value
    if not sections[-1]:
        sections.pop()
    return sections


def verify_entry(jar):
    with ZipFile(io.BytesIO(jar)) as archive:
        entries = archive.infolist()
        names = {entry.filename for entry in entries}
        if len(entries) != len(names) or any(entry.file_size > ENTRY_LIMIT
                or entry.compress_type not in (ZIP_STORED, ZIP_DEFLATED) for entry in entries):
            raise CatalogError("Invalid F-Droid entry JAR members")
        signature_files = [name for name in names if SIGNATURE.fullmatch(name)]
        if len(signature_files) != 1:
            raise CatalogError("Expected exactly one F-Droid entry JAR signer")
        signed_name = signature_files[0].rsplit(".", 1)[0] + ".SF"
        required = {signature_files[0], signed_name, "META-INF/MANIFEST.MF", "entry.json"}
        if names - {"META-INF/"} != required:
            raise CatalogError("Unexpected F-Droid entry JAR contents")
        signature = archive.read(signature_files[0])
        signed = archive.read(signed_name)
        manifest = archive.read("META-INF/MANIFEST.MF")
        entry = archive.read("entry.json")

    with TemporaryDirectory(prefix="stone-fdroid-") as temporary:
        message = Path(temporary) / "signature.sf"
        certificate = Path(temporary) / "signer.pem"
        message.write_bytes(signed)
        # The pinned repository certificate replaces CA trust. CMS still verifies the signature.
        result = subprocess.run([
            "/usr/bin/openssl", "cms", "-verify", "-inform", "DER", "-binary", "-noverify",
            "-content", message, "-signer", certificate,
        ], input=signature, capture_output=True, timeout=15)
        if result.returncode or result.stdout != signed:
            raise CatalogError("Invalid F-Droid entry JAR signature")
        pem = certificate.read_text(encoding="ascii")
        if pem.count("-----BEGIN CERTIFICATE-----") != 1 or hashlib.sha256(
                ssl.PEM_cert_to_DER_cert(pem)).hexdigest() != REPO_SIGNER:
            raise CatalogError("F-Droid entry JAR signer does not match the pinned certificate")

    signature_manifest = manifest_sections(signed)
    manifest_entries = manifest_sections(manifest)
    if (not signature_manifest or len(manifest_entries) != 2
            or manifest_entries[1].get(b"name") != b"entry.json"
            or signature_manifest[0].get(b"sha-256-digest-manifest") != base64.b64encode(hashlib.sha256(manifest).digest())
            or manifest_entries[1].get(b"sha-256-digest") != base64.b64encode(hashlib.sha256(entry).digest())):
        raise CatalogError("F-Droid entry JAR does not authenticate entry.json")
    return json.loads(entry)


def localized(values, locale, fallback):
    if isinstance(values, str):
        return values.strip() or fallback
    if not isinstance(values, dict):
        return fallback
    fields = {tag.replace("_", "-").lower(): value.strip()
              for tag, value in values.items() if isinstance(value, str) and value.strip()}
    preferred = locale.split("-")
    tags = ["-".join(preferred[:count]) for count in range(len(preferred), 0, -1)]
    if len(preferred) >= 3 and len(preferred[1]) == 4 and len(preferred[2]) in (2, 3):
        tags.insert(-1, preferred[0] + "-" + preferred[2])
    tags += [tag for tag in sorted(fields) if tag.startswith(preferred[0] + "-")]
    tags += ["en-us", "en"]
    return next((fields[tag] for tag in tags if tag in fields), next(iter(fields.values()), fallback))


def compatible_version(version):
    if not isinstance(version, dict) or version.get("releaseChannels") or version.get("obbMainFile") or version.get("obbPatchFile"):
        return False
    manifest = version.get("manifest")
    artifact = version.get("file")
    if not isinstance(manifest, dict) or not isinstance(artifact, dict):
        return False
    sdk = manifest.get("usesSdk", {})
    if not isinstance(sdk, dict):
        return False
    minimum, maximum = sdk.get("minSdkVersion", 1), manifest.get("maxSdkVersion", API_LEVEL)
    code, size = manifest.get("versionCode"), artifact.get("size")
    native = manifest.get("nativecode", [])
    signer = manifest.get("signer")
    signers = signer.get("sha256") if isinstance(signer, dict) else None
    return (
        type(minimum) is int and type(maximum) is int and 1 <= minimum <= API_LEVEL <= maximum
        and type(code) is int and 0 < code < 2**63
        and type(size) is int and 0 < size <= APK_LIMIT
        and isinstance(native, list) and (not native or ABI in native)
        and isinstance(signers, list) and signers and all(
            isinstance(signer, str) and SHA256.fullmatch(signer) for signer in signers)
        and isinstance(artifact.get("name"), str) and APK_NAME.fullmatch(artifact["name"])
        and isinstance(artifact.get("sha256"), str) and SHA256.fullmatch(artifact["sha256"])
    )


def project(index, locale):
    apps = []
    packages = index.get("packages")
    if not isinstance(packages, dict):
        raise CatalogError("F-Droid index is missing its package catalog")
    for package, entry in packages.items():
        if not PACKAGE_NAME.fullmatch(package) or not isinstance(entry, dict):
            continue
        metadata, versions = entry.get("metadata"), entry.get("versions")
        if not isinstance(metadata, dict) or not isinstance(versions, dict):
            continue
        preferred = metadata.get("preferredSigner")
        options = (version for digest, version in versions.items()
                   if compatible_version(version) and digest == version["file"]["sha256"])
        chosen = max(options, default=None, key=lambda version: (
            preferred in version["manifest"]["signer"]["sha256"],
            version["manifest"]["versionCode"],
            version["file"]["sha256"],
        ))
        if chosen is None:
            continue
        manifest, artifact = chosen["manifest"], chosen["file"]
        version_name = manifest.get("versionName")
        apps.append({
            "packageName": package,
            "name": localized(metadata.get("name"), locale, package)[:200],
            "summary": localized(metadata.get("summary"), locale, "")[:500],
            "versionName": (version_name.strip() if isinstance(version_name, str) else "")[:128] or str(manifest["versionCode"]),
            "versionCode": manifest["versionCode"],
            "downloadURL": REPO + artifact["name"][1:],
            "sha256": artifact["sha256"],
            "size": artifact["size"],
            "sourceURL": PACKAGES + package + "/",
        })
    return sorted(apps, key=lambda app: (app["name"].casefold(), app["packageName"]))


def valid_cached_app(app):
    if not isinstance(app, dict) or not all(isinstance(app.get(field), str) for field in (
            "packageName", "name", "summary", "versionName", "downloadURL", "sha256", "sourceURL")):
        return False
    return (
        PACKAGE_NAME.fullmatch(app["packageName"])
        and app["sourceURL"] == PACKAGES + app["packageName"] + "/"
        and app["downloadURL"].startswith(REPO)
        and APK_NAME.fullmatch("/" + app["downloadURL"][len(REPO):])
        and SHA256.fullmatch(app["sha256"])
        and type(app.get("versionCode")) is int and 0 < app["versionCode"] < 2**63
        and type(app.get("size")) is int and 0 < app["size"] <= APK_LIMIT
    )


def read_cache(path):
    try:
        with path.open("rb") as source:
            data = source.read(CACHE_LIMIT + 1)
        if len(data) <= CACHE_LIMIT:
            cache = json.loads(data)
            if (isinstance(cache, dict) and cache.get("schema") == CACHE_SCHEMA
                    and isinstance(cache.get("apps"), list) and isinstance(cache.get("locale"), str)
                    and isinstance(cache.get("digest"), str) and SHA256.fullmatch(cache["digest"])
                    and all(type(cache.get(field)) is int for field in ("timestamp", "expiresAt", "checkedAt"))
                    and all(valid_cached_app(app) for app in cache["apps"])):
                return cache
    except (OSError, ValueError):
        pass
    return None


def write_cache(path, cache):
    with NamedTemporaryFile(dir=path.parent, prefix=".market-catalog-", mode="w", encoding="utf-8", delete=False) as output:
        temporary = Path(output.name)
        try:
            json.dump(cache, output, ensure_ascii=False, separators=(",", ":"))
            output.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def refresh(cache, locale, now):
    descriptor = verify_entry(download("entry.jar", ENTRY_LIMIT))
    if not isinstance(descriptor, dict) or not isinstance(descriptor.get("index"), dict):
        raise CatalogError("Invalid signed F-Droid index descriptor")
    entry = descriptor["index"]
    timestamp, days = descriptor.get("timestamp"), descriptor.get("maxAge")
    if type(timestamp) is not int or type(days) is not int or not 1 <= days <= 31:
        raise CatalogError("Invalid F-Droid index lifetime")
    expires = timestamp // 1000 + days * 24 * 60 * 60
    if not 0 < timestamp <= (now + 60 * 60) * 1000 or expires <= now:
        raise CatalogError("F-Droid index timestamp is outside its signed lifetime")
    if cache and timestamp < cache["timestamp"]:
        raise CatalogError("F-Droid index is older than the previously verified index")
    digest, size = entry.get("sha256"), entry.get("size")
    if (entry.get("name") != "/index-v2.json" or not isinstance(digest, str) or not SHA256.fullmatch(digest)
            or type(size) is not int or not 0 < size <= INDEX_LIMIT):
        raise CatalogError("Invalid F-Droid index file metadata")
    if cache and cache["digest"] == digest and cache["locale"] == locale:
        apps = cache["apps"]
    else:
        index = download("index-v2.json", size)
        if len(index) != size or hashlib.sha256(index).hexdigest() != digest:
            raise CatalogError("F-Droid index does not match its signed size and SHA-256")
        data = json.loads(index)
        if not isinstance(data, dict):
            raise CatalogError("Invalid F-Droid index data")
        apps = project(data, locale)
    return {"schema": CACHE_SCHEMA, "digest": digest, "timestamp": timestamp, "expiresAt": expires,
            "checkedAt": now, "locale": locale, "apps": apps}


def catalog(path, locale, force):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with path.with_name(path.name + ".lock").open("ab") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        cache = read_cache(path)
        now = int(time.time())
        if (cache and not force and cache["locale"] == locale
                and 0 <= now - cache["checkedAt"] < CACHE_TTL and now < cache["expiresAt"]):
            return {"apps": cache["apps"], "stale": False}
        try:
            updated = refresh(cache, locale, now)
            write_cache(path, updated)
        except (OSError, ValueError, RuntimeError, BadZipFile, http.client.HTTPException,
                subprocess.SubprocessError) as error:
            if not cache:
                raise
            print(f"Stone app market is using a cached catalog: {error}", file=sys.stderr)
            return {"apps": cache["apps"], "stale": True}
        return {"apps": updated["apps"], "stale": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--locale", required=True)
    parser.add_argument("--refresh", action="store_true")
    args = parser.parse_args()
    locale = args.locale.replace("_", "-").lower()
    if not re.fullmatch(r"[a-z0-9]{1,8}(?:-[a-z0-9]{1,8}){0,8}", locale):
        parser.error("--locale must be a BCP 47 language tag")
    result = catalog(args.cache, locale, args.refresh)
    print(json.dumps(result, ensure_ascii=True, separators=(",", ":")))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, BadZipFile, http.client.HTTPException,
            subprocess.SubprocessError) as error:
        sys.exit(f"Stone app market: {error}")
