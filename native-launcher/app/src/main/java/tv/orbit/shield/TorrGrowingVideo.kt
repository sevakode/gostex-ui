package tv.orbit.shield

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Shares the worker's document through revocable, process-local read grants. */
internal object TorrGrowingVideo {
    const val START_BYTES = 64L * 1024
    private const val READ_WAIT_MS = 8_000L
    private const val PLAYER_CHOICE_MS = 30 * 60_000L
    private const val IDLE_GRANT_MS = 5 * 60_000L
    private const val MAX_GRANTS_PER_TRANSFER = 2
    private const val AUTHORITY_SUFFIX = ".growing-video"
    private val readers = Semaphore(4)
    private val expiryHandler by lazy { Handler(Looper.getMainLooper()) }
    private val transfers = ConcurrentHashMap<String, Transfer>()
    private val sessions = ConcurrentHashMap<Uri, Session>()

    internal data class Metadata(val name: String, val total: Long)

    private class Transfer(job: TorrDownloadJob, val descriptor: ParcelFileDescriptor) {
        val fd: FileDescriptor = descriptor.fileDescriptor
        val id = job.id
        val document = job.document
        val hash = job.hash
        val index = job.index
        val metadata = Metadata(job.finalName, job.total)
        val lock = ReentrantLock()
        val changed = lock.newCondition()
        var prefix = 0L
        var tailStart = job.total
        var finished = false
        @Volatile var failed = false
        var deferred = false
        var grants = 0

        fun ready(): Boolean = !finished && !failed && !deferred &&
            prefix >= minOf(START_BYTES, metadata.total) &&
            (prefix == metadata.total || tailStart < metadata.total)

        fun canRead(offset: Long, end: Long): Boolean =
            end <= prefix || offset >= tailStart || prefix >= tailStart

        fun releaseIfFinished() {
            if (finished && (failed || grants == 0)) runCatching { descriptor.close() }
        }
    }

    private class Session(val transfer: Transfer) {
        val startedWithoutTail = transfer.tailStart == transfer.metadata.total &&
            transfer.prefix < transfer.metadata.total
        @Volatile var pending = true
        @Volatile var closed = false
        var openReaders = 0
        @Volatile var terminalReadError = false
        @Volatile var expiresAt = Long.MAX_VALUE
        var expiration: Runnable? = null

        fun usable(): Boolean = !closed && !terminalReadError && !transfer.failed &&
            SystemClock.uptimeMillis() < expiresAt && transfer.fd.valid()
    }

    /** The reader can arrive before the writer. Only one descriptor per job is retained,
     * and a later writer must prove it opened the very same document. */
    private fun attach(job: TorrDownloadJob, fd: FileDescriptor, local: Boolean): Transfer? {
        if (job.http != null || job.total <= 0 || !TorrPlayback.isVideo(job.finalName)) return null
        val stat = Os.fstat(fd)
        if (!OsConstants.S_ISREG(stat.st_mode)) return null
        if (local && (job.offset !in START_BYTES..job.total || stat.st_size !in job.offset..job.total)) return null
        val existing = transfers[job.id] ?: run {
            val descriptor = ParcelFileDescriptor.dup(fd)
            val created = Transfer(job, descriptor).apply {
                deferred = local
                if (local) prefix = job.offset
            }
            val raced = transfers.putIfAbsent(job.id, created) ?: return created
            descriptor.close()
            raced
        }
        return existing.lock.withLock {
            if (existing.finished) return null
            val bound = Os.fstat(existing.fd)
            if (existing.document != job.document || existing.hash != job.hash || existing.index != job.index ||
                existing.metadata != Metadata(job.finalName, job.total) ||
                stat.st_dev != bound.st_dev || stat.st_ino != bound.st_ino) {
                // A stale read request cannot revoke a newer writer's descriptor.
                if (!local) finishLocked(existing, success = false)
                return null
            }
            if (local) {
                // Never infer a readable tail from file length. A sparse partial can
                // already be as long as the final file with an unwritten gap inside.
                existing.prefix = maxOf(existing.prefix, job.offset)
                existing.changed.signalAll()
            } else existing.deferred = false
            existing
        }
    }

    fun bind(job: TorrDownloadJob, fd: FileDescriptor): Boolean = try {
        attach(job, fd, local = false) != null
    } catch (_: Exception) {
        finish(job.id, success = false)
        false
    }

    /** Caller checked the exact partial, durable checkpoint and header on the I/O dispatcher. */
    fun reserveLocal(context: Context, job: TorrDownloadJob, fd: FileDescriptor): Uri? {
        val transfer = attach(job, fd, local = true) ?: return null
        return transfer.lock.withLock {
            if (transfer.finished || transfer.failed || transfer.prefix < job.offset) return null
            reserveLocked(context, transfer)
        }
    }

    /** This must be delivered synchronously before withdrawing coverage and truncating the file. */
    fun update(job: TorrDownloadJob, prefix: Long, tailStart: Long) {
        val transfer = transfers[job.id] ?: return
        if (job.hash != transfer.hash || job.index != transfer.index || job.http != null ||
            job.document != transfer.document || job.total != transfer.metadata.total ||
            prefix !in 0..job.total || tailStart !in 0..job.total) return
        transfer.lock.withLock {
            if (transfer.finished) return
            transfer.prefix = prefix
            transfer.tailStart = tailStart
            transfer.changed.signalAll()
        }
    }

    fun ready(jobId: String): Boolean {
        val transfer = transfers[jobId] ?: return false
        return transfer.lock.withLock { transfer.ready() }
    }

    /** An issued URI alone does not mean that a player is still reading the file. */
    fun hasDeferredReader(jobId: String): Boolean {
        val transfer = transfers[jobId] ?: return false
        return transfer.lock.withLock {
            transfer.deferred && !transfer.finished && sessions.values.any {
                it.transfer === transfer && !it.closed && !it.terminalReadError && it.openReaders > 0
            }
        }
    }

    /** Keep current readers on the verified document while the producer waits for its next attempt. */
    fun defer(jobId: String) = releaseWriter(jobId)

    /** A pause or network failure ends the producer, not playback of bytes already on disk.
     * The last URI release closes this descriptor unless a new writer has attached. */
    fun releaseWriter(jobId: String) {
        val transfer = transfers[jobId] ?: return
        transfer.lock.withLock {
            if (transfer.finished) return
            transfer.deferred = true
            if (transfer.grants == 0) finishLocked(transfer, success = false)
        }
    }

    fun finish(jobId: String, success: Boolean) {
        val transfer = transfers[jobId] ?: return
        transfer.lock.withLock { finishLocked(transfer, success) }
    }

    private fun finishLocked(transfer: Transfer, success: Boolean) {
        if (!transfers.remove(transfer.id, transfer)) return
        transfer.finished = true
        transfer.failed = !success
        transfer.deferred = false
        if (success) transfer.prefix = transfer.metadata.total
        transfer.changed.signalAll()
        transfer.releaseIfFinished()
    }

    /** Pin this writer's descriptor across rename while the user chooses or installs a player.
     * The URI is private until handoff. Reservations count against the same limit as grants. */
    fun reserve(context: Context, jobId: String): Uri? {
        val transfer = transfers[jobId] ?: return null
        return transfer.lock.withLock {
            if (!transfer.ready()) return null
            reserveLocked(context, transfer)
        }
    }

    private fun reserveLocked(context: Context, transfer: Transfer): Uri? {
        if (transfer.grants >= MAX_GRANTS_PER_TRANSFER) return null
        val uri = Uri.Builder().scheme("content").authority(context.packageName + AUTHORITY_SUFFIX)
            .appendPath(UUID.randomUUID().toString())
            .appendPath(transfer.metadata.name)
            .build()
        val session = Session(transfer)
        transfer.grants++
        sessions[uri] = session
        scheduleExpiry(context.applicationContext, uri, session, PLAYER_CHOICE_MS)
        return uri
    }

    fun close(context: Context, uri: Uri) {
        val session = sessions[uri] ?: return
        expire(context, uri, session)
    }

    /** A recreated chooser can inherit only the original, still private reservation. */
    fun reservedFor(jobId: String, uri: Uri): Boolean {
        val session = sessions[uri] ?: return false
        return session.transfer.id == jobId && session.pending && session.usable()
    }

    /** Only the chooser can activate a reservation, after the final resume decision. Do not
     * take the transfer lock here: a different reader may be in pread on a slow disk. */
    fun activateForLaunch(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content" || uri.authority != context.packageName + AUTHORITY_SUFFIX) return true
        val session = sessions[uri] ?: return false
        synchronized(session) {
            if (!session.pending || !session.usable() || readers.availablePermits() == 0) return false
            cancelExpiry(session)
            scheduleExpiry(context.applicationContext, uri, session)
            session.pending = false
            return true
        }
    }

    fun canLaunch(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content" || uri.authority != context.packageName + AUTHORITY_SUFFIX) return true
        val session = sessions[uri] ?: return false
        return !session.pending && session.usable() && readers.availablePermits() > 0
    }

    /** Before closing the grant, verify the exact file served to this player. */
    fun playbackSourceComplete(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content" || uri.authority != context.packageName + AUTHORITY_SUFFIX) return true
        val session = sessions[uri] ?: return false
        val transfer = session.transfer
        return transfer.lock.withLock {
            !session.pending && session.usable() && transfer.finished
        }
    }

    internal fun metadata(uri: Uri): Metadata? =
        sessions[uri]?.takeIf { !it.pending && it.usable() }?.transfer?.metadata

    internal fun openProxy(context: Context, uri: Uri): ParcelFileDescriptor {
        val session = sessions[uri] ?: throw FileNotFoundException("Unavailable video")
        val transfer = session.transfer
        transfer.lock.withLock {
            if (!canLaunch(context, uri) || !readers.tryAcquire())
                throw FileNotFoundException("Unavailable video")
            session.openReaders++
            cancelExpiry(session)
        }

        val app = context.applicationContext
        val thread = HandlerThread("gostex-video-reader")
        val released = AtomicBoolean(false)
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = transfer.metadata.total

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset < 0 || size !in 0..data.size) throw ErrnoException("read", OsConstants.EINVAL)
                return transfer.lock.withLock {
                    if (session.closed || transfer.failed) throw ErrnoException("read", OsConstants.EIO)
                    val total = transfer.metadata.total
                    if (offset >= total || size == 0) return 0
                    // VLC probes Matroska Cues before decoding the first cluster. A seek
                    // past the saved part cannot read that index yet. At the exact frontier
                    // keep waiting instead, so sequential playback can follow the writer.
                    val prefixOnly = session.startedWithoutTail && transfer.tailStart == total
                    if (prefixOnly && offset > transfer.prefix) return 0
                    val limit = if (prefixOnly && offset < transfer.prefix) transfer.prefix else total
                    val count = minOf(size.toLong(), limit - offset).toInt()
                    val end = offset + count
                    val deadline = SystemClock.elapsedRealtime() + READ_WAIT_MS
                    while (!transfer.canRead(offset, end)) {
                        if (session.closed || transfer.failed) throw ErrnoException("read", OsConstants.EIO)
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        if (remaining <= 0) throw ErrnoException("read", OsConstants.EAGAIN)
                        try {
                            transfer.changed.awaitNanos(remaining * 1_000_000)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw ErrnoException("read", OsConstants.EINTR)
                        }
                    }
                    if (session.closed || transfer.failed) throw ErrnoException("read", OsConstants.EIO)

                    // Hold the same lock used to withdraw coverage before the worker truncates.
                    var copied = 0
                    while (copied < count) {
                        val amount = try {
                            Os.pread(transfer.fd, data, copied, count - copied, offset + copied)
                        } catch (_: InterruptedIOException) {
                            throw ErrnoException("pread", OsConstants.EINTR)
                        } catch (error: ErrnoException) {
                            if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) {
                                session.terminalReadError = true
                            }
                            throw error
                        }
                        if (amount <= 0) {
                            // A short underlying file contradicts the writer's announced coverage.
                            session.terminalReadError = true
                            throw ErrnoException("pread", OsConstants.EIO)
                        }
                        copied += amount
                    }
                    copied
                }
            }

            override fun onRelease() {
                if (!released.compareAndSet(false, true)) return
                transfer.lock.withLock {
                    session.openReaders--
                    if (!session.closed && session.openReaders == 0) scheduleExpiry(app, uri, session)
                }
                readers.release()
                thread.quitSafely()
            }
        }
        return try {
            thread.start()
            val handler = Handler(thread.looper)
            context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
        } catch (_: Exception) {
            callback.onRelease()
            throw FileNotFoundException("Cannot open video")
        }
    }

    private fun scheduleExpiry(context: Context, uri: Uri, session: Session, timeout: Long = IDLE_GRANT_MS) {
        check(session.expiration == null)
        val task = object : Runnable {
            override fun run() = expire(context, uri, session, this)
        }
        session.expiration = task
        session.expiresAt = SystemClock.uptimeMillis() + timeout
        expiryHandler.postAtTime(task, session.expiresAt)
    }

    private fun cancelExpiry(session: Session) {
        session.expiration?.let(expiryHandler::removeCallbacks)
        session.expiration = null
        session.expiresAt = Long.MAX_VALUE
    }

    private fun expire(context: Context, uri: Uri, session: Session, expiration: Runnable? = null) {
        val transfer = session.transfer
        transfer.lock.withLock {
            synchronized(session) {
                if (session.closed || (expiration != null && session.expiration !== expiration)) return
                session.closed = true
                cancelExpiry(session)
            }
            sessions.remove(uri, session)
            transfer.grants--
            if (transfer.deferred && transfer.grants == 0) finishLocked(transfer, success = false)
            else {
                transfer.changed.signalAll()
                transfer.releaseIfFinished()
            }
        }
        context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
