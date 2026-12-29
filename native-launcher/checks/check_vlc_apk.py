"""Verify the public build information shown by the VLC companion's About dialog."""
import argparse
from pathlib import Path
import re
import subprocess


def check_resources(dump: str) -> None:
    # The native revisions are from libvlc-all 3.7.7. The core revision reported
    # by this AAR includes upstream's patches to the VLC source archive.
    expected = {
        "build_host": "GOSTEX",
        "build_time": "2026-12-29",
        "build_revision": "e5740f713d99",
        "build_libvlc_revision": "0b8dc65",
        "build_vlc_revision": "586dd059ac",
    }
    lines = [line.strip() for line in dump.splitlines() if line.strip()]
    for key, value in expected.items():
        entry = re.compile(rf"resource 0x[0-9a-fA-F]+ string/{key}")
        indices = [i for i, line in enumerate(lines) if entry.fullmatch(line)]
        if len(indices) != 1:
            raise ValueError(f"Expected one string/{key} in the APK")
        pos = indices[0] + 1
        if (pos >= len(lines) or lines[pos] != f'() "{value}"' or
                (pos + 1 < len(lines) and lines[pos + 1].startswith("("))):
            # Never echo a local account or hostname into release logs.
            raise ValueError(f"Unexpected or overridden string/{key} in the APK")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--aapt2", type=Path, required=True)
    args = parser.parse_args()
    try:
        check_resources(subprocess.check_output(
            [args.aapt2, "dump", "resources", args.apk], text=True, encoding="utf-8", timeout=30))
    except ValueError as exc:
        raise SystemExit(str(exc)) from None
    print("PASS: public VLC build metadata in the packaged APK")
