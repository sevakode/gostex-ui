"""Verify the offline VLC companion release kit against the frozen APK and repository patches."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tarfile

from check_vlc_apk import check_resources


PATCHES = Path(__file__).resolve().parents[1] / "vlc-patch" / "3.7.2"
PACKAGE = "tv.gostex.vlc"
VERSION = "3.7.2-gostex.8"
CODE = 13070270
CERTIFICATE = "9340af47ef933a86522ef340fd33045a874deafe6ddbd02049d3d42a2f6e74c8"
APK = "VLC-GOSTEX-3.7.2-android.apk"
SOURCE = f"gostex-vlc-{VERSION}-source.tar.gz"
ARTIFACTS = {
    APK: (122067970, "65c9264bd7d901ab34c659043f29f1fa74f57a26b7720680f2fc3afe299a7527"),
    SOURCE: (47216334, "605d6a7923460ba4935bb51070057089009b1d75e749f0ce929a4cd738d0226b"),
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def check_artifacts(kit):
    sums = kit / "SHA256SUMS"
    lines = sums.read_text(encoding="utf-8").splitlines() if sums.exists() else None
    for name, (size, checksum) in ARTIFACTS.items():
        path = kit / name
        require(path.stat().st_size == size, f"Wrong byte count for {name}")
        digest = hashlib.sha256()
        with path.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(chunk)
        require(digest.hexdigest() == checksum, f"Wrong SHA-256 for {name}")
        if lines is not None:
            entries = [line.split() for line in lines if line.split()[-1:] == [name]]
            require(entries == [[checksum, name]], f"Missing, duplicate or wrong SHA256SUMS entry for {name}")


def run(*command):
    return subprocess.run(command, check=True, capture_output=True, encoding="utf-8", timeout=60).stdout


def check_apk(path, aapt2, apksigner):
    signature = run(apksigner, "verify", "--print-certs", path)
    certificates = re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", signature, re.M)
    require([c.lower() for c in certificates] == [CERTIFICATE], "Unexpected VLC signing certificate")
    lines = run(aapt2, "dump", "badging", path).splitlines()
    for prefix in (f"package: name='{PACKAGE}' versionCode='{CODE}' versionName='{VERSION}'",
                   "minSdkVersion:'17'", "targetSdkVersion:'36'",
                   "leanback-launchable-activity: name='org.videolan.vlc.StartActivity'"):
        require(any(line.startswith(prefix) for line in lines), f"Missing APK metadata: {prefix}")
    abis = [line.split()[1:] for line in lines if line.startswith("native-code:")]
    require(abis == [["'arm64-v8a'", "'armeabi-v7a'", "'x86'", "'x86_64'"]], "Unexpected VLC ABIs")
    check_resources(run(aapt2, "dump", "resources", path))


def patch_targets(patch):
    """Read the target Git blob IDs recorded in the actual repository patch."""
    targets = {}
    for block in patch.decode().split("diff --git ")[1:]:
        path = re.match(r"a/(\S+) b/\1\n", block)
        index = re.search(r"^index [0-9a-f]+\.\.([0-9a-f]+)(?: |$)", block, re.M)
        require(path and index and path[1] not in targets, "Invalid or duplicate VLC patch target")
        targets[path[1]] = index[1]
    require(targets, "Empty VLC patch")
    return targets


def check_source(path):
    root = f"gostex-vlc-{VERSION}/"
    patches = (("gostex-vlc.patch", "vlc-android", "patchSha256", "patchedFiles"),
               ("gostex-libvlcjni.patch", "libvlcjni", "jniPatchSha256", "patchedJniFiles"))
    expected = {}
    targets = {}
    for name, folder, _, _ in patches:
        patch = (PATCHES / name).read_bytes()
        expected[name] = hashlib.sha256(patch).hexdigest()
        targets[folder] = patch_targets(patch)

    # Stream the pinned archive once. Never unpack its contents on the host.
    digests = {}
    metadata = {}
    with tarfile.open(path, "r|gz") as archive:
        for member in archive:
            if not member.isfile():
                continue
            relative = member.name[len(root):]
            require(member.name.startswith(root) and relative not in digests, "Invalid source archive layout")
            data = archive.extractfile(member).read()
            digests[relative] = hashlib.sha256(data).hexdigest()
            if relative in ("SOURCE-INPUTS.json", "vlc-android/build.gradle"):
                metadata[relative] = data.decode()
            folder, _, name = relative.partition("/")
            if name in targets.get(folder, {}):
                blob = hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()
                require(blob.startswith(targets[folder][name]), f"Patch target mismatch: {relative}")

    info = json.loads(metadata["SOURCE-INPUTS.json"])
    require((info["package"], info["version"], info["universalVersionCode"]) == (PACKAGE, VERSION, CODE),
            "Wrong VLC source identity")
    gradle = metadata["vlc-android/build.gradle"]
    for token in (f'appId = "{PACKAGE}"', f"versionCode = {CODE - 10000000}", f"'{VERSION}'"):
        require(token in gradle, f"Missing VLC source metadata: {token}")
    for name, folder, digest_key, files_key in patches:
        require(info[digest_key] == expected[name], f"Repository patch changed: {name}")
        require(info[files_key].keys() == targets[folder].keys(), f"Wrong targets for {name}")
        expected.update({f"{folder}/{file}": sha for file, sha in info[files_key].items()})
    for name, sha in info["policyTests"].items():
        require(hashlib.sha256((PATCHES / name).read_bytes()).hexdigest() == sha, f"Policy test changed: {name}")
        expected[f"gostex-tests/{name}"] = sha
    expected.update(info["licenses"])
    require(expected["vlc-android/COPYING"] == hashlib.sha256((PATCHES / "COPYING").read_bytes()).hexdigest(),
            "Repository licence changed")
    for item in info["sourceInputs"]:
        expected["upstream-inputs/" + item["archive"]] = item["sha256"]
    cpp = info["libvlcppCompatibilityPatch"]
    expected["vlc-android/buildsystem/patches/libvlcpp/" + cpp["name"]] = cpp["sha256"]
    for name, sha in expected.items():
        require(digests.get(name) == sha, f"Missing or mismatched archived file: {name}")
    return sum(map(len, targets.values()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("kit", "aapt2", "apksigner"):
        parser.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args()
    try:
        check_artifacts(args.kit)
        check_apk(args.kit / APK, args.aapt2, args.apksigner)
        count = check_source(args.kit / SOURCE)
    except (OSError, ValueError, KeyError, tarfile.TarError, subprocess.SubprocessError) as exc:
        raise SystemExit(f"FAIL: {exc}") from None
    print(f"PASS: {PACKAGE} {VERSION} ({CODE}), APK and source size/SHA-256, signer, TV metadata, "
          f"ABIs, About, {count} patch targets, policy tests, licences and upstream inputs")
