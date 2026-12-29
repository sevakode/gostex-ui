"""Run the production Responses client against synthetic HTTPS replies in an isolated JVM."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT, jar


def classpath(entries):
    return os.pathsep.join(map(str, entries))


def main():
    sdk = Path(os.getenv('ANDROID_SDK_ROOT') or os.getenv('ANDROID_HOME') or ROOT / '.tools/native/sdk')
    android = next(iter(sorted((sdk / 'platforms').glob('android-*/android.jar'), reverse=True)), None)
    if not android:
        raise SystemExit('Set ANDROID_SDK_ROOT to an SDK with an installed Android platform')
    local_json = ROOT / '.tools/native/test-json/json-20240303.jar'
    test_json = (Path(os.environ['PORTABLE_TEST_JSON_JAR']) if os.getenv('PORTABLE_TEST_JSON_JAR')
                 else local_json if local_json.is_file() else jar('org.json', 'json', '20180813'))
    if hashlib.sha256(test_json.read_bytes()).hexdigest() not in {
        '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed',
        '518080049ba83181914419d11a25d9bc9833a2d729b6a6e7469fa52851356da8',
    }:
        raise SystemExit('Use the verified org.json 20180813 or 20240303 test jar')
    project = ROOT / 'native-launcher'
    src = project / 'app/src/main/java/tv/orbit/shield'
    # The JDK needs real org.json classes ahead of the Android SDK stubs.
    dependencies = [COMPILER[1], COMPILER[-2], COMPILER[-1], test_json, android]
    with tempfile.TemporaryDirectory(prefix='gostex-agent-') as classes:
        subprocess.run([JAVA, '-cp', classpath(COMPILER), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-classpath', classpath(dependencies), '-d', classes,
                        src / 'GostexAgentConnection.kt', src / 'GostexAgentRuntime.kt',
                        project / 'hostchecks/GostexAgentRuntimeCheck.kt'], check=True)
        subprocess.run([JAVA, '-cp', classpath([classes, *dependencies]),
                        'tv.orbit.shield.GostexAgentRuntimeCheckKt'], check=True, timeout=30)


if __name__ == '__main__':
    main()
