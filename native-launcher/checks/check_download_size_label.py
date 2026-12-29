"""Run the production download size label on the JVM with deterministic Android formatter output."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

src = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
for name in ('TorrDownloadSelectedUi', 'TorrDownloadUi', 'LocalDownloadChoice', 'TorrPreparationDialog',
             'MovieLibraryActivity', 'HttpDownloadUi'):
    text = (src / f'{name}.kt').read_text()
    assert 'downloadSizeLabel(' in text, name
    assert 'Formatter.formatShortFileSize(' not in text and 'Formatter.formatFileSize(' not in text, name

context = '''package android.content
class Context(val shortLabel: String, val fullLabel: String, val expectedBytes: Long)
'''
formatter = '''package android.text.format
import android.content.Context
object Formatter {
    fun formatShortFileSize(context: Context, bytes: Long): String {
        check(bytes == context.expectedBytes)
        return context.shortLabel
    }
    fun formatFileSize(context: Context, bytes: Long): String {
        check(bytes == context.expectedBytes)
        return context.fullLabel
    }
}
'''
checks = r'''package tv.orbit.shield
import android.content.Context

fun main() {
    // Same number and placement of marks as the API 31 TV label around "12 MB".
    fun marks(left: Int, right: Int) = "\u200e".repeat(left) + "\u200f".repeat(right)
    val padded = marks(59, 44) + "12" + marks(4, 4) + " " + marks(54, 50) + "MB" + marks(12, 8)
    check(padded.length == 240)
    val tv = Context(padded, "12.01\u00a0MB", 12_010_000L)
    check(downloadSizeLabel(tv, tv.expectedBytes) == "12 MB")
    check(downloadSizeLabel(tv, tv.expectedBytes, short = false) == "12.01\u00a0MB")
    for (value in listOf("0 B", "2,5\u00a0МБ", "1,25\u202fGB", "1.0 kB", "١٢ م.ب")) {
        val fixture = Context(value, "\u200e$value\u200f", Long.MAX_VALUE)
        check(downloadSizeLabel(fixture, Long.MAX_VALUE) == value)
        check(downloadSizeLabel(fixture, Long.MAX_VALUE, short = false) == value)
    }
    println("PASS: TV direction marks removed, localized text, spacing, byte counts and precision preserved")
}
'''

with tempfile.TemporaryDirectory() as tmp:
    folder = Path(tmp)
    for name, text in [('Context', context), ('Formatter', formatter), ('Check', checks)]:
        (folder / f'{name}.kt').write_text(text)
    subprocess.run([JAVA, '-cp', os.pathsep.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', COMPILER[1], '-d', folder / 'classes',
                    src / 'DownloadSizeLabel.kt', *folder.glob('*.kt')], check=True)
    subprocess.run([JAVA, '-cp', os.pathsep.join([str(folder / 'classes'), str(COMPILER[1])]),
                    'tv.orbit.shield.CheckKt'], check=True)
