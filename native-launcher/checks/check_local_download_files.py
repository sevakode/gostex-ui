"""Exercise local queue documents in a private scratch directory without an Android device."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

src = ROOT / "native-launcher/app/src/main/java/tv/orbit/shield"
checks = r'''package tv.orbit.shield

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

fun main(args: Array<String>) {
    val sandbox = File(args.single())
    val root = File(sandbox, "local-downloads")
    val rootId = LOCAL_DOWNLOAD_ROOT
    val store = LocalDownloadFiles(root, rootId)
    val sibling = File(sandbox, "local-downloads-more").apply { mkdir() }
    val sentinel = File(sibling, "keep.mp4").apply { writeText("untouched") }
    fun reject(block: () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        check(failure is IOException) { "Expected filesystem rejection, got $failure" }
    }
    fun partial(parent: String) = store.create(parent, ".gostex-${UUID.randomUUID()}.partial", false)
    check(LOCAL_DOWNLOAD_TREE == "content://tv.orbit.shield.local-downloads/tree/local")
    check(store.get(rootId).directory && store.children(rootId).isEmpty())
    reject { store.delete(rootId) }
    for (id in listOf("", "..", "local/", "local/.", "local/..", "local//folder",
        "local/../local-downloads-more/keep.mp4", "local-downloads-more/keep.mp4", sentinel.absolutePath)) {
        reject { store.get(id) }
    }
    for (name in listOf("", "  ", ".", "..", "/outside", "a/b", "a\\b", "a\n", "a\u0000", "x".repeat(256))) {
        reject { store.create(rootId, name, true) }
    }
    reject { store.create(rootId, "video.mkv", false) }
    reject { store.create(rootId, ".gostex-not-a-uuid.partial", false) }
    val group = store.create(rootId, "Фильм [GOSTEX-${UUID.randomUUID()}]", true)
    val nested = store.create(group, "S01", true)
    val adjacent = store.create(group, "S010", true)
    reject { store.create(group, "s01", true) }
    reject { store.delete(adjacent) }
    val id = partial(nested)
    check(store.isChild(rootId, id) && store.isChild(group, id) && store.isChild(nested, id))
    check(!store.isChild(nested, adjacent) && !store.isChild(nested, nested))
    check(!store.isChild(nested, partial(adjacent)))
    val start = store.get(id)
    check(start.partial && !start.directory)
    reject { store.create(nested, start.file.name, false) }
    reject { store.create(nested, start.file.name, true) }
    reject { store.create(id, "subfolder", true) }
    val data = ByteArray(32769) { (it % 251).toByte() }
    start.file.writeBytes(data)
    val reopened = LocalDownloadFiles(root, rootId)
    check(reopened.children(nested).single().id == id)
    RandomAccessFile(reopened.get(id).file, "rw").use {
        check(it.length() == data.size.toLong())
        it.seek(16)
        it.write(89)
        data[16] = 89
    }
    reject { store.finish(id, "../keep.mp4") }
    reject { store.finish(id, ".gostex-${UUID.randomUUID()}.partial") }
    reject { store.finish(group, "changed") }
    val ready = store.finish(id, "Vídeo 01.mkv")
    reject { store.get(id) }
    reject { store.finish(ready, "Vídeo 02.mkv") }
    val file = reopened.get(ready)
    check(!file.partial && file.file.readBytes().contentEquals(data))
    val other = partial(nested)
    store.get(other).file.writeText("other")
    reject { store.finish(other, "Vídeo 01.mkv") }
    reject { store.finish(other, "VÍDEO 01.MKV") }
    check(file.file.readBytes().contentEquals(data) && store.get(other).file.readText() == "other")
    store.delete(other)
    check(store.children(nested).single().id == ready)
    println("PASS: tree IDs, nested groups, durable partial, non-truncating resume and no-replace rename")

    val links = store.get(adjacent).file
    Files.createSymbolicLink(File(links, "outside").toPath(), sibling.toPath())
    Files.createSymbolicLink(File(links, "link").toPath(), sentinel.toPath())
    reject { store.get("$adjacent/outside/keep.mp4") }
    reject { store.children(adjacent) }
    reject { store.delete("$adjacent/link") }
    reject { store.create("$adjacent/outside", "sub", true) }
    val alias = File(sandbox, "alias")
    Files.createSymbolicLink(alias.toPath(), sibling.toPath())
    reject { LocalDownloadFiles(alias, rootId).get(rootId) }
    check(sentinel.readText() == "untouched" && sibling.listFiles()!!.size == 1)
    println("PASS: file, directory and root links rejected, sibling untouched")

    val jobs = listOf(partial(group), partial(group))
    jobs.forEachIndexed { index, job -> store.get(job).file.writeText("job$index") }
    val gate = CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(2)
    try {
        val attempts = jobs.mapIndexed { index, job ->
            pool.submit<String?> {
                gate.await()
                try { store.finish(job, if (index == 0) "Final.mp4" else "final.MP4") }
                catch (_: IOException) { null }
            }
        }
        gate.countDown()
        val results = attempts.map { it.get(5, TimeUnit.SECONDS) }
        val winner = results.indices.single { results[it] != null }
        check(store.get(results[winner]!!).file.readText() == "job$winner")
        check(store.get(jobs[1-winner]).file.readText() == "job${1-winner}")
    } finally { pool.shutdownNow() }
    store.delete(ready)
    check(store.get(nested).directory && !file.file.exists())
    println("PASS: competing final names preserve both payloads, deletion limited to one file")
}
'''

with tempfile.TemporaryDirectory() as tmp:
    folder = Path(tmp)
    fixture = folder / 'Checks.kt'
    fixture.write_text(checks)
    subprocess.run([str(JAVA), '-cp', os.pathsep.join(map(str, COMPILER)),
                    'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
                    '-classpath', str(COMPILER[1]), '-d', str(folder / 'classes'),
                    str(src / 'LocalDownloadTree.kt'), str(src / 'LocalDownloadFiles.kt'), str(fixture)], check=True)
    subprocess.run([str(JAVA), '-cp', os.pathsep.join([str(folder / 'classes'), str(COMPILER[1])]),
                    'tv.orbit.shield.ChecksKt', tmp], check=True, timeout=30)
