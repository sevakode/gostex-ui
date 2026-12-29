"""Match the Android package to the reviewed static files from the same checkout."""
from __future__ import annotations

from hashlib import sha256
from pathlib import Path
import re
from zipfile import ZipFile

from check_game_metadata import load, require, validate_metadata

CATALOG_FIELDS = frozenset({
    'id', 'title', 'platform', 'emulator', 'component', 'files', 'tree', 'cover', 'scene',
    'genre', 'year', 'developer', 'players', 'demo', 'description', 'descriptionSource',
})
STATIC_FILES = {
    'catalog.json', 'descriptions.json', 'DESCRIPTION-LICENSE.txt', 'cover-extensions.json',
    'media-sources.json', 'metadata-aliases.json', 'art/catalog.json', 'libretro-covers/manifest.json',
}
PROFILES = {'assets/dexopt/baseline.prof', 'assets/dexopt/baseline.profm'}
ENGINE = 'lib/arm64-v8a/libgostex_torrserver.so'
ENGINE_FILES = {'assets/third-party/torrserver/' + name for name in ('LICENSE.txt', 'SOURCE.txt')}


def check_public_catalog(rows: list) -> bool:
    """Public metadata has no library locations, cover links or per-user fields."""
    return all(
        isinstance(row, dict) and row.keys() <= CATALOG_FIELDS
        and row.get('files', []) == [] and type(row.get('demo', False)) is bool
        and all(row.get(key, '') == '' for key in ('tree', 'cover', 'scene'))
        and all(isinstance(v, str) for k, v in row.items() if k not in ('files', 'demo'))
        for row in rows
    )


def source_inventory(root: Path) -> dict[str, Path]:
    launcher = root / 'native-launcher'
    assets = launcher / 'app/src/main/assets'
    release = launcher / 'release'
    expected = {'assets/' + name: assets / name for name in STATIC_FILES}

    def add(name, digest, size=None):
        path = assets / name.removeprefix('assets/')
        require(name not in expected and not path.is_symlink() and not path.parent.is_symlink(),
                'Invalid or duplicate release entry.')
        if size is not None:
            require(type(size) is int and path.stat().st_size == size, 'Index size mismatch.')
        require(sha256(path.read_bytes()).hexdigest() == digest, 'Recorded asset digest mismatch.')
        expected[name] = path

    notices = load(release, 'dependency-notices.json', dict)
    require(notices['version'] == 1 and isinstance(notices['files'], list) and notices['files'])
    for row in notices['files']:
        require(re.fullmatch(r'assets/licenses/[A-Za-z0-9_.-]+\.txt', row['path'])
                and isinstance(row['source'], str) and row['source'].strip(), 'Invalid dependency record.')
        add(row['path'], row['sha256'])
    require(expected['assets/licenses/gostex-MIT.txt'].read_bytes() == (root / 'LICENSE').read_bytes(),
            'Bundled project license differs from LICENSE.')

    indexes = load(assets, 'libretro-covers/manifest.json', dict)
    require(indexes['version'] == 1 and indexes['platforms'])
    for row in indexes['platforms'].values():
        require(re.fullmatch(r'[a-f0-9]{16}\.idx', row['file']) and type(row['bytes']) is int,
                'Invalid cover index record.')
        add('assets/libretro-covers/' + row['file'], row['sha256'], row['bytes'])

    catalog = load(assets, 'art/catalog.json', dict)
    images = ['assets/' + row['asset'] for row in catalog['artworks'] if 'asset' in row]
    reviews = load(release, 'artwork-rights.json', dict)['approved']
    require(sorted(images) == sorted(row['path'] for row in reviews), 'Artwork inventory mismatch.')
    for row in reviews:
        require(re.fullmatch(r'assets/art/[A-Za-z0-9_-]+\.(?:png|jpg|jpeg|webp|gif|avif)', row['path']),
                'Invalid artwork path.')
        add(row['path'], row['sha256'])

    require(load(assets, 'cover-extensions.json', dict) == {'version': 1, 'extensions': {}},
            'Unexpected cover extensions.')
    validate_metadata(assets)
    return expected


def check_release_assets(package: ZipFile, root: Path) -> list[str]:
    try:
        expected = source_inventory(root)
    except (AttributeError, KeyError, OSError, TypeError, ValueError, RecursionError):
        return ['Check source metadata, artwork, cover indexes and notice manifests for this revision.']

    entries = [m for m in package.infolist() if m.filename.startswith('assets/') and not m.is_dir()]
    names = {m.filename for m in entries}
    if len(names) != len(entries):
        return ['Duplicate file in APK assets.']
    # AGP creates baseline profiles. package_torrserver.py verifies the engine
    # and both generated notices against the matching source archive in CI.
    generated = PROFILES & names
    if ENGINE in package.namelist():
        generated |= ENGINE_FILES
    required = expected.keys() | generated
    extra = names - required
    missing = required - names
    if missing or extra:
        return [f'APK assets differ from inventory ({len(missing)} missing, {len(extra)} unexpected).']
    for name, path in expected.items():
        entry = package.getinfo(name)
        if (path.is_symlink() or path.stat().st_size != entry.file_size
                or package.read(entry) != path.read_bytes()):
            return ['Packaged asset differs from the release checkout.']
    return []
