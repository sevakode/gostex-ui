"""Run the TV notice reader against the release APK and optional-component fixtures."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

from kotlin_toolchain import COMPILER, JAVA, ROOT

APP = ROOT / 'native-launcher/app'
SOURCE = APP / 'src/main/java/tv/orbit/shield/ReleaseDocuments.kt'
CHECKS = '''package tv.orbit.shield

import java.util.zip.ZipFile

fun main(args: Array<String>) {
    val apk = args[0]
    val docs = ReleaseDocument.index(apk)
    check(docs.isNotEmpty() && docs.distinctBy { it.label }.size == docs.size)
    val paths = docs.flatMap { it.paths }
    ZipFile(apk).use { zip ->
        val expected = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }
            .filter { it.startsWith("assets/licenses/") || it == "assets/DESCRIPTION-LICENSE.txt" ||
                it == "assets/third-party/torrserver/SOURCE.txt" || it == "assets/third-party/torrserver/LICENSE.txt" ||
                (it.startsWith("META-INF/") && it.substringAfterLast('/') in listOf("NOTICE.txt", "LICENSE.txt")) }
            .toList()
        check(paths.sorted() == expected.sorted()) { "Missing or unexpected notices: ${paths.toSet() subtract expected.toSet()} / ${expected.toSet() subtract paths.toSet()}" }
        for (doc in docs) {
            val text = doc.read(apk)
            for (path in doc.paths) {
                val original = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
                check(original.isNotBlank() && original in text) { path }
                if (path.startsWith("META-INF/androidx/")) {
                    check(path.substringAfter("META-INF/").substringBeforeLast('/').replace('/', '.') in text)
                }
            }
            if (doc.paths.any { it.endsWith("-NOTICE.txt") }) {
                check(doc.paths.first().endsWith("-NOTICE.txt") && doc.paths.last().endsWith("-LICENSE.txt"))
            }
        }
    }
    println("PASS: ${paths.size} packaged notices accessible in ${docs.size} TV documents")
    val basic = ReleaseDocument.index(args[1])
    check(basic.size == 2 && basic.all { it.read(args[1]) == "visible" })
    for (bad in args.drop(2)) check(runCatching { basic.first().read(bad) }.isFailure)
    println("PASS: optional dependencies absent, unrelated files ignored, missing, empty and oversized notices rejected")
}
'''


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apk', type=Path, default=APP / 'build/outputs/apk/release/app-release.apk')
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        (folder / 'Check.kt').write_text(CHECKS)
        fixtures = []
        for i, text in enumerate(('visible', None, ' ', 'x' * (256 * 1024 + 1))):
            fixture = folder / f'{i}.apk'
            with ZipFile(fixture, 'w') as archive:
                if text is not None:
                    archive.writestr('assets/licenses/gostex-MIT.txt', text)
                archive.writestr('assets/DESCRIPTION-LICENSE.txt', 'visible')
                archive.writestr('assets/unrelated.txt', 'hidden')
            fixtures.append(str(fixture))
        runtime = str(COMPILER[1])
        classes = str(folder / 'classes')
        subprocess.run([str(JAVA), '-cp', os.pathsep.join(map(str, COMPILER)),
                        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
                        '-classpath', runtime, '-d', classes, str(SOURCE), str(folder / 'Check.kt')], check=True)
        subprocess.run([str(JAVA), '-cp', classes + os.pathsep + runtime, 'tv.orbit.shield.CheckKt',
                        str(args.apk), *fixtures], check=True)


if __name__ == '__main__':
    main()
