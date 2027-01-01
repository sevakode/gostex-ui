import json
import hashlib
from pathlib import Path
import tempfile
import unittest
import warnings
import zipfile

from check_game_metadata import validate_metadata
from check_public_release import ROOT, check
from check_release_assets import ENGINE, ENGINE_FILES, VOICE_JNI, VOICE_MODEL, check_release_assets, source_inventory


class PublicReleaseCheckTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.license = self.dir / 'LICENSE'
        self.license.write_text('Synthetic license terms for test only.\n')
        self.apk = self.dir / 'test.apk'

    def tearDown(self):
        self.tmp.cleanup()

    def package(self, catalog, extras=()):
        with zipfile.ZipFile(self.apk, 'w') as apk:
            if catalog is not None:
                apk.writestr('assets/catalog.json', catalog)
            for name, contents in extras:
                apk.writestr(name, contents)

    def check(self):
        return check(self.apk, [self.license])

    def test_empty_and_metadata_only_catalogs_pass(self):
        for catalog in ([], [{'id': 'metadata', 'tree': '', 'files': []}]):
            self.package(json.dumps(catalog))
            self.assertEqual([], self.check())

    def test_personal_tree_and_files_block_without_exposing_values(self):
        for row in ({'tree': 'private-synthetic-path', 'files': []},
                    {'tree': '', 'files': ['private-synthetic-file']}):
            self.package(json.dumps([row]))
            issues = self.check()
            self.assertTrue(issues)
            self.assertNotIn('private-synthetic', str(issues))

    def test_catalog_rejects_locations_extra_fields_and_duplicate_keys(self):
        for raw in ('[{"scene":"content://private-synthetic"}]', '[{"cover":"file:///private-synthetic"}]',
                    '[{"tree":"private-synthetic","tree":""}]', '[{"private-synthetic":"value"}]',
                    '[{"files":null}]', '[{"cover":false}]', '[{"title":{"extra":true}}]'):
            self.package(raw)
            issues = self.check()
            self.assertTrue(issues)
            self.assertNotIn('private-synthetic', str(issues))

    def test_missing_license_and_prohibited_assets_block(self):
        self.package('[]', [('assets/games/game.sfc', b'synthetic')])
        self.license.unlink()
        issues = self.check()
        self.assertEqual(2, len(issues))

    def test_missing_malformed_and_duplicate_catalog_block(self):
        for catalog in (None, '{bad', '{}', '[{"files":"bad"}]'):
            self.package(catalog)
            self.assertTrue(self.check())
        with warnings.catch_warnings():
            warnings.simplefilter('ignore', UserWarning)
            self.package('[]', [('assets/catalog.json', '[]')])
        self.assertTrue(self.check())

    def test_invalid_archive_and_oversized_catalog_block(self):
        self.apk.write_bytes(b'invalid')
        self.assertTrue(self.check())
        self.package(' ' * (1024 * 1024 + 1))
        self.assertTrue(self.check())

    def test_artwork_requires_specific_review_for_exact_bytes(self):
        image = b'synthetic image, not a real artwork'
        name = 'assets/art/synthetic.png'
        self.package('[]', [(name, image)])
        manifest = self.dir / 'artwork-rights.json'
        self.assertTrue(check(self.apk, [self.license], manifest))
        record = {'path': name, 'sha256': hashlib.sha256(image).hexdigest(),
                  'inclusionBasis': 'Synthetic owned test image', 'evidence': 'Test-only provenance record'}
        manifest.write_text(json.dumps({'version': 1, 'approved': [record]}))
        self.assertEqual([], check(self.apk, [self.license], manifest))
        self.package('[]', [(name, image + b' modified')])
        self.assertTrue(check(self.apk, [self.license], manifest))
        record['evidence'] = ''
        manifest.write_text(json.dumps({'version': 1, 'approved': [record]}))
        self.assertTrue(check(self.apk, [self.license], manifest))

    def test_game_images_block_even_with_artwork_approval(self):
        image = b'synthetic image'
        name = 'assets/media/synthetic.png'
        manifest = self.dir / 'artwork-rights.json'
        record = {'path': name, 'sha256': hashlib.sha256(image).hexdigest(),
                  'inclusionBasis': 'Synthetic owned test image', 'evidence': 'Test-only provenance record'}
        manifest.write_text(json.dumps({'version': 1, 'approved': [record]}))
        self.package('[]', [(name, image)])
        self.assertTrue(any('bundled game image' in issue for issue in check(self.apk, [self.license], manifest)))
        self.package(json.dumps([{'tree': '', 'files': [], 'cover': 'media/synthetic.png'}]))
        self.assertTrue(any('references bundled game images' in issue for issue in self.check()))

    def test_duplicate_artwork_and_duplicate_approval_block(self):
        image = b'test artwork'
        name = 'assets/art/synthetic.png'
        manifest = self.dir / 'artwork-rights.json'
        record = {'path': name, 'sha256': hashlib.sha256(image).hexdigest(),
                  'inclusionBasis': 'Synthetic owned test image', 'evidence': 'Test-only provenance record'}
        manifest.write_text(json.dumps({'version': 1, 'approved': [record, record]}))
        self.package('[]', [(name, image)])
        self.assertTrue(check(self.apk, [self.license], manifest))
        manifest.write_text(json.dumps({'version': 1, 'approved': [record]}))
        with warnings.catch_warnings():
            warnings.simplefilter('ignore', UserWarning)
            self.package('[]', [(name, image), (name, image)])
        self.assertTrue(check(self.apk, [self.license], manifest))


class ReleaseInventoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.files = source_inventory(ROOT)

    def package_issues(self, *, omit=None, change=None, extras=()):
        with tempfile.TemporaryFile() as stream:
            with warnings.catch_warnings(), zipfile.ZipFile(stream, 'w') as apk:
                warnings.simplefilter('ignore', UserWarning)
                for name, path in self.files.items():
                    if name == change:
                        apk.writestr(name, b'?' * path.stat().st_size)
                    elif name != omit:
                        apk.write(path, name)
                for name in extras:
                    apk.writestr(name, b'synthetic')
            with zipfile.ZipFile(stream) as apk:
                return check_release_assets(apk, ROOT)

    def test_current_static_files_and_generated_files(self):
        self.assertEqual([], self.package_issues())
        self.assertEqual([], self.package_issues(extras=[ENGINE, *ENGINE_FILES, 'assets/dexopt/baseline.prof']))
        self.assertTrue(self.package_issues(extras=[ENGINE]))
        self.assertTrue(self.package_issues(extras=ENGINE_FILES))

    def test_voice_requires_exact_model_and_library(self):
        for extras in ([VOICE_JNI], [VOICE_MODEL], [VOICE_JNI, VOICE_MODEL], ['assets/voice/other.bin']):
            self.assertTrue(self.package_issues(extras=extras))
        self.assertTrue(self.package_issues(omit='assets/third-party/whisper/MODEL-LICENSE.txt'))

    def test_missing_and_duplicate_notices(self):
        name = next(name for name in self.files if name.endswith('-NOTICE.txt'))
        self.assertTrue(self.package_issues(omit=name))
        self.assertTrue(self.package_issues(extras=[name]))

    def test_same_size_changes_are_detected(self):
        for name in ('assets/DESCRIPTION-LICENSE.txt', 'assets/descriptions.json',
                     next(name for name in self.files if name.endswith('.idx'))):
            self.assertTrue(self.package_issues(change=name))

    def test_unexpected_names_are_never_logged(self):
        issues = self.package_issues(extras=['assets/private-synthetic.json'])
        self.assertTrue(issues)
        self.assertNotIn('private-synthetic', str(issues))

    def test_unbundled_references_and_description_credits(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            for name in ('catalog.json', 'descriptions.json', 'media-sources.json', 'metadata-aliases.json'):
                (folder / name).write_bytes(self.files['assets/' + name].read_bytes())
            counts = validate_metadata(folder)['after']
            self.assertGreater(counts['historicalMediaRecords'], 0)
            self.assertEqual(0, counts['mediaFilesVerified'])
            path = folder / 'descriptions.json'
            for provider, key in (('Wikipedia', 'licenseUrl'), ('Wikipedia', 'adaptation'), ('GameFAQs', 'url')):
                data = json.loads(self.files['assets/descriptions.json'].read_bytes())
                row = next(item for locales in data.values() for item in locales.values()
                           if item.get('sourceName') == provider and item['modified'])
                row[key] = ''
                path.write_text(json.dumps(data), encoding='utf-8')
                with self.assertRaises(ValueError):
                    validate_metadata(folder)


if __name__ == '__main__':
    unittest.main()
