import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'tools/release/android_version.py'
spec = importlib.util.spec_from_file_location('android_version', SCRIPT)
android_version = importlib.util.module_from_spec(spec)
spec.loader.exec_module(android_version)


class AndroidVersionTest(unittest.TestCase):
    def test_release_and_preview_order(self):
        version = android_version.version_for
        self.assertEqual(version(282), (100292, '0.33.282'))
        self.assertEqual(version(282, 24), (100316, '0.33.282-rc.24'))
        self.assertEqual(version(283), (100392, '0.33.283'))
        # The installed rc.23 predates the new numbering scheme.
        self.assertGreater(version(282, 24)[0], 100302)
        self.assertGreater(version(283)[0], 100302)
        self.assertEqual(version(282, 99)[0] + 1, version(283)[0])
        self.assertEqual(version(283, 1)[0] + 99, version(284)[0])

    def test_bounds(self):
        self.assertEqual(android_version.version_for(20_999_279, 8)[0], 2_100_000_000)
        for run, rc in [(281, 99), (282, -1), (282, 100), (20_999_279, 9), (20_999_280, 0)]:
            with self.subTest(run=run, rc=rc), self.assertRaises(ValueError):
                android_version.version_for(run, rc)

    def test_badging(self):
        text = ("package: name='tv.orbit.shield' versionCode='100392' versionName='0.33.283' "
                "platformBuildVersionCode='36'\nsdkVersion:'28'\n")
        check = android_version.check_badging
        self.assertIsNone(check(text, 100392, '0.33.283'))
        for bad in ('', 'sdkVersion:\'28\'\n', text + text, text.replace('shield', 'shield.debug'),
                    text.replace('versionCode=', "versionCode='1' versionCode="),
                    text.replace('100392', '100391'), text.replace('100392', 'invalid'),
                    text.replace('0.33.283', '0.33.283-rc.1'), text.split('versionName')[0]):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                check(bad, 100392, '0.33.283')

    def test_cli_properties(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / 'version.properties'
            subprocess.run([sys.executable, '-B', str(SCRIPT), '--run', '282', '--rc', '24',
                            '--output', str(output)], check=True)
            self.assertEqual(output.read_bytes(), b'code=100316\nname=0.33.282-rc.24\n')

    def test_mismatched_apk_stops_before_copy_or_signature(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            apk, key, tool = work / 'test.apk', work / 'unused.key', work / 'aapt2'
            apk.touch()
            key.touch()
            tool.write_text(
                "#!/bin/sh\n"
                "echo \"package: name='tv.orbit.shield' versionCode='100302' versionName='0.33.282-rc.23'\"\n",
                encoding='ascii')
            tool.chmod(0o700)
            command = [sys.executable, '-B', str(SCRIPT.with_name('publish_feed.py')),
                       '--platform', 'android-arm64', '--android-run', '283', '--aapt2', str(tool),
                       '--artifact', str(apk), '--private-key', str(key), '--output', str(work / 'out'),
                       '--base-url', 'https://example.invalid/build-283']
            for flags, message in [([], 'APK versionCode'), (['--version-code', '100302'], 'manual version')]:
                result = subprocess.run(command + flags, text=True, capture_output=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertFalse((work / 'out').exists())


if __name__ == '__main__':
    unittest.main()
