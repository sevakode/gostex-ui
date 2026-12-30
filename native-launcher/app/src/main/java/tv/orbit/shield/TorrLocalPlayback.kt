package tv.orbit.shield

import android.content.Context
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException

/** The durable offset, not the apparent size of the sparse document, bounds offline reads. */
internal object TorrLocalPlayback {
    fun eligible(job: TorrDownloadJob): Boolean =
        job.http == null && job.state in setOf("paused", "error", "queued", "running") &&
            job.error != "video_invalid" && job.error != "source_changed" &&
            job.offset in TorrGrowingVideo.START_BYTES..job.total && TorrPlayback.isVideo(job.finalName) &&
            TorrDownloadEngine.isStrongEtag(job.etag)

    fun stillMatches(expected: TorrDownloadJob, now: TorrDownloadJob): Boolean =
        eligible(now) && now.offset >= expected.offset &&
            expected.copy(offset = now.offset, state = now.state, error = now.error, pinned = now.pinned) == now

    /** Called once per open, on the I/O dispatcher. A reader never starts or restarts a job. */
    fun reserve(context: Context, job: TorrDownloadJob): Uri? {
        if (!eligible(job) || PortableMaintenance.running) return null
        var reserved: Uri? = null
        try {
            TorrDownloadDocuments.verifyPartial(context, job)
            context.contentResolver.openFileDescriptor(Uri.parse(job.document), "r")?.use { descriptor ->
                val fd = descriptor.fileDescriptor
                val stat = Os.fstat(fd)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size !in job.offset..job.total) return null
                val header = ByteArray(SavedVideoIntegrity.HEADER_BYTES)
                var copied = 0
                while (copied < header.size) {
                    val n = Os.pread(fd, header, copied, header.size - copied, copied.toLong())
                    if (n <= 0) return null
                    copied += n
                }
                if (!SavedVideoIntegrity.matchesHeader(job.finalName, header, copied)) return null
                if (descriptor.canDetectErrors()) descriptor.checkError()
                val current = TorrDownloadStore.jobs.value.singleOrNull { it.id == job.id } ?: return null
                if (PortableMaintenance.running || !stillMatches(job, current)) return null
                reserved = TorrGrowingVideo.reserveLocal(context, job, fd)
            }
            return reserved
        } catch (error: Exception) {
            reserved?.let { TorrGrowingVideo.close(context, it) }
            if (error is CancellationException) throw error
            return null
        }
    }
}
