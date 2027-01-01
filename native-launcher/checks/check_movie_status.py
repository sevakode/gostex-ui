"""Movie card and preparation use the same bounded, torrent-only buffer progress."""
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import JAVA, COMPILER, ROOT

main = ROOT / "native-launcher/app/src/main"
src = main / "java/tv/orbit/shield"
locales = []
for language in ("", "-en", "-es", "-ru"):
    xml = ET.parse(main / f"res/values{language}/movies.xml")
    strings = {s.attrib["name"]: s.text for s in xml.findall("string") if s.attrib["name"].startswith("movies_status_")}
    assert "movies_status_hint" not in strings
    assert strings["movies_status_buffer"] != strings["movies_status_file"]
    assert all(token in strings["movies_status_cache"] for token in ("%1$s", "%2$s"))
    locales.append(strings.keys())
assert all(keys == locales[0] for keys in locales)

test = """package tv.orbit.shield
fun main() {
    check(torrentBufferTarget(33_554_432L, 18_001_529_477L) == 33_554_432L)
    check(torrentBufferTarget(33_554_432L, 400_000L) == 400_000L)
    check(torrentBufferTarget(0L, 400_000L) == null)
    check(torrentBufferTarget(null, 400_000L) == null)
    check(transferPercent(7_012_352L, 33_554_432L) == 20)
    check(transferPercent(null, 1L) == null)
    check(transferPercent(1L, null) == null)
    check(transferPercent(1L, 0L) == null)
    check(transferPercent(-1L, 3L) == null)
    check(transferPercent(0L, 3L) == 0)
    check(transferPercent(10L, 3L) == 100)
    check(transferPercent(Long.MAX_VALUE - 1, Long.MAX_VALUE) == 99)
    val watch = BufferProgressWatch()
    check(!watch.sample(100, 10_000))
    check(!watch.sample(100, 21_999))
    check(watch.sample(100, 22_000))
    check(!watch.sample(101, 22_200))
    check(!watch.sample(null, 50_000))
    check(!watch.sample(0, 50_001))
    println("PASS movie status: startup targets, unknown metrics, clamping, stalls, recovery and translations")
}
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder)
    script = path / "Test.kt"
    script.write_text(test)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", COMPILER[1], "-d", path / "out",
                    src / "TorrStatusLogic.kt", script], check=True)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, [path / "out", COMPILER[1]])), "tv.orbit.shield.TestKt"], check=True)
