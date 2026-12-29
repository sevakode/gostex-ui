"""Offline release checks for the exact description and its embedded source."""
import json
from pathlib import Path
import tempfile
import unittest

from check_game_metadata import ASSETS, check_description, validate_metadata


class DescriptionSourceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.assets = Path(directory.name)
        for name in ('catalog.json', 'descriptions.json', 'media-sources.json', 'metadata-aliases.json'):
            (self.assets / name).write_bytes((ASSETS / name).read_bytes())

    def test_only_reviewed_text_and_revision_pairs(self):
        validate_metadata(self.assets)
        path = self.assets / 'descriptions.json'
        data = json.loads(path.read_bytes())
        row = next(group['ru'] for group in data.values() if 'revisionUrl' in group['ru'])
        original = row.copy()
        for field, value in [('text', 'Changed summary'), ('revisionUrl', original['revisionUrl'].replace('oldid=', 'oldid=9')),
                             ('revisionUrl', None)]:
            with self.subTest(field=field, value=value):
                if value is None:
                    del row[field]
                else:
                    row[field] = value
                path.write_text(json.dumps(data), encoding='utf-8')
                with self.assertRaisesRegex(ValueError, 'reviewed description'):
                    validate_metadata(self.assets)
                row.update(original)

    def test_revision_url(self):
        data = json.loads((self.assets / 'descriptions.json').read_bytes())
        row = next(group['en'] for group in data.values() if 'revisionUrl' in group['en'])
        for url in ('https://example.org/w/index.php?oldid=1', 'https://en.wikipedia.org/w/index.php?oldid=0',
                    row['revisionUrl'].split('#')[0] + '#Other', row['revisionUrl'].replace('oldid=', 'extra=1&oldid=')):
            with self.subTest(url=url), self.assertRaises(ValueError):
                check_description('en', dict(row, revisionUrl=url))

    def test_fallback_source(self):
        path = self.assets / 'catalog.json'
        games = json.loads(path.read_bytes())
        row = next(game for game in games if 'descriptionSource' in game)
        for url in ('http://www.nintendo.com/game', 'https://www.nintendo.com.example.org/game',
                    'https://www.nintendo.com/game?other=1', 'file:///game'):
            with self.subTest(url=url), self.assertRaises(ValueError):
                row['descriptionSource'] = url
                path.write_text(json.dumps(games), encoding='utf-8')
                validate_metadata(self.assets)


if __name__ == '__main__':
    unittest.main()
