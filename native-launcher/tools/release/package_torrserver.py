#!/usr/bin/env python3
"""Build the strictly authenticated TorrServer APK payload and its corresponding source."""

import argparse
import gzip
from hashlib import sha256
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tarfile
import tempfile
from urllib.request import urlopen
from zipfile import BadZipFile, ZIP_DEFLATED, ZipFile


VERSION = 'MatriX.151-gostex.1'
REVISION = 'd8ff8c76984e9998b7b1b22ee2280ca2a23ee76d'
ORIGINAL_URL = f'https://codeload.github.com/YouROK/TorrServer/tar.gz/{REVISION}'
ORIGINAL_SIZE = 53678048
ORIGINAL_SHA256 = '4342822d070ea9d2f1e6357a278430b14ec0c8903fa7f412e64d7c53f6678b29'
STOCK_SHA256 = 'f32b80f0c428c25d7d91c8bd22ac0d13f6c6ff35b38da42a38aa2fadfa4bc31a'
LICENSE_SHA256 = '8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903'
SOURCE_ROOT = f'TorrServer-{VERSION}'
CORRESPONDING_SOURCE = f'{SOURCE_ROOT}-source.tar.gz'
APK_BINARY = 'lib/arm64-v8a/libgostex_torrserver.so'
APK_NOTICE_DIR = 'assets/third-party/torrserver'
HERE = Path(__file__).resolve().parent
PATCH = HERE / 'torrserver-strict-auth.patch'
BUILD_RECIPE = HERE / 'build_torrserver_android.sh'
GOSTEX_LICENSE = HERE.parents[2] / 'LICENSE'


def file_hash(path):
    digest = sha256()
    with path.open('rb') as stream:
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def original_source(args):
    args.cache_dir.mkdir(parents=True, exist_ok=True)
    path = args.cache_dir / f'TorrServer-{REVISION}.tar.gz'
    if args.upstream_source is not None:
        path = args.upstream_source
    elif not path.exists() and not args.offline:
        with tempfile.TemporaryDirectory(dir=args.cache_dir) as staging:
            candidate = Path(staging) / path.name
            with urlopen(ORIGINAL_URL, timeout=45) as response, candidate.open('wb') as output:
                remaining = ORIGINAL_SIZE
                while chunk := response.read(min(remaining + 1, 1024 * 1024)):
                    remaining -= len(chunk)
                    if remaining < 0:
                        raise ValueError('TorrServer upstream archive exceeds its pinned size')
                    output.write(chunk)
            require_upstream_source(candidate)
            candidate.replace(path)
    require_upstream_source(path)
    return path


def require_upstream_source(path):
    if path.stat().st_size != ORIGINAL_SIZE or file_hash(path) != ORIGINAL_SHA256:
        raise ValueError('TorrServer upstream archive does not match its pinned size and SHA-256')


def notice(binary_digest, source_digest):
    return f"""TorrServer {VERSION}
GOSTEX runs this arm64 executable as a separate process.
GOSTEX modified MatriX.151 to enforce HTTP authentication on all routes when enabled.
The executable is distributed under the GNU General Public License, version 3.
Copyright and license notices are retained in the source and LICENSE.txt.

Executable SHA-256: {binary_digest}
Upstream source revision: {REVISION}
Source archive: {CORRESPONDING_SOURCE}
Source archive SHA-256: {source_digest}

The source archive is supplied alongside the APK and contains the patched
source, exact vendored Go dependencies, license, patch and build recipe.
""".encode('utf-8')


def require_managed_elf(binary):
    if not 64 <= len(binary) <= 100 * 1024 * 1024:
        raise ValueError('Invalid TorrServer binary size')
    digest = sha256(binary).hexdigest()
    ident, file_type, machine, _, _, headers, _, _, _, header_size, count, *_ = struct.unpack_from(
        '<16sHHIQQQIHHHHHH', binary
    )
    if (digest == STOCK_SHA256 or VERSION.encode('ascii') not in binary
            or not ident.startswith(b'\x7fELF\x02\x01') or file_type != 3 or machine != 183
            or header_size != 56 or not 0 < count <= 64 or not 64 <= headers <= len(binary) - header_size * count):
        raise ValueError('Expected a built GOSTEX Android arm64 PIE, never a stock TorrServer release')
    loads = []
    interpreter = None
    for index in range(count):
        segment = struct.unpack_from('<IIQQQQQQ', binary, headers + header_size * index)
        if segment[0] == 1:
            loads.append(segment)
        if segment[0] == 3:
            interpreter = binary[segment[2]:segment[2] + segment[5]]
    if interpreter != b'/system/bin/linker64\x00':
        raise ValueError('TorrServer executable must use the Android arm64 linker')
    if not loads or any(segment[-1] < 16384 or (segment[2] - segment[3]) % 16384 for segment in loads):
        raise ValueError('TorrServer loadable ELF segments are not aligned for 16 KiB pages')
    return digest


def archive_source(source, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)

    def normalize(entry):
        entry.uid = entry.gid = entry.mtime = 0
        entry.uname = entry.gname = ''
        entry.mode = 0o755 if entry.isdir() or entry.mode & 0o111 else 0o644
        return entry

    with tempfile.TemporaryDirectory(dir=destination.parent) as staging:
        archive = Path(staging) / destination.name
        with archive.open('wb') as output, gzip.GzipFile(filename='', mode='wb', fileobj=output, mtime=0) as compressed:
            with tarfile.open(fileobj=compressed, mode='w') as tar:
                tar.add(source, arcname=SOURCE_ROOT, filter=normalize)
        archive.replace(destination)


def build(args):
    original = original_source(args)
    env = dict(os.environ, GOENV='off', GOFLAGS='', GOTOOLCHAIN='local', GOWORK='off',
               GOPROXY='off' if args.offline else 'https://proxy.golang.org', GOSUMDB='sum.golang.org')
    with tempfile.TemporaryDirectory(prefix='gostex-torrserver-') as staging:
        work = Path(staging)
        with tarfile.open(original, 'r:gz') as tar:
            # Extraction is restricted to the verified immutable upstream archive.
            tar.extractall(work)
        source = work / f'TorrServer-{REVISION}'
        subprocess.run(['git', 'apply', '--unidiff-zero', '--check', PATCH], cwd=source, check=True)
        subprocess.run(['git', 'apply', '--unidiff-zero', PATCH], cwd=source, check=True)
        recipe_dir = source / 'gostex'
        recipe_dir.mkdir()
        shutil.copyfile(PATCH, recipe_dir / PATCH.name)
        shutil.copyfile(BUILD_RECIPE, recipe_dir / BUILD_RECIPE.name)
        shutil.copyfile(GOSTEX_LICENSE, recipe_dir / 'GOSTEX-LICENSE.txt')

        server = source / 'server'
        locks = [server / 'go.mod', server / 'go.sum']
        pinned = [file_hash(lock) for lock in locks]
        subprocess.run(['go', 'mod', 'vendor'], cwd=server, env=env, check=True)
        subprocess.run(['go', 'mod', 'verify'], cwd=server, env=env, check=True)
        if pinned != [file_hash(lock) for lock in locks]:
            raise ValueError('Go dependency resolution changed the pinned upstream module files')
        offline = dict(env, GOPROXY='off', CGO_ENABLED='0')
        subprocess.run(['go', 'test', '-mod=vendor', '-tags=nosqlite',
                        '-run', 'TestManagedAuthAllRoutes|TestGostexTorrentSourceSurvivesNoMetadataAndReopen',
                        './web/auth', './settings'],
                       cwd=server, env=offline, check=True)

        created = work / 'TorrServer'
        subprocess.run(['bash', BUILD_RECIPE, source, args.ndk.resolve(), created], env=env, check=True)
        binary = created.read_bytes()
        binary_digest = require_managed_elf(binary)
        license_data = (source / 'LICENSE').read_bytes()
        if sha256(license_data).hexdigest() != LICENSE_SHA256:
            raise ValueError('TorrServer LICENSE does not match its pinned SHA-256')

        source_archive = args.release_dir / CORRESPONDING_SOURCE
        archive_source(source, source_archive)
        executable = args.bundle_dir / 'jniLibs' / APK_BINARY.removeprefix('lib/')
        executable.parent.mkdir(parents=True, exist_ok=True)
        executable.write_bytes(binary)
        notice_dir = args.bundle_dir / APK_NOTICE_DIR
        notice_dir.mkdir(parents=True, exist_ok=True)
        (notice_dir / 'LICENSE.txt').write_bytes(license_data)
        (notice_dir / 'SOURCE.txt').write_bytes(notice(binary_digest, file_hash(source_archive)))
    print(f'Built {VERSION} {binary_digest} with GPL source {source_archive}')


def exact_zip_member(apk, name, maximum):
    files = [entry for entry in apk.infolist() if entry.filename == name]
    if len(files) != 1 or files[0].file_size > maximum:
        raise ValueError(f'APK must contain exactly one valid {name}')
    return files[0]


def verify_apk(args):
    with ZipFile(args.apk) as apk:
        if args.command == 'verify-external-apk':
            if any(entry.filename.endswith('/libgostex_torrserver.so') for entry in apk.infolist()):
                raise ValueError('External-only APK contains a bundled TorrServer engine')
            print('Verified external-only APK')
            return
        if args.source_archive.name != CORRESPONDING_SOURCE:
            raise ValueError(f'Expected {CORRESPONDING_SOURCE} alongside the APK')
        if [entry.filename for entry in apk.infolist() if entry.filename.endswith('/libgostex_torrserver.so')] != [APK_BINARY]:
            raise ValueError('APK must contain only the expected arm64 engine')
        executable = exact_zip_member(apk, APK_BINARY, 100 * 1024 * 1024)
        if executable.compress_type != ZIP_DEFLATED:
            raise ValueError('APK must extract TorrServer into nativeLibraryDir')
        binary_digest = require_managed_elf(apk.read(executable))
        source_digest = file_hash(args.source_archive)
        license_data = apk.read(exact_zip_member(apk, f'{APK_NOTICE_DIR}/LICENSE.txt', 64 * 1024))
        copied_notice = apk.read(exact_zip_member(apk, f'{APK_NOTICE_DIR}/SOURCE.txt', 8 * 1024))
        if sha256(license_data).hexdigest() != LICENSE_SHA256 or copied_notice != notice(binary_digest, source_digest):
            raise ValueError('APK license and source notice must match the build artifacts')

    with tarfile.open(args.source_archive, 'r:gz') as archive:
        for name, expected in (('LICENSE', license_data), (f'gostex/{PATCH.name}', PATCH.read_bytes()),
                               (f'gostex/{BUILD_RECIPE.name}', BUILD_RECIPE.read_bytes()),
                               ('gostex/GOSTEX-LICENSE.txt', GOSTEX_LICENSE.read_bytes())):
            stream = archive.extractfile(f'{SOURCE_ROOT}/{name}')
            if stream is None or stream.read(len(expected) + 1) != expected:
                raise ValueError(f'Source archive contains an invalid {name}')
        if not archive.getmember(f'{SOURCE_ROOT}/server/vendor/modules.txt').isfile():
            raise ValueError('Corresponding source must include vendored Go modules')
    print(f'Verified APK {VERSION}, license, build recipe and corresponding source')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest='command', required=True)
    builder = modes.add_parser('build')
    builder.add_argument('--cache-dir', type=Path, required=True)
    builder.add_argument('--bundle-dir', type=Path, required=True)
    builder.add_argument('--release-dir', type=Path, required=True)
    builder.add_argument('--ndk', type=Path, required=True)
    builder.add_argument('--upstream-source', type=Path)
    builder.add_argument('--offline', action='store_true')
    verify = modes.add_parser('verify-apk')
    verify.add_argument('--apk', type=Path, required=True)
    verify.add_argument('--source-archive', type=Path, required=True)
    modes.add_parser('verify-external-apk').add_argument('--apk', type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == 'build':
            build(args)
        else:
            verify_apk(args)
    except (BadZipFile, KeyError, OSError, subprocess.CalledProcessError, tarfile.TarError, ValueError) as error:
        parser.exit(1, f'TorrServer packaging failed: {error}\n')


if __name__ == '__main__':
    main()
