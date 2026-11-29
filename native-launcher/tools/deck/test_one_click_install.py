#!/usr/bin/env python3
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

spec = importlib.util.spec_from_file_location("one_click", Path(__file__).with_name("one-click-install.py"))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


class OneClickTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_download_checks_hash_and_limit(self):
        payload = b"known release payload"
        digest = hashlib.sha256(payload).hexdigest()
        with mock.patch.dict(installer.ASSETS, {"test": (digest, len(payload))}, clear=True), \
             mock.patch.object(installer.urllib.request, "urlopen", return_value=io.BytesIO(payload)):
            installer.download("test", self.root / "good")
        self.assertEqual(payload, (self.root / "good").read_bytes())
        for expected, limit in (("0" * 64, 100), (digest, 1)):
            with self.subTest(expected=expected, limit=limit), \
                 mock.patch.dict(installer.ASSETS, {"test": (expected, limit)}, clear=True), \
                 mock.patch.object(installer.urllib.request, "urlopen", return_value=io.BytesIO(payload)):
                with self.assertRaises(ValueError):
                    installer.download("test", self.root / f"bad-{limit}")

    def test_feed_only_created_if_absent(self):
        path = self.root / "settings/desktop.properties"
        self.assertTrue(installer.seed_feed(path))
        self.assertIn(installer.FEED, path.read_text())
        for existing in (b"updates.feedUrl=\n", b"unknown future settings", b"custom"):
            path.write_bytes(existing)
            self.assertFalse(installer.seed_feed(path))
            self.assertEqual(existing, path.read_bytes())
        path.unlink()
        path.symlink_to(self.root / "missing")
        self.assertFalse(installer.seed_feed(path))
        self.assertTrue(path.is_symlink())

    def test_existing_installation_is_not_replaced(self):
        home = self.root / "home"
        target = home / ".local/bin/gostex-launch"
        target.parent.mkdir(parents=True)
        target.write_text("existing")
        with mock.patch.dict(os.environ, {"HOME": str(home), "XDG_DATA_HOME": "", "XDG_CONFIG_HOME": ""}), \
             mock.patch.object(installer.platform, "system", return_value="Linux"), \
             mock.patch.object(installer.platform, "machine", return_value="x86_64"), \
             mock.patch.object(installer.os, "geteuid", return_value=1000), \
             mock.patch.object(installer, "download") as download:
            with self.assertRaisesRegex(RuntimeError, "Existing GOSTEX"):
                installer.install()
            download.assert_not_called()
        self.assertEqual("existing", target.read_text())

    def test_no_install_if_any_download_fails(self):
        home = self.root / "fresh"
        with mock.patch.dict(os.environ, {"HOME": str(home), "XDG_DATA_HOME": "", "XDG_CONFIG_HOME": ""}), \
             mock.patch.object(installer.platform, "system", return_value="Linux"), \
             mock.patch.object(installer.platform, "machine", return_value="x86_64"), \
             mock.patch.object(installer.os, "geteuid", return_value=1000), \
             mock.patch.object(installer, "download", side_effect=ValueError("checksum")), \
             mock.patch.object(installer.subprocess, "run") as run:
            with self.assertRaises(ValueError):
                installer.install()
            run.assert_not_called()
        self.assertFalse((home / ".config/gostex/desktop.properties").exists())


if __name__ == "__main__":
    unittest.main()
