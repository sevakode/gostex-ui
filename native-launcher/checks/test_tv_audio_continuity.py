"""Synthetic fixtures for the TV recording checker. No emulator required."""
from array import array
import math
from pathlib import Path
import random
import sys
from tempfile import TemporaryDirectory
import unittest
import wave

from check_tv_audio_continuity import analyze


RATE = 16000


def sweep(seconds=6, slope=10):
    return array("h", (round(81 * math.sin(math.tau * (440 * t + slope * t * t / 2)))
                       for t in (i / RATE for i in range(seconds * RATE))))


class TestSweep(unittest.TestCase):
    def run_check(self, left, right=None, **options):
        data = left
        if right is not None:
            data = array("h", [0]) * (len(left) * 2)
            data[::2], data[1::2] = left, right
        if sys.byteorder != "little":
            data = data[:]
            data.byteswap()
        with TemporaryDirectory() as folder:
            path = Path(folder) / "sample.wav"
            with wave.open(str(path), "wb") as wav:
                wav.setparams((1 if right is None else 2, 2, RATE, 0, "NONE", ""))
                wav.writeframes(data.tobytes())
            return analyze(path, **options)

    def test_sweep_and_short_virtual_clock(self):
        for slope in (10, 10 / .87):
            result = self.run_check(sweep(slope=slope))
            self.assertEqual(result["status"], "PASS", result)
            self.assertAlmostEqual(result["channels"][0]["sweep_hz_per_wav_s"], slope, delta=.15)

    def test_silence_noise_and_constant_pitch(self):
        rng = random.Random(17)
        for samples in (array("h", [0]) * (RATE * 6),
                        array("h", (rng.randint(-99, 99) for _ in range(RATE * 6))),
                        sweep(slope=0)):
            self.assertEqual(self.run_check(samples)["status"], "FAIL")

    def test_unaligned_100ms_in_right_channel(self):
        good = sweep()
        bad = good[:]
        start = 2 * RATE - 711
        bad[start:start + RATE // 10] = array("h", [0]) * (RATE // 10)
        result = self.run_check(good, bad)
        self.assertEqual(result["status"], "FAIL")
        self.assertFalse(result["channels"][0]["issues"])
        self.assertIn("quiet_at_least_100ms", result["channels"][1]["issues"])

    def test_noise_replaces_100ms_across_windows(self):
        rng = random.Random(51)
        samples = sweep()
        start = 2 * RATE - RATE // 20
        samples[start:start + RATE // 10] = array("h", (rng.randint(-99, 99) for _ in range(RATE // 10)))
        result = self.run_check(samples)
        self.assertEqual(result["status"], "FAIL")

    def test_short_dip_measured(self):
        samples = sweep()
        samples[RATE:RATE + RATE // 25] = array("h", [0]) * (RATE // 25)
        result = self.run_check(samples)
        self.assertEqual(result["status"], "PASS", result)
        self.assertAlmostEqual(result["channels"][0]["longest_quiet_ms"], 40, delta=.2)

    def test_deleted_second_replay_and_freeze(self):
        s = sweep(12)
        freeze = array("h", (round(81 * math.sin(math.tau * 480 * i / RATE)) for i in range(2 * RATE)))
        for replacement in (s[5 * RATE:6 * RATE], s[3 * RATE:5 * RATE], freeze):
            result = self.run_check(s[:4 * RATE] + replacement + s[6 * RATE:])
            self.assertIn("stalled_or_skipped_time", result["channels"][0]["issues"])

    def test_explicit_interval(self):
        samples = array("h", [0]) * RATE + sweep()
        self.assertEqual(self.run_check(samples)["status"], "FAIL")
        for stop in (7, 5.0999):
            self.assertEqual(self.run_check(samples, start=1, end=stop)["status"], "PASS")
        for start, end in ((-1, 6), (2, 2.5), (2, 9)):
            with self.assertRaises(ValueError):
                self.run_check(samples, start=start, end=end)


if __name__ == "__main__":
    unittest.main()
