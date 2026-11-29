"""Verify generation and execution of a standalone pinned Deck installer."""
from hashlib import sha256
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
from zipfile import ZipFile


RELEASE_TOOLS = Path(__file__).resolve().parents[1] / "tools/release"
with mock.patch.object(sys, "path", [str(RELEASE_TOOLS), *sys.path]):
    from prepare_deck_installer import prepare


class PrepareDeckInstallerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        keys = tempfile.TemporaryDirectory()
        cls.addClassCleanup(keys.cleanup)
        cls.private = Path(keys.name) / "private.pem"
        cls.public = Path(keys.name) / "public.der"
        subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048",
                        "-out", str(cls.private)], check=True, capture_output=True)
        subprocess.run(["openssl", "pkey", "-in", str(cls.private), "-pubout", "-outform", "DER",
                        "-out", str(cls.public)], check=True, capture_output=True)

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.source = self.root / "release"
        self.source.mkdir()
        self.output = self.root / "gostex-deck-install.py"
        self.repo = "owner/project"
        self.tag = "build-281"
        self.code = 100291
        self.version = "0.33.281"
        self.base = f"https://github.com/{self.repo}/releases/download/{self.tag}/"
        self.latest = f"https://github.com/{self.repo}/releases/latest/download/linux-x64.properties"
        self.zip_name = f"gostex-linux-x64-{self.version}.zip"
        self.payloads = {name: f"synthetic fixture for {name}".encode() for name in (
            "gostex-install.py", "bootstrap.py", "gostex.svg")}
        self.payloads[self.zip_name] = self.desktop_archive(self.code, self.version)
        for name, payload in self.payloads.items():
            (self.source / name).write_bytes(payload)
        binary = self.payloads[self.zip_name]
        self.feed = self.source / "linux-x64.properties"
        self.signature = self.source / "linux-x64.properties.sig"
        self.fields = {
            "schema.version": "1", "platform": "linux-x64", "versionCode": str(self.code),
            "versionName": self.version, "url": (self.base + self.zip_name).replace(":", "\\:"),
            "sha256": sha256(binary).hexdigest(), "size": str(len(binary)),
        }
        self.sign()

    @staticmethod
    def desktop_archive(code, version):
        application = io.BytesIO()
        with ZipFile(application, "w") as jar:
            jar.writestr("gostex-build.properties", f"code={code}\nname={version}\n")
        bundle = io.BytesIO()
        with ZipFile(bundle, "w") as archive:
            archive.writestr("GOSTEX/lib/app/desktop-1234abcd.jar", application.getvalue())
        return bundle.getvalue()

    def sign(self):
        self.feed.write_text("".join(f"{key}={value}\n" for key, value in self.fields.items()), encoding="utf-8")
        subprocess.run(["openssl", "dgst", "-sha256", "-sign", str(self.private), "-out", str(self.signature),
                        str(self.feed)], check=True, capture_output=True)

    def generate(self):
        prepare(self.source, self.output, self.repo, self.tag, self.code, self.version, public_key=self.public)

    def test_executes_only_the_four_pinned_assets_with_exact_version(self):
        self.generate()
        spec = importlib.util.spec_from_file_location("generated_deck_installer", self.output)
        generated = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(generated)
        self.assertEqual(self.base, generated.BASE)
        self.assertEqual(self.latest, generated.FEED)
        self.assertEqual({name: (sha256(data).hexdigest(), len(data)) for name, data in self.payloads.items()},
                         generated.ASSETS)

        def download(request, *, timeout):
            self.assertEqual(timeout, 30)
            self.assertTrue(request.full_url.startswith(self.base))
            return io.BytesIO(self.payloads[request.full_url.removeprefix(self.base)])

        def install(argv, *, check):
            self.assertTrue(check)
            stage = Path(argv[1]).parent
            self.assertEqual({path.name: path.read_bytes() for path in stage.iterdir()}, self.payloads)
            self.assertEqual([sys.executable, str(stage / "gostex-install.py"),
                              "--archive", str(stage / self.zip_name), "--version-code", str(self.code),
                              "--version-name", self.version, "--sha256", self.fields["sha256"]], argv)

        home = self.root / "home"
        with mock.patch.object(generated.Path, "home", return_value=home), \
             mock.patch.dict(os.environ, {"XDG_DATA_HOME": "", "XDG_CONFIG_HOME": ""}), \
             mock.patch.object(generated.platform, "system", return_value="Linux"), \
             mock.patch.object(generated.platform, "machine", return_value="x86_64"), \
             mock.patch.object(generated.os, "geteuid", return_value=1000), \
             mock.patch.object(generated.urllib.request, "urlopen", side_effect=download) as fetch, \
             mock.patch.object(generated.subprocess, "run", side_effect=install) as run:
            generated.install()
        self.assertEqual([self.base + name for name in self.payloads],
                         [args[0][0].full_url for args in fetch.call_args_list])
        run.assert_called_once()
        self.assertIn(f"updates.feedUrl={self.latest}\n", (home / ".config/gostex/desktop.properties").read_text())

    def test_rejects_tampered_feed_and_signature(self):
        self.feed.write_text(self.feed.read_text().replace("linux-x64", "linux-arm64"))
        with self.assertRaises(subprocess.CalledProcessError):
            self.generate()
        self.sign()
        self.signature.write_bytes(b"invalid signature")
        with self.assertRaises(subprocess.CalledProcessError):
            self.generate()
        self.assertFalse(self.output.exists())

    def test_requires_matching_version_and_same_tag_url(self):
        for field, value in {
                "platform": "android-arm64", "versionCode": "100004", "versionName": "0.33.4",
                "url": self.fields["url"].replace(self.tag, "build-8")}.items():
            with self.subTest(field=field), mock.patch.dict(self.fields, {field: value}):
                self.sign()
                with self.assertRaisesRegex(ValueError, "does not describe the requested release"):
                    self.generate()
                self.assertFalse(self.output.exists())

    def test_requires_signed_archive_bytes_and_all_install_assets(self):
        archive = self.source / self.zip_name
        data = archive.read_bytes()
        archive.write_bytes(data[::-1])
        with self.assertRaisesRegex(ValueError, "checksum"):
            self.generate()
        archive.write_bytes(data)
        (self.source / "bootstrap.py").unlink()
        with self.assertRaisesRegex(ValueError, "bootstrap.py"):
            self.generate()
        self.assertFalse(self.output.exists())

    def test_rejects_signed_archive_with_stale_embedded_version(self):
        data = self.desktop_archive(100004, "0.33.4")
        (self.source / self.zip_name).write_bytes(data)
        self.fields.update(sha256=sha256(data).hexdigest(), size=str(len(data)))
        self.sign()
        with self.assertRaisesRegex(ValueError, "app image version does not match"):
            self.generate()
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
