package tv.orbit.shield

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext

internal fun TorrDownloadRecoveryWait.messageResource() = when (this) {
    TorrDownloadRecoveryWait.UNMETERED_NETWORK -> R.string.torr_download_waiting_unmetered
    TorrDownloadRecoveryWait.EXTERNAL_POWER -> R.string.torr_download_waiting_external_power
    TorrDownloadRecoveryWait.NETWORK_AND_POWER -> R.string.torr_download_waiting_network_and_power
}

/** Scope the flag to the visible dialog. Closing it never changes device sleep settings. */
private fun AlertDialog.keepPreparingScreenOn(active: Boolean) {
    val owner = window ?: return
    if ((owner.attributes.flags and FLAG_KEEP_SCREEN_ON != 0) == active) return
    if (active) owner.addFlags(FLAG_KEEP_SCREEN_ON) else owner.clearFlags(FLAG_KEEP_SCREEN_ON)
}

internal fun TorrDownloadJob.runningStatus() = when (error) {
    "retrying" -> R.string.torr_download_retrying
    "waiting_network" -> R.string.torr_download_waiting_network
    else -> R.string.torr_download_running
}

/** Shared preparation UI for the media library and direct torrent playback. */
internal object TorrPreparationDialog {
    fun matchingDownload(
        activity: ComponentActivity,
        hash: String,
        fileId: Int,
        fileSize: Long,
        backend: TorrBackend = TorrBackend.EXTERNAL,
    ): TorrDownloadJob? {
        val folder = activity.getSharedPreferences("orbit", Context.MODE_PRIVATE).getString("downloads.folder", "")
        return TorrDownloadStore.jobs.value.filter {
            it.http == null && it.backend == backend && it.hash.equals(hash, true) && it.index == fileId && it.total == fileSize
        }.let { jobs -> jobs.singleOrNull { it.tree == folder } ?: jobs.singleOrNull() }
    }

    /** The transfer owns all network reads. This dialog observes only its local document. */
    fun showGrowing(
        activity: ComponentActivity,
        job: TorrDownloadJob,
        onOpen: (Uri) -> Unit,
        allowAutoOpen: Boolean = true,
        onResumed: () -> Unit = {},
        onDismiss: () -> Unit,
    ): AlertDialog {
        var meter by mutableStateOf<TorrMeter?>(null)
        var message by mutableStateOf(activity.getString(R.string.movies_growing_waiting))
        val dialog = AlertDialog.Builder(activity, R.style.MovieTransfer)
            .setTitle(R.string.movies_growing_title)
            .setView(activity.transferView { TransferBody(meter, message) })
            .setNegativeButton(R.string.movies_cancel, null)
            .setNeutralButton(R.string.movies_growing_resume, null)
            .setPositiveButton(R.string.movies_buffer_open, null)
            .create()
        var monitor: Job? = null
        var opening: Job? = null
        var invalid = false
        fun current() = TorrDownloadStore.jobs.value.firstOrNull { it.id == job.id }
        fun visible() = dialog.isShowing && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        var localFailed = false
        fun live(now: TorrDownloadJob) = now.state == "done" ||
            (now.state in setOf("running", "finalizing") && TorrGrowingVideo.ready(now.id))
        fun local(now: TorrDownloadJob) = !localFailed && TorrLocalPlayback.eligible(now)
        fun resume(now: TorrDownloadJob) {
            if (now.state !in setOf("paused", "error") || now.error == "video_invalid" || opening?.isActive == true) return
            runCatching { TorrDownloadActions.start(activity, now.id) }.onSuccess { onResumed() }.onFailure {
                android.widget.Toast.makeText(activity, R.string.torr_download_failed, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        fun open(now: TorrDownloadJob) {
            if (!visible() || opening?.isActive == true || invalid) return
            opening = activity.lifecycleScope.launch {
                var pending: Uri? = null
                try {
                    val uri = when {
                        now.state == "done" -> {
                            val intact = withContext(Dispatchers.IO) { TorrPrefetch.playable(activity, now) }
                            if (!intact) invalid = current() == now
                            if (intact && current() == now) Uri.parse(now.document) else null
                        }
                        live(now) -> TorrGrowingVideo.reserve(activity, now.id).also { pending = it }
                        local(now) -> {
                            // A cancelled caller must still release a reservation created on I/O.
                            withContext(Dispatchers.IO) {
                                pending = TorrLocalPlayback.reserve(activity.applicationContext, now)
                            }
                            val latest = current()
                            if (pending == null && latest == now) localFailed = true
                            pending?.takeIf { latest != null && TorrLocalPlayback.stillMatches(now, latest) &&
                                TorrGrowingVideo.reservedFor(now.id, it) }
                        }
                        else -> null
                    } ?: return@launch
                    if (!visible() || PortableMaintenance.running) return@launch
                    dialog.dismiss()
                    onOpen(uri)
                    pending = null
                } finally {
                    pending?.let { TorrGrowingVideo.close(activity, it) }
                }
            }
        }
        dialog.setOnDismissListener { monitor?.cancel(); opening?.cancel(); onDismiss() }
        dialog.showTransfer(activity)
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val retry = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        retry.visibility = View.GONE
        retry.setOnClickListener { current()?.let { resume(it) } }
        button.isEnabled = false
        button.setOnClickListener {
            val now = current() ?: return@setOnClickListener
            if (live(now) || local(now)) open(now) else resume(now)
        }
        monitor = activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val speed = TorrDownloadSpeed()
                val watch = BufferProgressWatch()
                while (isActive && visible()) {
                    val now = current()
                    val saved = now != null && !live(now) && local(now)
                    val readable = now != null && (saved || live(now)) && !invalid
                    val resumable = now != null && now.state in setOf("paused", "error") && now.error != "video_invalid"
                    val hold = TorrDownloadStore.recoveryHold.value
                    val wait = hold.reason.takeIf { now?.state == "queued" && now.id in hold.jobIds }
                    val summary = activity.getString(when {
                        invalid || now?.error == "video_invalid" -> R.string.torr_download_video_invalid
                        now == null -> R.string.movies_growing_unavailable
                        saved -> R.string.movies_growing_saved
                        readable -> R.string.movies_growing_ready
                        localFailed -> R.string.movies_growing_retry_open
                        resumable -> R.string.movies_growing_paused
                        wait != null -> wait.messageResource()
                        now.state == "queued" -> R.string.movies_growing_queued
                        else -> R.string.movies_growing_waiting
                    })
                    message = summary
                    val progress = TorrDownloadLiveProgress.current.value
                    val offset = now?.let { downloadDisplayOffset(it, progress) }
                    val waiting = now?.state == "running" && now.runningStatus() == R.string.torr_download_running
                    dialog.keepPreparingScreenOn(waiting && !readable && !watch.sample(offset, SystemClock.elapsedRealtime()))
                    meter = if (now == null || offset == null) null else {
                        val status = when (now.state) {
                            "queued" -> if (now.error == TORR_WAITING_SERVER) R.string.torr_download_waiting_server else R.string.torr_download_queued
                            "running" -> now.runningStatus()
                            "finalizing" -> R.string.torr_download_finalizing
                            "paused" -> R.string.torr_download_paused
                            "done" -> R.string.prefetch_ready
                            else -> R.string.torr_download_error
                        }
                        activity.fileMeter(now, offset, status, speed.sample(now, progress))
                    }
                    val buttonLabel = activity.getText(when {
                        saved -> R.string.movies_growing_play_saved
                        resumable -> R.string.movies_growing_resume
                        else -> R.string.movies_buffer_open
                    })
                    val showRetry = saved && resumable
                    if (!showRetry && retry.hasFocus()) button.requestFocus()
                    retry.visibility = if (showRetry) View.VISIBLE else View.GONE
                    if (button.text != buttonLabel) button.text = buttonLabel
                    button.isEnabled = readable || resumable
                    if (allowAutoOpen && readable && !resumable && TorrPlaybackPreferences.autoPlay(activity)) open(requireNotNull(now))
                    delay(400)
                }
            }
        }
        return dialog
    }

    fun show(activity: ComponentActivity, hash: String, fileId: Int, onOpen: () -> Unit, onDismiss: () -> Unit, startPreload: Boolean = true, trackDownload: Boolean = false, downloadPreparation: Job? = null,
             damagedLocalCopy: Boolean = false): AlertDialog {
        val warning = if (damagedLocalCopy) activity.getString(R.string.prefetch_damaged_stream) else ""
        var downloadMessage by mutableStateOf(if (trackDownload) activity.getString(R.string.prefetch_preparing) else "")
        var meter by mutableStateOf(activity.bufferMeter(null, fileId, R.string.movies_status_connecting))
        var hint by mutableStateOf("")
        val dialog = AlertDialog.Builder(activity, R.style.MovieTransfer)
            .setTitle(R.string.movies_buffer_title)
            .setView(activity.transferView {
                TransferBody(meter, listOf(warning, downloadMessage, hint).filter { it.isNotEmpty() }.joinToString("\n"))
            })
            .setNeutralButton(R.string.movies_status_retry, null)
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(R.string.movies_buffer_open, null)
            .create()
        var monitor: Job? = null
        var preload: Job? = null
        var downloadMonitor: Job? = null
        var preparationCompletion: kotlinx.coroutines.DisposableHandle? = null
        dialog.setOnDismissListener {
            monitor?.cancel(); preload?.cancel(); downloadMonitor?.cancel(); preparationCompletion?.dispose(); onDismiss()
        }
        dialog.showTransfer(activity)
        if (trackDownload) {
            fun updateDownload(jobs: List<TorrDownloadJob> = TorrDownloadStore.jobs.value,
                progress: TorrDownloadProgress? = TorrDownloadLiveProgress.current.value) {
                val job = jobs.singleOrNull { it.http == null && it.backend == TorrBackend.EXTERNAL && it.hash.equals(hash, true) && it.index == fileId }
                downloadMessage = if (job == null) {
                    activity.getString(when {
                        downloadPreparation?.isActive == true -> R.string.prefetch_preparing
                        TorrPrefetch.count(activity) == 0 -> R.string.prefetch_status_disabled
                        !TorrPrefetch.destinationAvailable(activity) -> R.string.prefetch_status_folder
                        else -> R.string.prefetch_not_queued
                    })
                } else {
                    val status = when (job.state) {
                        "queued" -> R.string.torr_download_queued
                        "running" -> job.runningStatus()
                        "paused" -> R.string.torr_download_paused
                        "finalizing" -> R.string.torr_download_finalizing
                        "done" -> R.string.prefetch_ready
                        else -> if (job.error == "video_invalid") R.string.torr_download_video_invalid else R.string.torr_download_error
                    }
                    val displayOffset = downloadDisplayOffset(job, progress)
                    val downloaded = downloadSizeLabel(activity, displayOffset)
                    val total = downloadSizeLabel(activity, job.total)
                    val percent = if (job.total > 0) (displayOffset.toDouble() * 100 / job.total).toInt().coerceIn(0, 100) else 0
                    activity.getString(R.string.prefetch_buffer_progress, activity.getString(status), downloaded, total, percent)
                }
            }
            updateDownload()
            downloadMonitor = activity.lifecycleScope.launch {
                activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    combine(TorrDownloadStore.jobs, TorrDownloadLiveProgress.current) { jobs, progress ->
                        jobs to progress
                    }.collect { (jobs, progress) -> updateDownload(jobs, progress) }
                }
            }
            preparationCompletion = downloadPreparation?.invokeOnCompletion {
                activity.lifecycleScope.launch {
                    if (dialog.isShowing && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) updateDownload()
                }
            }
        }
        var opened = false
        fun openOnce() {
            if (opened || !dialog.isShowing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            opened = true
            dialog.dismiss()
            onOpen()
        }
        val open = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val retry = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        open.setOnClickListener { openOnce() }
        fun offerRetry(show: Boolean) {
            if (!show && retry.hasFocus()) open.requestFocus()
            retry.visibility = if (show) View.VISIBLE else View.GONE
        }

        // Returning from VLC never restarts playback or the transfer. An explicit retry
        // initiates a fresh preparation and invalidates the previous probes.
        fun prepare(start: Boolean) {
            monitor?.cancel()
            preload?.cancel()
            var candidate = false
            var failed = false
            var sawPreload = false
            offerRetry(!start)
            dialog.keepPreparingScreenOn(start)
            meter = activity.bufferMeter(null, fileId, R.string.movies_status_connecting)
            hint = if (start) "" else activity.getString(R.string.movies_status_return_hint)
            if (start) preload = activity.lifecycleScope.launch {
                val entry = try { TorrServerCatalog.preload(hash, fileId) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                if (!isActive || !dialog.isShowing) return@launch
                candidate = completedSelectedPreload(entry?.serverState, entry?.files?.singleOrNull { it.id == fileId }?.size)
                failed = !candidate
            }
            monitor = activity.lifecycleScope.launch {
                activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    var ready = false
                    var lastEdgeProbe = 0L
                    var edgesFailed = false
                    val watch = BufferProgressWatch()
                    while (isActive && dialog.isShowing) {
                        val entry = withContext(Dispatchers.IO) {
                            runCatching {
                                if (start) TorrServerCatalog.loadFiles(hash, readTimeoutMs = 4000)
                                else TorrServerCatalog.status(hash)
                            }.getOrNull()
                        }
                        if (!isActive || !dialog.isShowing) break
                        val now = SystemClock.elapsedRealtime()
                        if (start && entry?.serverState == 2) sawPreload = true
                        val size = entry?.files?.singleOrNull { it.id == fileId }?.size
                        val full = selectedTorrentPreloadReady(entry?.serverState, entry?.cachedBytes, entry?.preloadBytes, size)
                        val observed = observedTorrentPreloadReady(start, sawPreload, entry?.serverState,
                            entry?.cachedBytes, entry?.preloadBytes, size)
                        val stalled = watch.sample(entry?.cachedBytes, now)
                        if (!full) {
                            ready = false
                            edgesFailed = false
                        }
                        if (start && !ready && full && (candidate || observed) && size != null &&
                            (lastEdgeProbe == 0L || now - lastEdgeProbe >= 10_000L)) {
                            lastEdgeProbe = now
                            meter = activity.bufferMeter(entry, fileId, R.string.movies_status_checking)
                            hint = ""
                            ready = withContext(Dispatchers.IO) {
                                runCatching { TorrServerCatalog.canReadVideoEdges(hash, fileId, size) }.getOrDefault(false)
                            }
                            if (!isActive || !dialog.isShowing) break
                            edgesFailed = !ready
                        }
                        // A slow preload can outlive its HTTP request. Trust fresh server progress.
                        val interrupted = failed && entry?.serverState != 2
                        val retryable = !start || (!ready && (interrupted || entry == null || stalled || edgesFailed))
                        dialog.keepPreparingScreenOn(start && !ready && !retryable)
                        offerRetry(retryable)
                        val status = when {
                            entry == null -> R.string.movies_status_unavailable_short
                            !start -> R.string.movies_status_return
                            ready -> R.string.movies_status_ready
                            full || edgesFailed -> R.string.movies_status_edge_wait
                            stalled -> R.string.movies_status_no_data
                            else -> torrentStateLabel(entry.serverState)
                        }
                        meter = activity.bufferMeter(entry, fileId, status)
                        hint = when {
                            !start -> activity.getString(R.string.movies_status_return_hint)
                            retryable -> activity.getString(R.string.movies_status_slow)
                            !trackDownload && !damagedLocalCopy && TorrDownloadStore.jobs.value.none {
                                it.backend == TorrBackend.EXTERNAL && it.hash.equals(hash, true) && it.index == fileId
                            } -> activity.getString(R.string.movies_status_online)
                            else -> ""
                        }
                        if (shouldAutoOpenPrepared(ready, TorrPlaybackPreferences.autoPlay(activity),
                                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))) {
                            openOnce()
                            break
                        }
                        delay(if (start) 2000L else 5000L)
                    }
                }
            }
        }
        retry.setOnClickListener { prepare(true) }
        prepare(startPreload)
        return dialog
    }
}

internal fun torrentStatusText(context: Context, entry: TorrCatalogEntry): String {
    val unknown = context.getString(R.string.movies_buffer_unknown)
    fun size(value: Long?) = value?.let { downloadSizeLabel(context, it, short = false) } ?: unknown
    val speed = downloadSpeedLabel(context, entry.downloadBytesPerSecond)
    val state = torrentStateLabel(entry.serverState)
    val values = context.getString(R.string.movies_status_metrics, context.getString(state), size(entry.cachedBytes),
        size(entry.preloadBytes), speed, entry.connectedSeeders?.toString() ?: unknown)
    return values + "\n\n" + context.getString(R.string.movies_status_snapshot)
}
