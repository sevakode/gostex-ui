"""Exercise local playback admission, chooser reservations and proxy reads with a JVM clock."""
import os
from pathlib import Path
import re
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

SOURCE = ROOT / "native-launcher/app/src/main/java/tv/orbit/shield"
SOURCES = [SOURCE / name for name in ("TorrGrowingVideo.kt", "TorrLocalPlayback.kt",
                                      "SavedVideoIntegrity.kt", "TorrPlayback.kt")]
# Use the production validator without pulling the network engine into the fixture.
engine = (SOURCE / "TorrDownloadEngine.kt").read_text(encoding="utf-8")
validator = re.search(r"^    internal fun isStrongEtag\(.*(?:\n        .+)+", engine, re.M)
assert validator, "Missing ETag validator"
STUBS = {
    'Engine.kt': 'package tv.orbit.shield\nobject TorrDownloadEngine {\n' + validator[0] + '\n}\n',
    'Cancellation.kt': '''package kotlinx.coroutines
typealias CancellationException = java.util.concurrent.CancellationException
''',
    'Content.kt': '''package android.content
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import java.io.FileInputStream
class ContentResolver {
    val opens = mutableListOf<Pair<Uri, String>>()
    var onOpen: () -> Unit = {}
    var onCheck: () -> Unit = {}
    var onClose: () -> Unit = {}
    fun openFileDescriptor(uri: Uri, mode: String): ParcelFileDescriptor? {
        opens += uri to mode
        onOpen()
        return ParcelFileDescriptor(FileInputStream("video"), onCheck, onClose)
    }
    fun openInputStream(uri: Uri): FileInputStream? = error("Unexpected second descriptor")
}
class Context {
    val packageName = "tv.orbit.shield"
    val applicationContext get() = this
    val storage = StorageManager()
    val contentResolver = ContentResolver()
    fun getSystemService(type: Class<StorageManager>) = storage
    fun revokeUriPermission(uri: Uri, flags: Int) {}
}
object Intent { const val FLAG_GRANT_READ_URI_PERMISSION = 1 }
''',
    'Uri.kt': '''package android.net
data class Uri(val scheme: String, val authority: String, val path: String = "") {
    companion object { fun parse(raw: String) = Uri("content", "fixture", raw) }
    class Builder {
        private var uri = Uri("", "")
        fun scheme(value: String) = apply { uri = uri.copy(scheme = value) }
        fun authority(value: String) = apply { uri = uri.copy(authority = value) }
        fun appendPath(value: String) = apply { uri = uri.copy(path = uri.path + "/" + value) }
        fun build() = uri
    }
}
''',
    'Os.kt': '''package android.os
import java.io.FileDescriptor
import java.io.FileInputStream
object SystemClock {
    var now = 0L
    var elapsedStep = 0L
    var readClock: java.util.concurrent.CountDownLatch? = null
    fun uptimeMillis() = now
    fun elapsedRealtime() = now.also { now += elapsedStep; readClock?.countDown() }
}
object Looper { fun getMainLooper() = this }
class HandlerThread(name: String) {
    val looper = Looper
    fun start() {}
    fun quitSafely() {}
}
class Handler(looper: Looper) {
    companion object { val tasks = mutableMapOf<Runnable, Long>() }
    fun postAtTime(task: Runnable, time: Long) { tasks[task] = time }
    fun removeCallbacks(task: Runnable) { tasks.remove(task) }
}
class ParcelFileDescriptor(val input: FileInputStream, val providerCheck: () -> Unit = {},
                           val providerClose: () -> Unit = {}) : java.io.Closeable {
    companion object {
        const val MODE_READ_ONLY = 1
        val opened = mutableListOf<FileDescriptor>()
        lateinit var lastDup: ParcelFileDescriptor
        fun dup(fd: FileDescriptor) = ParcelFileDescriptor(FileInputStream("video")).also { lastDup = it }
    }
    val fileDescriptor get() = input.fd
    init { opened.add(fileDescriptor) }
    fun canDetectErrors() = true
    fun checkError() = providerCheck()
    override fun close() { input.close(); providerClose() }
}
abstract class ProxyFileDescriptorCallback {
    abstract fun onGetSize(): Long
    abstract fun onRead(offset: Long, size: Int, data: ByteArray): Int
    abstract fun onRelease()
}
''',
    'Storage.kt': '''package android.os.storage
import android.os.*
class StorageManager {
    lateinit var callback: ProxyFileDescriptorCallback
    fun openProxyFileDescriptor(mode: Int, cb: ProxyFileDescriptorCallback, handler: Handler): ParcelFileDescriptor {
        callback = cb
        return ParcelFileDescriptor.lastDup
    }
}
''',
    'System.kt': '''package android.system
import java.io.FileDescriptor
class ErrnoException(operation: String, val errno: Int) : Exception(operation)
object OsConstants {
    const val EINVAL = 22
    const val EIO = 5
    const val EAGAIN = 11
    const val EINTR = 4
    fun S_ISREG(mode: Int) = true
}
object Os {
    val st_mode = 1
    val st_dev = 1
    var st_ino = 1
    var length = 500_000L
    data class Stat(val st_mode: Int, val st_dev: Int, val st_ino: Int, val st_size: Long)
    fun fstat(fd: FileDescriptor) = Stat(st_mode, st_dev, if (fd === replacement) 2 else st_ino, length)
    var replacement: FileDescriptor? = null
    var read: () -> Int = { 1 }
    var lastRead: FileDescriptor? = null
    var lastCount = 0
    var header: ByteArray? = null
    fun pread(fd: FileDescriptor, data: ByteArray, start: Int, count: Int, offset: Long): Int {
        lastRead = fd
        lastCount = count
        header?.let {
            // Split the signature itself across reads to exercise the positional loop.
            val amount = minOf(count, it.size - offset.toInt(), if (offset == 0L) 2 else 1024)
            if (amount <= 0) return 0
            it.copyInto(data, start, offset.toInt(), offset.toInt() + amount)
            return amount
        }
        return read()
    }
}
''',
}

CHECKS = '''package tv.orbit.shield
import android.content.Context
import android.net.Uri
import android.os.*
import android.system.*
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class TorrDownloadJob(val id: String, val total: Long = 500000L, val document: String = "partial",
                           val finalName: String = "video.mp4", val http: String? = null,
                           val offset: Long = 0L, val etag: String? = null,
                           val hash: String = "a".repeat(40), val index: Int = 1,
                           val state: String = "paused", val error: String = "", val pinned: Boolean = false)
object PortableMaintenance { var running = false }
object TorrDownloadStore {
    object jobs { var value = emptyList<TorrDownloadJob>() }
}
object TorrDownloadDocuments {
    var verify: (TorrDownloadJob) -> Unit = {}
    fun verifyPartial(context: Context, job: TorrDownloadJob) = verify(job)
}

private fun checkLocalPlayback(context: Context, local: TorrDownloadJob) {
    val resolver = context.contentResolver
    val store = TorrDownloadStore.jobs
    val registry = TorrGrowingVideo
    val length = Os.length
    Os.length = local.total
    val good = ByteArray(SavedVideoIntegrity.HEADER_BYTES)
    byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()).copyInto(good)
    Os.header = good
    fun clean() {
        check(Handler.tasks.isEmpty() && ParcelFileDescriptor.opened.none { it.valid() })
    }
    fun reject(job: TorrDownloadJob = local) {
        store.value = listOf(job)
        check(TorrLocalPlayback.reserve(context, job) == null)
        clean()
    }
    for (bad in listOf(local.copy(etag = null), local.copy(etag = "W/" + local.etag),
                       local.copy(state = "done"), local.copy(error = "source_changed"),
                       local.copy(error = "video_invalid"), local.copy(finalName = "notes.txt"),
                       local.copy(http = "http"), local.copy(offset = 65535L))) reject(bad)
    PortableMaintenance.running = true
    reject()
    PortableMaintenance.running = false
    TorrDownloadDocuments.verify = { throw java.io.IOException("Moved document") }
    reject()
    TorrDownloadDocuments.verify = {}
    check(resolver.opens.isEmpty())

    Os.length = local.offset - 1
    reject()
    Os.length = local.total + 1
    reject()
    Os.length = local.total
    Os.header = good.copyOf().apply { this[3] = 0 }
    reject()
    Os.header = good.copyOf(good.size - 1)
    reject()
    Os.header = good
    resolver.onOpen = { throw FileNotFoundException() }
    reject()
    resolver.onOpen = { PortableMaintenance.running = true }
    reject()
    PortableMaintenance.running = false
    for (changed in listOf(local.copy(document = "moved"), local.copy(hash = "b".repeat(40)),
                           local.copy(index = 2), local.copy(etag = "\\"changed\\""),
                           local.copy(offset = local.offset - 1), local.copy(state = "done"),
                           local.copy(error = "video_invalid"))) {
        resolver.onOpen = { store.value = listOf(changed) }
        reject()
    }
    resolver.onOpen = { store.value = emptyList() }
    reject()
    resolver.onOpen = { store.value = listOf(local, local) }
    reject()
    resolver.onOpen = {}
    resolver.onCheck = { throw java.io.IOException("Read error") }
    reject()
    resolver.onCheck = { throw java.util.concurrent.CancellationException() }
    val error = runCatching { TorrLocalPlayback.reserve(context, local) }.exceptionOrNull()
    check(error is java.util.concurrent.CancellationException)
    clean()
    resolver.onCheck = {}
    // Closing the source may report an error after the registry duplicated the FD.
    resolver.onClose = { throw java.io.IOException("Close error") }
    reject()
    resolver.onClose = {}
    resolver.onOpen = {
        store.value = listOf(local.copy(offset = local.offset + 1, state = "running", pinned = true))
    }
    val before = resolver.opens.size
    val choice = checkNotNull(TorrLocalPlayback.reserve(context, local))
    check(resolver.opens.size == before + 1 && resolver.opens.all { it == (Uri.parse(local.document) to "r") })
    check(registry.reservedFor(local.id, choice) && !registry.canLaunch(context, choice))
    check(ParcelFileDescriptor.opened.single { it.valid() } === ParcelFileDescriptor.lastDup.fileDescriptor)
    registry.close(context, choice)
    clean()
    resolver.onOpen = {}
    store.value = emptyList()
    Os.header = null
    Os.length = length
    println("PASS read-only local admission, EBML, size, ETag, provider failures, job races and FD cleanup")
}

fun main() = FileInputStream("video").use { writer ->
    val context = Context()
    val registry = TorrGrowingVideo
    val job = TorrDownloadJob("test")
    fun reserve(): Uri {
        check(registry.bind(job, writer.fd))
        registry.update(job, 100000L, 400000L)
        return checkNotNull(registry.reserve(context, job.id))
    }
    fun activate(uri: Uri) = registry.activateForLaunch(context, uri)
    fun grant(): Uri = reserve().also { check(activate(it)) }
    fun can(uri: Uri) = registry.canLaunch(context, uri)
    fun reader(uri: Uri): ProxyFileDescriptorCallback {
        registry.openProxy(context, uri)
        return context.storage.callback
    }
    fun denied(uri: Uri) {
        check(runCatching { registry.openProxy(context, uri) }.exceptionOrNull() is FileNotFoundException)
    }
    fun privateChoice(uri: Uri) {
        check(!can(uri) && registry.metadata(uri) == null)
        check(!registry.playbackSourceComplete(context, uri))
        denied(uri)
    }
    for (other in listOf(Uri("https", "example.org"), Uri("content", "other"))) {
        check(activate(other) && can(other))
    }

    val choosing = reserve()
    val oldChoiceTimer = Handler.tasks.keys.single()
    check(registry.reservedFor(job.id, choosing))
    check(!registry.reservedFor("another", choosing))
    check(Handler.tasks[oldChoiceTimer] == SystemClock.now + 1_800_000L)
    privateChoice(choosing)
    check(!activate(choosing.copy(path = "/lost")))
    SystemClock.now += 1_799_999L
    privateChoice(choosing)
    check(activate(choosing) && can(choosing))
    check(!registry.reservedFor(job.id, choosing))
    check(!activate(choosing) && registry.metadata(choosing)?.total == job.total)
    check(Handler.tasks.values.single() == SystemClock.now + 300_000L)
    SystemClock.now++
    oldChoiceTimer.run()
    check(can(choosing) && !registry.playbackSourceComplete(context, choosing))
    val growing = reader(choosing)
    check(growing.onRead(0, 1, ByteArray(1)) == 1)
    growing.onRelease()
    registry.close(context, choosing)
    check(!activate(choosing))
    registry.finish(job.id, false)
    println("PASS private chooser, single activation after a long wait, stale timer and active download")

    // The worker finishes while the installer is open. Reuse the path and job ID
    // for another transfer to prove the reserved URI still reads the first FD.
    val pending = reserve()
    val original = ParcelFileDescriptor.lastDup.fileDescriptor
    SystemClock.now += 300_001L
    check(File("video").renameTo(File("finished.mp4")))
    registry.finish(job.id, true)
    privateChoice(pending)
    check(registry.reservedFor(job.id, pending))
    File("video").writeText("replacement")
    FileInputStream("video").use { replacement ->
        check(registry.bind(job, replacement.fd))
        check(original.valid() && original !== ParcelFileDescriptor.lastDup.fileDescriptor)
        check(activate(pending) && !activate(pending))
        check(can(pending) && registry.playbackSourceComplete(context, pending))
        val complete = reader(pending)
        check(complete.onRead(250_000L, 1, ByteArray(1)) == 1 && Os.lastRead === original)
        complete.onRelease()
        registry.close(context, pending)
        check(!original.valid())
        registry.finish(job.id, false)
    }
    check(File("video").delete() && File("finished.mp4").renameTo(File("video")))
    check(Handler.tasks.isEmpty())
    println("PASS rename during player setup keeps the original descriptor across ID and path reuse")

    val expired = reserve()
    val selectionTimeout = Handler.tasks.keys.single()
    registry.finish(job.id, true)
    SystemClock.now += 1_800_000L
    check(!registry.reservedFor(job.id, expired))
    privateChoice(expired)
    check(!activate(expired))
    selectionTimeout.run()
    check(!activate(expired) && Handler.tasks.isEmpty())
    denied(expired)

    val cancelled = reserve()
    val otherChoice = reserve()
    check(registry.reserve(context, job.id) == null)
    registry.close(context, cancelled)
    check(!activate(cancelled))
    denied(cancelled)
    val reusedSlot = reserve()
    check(reusedSlot != cancelled && activate(reusedSlot))
    check(registry.reserve(context, job.id) == null)
    registry.close(context, reusedSlot)
    registry.finish(job.id, false)
    check(!activate(otherChoice))
    denied(otherChoice)
    registry.close(context, otherChoice)
    val invalidFd = reserve()
    ParcelFileDescriptor.lastDup.close()
    check(!activate(invalidFd))
    denied(invalidFd)
    registry.close(context, invalidFd)
    registry.finish(job.id, false)
    check(Handler.tasks.isEmpty())
    println("PASS chooser deadline, cancellation, reservation limit, failed transfer and closed FD")

    val first = grant()
    check(can(first) && !can(first.copy(path = "/lost")))
    registry.defer(job.id)
    check(!registry.ready(job.id) && can(first))
    check(registry.bind(job, writer.fd) && can(first))
    registry.finish(job.id, success = true)
    check(can(first) && registry.playbackSourceComplete(context, first))
    registry.close(context, first)
    check(!can(first))
    println("PASS foreign, missing, retry, committed rename and explicit close")

    val failed = grant()
    registry.finish(job.id, success = false)
    val fresh = grant()
    check(!can(failed) && can(fresh))
    registry.close(context, failed)
    val staleTimer = Handler.tasks.keys.single()
    val open = reader(fresh)
    SystemClock.now += 300000
    staleTimer.run()
    check(can(fresh))
    open.onRelease()
    val beforeReopen = Handler.tasks.keys.single()
    SystemClock.now += 299_999L
    check(can(fresh))
    val reopened = reader(fresh)
    SystemClock.now++
    beforeReopen.run()
    check(can(fresh))
    reopened.onRelease()
    val timer = Handler.tasks.keys.single()
    SystemClock.now += 299_999L
    check(can(fresh))
    SystemClock.now++
    check(!can(fresh)) // Main queue has not yet run the expiry callback.
    denied(fresh)
    check(!activate(fresh))
    timer.run()
    check(!can(fresh) && registry.metadata(fresh) == null)
    registry.finish(job.id, false)
    println("PASS producer failure, fresh grant, active reader and idle timeout")

    // A sparse document can already have the final size. Neither a hole nor its
    // unverified suffix may reach pread, even when the saved offset exceeds 4 GiB.
    val local = job.copy(id = "local", total = 18_000_000_000L, offset = 15_900_000_000L,
                         finalName = "movie.mkv", etag = "\\"original\\"")
    checkLocalPlayback(context, local)
    fun reserveLocal() = checkNotNull(registry.reserveLocal(context, local, writer.fd))
    fun assertGap(callback: ProxyFileDescriptorCallback, offset: Long) {
        Os.lastRead = null
        SystemClock.elapsedStep = 60_000L // Expire the read wait without a real sleep.
        val error = try {
            runCatching { callback.onRead(offset, 1, ByteArray(1)) }.exceptionOrNull()
        } finally {
            SystemClock.elapsedStep = 0
        }
        check(error is ErrnoException && error.errno == OsConstants.EAGAIN && Os.lastRead == null)
    }
    Os.length = local.offset - 1
    check(registry.reserveLocal(context, local, writer.fd) == null)
    Os.length = local.total + 1
    check(registry.reserveLocal(context, local, writer.fd) == null)
    Os.length = local.offset
    for (bad in listOf(local.copy(offset = 65535), local.copy(offset = local.total + 1),
                       local.copy(http = "not a torrent"))) {
        check(registry.reserveLocal(context, bad, writer.fd) == null)
    }
    val abandoned = reserveLocal()
    val abandonedFd = ParcelFileDescriptor.lastDup.fileDescriptor
    privateChoice(abandoned)
    registry.close(context, abandoned)
    check(!abandonedFd.valid() && !activate(abandoned) && Handler.tasks.isEmpty())
    Os.length = local.total
    val offline = reserveLocal()
    val localFd = ParcelFileDescriptor.lastDup.fileDescriptor
    privateChoice(offline)
    check(registry.reservedFor(local.id, offline))
    check(activate(offline))
    val partial = reader(offline)
    check(registry.hasDeferredReader(local.id))
    val otherSources = listOf(local.copy(hash = "b".repeat(40)), local.copy(index = local.index + 1))
    val foreign = otherSources + listOf(local.copy(document = "another"), local.copy(finalName = "another.mkv"))
    for (other in foreign) {
        check(registry.reserveLocal(context, other, writer.fd) == null)
    }
    Os.replacement = writer.fd
    check(registry.reserveLocal(context, local, writer.fd) == null)
    Os.replacement = null
    check(can(offline))
    check(partial.onRead(local.offset - 1, 1, ByteArray(1)) == 1 && Os.lastRead === localFd)
    check(partial.onRead(local.offset - 1, 2, ByteArray(2)) == 1 && Os.lastRead === localFd)
    check(Os.lastCount == 1)
    assertGap(partial, local.offset)
    // A non-sequential MKV index probe may skip missing metadata but must not read the hole.
    check(partial.onRead(local.total - 1, 1, ByteArray(1)) == 0 && Os.lastRead == null)
    check(can(offline) && !registry.playbackSourceComplete(context, offline))
    check(registry.bind(local, writer.fd))
    check(!registry.hasDeferredReader(local.id))
    for (other in otherSources + local.copy(http = "not a torrent")) {
        registry.update(other, local.total, local.total)
        assertGap(partial, local.offset)
    }
    registry.update(local, local.offset + 100, local.total - 65536)
    // A stale checkpoint reaching a live writer must neither retract the new
    // prefix nor claim the file is complete. Both choices share one limit.
    val staleChoice = reserveLocal()
    check(registry.reserveLocal(context, local, writer.fd) == null)
    check(registry.reserve(context, local.id) == null)
    registry.close(context, staleChoice)
    check(partial.onRead(local.offset + 99, 1, ByteArray(1)) == 1 && Os.lastRead === localFd)
    check(partial.onRead(local.total - 1, 1, ByteArray(1)) == 1)
    registry.releaseWriter(local.id)
    check(registry.hasDeferredReader(local.id))
    check(!registry.ready(local.id) && registry.reserve(context, local.id) == null)
    check(can(offline) && !registry.playbackSourceComplete(context, offline))
    check(partial.onRead(local.offset - 1, 1, ByteArray(1)) == 1 && Os.lastRead === localFd)
    assertGap(partial, local.offset + 100)
    // Signal only after the proxy has checked coverage and entered its wait loop.
    val waitingOnGap = CountDownLatch(2)
    SystemClock.readClock = waitingOnGap
    var resumedRead = -1
    val pendingRead = thread(isDaemon = true) {
        resumedRead = partial.onRead(local.offset + 100, 1, ByteArray(1))
    }
    check(waitingOnGap.await(5, TimeUnit.SECONDS) && Os.lastRead == null)
    check(registry.bind(local, writer.fd))
    registry.update(local, local.total, local.total)
    pendingRead.join(5000)
    SystemClock.readClock = null
    check(!pendingRead.isAlive && resumedRead == 1 && Os.lastRead === localFd)
    check(!registry.playbackSourceComplete(context, offline))
    registry.finish(local.id, true)
    check(registry.playbackSourceComplete(context, offline))
    check(partial.onRead(local.offset + 100, 1, ByteArray(1)) == 1 && Os.lastRead === localFd)
    partial.onRelease()
    registry.close(context, offline)
    check(!localFd.valid() && Handler.tasks.isEmpty())
    println("PASS offline checkpoint, sparse gap, same reader across writer outage and final commit")

    val detached = reserveLocal()
    val detachedFd = ParcelFileDescriptor.lastDup.fileDescriptor
    check(registry.bind(local, writer.fd))
    registry.releaseWriter(local.id)
    check(activate(detached))
    registry.close(context, detached)
    check(!detachedFd.valid() && Handler.tasks.isEmpty())
    for (other in foreign) {
        val pendingLocal = reserveLocal()
        check(!registry.bind(other, writer.fd) && !activate(pendingLocal))
        registry.close(context, pendingLocal)
        check(!ParcelFileDescriptor.lastDup.fileDescriptor.valid() && Handler.tasks.isEmpty())
    }
    val swapped = reserveLocal()
    Os.replacement = writer.fd
    check(!registry.bind(local, writer.fd) && !activate(swapped))
    Os.replacement = null
    denied(swapped)
    registry.close(context, swapped)
    check(!ParcelFileDescriptor.lastDup.fileDescriptor.valid() && Handler.tasks.isEmpty())
    Os.length = job.total
    println("PASS local grant before writer loss, last close and replacement inode")

    val broken = grant()
    val sibling = grant()
    val cb = reader(broken)
    for (errno in listOf(OsConstants.EAGAIN, OsConstants.EINTR, OsConstants.EIO)) {
        Os.read = { throw ErrnoException("read", errno) }
        check((runCatching { cb.onRead(0, 1, ByteArray(1)) }.exceptionOrNull() as ErrnoException).errno == errno)
        check(can(broken) == (errno != OsConstants.EIO) && can(sibling))
    }
    cb.onRelease()
    registry.finish(job.id, true)
    check(!can(broken) && can(sibling))
    registry.close(context, broken)
    registry.close(context, sibling)
    println("PASS temporary and terminal errors scoped to the exact grant")

    val replaced = grant()
    registry.defer(job.id)
    Os.replacement = writer.fd
    check(!registry.bind(job, writer.fd) && !can(replaced))
    registry.close(context, replaced)
    Os.replacement = null
    val short = grant()
    val truncated = reader(short)
    Os.read = { 0 }
    check((runCatching { truncated.onRead(0, 1, ByteArray(1)) }.exceptionOrNull() as ErrnoException).errno == OsConstants.EIO)
    truncated.onRelease()
    check(!can(short))
    registry.close(context, short)
    println("PASS replacement inode and unexpected end of file")

    val live = grant()
    val waiting = reserve()
    val callbacks = List(4) { reader(live) }
    check(!can(live))
    check(!activate(waiting))
    denied(waiting)
    denied(live)
    registry.close(context, waiting)
    callbacks.drop(1).forEach { it.onRelease() }
    val entered = CountDownLatch(1)
    val resume = CountDownLatch(1)
    Os.read = { entered.countDown(); resume.await(); 1 }
    val busy = thread(isDaemon = true) { callbacks.first().onRead(0, 1, ByteArray(1)) }
    try {
        check(entered.await(5, TimeUnit.SECONDS))
        check(can(live)) // Must not wait for the read lock.
    } finally { resume.countDown() }
    busy.join()
    callbacks.first().onRelease()
    ParcelFileDescriptor.lastDup.close()
    check(!can(live))
    registry.finish(job.id, false)
    registry.close(context, live)
    check(Handler.tasks.isEmpty())
    println("PASS reader capacity, concurrent pread and invalid descriptor")
}
'''

with tempfile.TemporaryDirectory(prefix='gostex-grants-') as tmp:
    work = Path(tmp)
    (work / 'video').write_bytes(b'fixture')
    for name, source in {**STUBS, 'Checks.kt': CHECKS}.items():
        (work / name).write_text(source, encoding='utf-8')
    subprocess.run([JAVA, '-cp', os.pathsep.join(map(str, COMPILER)),
                    'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
                    '-classpath', COMPILER[1], '-d', work / 'classes', *SOURCES, *sorted(work.glob('*.kt'))],
                   check=True, timeout=90)
    subprocess.run([JAVA, '-cp', os.pathsep.join(['classes', str(COMPILER[1])]),
                    'tv.orbit.shield.ChecksKt'], cwd=work, check=True, timeout=20)
