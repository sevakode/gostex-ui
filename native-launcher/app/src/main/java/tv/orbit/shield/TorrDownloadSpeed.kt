package tv.orbit.shield

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val SPEED_WINDOW_MS = 3_000L
private val TorrDownloadJob.waitingForRetry get() = error == "waiting_network" || error == "retrying"

/** Rolling file write rate from UI offsets. A cached prefix is never counted as new traffic. */
internal class TorrDownloadSpeed {
    private data class Point(val time: Long, val offset: Long)
    private val points = ArrayDeque<Point>()
    private var jobId: String? = null

    fun reset() {
        points.clear()
        jobId = null
    }

    fun sample(job: TorrDownloadJob, progress: TorrDownloadProgress?, nowMs: Long = SystemClock.elapsedRealtime()): Long? {
        if (job.state != "running" || job.total <= 0 || job.waitingForRetry) {
            reset()
            return if (job.state == "running" && job.waitingForRetry) 0L else null
        }
        val offset = downloadDisplayOffset(job, progress)
        val last = points.lastOrNull()
        if (job.id != jobId || last == null || offset < last.offset || nowMs - last.time !in 0..SPEED_WINDOW_MS) {
            reset()
            jobId = job.id
        } else if (nowMs == last.time) points.removeLast()
        points.addLast(Point(nowMs, offset))
        // Keep the last sample at or before the window boundary, even on uneven UI ticks.
        while (points.size > 1 && nowMs - points[1].time >= SPEED_WINDOW_MS) points.removeFirst()
        val elapsed = nowMs - points.first().time
        val written = offset - points.first().offset
        if (elapsed < 1_000L || (written == 0L && elapsed < SPEED_WINDOW_MS)) return null
        return (written * 1_000.0 / elapsed).toLong()
    }
}

internal fun downloadSpeedLabel(context: Context, bytesPerSecond: Long?): String =
    if (bytesPerSecond == null || bytesPerSecond < 0) "—"
    else context.getString(R.string.torr_status_rate_value, downloadSizeLabel(context, bytesPerSecond))

@Composable
internal fun rememberDownloadSpeed(job: TorrDownloadJob): Long? {
    if (job.state != "running") return null
    if (job.waitingForRetry) return 0L
    if (job.total <= 0) return null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentJob by rememberUpdatedState(job)
    var rate by remember(lifecycle, job.id, job.total) { mutableStateOf<Long?>(null) }
    LaunchedEffect(lifecycle, job.id, job.total) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val sampler = TorrDownloadSpeed()
            try {
                while (isActive) {
                    rate = sampler.sample(currentJob, TorrDownloadLiveProgress.current.value)
                    delay(500)
                }
            } finally {
                rate = null
            }
        }
    }
    return rate
}
