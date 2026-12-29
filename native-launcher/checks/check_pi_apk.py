"""Verify the worker reached by R.raw.gostex_pi in a resource-shrunk APK."""
import argparse
from pathlib import Path
import re
import subprocess
import zipfile


WORKER = Path(__file__).resolve().parents[1] / "app/src/main/res/raw/gostex_pi.mjs"


def worker_path(resources: str) -> str:
    # AAPT2 shortens resource paths. Require one default file, with no device overrides.
    lines = [line.strip() for line in resources.splitlines() if line.strip()]
    entries = [i for i, line in enumerate(lines)
               if re.fullmatch(r"resource 0x[0-9a-fA-F]+ raw/gostex_pi", line)]
    if len(entries) != 1:
        raise SystemExit("Expected one raw/gostex_pi resource in the APK")
    pos = entries[0] + 1
    if pos >= len(lines) or (pos + 1 < len(lines) and lines[pos + 1].startswith("(")):
        raise SystemExit("Expected a single default file for raw/gostex_pi")
    match = re.fullmatch(r"\(\) \(file\) (res/\S+)", lines[pos])
    if not match:
        raise SystemExit("Missing default file for raw/gostex_pi")
    return match.group(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt2", required=True, type=Path)
    parser.add_argument("--apk", required=True, type=Path)
    args = parser.parse_args()
    try:
        resources = subprocess.check_output(
            [args.aapt2, "dump", "resources", args.apk], text=True, encoding="utf-8", timeout=30)
    except subprocess.SubprocessError:
        raise SystemExit("AAPT2 could not inspect the APK resource table") from None
    name = worker_path(resources)
    expected = WORKER.read_bytes()
    with zipfile.ZipFile(args.apk) as apk:
        files = [item for item in apk.infolist() if item.filename == name]
        if len(files) != 1:
            raise SystemExit("Missing or duplicate Pi worker file in the APK")
        if not expected or files[0].file_size != len(expected) or apk.read(files[0]) != expected:
            raise SystemExit("Packaged Pi worker differs from the tested source")
    print(f"PASS: raw/gostex_pi matches all {len(expected)} source bytes")


if __name__ == "__main__":
    main()
