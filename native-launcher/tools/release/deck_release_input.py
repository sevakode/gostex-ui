#!/usr/bin/env python3
"""Validate an approved Linux release input and the final combined assets."""

import argparse
from hashlib import sha256
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import tempfile
from zipfile import BadZipFile, ZipFile

from carry_forward_linux import BOOTSTRAP, FEED, KEY, NATIVE, parse_properties, source_file
from prepare_deck_installer import DECK_FILES, MAX_ARCHIVE, prepare, verify_build_version


INSTALLER = 'gostex-deck-install.py'


def inspect_archive(archive: Path, version: tuple[int, str]) -> None:
    spec = importlib.util.spec_from_file_location('gostex_deck_bootstrap', BOOTSTRAP)
    bootstrap = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(bootstrap)
    try:
        bootstrap._check_zip_directory(archive)
    except bootstrap.InstallError as error:
        raise ValueError(str(error)) from error
    with ZipFile(archive) as bundle, bundle.open('GOSTEX/bin/GOSTEX') as launcher:
        header = launcher.read(20)
    if len(header) != 20 or header[:6] != b'\x7fELF\x02\x01' or header[18:20] != b'\x3e\x00':
        raise ValueError('Expected a native Linux ELF64 x86-64 launcher')
    verify_build_version(archive, *version)


def api(repo: str, asset_id: str, media: str) -> list[str]:
    return ['gh', 'api', '--hostname', 'github.com', '-H', f'Accept: {media}',
            f'repos/{repo}/releases/assets/{asset_id}']


def ingest(repo: str, asset_id: str, expected_digest: str, output: Path, version: tuple[int, str]) -> None:
    if not re.fullmatch(r'[1-9][0-9]{0,19}', asset_id):
        raise ValueError('Expected a numeric release asset ID')
    payload = subprocess.check_output(api(repo, asset_id, 'application/vnd.github+json'), timeout=30)
    asset = json.loads(payload)
    if not isinstance(asset, dict):
        raise ValueError('GitHub did not return release asset metadata')
    size = asset.get('size')
    filename = f'gostex-linux-x64-{version[1]}.zip'
    if (str(asset.get('id')) != asset_id or asset.get('state') != 'uploaded' or asset.get('name') != filename or
            asset.get('digest') != 'sha256:' + expected_digest or type(size) is not int or not 0 < size <= MAX_ARCHIVE):
        raise ValueError('GitHub asset metadata does not match the approved ZIP')
    output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='.deck-zip-', dir=output) as temporary:
        archive = Path(temporary) / filename
        observed = sha256()
        received = 0
        with subprocess.Popen(api(repo, asset_id, 'application/octet-stream'), stdout=subprocess.PIPE) as download:
            try:
                with archive.open('xb') as target:
                    for block in iter(lambda: download.stdout.read(1024 * 1024), b''):
                        received += len(block)
                        if received > size:
                            raise ValueError('Linux download exceeds its declared size')
                        observed.update(block)
                        target.write(block)
            except BaseException:
                download.kill()
                raise
            if download.wait() != 0:
                raise ValueError('GitHub asset download failed')
        if received != size or observed.hexdigest() != expected_digest:
            raise ValueError('Downloaded Linux ZIP differs from the approved asset')
        inspect_archive(archive, version)
        archive.rename(output / filename)
    print(f'Accepted Linux ZIP {expected_digest} ({size} bytes)', flush=True)


def verify(source: Path, previous: Path, repo: str, tag: str, digest: str, version: tuple[int, str]) -> None:
    prior = source_file(previous, FEED, 16 * 1024)
    prior_signature = source_file(previous, FEED + '.sig', 4096)
    subprocess.run(['openssl', 'dgst', '-sha256', '-keyform', 'DER', '-verify', str(KEY), '-signature',
                    str(prior_signature), str(prior)], check=True)
    old = parse_properties(prior.read_text(encoding='utf-8'))
    old_code = old['versionCode']
    if (old['schema.version'] != '1' or old['platform'] != 'linux-x64' or
            not re.fullmatch(r'[1-9][0-9]{0,9}', old_code) or int(old_code) >= version[0]):
        raise ValueError('Linux promotion requires an older verified version on the current channel')

    current = parse_properties(source_file(source, FEED, 16 * 1024).read_text(encoding='utf-8'))
    if current['sha256'] != digest:
        raise ValueError('Linux feed disagrees with the owner-pinned archive digest')
    for name in DECK_FILES:
        staged = source_file(source, name, 1024 ** 2)
        if staged.read_bytes() != (NATIVE / 'tools/deck' / name).read_bytes():
            raise ValueError(f'Installer helper differs from reviewed source: {name}')
    with tempfile.TemporaryDirectory(prefix='gostex-deck-pins-') as temporary:
        generated = Path(temporary) / INSTALLER
        prepare(source, generated, repo, tag, *version)
        if source_file(source, INSTALLER, 1024 ** 2).read_bytes() != generated.read_bytes():
            raise ValueError('Published first-install script does not pin the exact Linux assets')
    inspect_archive(source / f'gostex-linux-x64-{version[1]}.zip', version)
    print(f'Verified signed Linux promotion {old_code} → {version[0]}', flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', required=True)
    parser.add_argument('--sha256', required=True)
    parser.add_argument('--version-code', required=True, type=int)
    parser.add_argument('--version-name', required=True)
    commands = parser.add_subparsers(dest='command', required=True)
    stage = commands.add_parser('ingest')
    stage.add_argument('--asset-id', required=True)
    stage.add_argument('--output', required=True, type=Path)
    checked = commands.add_parser('verify')
    checked.add_argument('--source', required=True, type=Path)
    checked.add_argument('--previous', required=True, type=Path)
    checked.add_argument('--tag', required=True)
    args = parser.parse_args()
    if not 1 <= args.version_code <= 2_100_000_000 or not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', args.version_name):
        parser.error('Expected a positive version code and a three-part numeric name')
    if (not re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', args.repo) or
            any(part in {'.', '..'} for part in args.repo.split('/')) or not re.fullmatch(r'[a-f0-9]{64}', args.sha256)):
        parser.error('Expected the same GitHub repository and a lowercase 64-character SHA-256')
    version = args.version_code, args.version_name
    try:
        if args.command == 'ingest':
            ingest(args.repo, args.asset_id, args.sha256, args.output, version)
        else:
            verify(args.source, args.previous, args.repo, args.tag, args.sha256, version)
    except (BadZipFile, KeyError, OSError, ValueError, subprocess.SubprocessError) as error:
        parser.exit(1, f'Cannot accept Linux release input: {error}\n')


if __name__ == '__main__':
    main()
