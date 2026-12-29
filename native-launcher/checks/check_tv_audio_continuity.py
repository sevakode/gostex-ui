"""Check a closed PCM16 WAV of the 440 + 10*t Hz TV test sweep.

Choose the active interval explicitly. Time here is WAV sample time. A virtual
audio sink may emit 10–13% fewer seconds than wall time. Neither A/V sync nor
missing wall-clock time can be inferred from this recording alone.
"""
import argparse
from array import array
import json
import math
from statistics import mean, median
import sys
import wave


def channel(samples, rate, offset):
    # Near-zero samples include small integer quantization noise. Count them
    # individually so an unaligned 100 ms dropout cannot fall between windows.
    quiet = longest = quiet_end = 0
    for i, x in enumerate(samples):
        quiet = quiet + 1 if abs(x) <= 2 else 0
        if quiet > longest:
            longest, quiet_end = quiet, i + 1

    issues = []
    if longest * 10 >= rate:
        issues.append("quiet_at_least_100ms")
    window = rate // 4
    estimates, rms, bad = [], [], []
    last_cycle = untracked = 0
    for i in range(0, len(samples) - (rate + 9) // 10 + 1, window):
        # Merge a tail under 100 ms into its neighbour. Ignoring that tail
        # would report a fictitious gap in tracked cycles at the end.
        stop = i + window
        if (len(samples) - stop) * 10 < rate:
            stop = len(samples)
        block = samples[i:stop]
        rms.append(math.sqrt(sum(x * x for x in block) / len(block)))
        rising = [j - a / (b - a) for j, (a, b) in enumerate(zip(block, block[1:])) if a <= 0 < b]
        periods = [b - a for a, b in zip(rising, rising[1:])]
        typical = median(periods) if periods else 0
        # The sweep moves 2.5 Hz/quarter second. Average the main cluster
        # of periods to tolerate PCM rounding and isolated phase glitches.
        stable = []
        for j, period in enumerate(periods):
            if abs(period - typical) <= .04 * typical:
                stable.append(period)
                # A gap in tracked cycles can expose noise replacing the tone
                # without generating digital silence. Precision is ~one cycle.
                untracked = max(untracked, i + rising[j] - last_cycle)
                last_cycle = i + rising[j + 1]
        hz = rate / mean(stable) if stable else 0
        # 440..2640 Hz for 220 s. Require a signal above the PCM floor
        # with at least three quarters of each block in the main cluster.
        if rms[-1] < 8 or not 435 <= hz <= 2650 or sum(stable) < .75 * len(block):
            bad.append(round(offset + i / rate, 4))
        else:
            estimates.append(((i + len(block) / 2) / rate, hz))
    untracked = max(untracked, len(samples) - last_cycle)
    if untracked * 10 >= rate:
        issues.append("untracked_at_least_100ms")
    if bad:
        issues.append("weak_or_unstable_sweep")
    result = dict(issues=issues, longest_quiet_ms=round(1000 * longest / rate, 4),
                  quiet_start_s=round(offset + (quiet_end - longest) / rate, 5) if longest else None,
                  longest_untracked_ms=round(1000 * untracked / rate, 4),
                  invalid_windows_s=bad, windows=len(rms), min_window_rms=round(min(rms), 3))
    if bad:
        return result

    # 10 Hz/source second, allowing up to 20% shortening on the virtual
    # clock (12.5 Hz/WAV second). Local bounds allow additional jitter.
    first, last = estimates[0], estimates[-1]
    slope = (last[1] - first[1]) / (last[0] - first[0])
    result.update(first_hz=round(first[1], 3), last_hz=round(last[1], 3),
                  sweep_hz_per_wav_s=round(slope, 3),
                  estimated_source_advance_s=round((last[1] - first[1]) / 10, 3),
                  wav_center_span_s=round(last[0] - first[0], 5))
    if not 9 <= slope <= 12.5:
        issues.append("unexpected_sweep_rate")
    # A one-second edit adds or removes 10 Hz. Check local increments as
    # well as the net rate so a skip and a later repeat cannot cancel out.
    for stride, low, high in [(1, -1, 7), (4, 6, 16)]:
        jumps = [(t, hz - prev) for (_, prev), (t, hz) in zip(estimates, estimates[stride:])]
        result[f"step_{stride}_windows_hz"] = [round(fn(d for _, d in jumps), 3) for fn in (min, max)]
        suspect = [round(offset + t, 4) for t, d in jumps if not low <= d <= high]
        if suspect:
            issues.append("frequency_jump" if stride == 1 else "stalled_or_skipped_time")
            result[f"suspect_{stride}_windows_s"] = suspect
    return result


def analyze(path, start=0.0, end=None):
    with wave.open(str(path), "rb") as wav:
        rate, count = wav.getframerate(), wav.getnchannels()
        if wav.getsampwidth() != 2 or count not in (1, 2) or not 16000 <= rate <= 96000:
            raise ValueError("Expected 16-bit PCM, mono or stereo, 16–96 kHz")
        first = round(start * rate)
        stop = wav.getnframes() if end is None else round(end * rate)
        if first < 0 or stop > wav.getnframes() or stop - first < 2 * rate:
            raise ValueError("Choose at least two seconds inside the WAV")
        wav.setpos(first)
        pcm = array("h", wav.readframes(stop - first))
        if sys.byteorder != "little":
            pcm.byteswap()
        if len(pcm) != count * (stop - first):
            raise ValueError("Truncated WAV")
    channels = [channel(pcm[i::count], rate, first / rate) for i in range(count)]
    return dict(status="FAIL" if any(c["issues"] for c in channels) else "PASS",
                rate_hz=rate, start_s=first / rate, end_s=stop / rate, channels=channels,
                scope="PCM sample clock, near-silence >=100 ms and sweep progress. No wall-clock or A/V sync claim.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav")
    parser.add_argument("--start", type=float, default=0, help="start in WAV seconds")
    parser.add_argument("--end", type=float, help="exclusive end in WAV seconds")
    args = parser.parse_args()
    try:
        result = analyze(args.wav, args.start, args.end)
    except (OSError, EOFError, wave.Error, ValueError, OverflowError) as error:
        parser.error(str(error) or "Unexpected end of WAV")
    print(json.dumps(result, indent=2))
    return int(result["status"] != "PASS")


if __name__ == "__main__":
    sys.exit(main())
