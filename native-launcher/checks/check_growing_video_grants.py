"""Exercise chooser reservations, read grants and proxy callbacks with a controlled JVM clock."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

SOURCE = ROOT / "native-launcher/app/src/main/java/tv/orbit/shield/TorrGrowingVideo.kt"
STUBS = {
    'Content.kt': '''package android.content
import android.net.Uri
import android.os.storage.StorageManager
class Context {
    val packageName = "tv.orbit.shield"
    val applicationContext get() = this
    val storage = StorageManager()
    fun getSystemService(type: Class<StorageManager>) = storage
    fun revokeUriPermission(uri: Uri, flags: Int) {}
}
object Intent { const val FLAG_GRANT_READ_URI_PERMISSION = 1 }
''',
    'Uri.kt': '''package android.net
data class Uri(val scheme: String, val authority: String, val path: String = "") {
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
    fun uptimeMillis() = now
    fun elapsedRealtime() = now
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
class ParcelFileDescriptor(val input: FileInputStream) {
    companion object {
        const val MODE_READ_ONLY = 1
        lateinit var lastDup: ParcelFileDescriptor
        fun dup(fd: FileDescriptor) = ParcelFileDescriptor(FileInputStream("video")).also { lastDup = it }
    }
    val fileDescriptor get() = input.fd
    fun close() = input.close()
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
    data class Stat(val st_mode: Int, val st_dev: Int, val st_ino: Int)
    fun fstat(fd: FileDescriptor) = Stat(st_mode, st_dev, if (fd === replacement) 2 else st_ino)
    var replacement: FileDescriptor? = null
    var read: () -> Int = { 1 }
    var lastRead: FileDescriptor? = null
    fun pread(fd: FileDescriptor, data: ByteArray, start: Int, count: Int, offset: Long): Int {
        lastRead = fd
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
                           val finalName: String = "video.mp4", val http: String? = null)
object TorrPlayback { fun isVideo(name: String) = true }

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
    println("PASS producer failure, fresh grant, active reader and idle timeout")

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
                    '-classpath', COMPILER[1], '-d', work / 'classes', SOURCE, *sorted(work.glob('*.kt'))],
                   check=True, timeout=90)
    subprocess.run([JAVA, '-cp', os.pathsep.join(['classes', str(COMPILER[1])]),
                    'tv.orbit.shield.ChecksKt'], cwd=work, check=True, timeout=20)
