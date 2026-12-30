package tv.orbit.shield

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Uses the existing user-selected download folder and the same single transfer worker. */
internal object TorrPrefetch {
    private const val COUNT = "downloads.prefetch.count"
    private const val QUOTA = "downloads.prefetch.quotaGiB"
    private val infoHash = Regex("[0-9a-fA-F]{40}")
    val counts = listOf(0, 1, 2, 3)
    val quotas = listOf(4, 8, 16, 32, 64)
    fun count(context: Context): Int = runCatching { context.getSharedPreferences("orbit", 0).getInt(COUNT, 1) }.getOrDefault(1).takeIf { it in counts } ?: 1
    fun quota(context: Context): Int = runCatching { context.getSharedPreferences("orbit", 0).getInt(QUOTA, 8) }.getOrDefault(8).takeIf { it in quotas } ?: 8
    fun setCount(context: Context, value: Int) { require(value in counts); check(context.getSharedPreferences("orbit", 0).edit().putInt(COUNT, value).commit()) }
    fun setQuota(context: Context, value: Int) { require(value in quotas); check(context.getSharedPreferences("orbit", 0).edit().putInt(QUOTA, value).commit()) }

    fun destinationAvailable(context: Context): Boolean = destination(context) != null

    private fun destination(context: Context): Uri? {
        val folder = context.getSharedPreferences("orbit", 0).getString("downloads.folder", "").orEmpty()
        val tree = runCatching { Uri.parse(folder) }.getOrNull() ?: return null
        return tree.takeIf { writable(context, it) }
    }

    private fun writable(context: Context, tree: Uri): Boolean =
        tree.toString() == LOCAL_DOWNLOAD_TREE || tree.scheme == "content" && context.contentResolver.persistedUriPermissions.any { permission ->
            permission.uri == tree && permission.isReadPermission && permission.isWritePermission
        }

    /** Reconnect previously saved files whose queue records were removed, without starting transfers. */
    suspend fun recoverSaved(context: Context, movieId: String, hashes: List<String>) {
        currentCoroutineContext().ensureActive()
        if (PortableMaintenance.running || !destinationAvailable(context)) return
        val tree = Uri.parse(context.getSharedPreferences("orbit", 0).getString("downloads.folder", ""))
        // Validate the durable journal before any discovery; never replace a damaged journal.
        TorrDownloadStore.recover(context)
        for (hash in hashes.map { it.lowercase(java.util.Locale.ROOT) }.distinct().take(10)) {
            currentCoroutineContext().ensureActive()
            if (PortableMaintenance.running) return
            val managed = runCatching { TorrDownloadGroups.hasRecord(context, tree, hash) }.getOrDefault(false)
            if (!managed) continue
            // Opening a card with a local prefix must work even when the server cannot respond.
            if (savedVideos(movieId, hash, TorrBackend.EXTERNAL).any { it.state != "done" }) continue
            // action=get reads the server's cached metadata. /stream would open the torrent and contact peers.
            val entry = try { TorrServerCatalog.status(hash, timeoutMs = 1000) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { continue }
            recoverEntry(context, movieId, entry)
        }
    }

    suspend fun recoverEntry(
        context: Context, movieId: String, entry: TorrCatalogEntry, backend: TorrBackend = TorrBackend.EXTERNAL,
    ) {
        currentCoroutineContext().ensureActive()
        // Older folder records identify the torrent but cannot prove which engine owned an orphan.
        if (backend == TorrBackend.BUNDLED) return
        if (PortableMaintenance.running || !destinationAvailable(context)) return
        val tree = Uri.parse(context.getSharedPreferences("orbit", 0).getString("downloads.folder", ""))
        TorrDownloadStore.recover(context)
        val existing = TorrDownloadStore.jobs.value.filter { it.tree == tree.toString() && it.hash.equals(entry.hash, true) }.map { it.index }.toSet()
        val files = entry.files.filter { TorrPlayback.isVideo(it.path) && it.size > 0 && it.id !in existing }.take(100)
        if (files.isEmpty()) return
        val coroutine = currentCoroutineContext()
        try {
            TorrDownloadDocuments.recoverCompletedFiles(context, tree, entry, files, movieId) {
                coroutine.ensureActive()
                if (PortableMaintenance.running || context.getSharedPreferences("orbit", 0).getString("downloads.folder", "") != tree.toString())
                    throw kotlinx.coroutines.CancellationException("Download discovery no longer active")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Missing or inaccessible folders are left untouched; playback still works.
        }
    }

    enum class Request { PREFETCH, PLAY_SELECTED, REUSE_ONLY, SAVE_OFFLINE }

    /** Only the save action promotes an existing prefetch to a user-selected download. */
    suspend fun start(
        context: Context,
        movieId: String,
        entry: TorrCatalogEntry,
        videos: List<TorrCatalogFile>,
        currentId: Int,
        backend: TorrBackend = TorrBackend.EXTERNAL,
        request: Request = Request.PREFETCH,
        resumedJobId: String? = null,
        canStart: () -> Boolean,
    ): TorrDownloadJob? {
        if (PortableMaintenance.running || !canStart()) return null
        val file = videos.singleOrNull { it.id == currentId && it.size > 0 && it in entry.files } ?: return null
        if (request != Request.PREFETCH) return startSelected(context, movieId, entry, file, backend, request, canStart)
        fun selected(tree: Uri) = singleMovieJob(
            matchingJobs(entry, file).filter { it.backend == backend && it.tree == tree.toString() }, movieId,
        )
        fun resumed(tree: Uri) = resumedJobId == null || selected(tree)?.let {
            it.id == resumedJobId && it.state in setOf("queued", "running", "finalizing", "done")
        } == true
        val (tree, freshJobs) = withContext(Dispatchers.IO) {
            if (PortableMaintenance.running) return@withContext null
            val tree = destination(context) ?: return@withContext null
            TorrDownloadStore.recover(context)
            if (!resumed(tree)) return@withContext null
            val jobs = if (count(context) > 0)
                prepare(context, movieId, tree, entry, videos, currentId, backend, includeCurrent = resumedJobId == null)
            else emptyList()
            tree to jobs
        } ?: return null
        if (PortableMaintenance.running || !canStart() || !resumed(tree) ||
            context.getSharedPreferences("orbit", 0).getString("downloads.folder", "") != tree.toString()) return null
        val pending = freshJobs.filter { it.state != "done" }
        if (pending.isNotEmpty() && count(context) > 0) {
            try {
                TorrDownloadActions.startMany(context, pending.map { it.id })
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The queue retains the file even if Android denies the foreground start.
            }
        }
        return selected(tree)
    }

    private fun matchingJobs(entry: TorrCatalogEntry, file: TorrCatalogFile): List<TorrDownloadJob> =
        TorrDownloadStore.jobs.value.filter {
            it.http == null && it.hash.equals(entry.hash, ignoreCase = true) &&
                it.index == file.id && it.total == file.size
        }

    private fun singleMovieJob(matches: List<TorrDownloadJob>, movieId: String): TorrDownloadJob? {
        val owned = matches.filter { it.prefetchMovieId == movieId }
        // A manually queued copy can be used when it is the only matching destination.
        return if (owned.isEmpty()) matches.singleOrNull()?.takeIf { it.prefetchMovieId.isBlank() }
        else owned.singleOrNull()
    }

    /** Recheck the live queue at HTTP handoff. Never enqueue or resume anything from this check. */
    fun activeBeforeStream(movieId: String, entry: TorrCatalogEntry, file: TorrCatalogFile): TorrDownloadJob? {
        if (PortableMaintenance.running || file.size <= 0 || file !in entry.files) return null
        val active = matchingJobs(entry, file).filter {
            it.state in setOf("queued", "running", "finalizing") && it.error != "video_invalid"
        }
        return singleMovieJob(active, movieId)
    }

    /** A former folder can still hold the active transfer or the user's finished manual copy. */
    fun existingExternalPlaybackJob(
        context: Context, movieId: String, entry: TorrCatalogEntry, file: TorrCatalogFile,
    ): TorrDownloadJob? {
        if (PortableMaintenance.running || !infoHash.matches(entry.hash) || file.id <= 0 || file.size <= 0 ||
            file !in entry.files || !TorrPlayback.isVideo(file.path)) return null
        val matches = matchingJobs(entry, file).filter { it.backend == TorrBackend.EXTERNAL }
        val currentFolder = destination(context)?.toString()
        if (currentFolder != null && singleMovieJob(matches.filter { it.tree == currentFolder }, movieId) != null) return null
        val only = matches.singleOrNull()?.takeUnless { it.error == "video_invalid" } ?: return null
        // The caller validates size and playable bytes before opening. A finished file needs no write grant.
        if (only.state == "done" && only.prefetchMovieId.isBlank()) return only
        return only.takeIf {
            (it.prefetchMovieId == movieId || it.prefetchMovieId.isBlank()) &&
                it.state in setOf("queued", "running", "finalizing") &&
                writable(context, Uri.parse(it.tree))
        }
    }

    /** Only the card's current source can supply a quick-play menu. Recheck each document at playback. */
    fun savedVideos(movieId: String, hash: String, backend: TorrBackend): List<TorrDownloadJob> {
        if (movieId.isBlank() || !infoHash.matches(hash) || PortableMaintenance.running) return emptyList()
        val matches = TorrDownloadStore.jobs.value.filter {
            it.backend == backend && it.http == null && it.hash.equals(hash, true) && it.index > 0
        }
        // A manual partial can belong to this torrent without having been created on the card.
        // Offer it only when the selected file has a single destination, never another card's job.
        val counts = matches.groupingBy { it.index }.eachCount()
        return matches.filter {
            if (it.state == "done") it.prefetchMovieId == movieId && it.total > 0 &&
                it.error != "video_invalid" && TorrPlayback.isVideo(it.finalName)
            else (it.prefetchMovieId == movieId || it.prefetchMovieId.isBlank() && counts[it.index] == 1) &&
                TorrLocalPlayback.eligible(it)
        }.sortedBy { it.index }
    }

    // A partial offline listing cannot establish the last episode of a season.
    fun consecutiveSavedVideos(saved: List<TorrDownloadJob>): Boolean =
        saved.zipWithNext().all { (a, b) -> b.index == a.index + 1 } &&
            orderedEpisodeFiles(saved.map { it.finalName }, allowSeasonChange = false)

    /** Resolve the tapped row from the journal, even if the torrent catalog is unavailable. */
    fun exactPlaybackJob(
        context: Context, movieId: String, hash: String, fileId: Int, backend: TorrBackend,
        jobId: String, fileSize: Long? = null, expected: TorrDownloadJob? = null,
    ): TorrDownloadJob? {
        if (PortableMaintenance.running || movieId.isBlank() || !infoHash.matches(hash) || fileId <= 0) return null
        val job = TorrDownloadStore.jobs.value.singleOrNull {
            it.id == jobId && it.http == null && it.backend == backend &&
                it.hash.equals(hash, ignoreCase = true) && it.index == fileId && it.total > 0 &&
                (fileSize == null || it.total == fileSize) && TorrPlayback.isVideo(it.finalName)
        } ?: return null
        if (expected != null && (job.offset < expected.offset || expected.copy(
                offset = job.offset, state = job.state, error = job.error, pinned = job.pinned,
            ) != job)) return null
        if (job.prefetchMovieId != movieId && (expected == null || job.prefetchMovieId.isNotBlank() ||
                job !in savedVideos(movieId, hash, backend))) return null
        return job.takeIf {
            it.error != "video_invalid" &&
                (it.state == "done" || runCatching { writable(context, Uri.parse(it.tree)) }.getOrDefault(false))
        }
    }

    private suspend fun startSelected(
        context: Context, movieId: String, entry: TorrCatalogEntry, file: TorrCatalogFile,
        backend: TorrBackend, request: Request, canStart: () -> Boolean,
    ): TorrDownloadJob? {
        if (!infoHash.matches(entry.hash) || file.id <= 0 || !TorrPlayback.isVideo(file.path)) return null
        if (request == Request.REUSE_ONLY && matchingJobs(entry, file).none { it.backend != backend }) return null
        val (job, freshFolder) = withContext(Dispatchers.IO) {
            if (PortableMaintenance.running) return@withContext null
            TorrDownloadStore.recover(context)
            val folder = destination(context)
            fun selectExisting(matches: List<TorrDownloadJob>): TorrDownloadJob? {
                val preferred = matches.filter { it.backend == backend }
                // Across engines, reuse only a single durable copy that belongs to this card or was queued manually.
                val existing = if (preferred.isEmpty()) matches.singleOrNull()
                    ?.takeIf { it.prefetchMovieId == movieId || it.prefetchMovieId.isBlank() }
                    else singleMovieJob(preferred.filter { it.tree == folder?.toString() }, movieId)
                        ?: singleMovieJob(preferred, movieId)
                existing ?: return null
                if (existing.error == "video_invalid") return null
                val tree = Uri.parse(existing.tree)
                if (existing.state != "done") return existing.takeIf { writable(context, tree) }
                if (existing.backend == backend) return existing
                val document = Uri.parse(existing.document)
                return existing.takeIf {
                    existing.tree == LOCAL_DOWNLOAD_TREE || context.contentResolver.persistedUriPermissions.any { grant ->
                        grant.isReadPermission && (grant.uri == tree || grant.uri == document)
                    }
                }
            }
            val matches = matchingJobs(entry, file)
            if (matches.isNotEmpty()) {
                val existing = selectExisting(matches) ?: return@withContext null
                return@withContext existing to null
            }
            if (request == Request.REUSE_ONLY) return@withContext null
            val tree = folder ?: return@withContext null
            val fresh = prepare(context, movieId, tree, entry, listOf(file), file.id, backend, ensureSelected = true)
                .singleOrNull()
            if (fresh != null) return@withContext fresh to tree.toString()
            val existing = selectExisting(matchingJobs(entry, file)) ?: return@withContext null
            existing to null
        } ?: return null
        if (PortableMaintenance.running || !canStart() ||
            freshFolder != null && destination(context)?.toString() != freshFolder) return null
        val current = if (request == Request.SAVE_OFFLINE && !job.pinned && job.prefetchMovieId == movieId && job.state != "done") {
            withContext(Dispatchers.IO) { TorrDownloadStore.pinEpisode(context, job, movieId) }
        } else TorrDownloadStore.jobs.value.firstOrNull { it.id == job.id }
        if (current == null || PortableMaintenance.running || !canStart()) return null
        if (current.error == "video_invalid") return null
        // A queued job already has a worker or a recovery hold. Keep its wait reason intact.
        if (current.state in setOf("paused", "error")) {
            try {
                TorrDownloadActions.startMany(context, listOf(current.id))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return null
            }
        }
        return TorrDownloadStore.jobs.value.firstOrNull { it.id == job.id && it.state in setOf("queued", "running", "finalizing", "done") }
    }

    /** Called by the already-running foreground worker after one offline episode completes. */
    suspend fun continueAfter(context: Context, completed: TorrDownloadJob) {
        if (completed.prefetchMovieId.isBlank() || count(context) == 0 || PortableMaintenance.running) return
        val current = TorrDownloadStore.jobs.value.firstOrNull { it.id == completed.id && it.state == "done" } ?: return
        val folder = context.getSharedPreferences("orbit", 0).getString("downloads.folder", "").orEmpty()
        if (folder != current.tree) return
        val tree = Uri.parse(folder)
        if (!writable(context, tree)) return
        val entry = withDownloadTorrServer(context, current.backend) { port, authorize ->
            TorrServerCatalog.loadFiles(current.hash, port, authorize = authorize)
        }
        val videos = entry.files.filter { TorrPlayback.isVideo(it.path) }
        // Re-check preferences and the finished record after the network request.
        if (count(context) == 0 || PortableMaintenance.running || destination(context) != tree ||
            TorrDownloadStore.jobs.value.none { it.id == current.id && it.state == "done" }) return
        val jobs = prepare(context, current.prefetchMovieId, tree, entry, videos, current.index, current.backend)
        val pending = jobs.filter { it.state != "done" }
        if (pending.isNotEmpty()) TorrDownloadStore.queue(context, pending.map { it.id })
    }

    /** Refill a queue stopped by its space limit when the user deletes a saved episode. */
    suspend fun refillAfterDelete(context: Context, removed: TorrDownloadJob, canStart: () -> Boolean) {
        if (removed.prefetchMovieId.isBlank() || count(context) == 0 || PortableMaintenance.running) return
        val folder = context.getSharedPreferences("orbit", 0).getString("downloads.folder", "").orEmpty()
        if (folder != removed.tree) return
        val tree = Uri.parse(folder)
        if (!writable(context, tree)) return
        val jobs = withContext(Dispatchers.IO) {
            val related = TorrDownloadStore.jobs.value.filter {
                it.prefetchMovieId == removed.prefetchMovieId && it.backend == removed.backend && it.hash.equals(removed.hash, true)
            }
            if (related.any { it.state in setOf("running", "queued", "paused", "error", "finalizing") }) return@withContext emptyList()
            val entry = withDownloadTorrServer(context, removed.backend) { port, authorize ->
                TorrServerCatalog.loadFiles(removed.hash, port, authorize = authorize)
            }
            if (count(context) == 0 || PortableMaintenance.running || destination(context) != tree) return@withContext emptyList()
            val videos = entry.files.filter { TorrPlayback.isVideo(it.path) }
            if (!orderedEpisodeFiles(videos.map { it.path })) return@withContext emptyList()
            val anchors = (related.filter { it.state == "done" }.map { it.index } + removed.index).toSet()
            val anchor = videos.lastOrNull { it.id in anchors } ?: return@withContext emptyList()
            prepare(context, removed.prefetchMovieId, tree, entry, videos, anchor.id, removed.backend)
        }
        val pending = jobs.filter { it.state != "done" }
        if (pending.isNotEmpty() && canStart() && count(context) > 0 && destination(context) == tree) {
            TorrDownloadActions.startMany(context, pending.map { it.id })
        }
    }

    @Synchronized private fun prepare(
        context: Context, movieId: String, tree: Uri, entry: TorrCatalogEntry, videos: List<TorrCatalogFile>,
        currentId: Int, backend: TorrBackend, includeCurrent: Boolean = false, ensureSelected: Boolean = false,
    ): List<TorrDownloadJob> {
        TorrDownloadStore.recover(context)
        val existing = TorrDownloadStore.jobs.value
        // One worker serves the whole queue. Never give it the next episode while the
        // selected one is still waiting for the user to confirm Resume in the dialog.
        if (includeCurrent && existing.any {
                it.http == null && it.hash.equals(entry.hash, true) && it.index == currentId &&
                    (it.state == "paused" || it.state == "error")
            }) return emptyList()
        // Files the user saved explicitly do not consume the automatic prefetch allowance.
        val used = existing.filter { it.prefetchMovieId.isNotBlank() && !it.pinned }.fold(0L) { sum, job ->
            if (Long.MAX_VALUE - sum < job.total) Long.MAX_VALUE else sum + job.total
        }
        val reserve = TorrDownloadSpace.read(context).toLong() * 1024 * 1024
        val cap = quota(context).toLong() * 1024 * 1024 * 1024
        val episodes = videos.map { PrefetchEpisode(it.id, it.path, it.size) }
        // Shared group paths must not create duplicate physical copies for the other engine.
        val existingIds = existing.filter { it.hash.equals(entry.hash, true) }.map { it.index }.toSet()
        val candidates = if (ensureSelected) {
            // The user chose this exact file; the automatic-series quota does not apply, free space is checked below.
            listOfNotNull(episodes.singleOrNull { it.id == currentId && it.id !in existingIds && it.bytes > 0 })
        } else planEpisodePrefetch(episodes, currentId, count(context), existingIds,
            Long.MAX_VALUE, reserve, cap, used, includeCurrent)
        // Bytes still owed to downloads that are actually progressing in this folder are already spoken for;
        // paused jobs stay under the user's control and do not block new files.
        val owed = existing.filter { it.tree == tree.toString() && it.state in setOf("queued", "running", "finalizing") }
            .fold(0L) { sum, job -> val left = (job.total - job.offset).coerceAtLeast(0); if (Long.MAX_VALUE - sum < left) Long.MAX_VALUE else sum + left }
        val prepared = mutableListOf<TorrDownloadJob>()
        for (candidate in candidates) {
            val file = videos.first { it.id == candidate.id }
            val job = try { TorrDownloadDocuments.enqueue(context, tree, entry, file, movieId, backend, pinned = ensureSelected) }
                catch (_: TorrDownloadDestinationExists) {
                    if (backend == TorrBackend.BUNDLED) break
                    try { TorrDownloadDocuments.recoverCompleted(context, tree, entry, file, movieId, pinned = ensureSelected) }
                    catch (_: Exception) { break }
                } catch (_: Exception) { break }
            if (job.state == "done") { prepared += job; continue }
            val enough = runCatching {
                TorrSafTarget.open(context.contentResolver, Uri.parse(job.document)).use { target ->
                    val free = target.availableBytes()
                    val pending = prepared.filter { it.state != "done" }.fold(0L) { sum, it -> if (Long.MAX_VALUE - sum < it.total) Long.MAX_VALUE else sum + it.total }
                    // Subtract step by step so huge totals cannot overflow into a positive budget.
                    var budget = free - reserve
                    free >= reserve && owed <= budget && run { budget -= owed; pending <= budget } && candidate.bytes <= budget - pending
                }
            }.getOrDefault(false)
            if (!enough) { runCatching { TorrDownloadDocuments.discard(context, job.id) }; break }
            prepared += job
        }
        return prepared
    }

    fun savedStatus(context: Context, job: TorrDownloadJob, checkActive: () -> Unit = {}): SavedVideoIntegrity.Result {
        if (job.state != "done") return SavedVideoIntegrity.Result.UNAVAILABLE
        checkActive()
        return try {
            val uri = Uri.parse(job.document)
            val resolver = context.contentResolver
            val size = resolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
            } ?: -1L
            checkActive()
            when {
                size < 0 -> SavedVideoIntegrity.Result.UNAVAILABLE
                size != job.total -> SavedVideoIntegrity.Result.INVALID
                TorrPlayback.isVideo(job.finalName) -> SavedVideoIntegrity.check(resolver, uri, job.finalName, size, checkActive)
                resolver.openAssetFileDescriptor(uri, "r")?.use { true } == true -> SavedVideoIntegrity.Result.VALID
                else -> SavedVideoIntegrity.Result.UNAVAILABLE
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            checkActive()
            SavedVideoIntegrity.Result.UNAVAILABLE
        }
    }

    fun playable(context: Context, job: TorrDownloadJob): Boolean =
        savedStatus(context, job) == SavedVideoIntegrity.Result.VALID
}
