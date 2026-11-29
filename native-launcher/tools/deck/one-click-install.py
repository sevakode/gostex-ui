#!/usr/bin/env python3
"""First user-local GOSTEX installation on Steam Deck; no sudo required.

This installer pins a reviewed release. The installed application uses its
separately signed release feed for subsequent updates.
"""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
import urllib.request

# BEGIN RELEASE PINS
BASE = "https://github.com/sevakode/gostex-ui/releases/download/build-8/"
FEED = "https://github.com/sevakode/gostex-ui/releases/latest/download/linux-x64.properties"
VERSION_CODE = 100004
VERSION_NAME = "0.33.4"
ASSETS = {
    "gostex-install.py": ("456f5864e28dd6e669e958527bd904bd0002db38d4d3bb27582e600e0495b7a4", 100_000),
    "bootstrap.py": ("185d2104f8edf711526f844a3cc95c9e51f25422ae9accd926103682f31596ba", 200_000),
    "gostex.svg": ("5b85390f4ae1644fffa9a948cb901710b75311a14de4625cae698a0af0694bea", 100_000),
    "gostex-linux-x64-0.33.4.zip": ("3c40d5421ab276ec86244ae7db7b86bc7098b62f1010ebe342b66a891bcc47b6", 80_000_000),
}
# END RELEASE PINS


def xdg(name: str, default: Path) -> Path:
    value = os.environ.get(name, "")
    return Path(value) if value and Path(value).is_absolute() else default


def download(name: str, destination: Path) -> None:
    expected, limit = ASSETS[name]
    request = urllib.request.Request(BASE + name, headers={"User-Agent": "GOSTEX-Deck-Installer/1"})
    digest = hashlib.sha256()
    size = 0
    with urllib.request.urlopen(request, timeout=30) as response, destination.open("xb") as output:
        while True:
            chunk = response.read(1024 * 1024)
            if not chunk:
                break
            size += len(chunk)
            if size > limit:
                raise ValueError(f"Download exceeds size limit: {name}")
            digest.update(chunk)
            output.write(chunk)
    if digest.hexdigest() != expected:
        raise ValueError(f"Checksum mismatch: {name}")


def seed_feed(path: Path) -> bool:
    """Create initial settings atomically; preserve any existing choice/file."""
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, filename = tempfile.mkstemp(prefix=".gostex-first-run-", dir=path.parent)
    temporary = Path(filename)
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(f"schema.version=1\nitems.count=0\nupdates.feedUrl={FEED}\n".encode())
            output.flush()
            os.fsync(output.fileno())
        try:
            os.link(temporary, path)
        except FileExistsError:
            return False
        return True
    finally:
        temporary.unlink(missing_ok=True)


def install() -> None:
    if platform.system() != "Linux" or platform.machine().lower() not in ("x86_64", "amd64"):
        raise RuntimeError("This installer requires x86-64 Linux / Steam Deck")
    if os.geteuid() == 0:
        raise RuntimeError("Run as the normal desktop user, without sudo")
    home = Path.home()
    data = xdg("XDG_DATA_HOME", home / ".local/share")
    config = xdg("XDG_CONFIG_HOME", home / ".config") / "gostex/desktop.properties"
    # The existing installer replaces its own stable entry points. Refuse a
    # potentially existing installation rather than guessing who owns them.
    targets = [data / "gostex", home / ".local/bin/gostex-launch",
               data / "applications/gostex.desktop", data / "icons/hicolor/scalable/apps/gostex.svg"]
    if any(os.path.lexists(path) for path in targets):
        raise RuntimeError("Existing GOSTEX files found; first-install tool will not replace them")
    with tempfile.TemporaryDirectory(prefix="gostex-install-") as folder:
        stage = Path(folder)
        for name in ASSETS:
            print(f"Downloading and checking {name}...", flush=True)
            download(name, stage / name)
        archive = stage / f"gostex-linux-x64-{VERSION_NAME}.zip"
        subprocess.run([sys.executable, str(stage / "gostex-install.py"), "--archive", str(archive),
                        "--version-code", str(VERSION_CODE), "--version-name", VERSION_NAME,
                        "--sha256", ASSETS[archive.name][0]], check=True)
    try:
        created = seed_feed(config)
        print("Update channel configured." if created else "Existing update settings preserved.")
    except OSError as error:
        print(f"Installed, but update channel needs setup in GOSTEX settings: {error}", file=sys.stderr)
    print("Open Steam in Desktop Mode: Games > Add a Non-Steam Game > GOSTEX.")


if __name__ == "__main__":
    try:
        install()
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"GOSTEX installation failed: {error}", file=sys.stderr)
        sys.exit(1)
