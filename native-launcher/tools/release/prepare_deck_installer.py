#!/usr/bin/env python3
"""Generate the first-install script pinned to a verified Linux release."""
import argparse
from hashlib import sha256
from io import BytesIO
from pathlib import Path
import re
import subprocess
from zipfile import BadZipFile, ZipFile

from carry_forward_linux import FEED, KEY, NATIVE, parse_properties, source_file, verify_archive


TEMPLATE = NATIVE / "tools/deck/one-click-install.py"
DECK_FILES = ("gostex-install.py", "bootstrap.py", "gostex.svg")
MAX_ARCHIVE = 1024 ** 3


def verify_build_version(archive: Path, code: int, name: str) -> None:
    with ZipFile(archive) as bundle:
        jars = [entry for entry in bundle.infolist()
                if re.fullmatch(r"GOSTEX/lib/app/desktop(?:-[a-f0-9]+)?\.jar", entry.filename)]
        if len(jars) != 1 or not 0 < jars[0].file_size <= 20 * 1024 ** 2:
            raise ValueError("Expected one Desktop application JAR in the Linux archive")
        with ZipFile(BytesIO(bundle.read(jars[0]))) as application:
            versions = [entry for entry in application.infolist() if entry.filename == "gostex-build.properties"]
            if len(versions) != 1 or not 0 < versions[0].file_size <= 4096:
                raise ValueError("Expected one embedded Desktop build version")
            lines = application.read(versions[0]).decode("utf-8").splitlines()
            if sorted(lines) != [f"code={code}", f"name={name}"]:
                raise ValueError("The app image version does not match the signed Linux feed")


def prepare(source: Path, output: Path, repo: str, tag: str, version_code: int, version_name: str,
            *, public_key: Path = KEY) -> None:
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo) or not re.fullmatch(r"build-[0-9]+", tag):
        raise ValueError("Expected a GitHub repository and a versioned build tag")
    if not 0 < version_code <= 2_100_000_000 or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version_name):
        raise ValueError("Expected the release version code and a three-part version name")

    feed = source_file(source, FEED, 16 * 1024)
    signature = source_file(source, FEED + ".sig", 4096)
    subprocess.run(["openssl", "dgst", "-sha256", "-keyform", "DER", "-verify", str(public_key),
                    "-signature", str(signature), str(feed)], check=True, capture_output=True)
    fields = parse_properties(feed.read_text(encoding="utf-8"))
    releases = f"https://github.com/{repo}/releases"
    base = f"{releases}/download/{tag}/"
    latest_feed = f"{releases}/latest/download/{FEED}"
    archive_name = f"gostex-linux-x64-{version_name}.zip"
    expected = {"schema.version": "1", "platform": "linux-x64", "versionCode": str(version_code),
                "versionName": version_name, "url": base + archive_name}
    if any(fields[key] != value for key, value in expected.items()):
        raise ValueError("Signed Linux feed does not describe the requested release")
    if not re.fullmatch(r"[a-fA-F0-9]{64}", fields["sha256"]) or not re.fullmatch(r"[0-9]+", fields["size"]):
        raise ValueError("Signed Linux feed has an invalid archive checksum or size")
    archive = source_file(source, archive_name, MAX_ARCHIVE)
    digest = fields["sha256"].lower()
    size = int(fields["size"])
    verify_archive(archive, size, digest)
    verify_build_version(archive, version_code, version_name)

    assets = {}
    for name in DECK_FILES:
        payload = source_file(source, name, 1024 ** 2).read_bytes()
        assets[name] = (sha256(payload).hexdigest(), len(payload))
    assets[archive_name] = (digest, size)
    pins = [
        f"BASE = {base!r}",
        f"FEED = {latest_feed!r}",
        f"VERSION_CODE = {version_code}",
        f"VERSION_NAME = {version_name!r}",
        "ASSETS = {",
        *(f"    {name!r}: {asset!r}," for name, asset in assets.items()),
        "}",
    ]
    before, begin, previous = TEMPLATE.read_text(encoding="utf-8").partition("# BEGIN RELEASE PINS\n")
    _, end, after = previous.partition("# END RELEASE PINS\n")
    if not begin or not end:
        raise ValueError("Deck installer template is missing its pin markers")
    with output.open("x", encoding="utf-8", newline="\n") as script:
        script.write(before + begin + "\n".join(pins) + "\n" + end + after)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--repo", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--version-code", required=True, type=int)
    parser.add_argument("--version-name", required=True)
    args = parser.parse_args()
    try:
        prepare(args.source, args.output, args.repo, args.tag, args.version_code, args.version_name)
    except subprocess.CalledProcessError:
        parser.exit(1, "Cannot prepare the Deck installer: invalid Linux feed signature\n")
    except (BadZipFile, OSError, ValueError) as error:
        parser.exit(1, f"Cannot prepare the Deck installer: {error}\n")
    print(f"Prepared {args.output.name} for {args.tag} / {args.version_name}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
