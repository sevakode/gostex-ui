#!/usr/bin/env python3
"""Number Android builds independently of the Linux channel."""

import argparse
from pathlib import Path
import re

# The last public APK before reserving room for local builds.
BASE_RUN = 282
BASE_CODE = 100292
STRIDE = 100
MAX_CODE = 2_100_000_000


def version_for(run: int, rc: int = 0) -> tuple[int, str]:
    if type(run) is not int or run < BASE_RUN or type(rc) is not int or not 0 <= rc < STRIDE:
        raise ValueError(f'Expected run >= {BASE_RUN} and a candidate number from 0 to {STRIDE - 1}')
    code = BASE_CODE + STRIDE * (run - BASE_RUN) + rc
    if code > MAX_CODE:
        raise ValueError('Android version code is out of range')
    return code, f'0.33.{run}' + (f'-rc.{rc}' if rc else '')


def check_badging(text: str, code: int, name: str) -> None:
    """Check the package compiled into the APK before signing the update feed."""
    entries = [line for line in text.splitlines() if line.startswith('package:')]
    if len(entries) != 1:
        raise ValueError('Expected one Android package in aapt2 output')
    for key, value in [('name', 'tv.orbit.shield'), ('versionCode', str(code)), ('versionName', name)]:
        if re.findall(rf"(?:^|\s){key}='([^']*)'(?=\s|$)", entries[0]) != [value]:
            raise ValueError(f'APK {key} does not match the expected Android release')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=int, required=True, help='Workflow run or base run for a local RC')
    parser.add_argument('--rc', type=int, default=0, help='Local preview number, 1 through 99')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        code, name = version_for(args.run, args.rc)
    except ValueError as error:
        parser.error(str(error))
    args.output.write_text(f'code={code}\nname={name}\n', encoding='ascii')
    print(f'Android {name} ({code})')


if __name__ == '__main__':
    main()
