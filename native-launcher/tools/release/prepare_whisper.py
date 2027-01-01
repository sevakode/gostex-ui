#!/usr/bin/env python3
"""Prepare the Android arm64 Whisper JNI library and multilingual Tiny Q5_1 model."""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile


CPP = Path(__file__).resolve().parents[2] / 'app/src/main/cpp'
SOURCE_URL = 'https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6'
SOURCE_SHA = '7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445'
MODEL_URL = ('https://huggingface.co/ggerganov/whisper.cpp/resolve/'
             '5359861c739e955e79d9a303bcbc70fb988958b1/ggml-tiny-q5_1.bin')
MODEL_SHA = '818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7'


def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        while chunk := stream.read(1024 * 1024):
            value.update(chunk)
    return value.hexdigest()


def fetch(path, url, expected):
    if path.is_file() and digest(path) == expected:
        return path
    with tempfile.TemporaryDirectory(dir=path.parent) as folder:
        candidate = Path(folder) / path.name
        subprocess.run(['curl', '-q', '--fail', '--silent', '--show-error', '--location',
                        '--proto', '=https', '--proto-redir', '=https', '--retry', '3',
                        '--connect-timeout', '20', '--max-time', '300', '-o', candidate, url], check=True)
        if digest(candidate) != expected:
            raise ValueError(f'Unexpected SHA-256 for {path.name}')
        candidate.replace(path)
    return path


def build(sdk, stage, archive, output):
    ndk = sdk / 'ndk/28.2.13676358'
    tools = sdk / 'cmake/3.31.6/bin'
    host = {'darwin': 'darwin-x86_64', 'linux': 'linux-x86_64'}[sys.platform]
    strip = ndk / 'toolchains/llvm/prebuilt' / host / 'bin/llvm-strip'
    with tarfile.open(archive, 'r:gz') as tar:
        for entry in tar.getmembers():
            if (not entry.name.startswith('whisper.cpp-1.9.6/') and entry.name != 'whisper.cpp-1.9.6'
                    or '..' in Path(entry.name).parts or not (entry.isdir() or entry.isfile())):
                raise ValueError(f'Unexpected source archive entry: {entry.name}')
        tar.extractall(stage, **({'filter': 'data'} if hasattr(tarfile, 'data_filter') else {}))

    cmake = tools / 'cmake'
    build_dir = stage / 'build'
    source = stage / 'whisper.cpp-1.9.6'
    # Keep upstream Git version detection from using the enclosing launcher's history.
    env = dict(os.environ, GIT_CEILING_DIRECTORIES=str(stage))
    subprocess.run([
        cmake, '-S', CPP, '-B', build_dir, '-G', 'Ninja',
        f'-DCMAKE_MAKE_PROGRAM={tools / "ninja"}',
        f'-DCMAKE_TOOLCHAIN_FILE={ndk / "build/cmake/android.toolchain.cmake"}',
        '-DANDROID_ABI=arm64-v8a', '-DANDROID_PLATFORM=android-28', '-DANDROID_STL=c++_static',
        '-DCMAKE_BUILD_TYPE=Release', '-DWHISPER_BUILD_IS_DEV=OFF', f'-DWHISPER_SOURCE_DIR={source}',
        f'-DCMAKE_C_FLAGS=-ffile-prefix-map="{stage}"=.', f'-DCMAKE_CXX_FLAGS=-ffile-prefix-map="{stage}"=.',
    ], env=env, check=True)
    subprocess.run([cmake, '--build', build_dir, '--target', 'gostex_whisper',
                    '--parallel', '3'], env=env, check=True)
    subprocess.run([strip, '--strip-unneeded', '-o', output, build_dir / output.name], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('sdk', 'work', 'bundle'):
        parser.add_argument('--' + name, type=Path, required=True)
    args = parser.parse_args()
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    archive = fetch(work / 'whisper.tar.gz', SOURCE_URL, SOURCE_SHA)
    model = fetch(work / 'tiny.bin', MODEL_URL, MODEL_SHA)
    library = args.bundle / 'jniLibs/arm64-v8a/libgostex_whisper.so'
    weights = args.bundle / 'assets/voice/tiny.bin'
    library.parent.mkdir(parents=True, exist_ok=True)
    weights.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=work) as folder:
        build(args.sdk.resolve(), Path(folder), archive, library)
    shutil.copyfile(model, weights)
    print(f'{library}: {digest(library)}')
    print(f'{weights}: {MODEL_SHA}')


if __name__ == '__main__':
    main()
