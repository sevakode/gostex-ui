"""Exercise the production bounded retry policy."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

src = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield/TorrDownloadRetry.kt'
service = src.with_name('TorrDownloadService.kt').read_text()
# Compile the worker's lease handoff against a counted fake process.
start = service.index('        private var server: ManagedTorrServer.Lease?')
owner = service[start:service.index('        private val notificationPause', start)]

checks = '''package tv.orbit.shield

private class TorrDownloadService {
    inner class Transfer {
''' + owner + '''
    }
}

private object ManagedTorrServer {
    class Process(var clients: Int = 0, var alive: Boolean = true)
    class Lease(val process: Process) {
        private var closed = false
        fun close() {
            check(!closed && process.clients > 0)
            closed = true
            if (--process.clients == 0) process.alive = false
        }
    }
    private var current = Process()
    var unavailable = false
    fun acquire(context: TorrDownloadService): Lease {
        if (unavailable) throw java.io.IOException()
        if (!current.alive) current = Process()
        current.clients++
        return Lease(current)
    }
}

private fun checkLeaseHandoff() {
    val service = TorrDownloadService()
    val transfer = service.Transfer()
    val original = transfer.acquireServer().process
    repeat(2) {
        check(transfer.acquireServer().process === original)
        check(original.alive && original.clients == 1)
    }
    original.alive = false
    val replacement = transfer.acquireServer().process
    check(replacement !== original && original.clients == 0)
    val other = service.Transfer()
    check(other.acquireServer().process === replacement)
    transfer.releaseServer()
    transfer.releaseServer()
    check(replacement.alive && replacement.clients == 1)
    ManagedTorrServer.unavailable = true
    try {
        check(runCatching { other.acquireServer() }.exceptionOrNull() is java.io.IOException)
    } finally {
        other.releaseServer()
        ManagedTorrServer.unavailable = false
    }
    check(!replacement.alive && replacement.clients == 0)
    println("PASS: short retries retain one live server, replace a dead one and release owned clients")
}

internal data class TorrDownloadJob(
    val id: String, val prefetchMovieId: String = "", val pinned: Boolean = false,
)

private fun checkWatching() {
    val retry = TorrDownloadDeferredRetry()
    val current = TorrDownloadJob("playing", "series")
    val next = TorrDownloadJob("next", "series")
    val manual = TorrDownloadJob("manual")
    val pinned = next.copy(id = "saved", pinned = true)
    val queue = listOf(next, current)
    fun choose(now: Long, jobs: List<TorrDownloadJob> = queue, watching: Boolean = true) =
        retry.choose(jobs, now) { watching && it == current.id }
    check(retry.defer(current.id, 100L, "source_timeout", 1_000L))
    check(choose(1_000L).let { it.job == null && it.wakeAt == 2_000L })
    check(choose(15_500L).wakeAt == 16_000L)
    check(choose(16_000L).job == current)
    check(choose(1_001L, queue + manual).job == manual)
    check(choose(1_001L, queue + pinned).job == pinned)
    check(choose(1_001L, listOf(current)).wakeAt == 16_000L)
    check(choose(2_000L, watching = false).job == next)
    check(choose(2_000L, listOf(next)).job == next)
    check(choose(2_000L, emptyList()).let { it.job == null && it.wakeAt == null })
    check(retry.deadline(current.id) == 16_000L)
    retry.forget(current.id)
    check(choose(2_000L).job == next)
    println("PASS: a watched retry precedes prefetch, preserves backoff and allows independent manual jobs")
}

private fun checkDeferredRetries() {
    val retry = TorrDownloadDeferredRetry()
    val reasons = listOf("source_timeout", "source_connect", "source_io", "source_incomplete")
    check(retry.ids().isEmpty() && retry.deadline("first") == null)
    for (reason in listOf("source_changed", "source_response", "source_auth", "storage", "space", "finalize")) {
        check(!retry.defer("first", 100, reason, nowMs = 1000))
    }
    check(retry.ids().isEmpty())

    check(retry.defer("first", 100, reasons[0], nowMs = 1000))
    check(retry.deadline("first") == 16_000L)
    val oneJob = retry.ids()
    check(retry.defer("second", 20, reasons[1], nowMs = 5000))
    check(retry.deadline("second") == 20_000L && oneJob == setOf("first"))
    check(retry.defer("first", 100, reasons[2], nowMs = 16_000))
    check(retry.deadline("first") == 46_000L && retry.deadline("second") == 20_000L)
    check(retry.defer("first", 99, reasons[3], nowMs = 46_000))
    check(retry.deadline("first") == 106_000L)
    check(!retry.defer("first", 100, reasons[1], nowMs = 106_000))
    check(retry.deadline("first") == 106_000L)
    check(!retry.defer("first", 101, "source_changed", nowMs = 106_000))
    check(retry.deadline("first") == 106_000L)
    check(retry.defer("first", 101, reasons[1], nowMs = 106_000))
    check(retry.deadline("first") == 121_000L)

    retry.forget("second")
    check(retry.deadline("second") == null && retry.ids() == setOf("first"))
    retry.forget("first")
    check(retry.ids().isEmpty())
    check(retry.defer("first", 101, reasons[0], nowMs = Long.MAX_VALUE - 1000))
    check(retry.deadline("first") == Long.MAX_VALUE)
    println("PASS: deferred first/second/third attempts are independent, bounded and renewed by durable progress")
}

fun main() {
  checkLeaseHandoff()
  for (reason in listOf("source_timeout", "source_connect", "source_io", "source_incomplete")) {
    val retry = TorrDownloadRetry(100)
    check(retry.delayAfterFailure(reason, 100, enabled = false) == null)
    check(retry.delayAfterFailure(reason, 100, enabled = true) == 2000L)
    check(retry.delayAfterFailure(reason, 100, enabled = true) == 5000L)
    check(retry.delayAfterFailure(reason, 100, enabled = true) == null)
    check(retry.delayAfterFailure(reason, 99, enabled = true) == null)
  }
  val recovered = TorrDownloadRetry(initialOffset = 100)
  for (offset in listOf(200L, 300L, 400L, 500L)) {
    check(recovered.delayAfterFailure("source_timeout", offset, enabled = true) == 2000L)
    check(recovered.delayAfterFailure("source_incomplete", offset, enabled = true) == 5000L)
  }
  check(recovered.delayAfterFailure("source_timeout", 500, enabled = true) == null)
  for (reason in listOf("source_changed", "source_response", "source_auth", "storage", "space", "finalize"))
    check(recovered.delayAfterFailure(reason, 600, enabled = true) == null)
  println("PASS: durable progress renews retry budget; stalls, disabled retries and permanent errors stay bounded")
  checkDeferredRetries()
  checkWatching()
}
'''
with tempfile.TemporaryDirectory(prefix='gostex-recovery-test-') as td:
    folder = Path(td); (folder / 'Checks.kt').write_text(checks)
    cp = str(COMPILER[1])
    result = subprocess.run([str(JAVA), '-cp', os.pathsep.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-classpath', cp, '-d', str(folder / 'classes'), str(src),
        str(src.with_name('TorrDownloadDeferredRetry.kt')), str(folder / 'Checks.kt')], capture_output=True, text=True)
    if result.returncode: raise SystemExit(result.stderr)
    result = subprocess.run([str(JAVA), '-cp', f'{folder / "classes"}:{cp}', 'tv.orbit.shield.ChecksKt'], capture_output=True, text=True)
    print(result.stdout, end='')
    if result.returncode: raise SystemExit(result.stderr)
