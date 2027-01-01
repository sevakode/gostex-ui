package tv.orbit.shield

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private class MovieNavigation : ViewModel() {
    var initialized = false
    var page by mutableStateOf("saved")
    var selected by mutableStateOf<MovieCatalogItem?>(null)
    var results by mutableStateOf<List<MovieCatalogItem>>(emptyList())
    var query by mutableStateOf("")
    var pendingEpisodeDelete: TorrDownloadJob? = null
    var searchCompleted by mutableStateOf(false)
    var detailFromSearch = false
}

private fun SavedMovie.catalogItem() =
    MovieCatalogItem(id, title, year, poster, durationSeconds = durationSeconds, mediaType = mediaType)

/** Film metadata and user-owned sources; streaming is delegated to an installed player. */
class MovieLibraryActivity : ComponentActivity() {
    private val videoPlayer = VideoPlayerChooser(this) { emulatorInstall }
    private val navigation by viewModels<MovieNavigation> { viewModelFactory { initializer { MovieNavigation() } } }
    private val selected get() = navigation.selected
    private var saved by mutableStateOf<List<SavedMovie>>(emptyList())
    private var discoverSavedSources by mutableStateOf(false)
    private var sources by mutableStateOf<List<MovieStreamOption>>(emptyList())
    private var addons by mutableStateOf<List<ConfiguredMovieAddon>>(emptyList())
    private var error by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var progressMessage by mutableStateOf("")
    private var searchedSources by mutableStateOf(false)
    private var sourceEpisode by mutableStateOf<MovieEpisode?>(null)
    private var missingTorrent by mutableStateOf<MovieTorrentRef?>(null)
    private var readFailed = false
    private var requestGeneration = 0L
    private var torrentPlaybackGeneration: Long? = null
    private var sourceLookupJob: Job? = null
    private var bufferDialog by mutableStateOf<AlertDialog?>(null)
    private var lastPreparedMovie by mutableStateOf<String?>(null)
    private var lastPreparedTorrent by mutableStateOf<MovieTorrentRef?>(null)
    private var lastPreparedFileId by mutableStateOf<Int?>(null)
    private var sourceRemovalVersion by mutableIntStateOf(0)
    private var pendingFileId: String? = null
    private var pendingRestoreTorrent: MovieTorrentRef? = null
    private var pendingSourceSwitch: SourceSwitchRequest? = null
    private var sourceSwitchFocus by mutableStateOf<SourceSwitchRequest?>(null)
    private var pendingTorrent: MovieTorrentRef? = null
    private var pendingTorrentTitle: String = ""

    private val torrentPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = pendingFileId.also { pendingFileId = null }
        val restore = pendingRestoreTorrent.also { pendingRestoreTorrent = null }
        val sourceSwitch = pendingSourceSwitch.also { pendingSourceSwitch = null }
        val uri = result.data?.data
        if (sourceSwitch != null) {
            if (result.resultCode == RESULT_OK && uri != null) switchTorrentSource(sourceSwitch, uri)
            return@registerForActivityResult
        }
        if (id != null && uri != null) {
            if (restore != null) {
                restoreTorrentFile(id, restore, uri)
                return@registerForActivityResult
            }
            val flags = result.data?.flags ?: 0
            val accepted = runCatching {
                contentResolver.takePersistableUriPermission(uri, flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val movie = saved.first { it.id == id }
                val source = MovieSource(uri.lastPathSegment?.substringAfterLast('/')?.takeLast(120) ?: "Torrent", uri.toString())
                check(MovieLibraryStore.save(this, movie.copy(sources = movie.sources.filterNot { it.uri == source.uri } + source)))
                refresh()
            }.isSuccess
            if (!accepted) toast(R.string.movies_file_error)
        }
    }

    private data class SourceSwitchRequest(val movieId: String, val source: MovieSource)

    private data class BundledFolderRequest(
        val movieId: String,
        val torrent: MovieTorrentRef,
        val fileId: Int,
        val choosePlayer: Boolean,
    )

    private var pendingBundledFolder: BundledFolderRequest? = null
    private val bundledFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val request = pendingBundledFolder.also { pendingBundledFolder = null }
        if (uri == null || request == null || busy || PortableMaintenance.running ||
            request.movieId != selected?.id) return@registerForActivityResult
        try {
            require(uri.scheme == "content")
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            check(getSharedPreferences("orbit", MODE_PRIVATE).edit().putString("downloads.folder", uri.toString()).commit())
        } catch (_: Exception) {
            error = getString(R.string.torr_folder_access_failed)
            return@registerForActivityResult
        }
        prepareTorrent(Uri.parse(request.torrent.uri), null, request.choosePlayer, null, exactFileId = request.fileId)
    }

    private fun chooseBundledFolder(movieId: String, torrent: MovieTorrentRef, fileId: Int, choosePlayer: Boolean) {
        if (pendingBundledFolder != null || PortableMaintenance.running || selected?.id != movieId) return
        if (!canOpenFolderPicker(report = false)) {
            val generation = requestGeneration
            chooseLocalDownloads(current = { generation == requestGeneration && !busy && selected?.id == movieId }) {
                prepareTorrent(Uri.parse(torrent.uri), null, choosePlayer, null, exactFileId = fileId)
            }
            return
        }
        AlertDialog.Builder(this)
            .setMessage(R.string.movies_bundled_folder)
            .setPositiveButton(R.string.torr_download_choose_folder) { _, _ ->
                if (selected?.id == movieId && !PortableMaintenance.running) {
                    pendingBundledFolder = BundledFolderRequest(movieId, torrent, fileId, choosePlayer)
                    runCatching { bundledFolderPicker.launch(null) }.onFailure {
                        pendingBundledFolder = null
                        error = getString(R.string.torr_folder_access_failed)
                    }
                }
            }
            .setNegativeButton(R.string.movies_cancel, null)
            .show()
    }

    // Saved episodes only need read access to the folder recorded in the download journal.
    private var folderReadGrants by mutableStateOf<Set<TorrDownloadFolderAccess.Identity>?>(null)
    private var folderSnapshotGeneration = 0
    private var folderAccessRequest: ArrayList<String>? = null
    private var folderAccessBusy by mutableStateOf(false)
    private var folderAccessReturnFocus by mutableStateOf<String?>(null)
    private var playerReturnFocus by mutableStateOf<String?>(null)
    private var deleteFolderReturnFocus by mutableStateOf<String?>(null)

    private val folderAccessPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val saved = folderAccessRequest
        folderAccessRequest = null
        val request = saved?.takeIf { it.size == 5 }
            ?.let { TorrDownloadFolderAccess.Request(it[0], it[1], it[2], it[3], it[4]) }
        folderAccessBusy = true
        ++folderSnapshotGeneration
        lifecycleScope.launch {
            try {
                val ready = TorrDownloadStartup.prepare(applicationContext)
                val result = withContext(Dispatchers.IO) {
                    // Re-read the journal so a job changed while the picker was open is rejected as stale.
                    val current = if (ready && !PortableMaintenance.running) TorrDownloadStore.jobs.value
                        .firstOrNull { it.id == request?.id }?.let(::folderAccessRequestFor) else null
                    TorrDownloadFolderAccess.restore(contentResolver, request, current, uri)
                }
                ++folderSnapshotGeneration
                folderReadGrants = result.readGrants
                when (result.outcome) {
                    TorrDownloadFolderAccess.Outcome.RESTORED -> toast(R.string.movie_folder_access_restored)
                    TorrDownloadFolderAccess.Outcome.CANCELLED -> toast(R.string.torr_folder_access_cancelled)
                    TorrDownloadFolderAccess.Outcome.DIFFERENT_FOLDER -> error = getString(R.string.torr_folder_access_different)
                    TorrDownloadFolderAccess.Outcome.STALE -> error = getString(R.string.movie_folder_access_stale)
                    TorrDownloadFolderAccess.Outcome.UNAVAILABLE -> error = getString(R.string.torr_folder_access_failed)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { error = getString(R.string.torr_folder_access_failed) }
            finally {
                folderAccessBusy = false
                folderAccessReturnFocus = request?.id
            }
        }
    }

    private fun folderAccessRequestFor(job: TorrDownloadJob) =
        TorrDownloadFolderAccess.Request(job.id, job.tree, job.document, job.state, job.error)

    private fun needsFolderAccess(job: TorrDownloadJob) =
        TorrDownloadFolderAccess.needsRestore(job.state, job.error, job.tree, null, folderReadGrants)

    /** Reads only the persisted permission list; a failed read stays unknown rather than "missing". */
    private fun refreshFolderGrants() {
        val generation = ++folderSnapshotGeneration
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { TorrDownloadFolderAccess.snapshotGrants(contentResolver) }
            if (generation == folderSnapshotGeneration) folderReadGrants = snapshot?.read
        }
    }

    /** Regrants only the recorded folder; the job, the file and the default download folder stay unchanged. */
    private fun restoreFolderAccess(job: TorrDownloadJob) {
        if (folderAccessBusy || folderAccessRequest != null || PortableMaintenance.running || !needsFolderAccess(job)) return
        error = "" // a message from an earlier attempt must not outlive a new one
        if (!canOpenFolderPicker()) return
        folderAccessRequest = arrayListOf(job.id, job.tree, job.document, job.state, job.error)
        try { folderAccessPicker.launch(Uri.parse(job.tree)) }
        catch (_: Exception) {
            folderAccessRequest = null
            folderAccessReturnFocus = job.id
            error = getString(R.string.document_picker_unavailable)
        }
    }

    private fun canOpenFolderPicker(report: Boolean = true): Boolean {
        val resolved = runCatching { packageManager.resolveActivity(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo }.getOrNull()
        if (resolved != null && resolved.enabled && resolved.applicationInfo.enabled &&
            resolved.packageName != "com.android.tv.frameworkpackagestubs" &&
            resolved.packageName != "com.google.android.tv.frameworkpackagestubs") return true
        if (report) error = getString(R.string.document_picker_unavailable)
        return false
    }

    private val episodeDeletePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val expected = navigation.pendingEpisodeDelete ?: return@registerForActivityResult
        navigation.pendingEpisodeDelete = null
        lifecycleScope.launch {
            lifecycle.withResumed {
                deleteFolderReturnFocus = expected.id
                val original = TorrDownloadFolderAccess.identity(expected.tree)
                when {
                    uri == null -> Unit
                    !canDeleteEpisode(expected) -> error = getString(R.string.movie_folder_access_stale)
                    original == null || original != TorrDownloadFolderAccess.identity(uri.toString()) ->
                        error = getString(R.string.torr_folder_access_different)
                    !hasEpisodeDeleteAccess(expected) -> error = getString(R.string.prefetch_delete_folder_read_only)
                    // Use the temporary grant from DocumentsUI. The user's saved read access stays read-only.
                    else -> confirmEpisodeDeletion(expected)
                }
            }
        }
    }

    private fun canDeleteEpisode(job: TorrDownloadJob): Boolean = !PortableMaintenance.running &&
        navigation.page == "detail" && selected?.id == job.prefetchMovieId && job.state == "done" &&
        TorrDownloadStore.jobs.value.any { it == job }

    private fun hasEpisodeDeleteAccess(job: TorrDownloadJob): Boolean = job.tree == LOCAL_DOWNLOAD_TREE || checkUriPermission(
        Uri.parse(job.document), android.os.Process.myPid(), android.os.Process.myUid(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun requestEpisodeDeletion(job: TorrDownloadJob) {
        if (folderAccessBusy || folderAccessRequest != null || navigation.pendingEpisodeDelete != null ||
            !canDeleteEpisode(job)) return
        error = ""
        if (hasEpisodeDeleteAccess(job)) {
            confirmEpisodeDeletion(job)
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.prefetch_delete)
            .setMessage(getString(R.string.prefetch_delete_folder_hint, job.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.prefetch_delete_choose_folder) { _, _ ->
                if (!canDeleteEpisode(job)) {
                    error = getString(R.string.movie_folder_access_stale)
                } else if (canOpenFolderPicker()) {
                    navigation.pendingEpisodeDelete = job
                    try { episodeDeletePicker.launch(Uri.parse(job.tree)) }
                    catch (_: Exception) {
                        navigation.pendingEpisodeDelete = null
                        deleteFolderReturnFocus = job.id
                        error = getString(R.string.document_picker_unavailable)
                    }
                }
            }.show()
    }

    private fun confirmEpisodeDeletion(job: TorrDownloadJob) {
        val dialog = AlertDialog.Builder(this).setTitle(R.string.prefetch_delete)
            .setMessage(getString(R.string.prefetch_delete_confirm, job.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.prefetch_delete) { _, _ ->
                if (!canDeleteEpisode(job)) {
                    error = getString(R.string.movie_folder_access_stale)
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val removed = withContext(Dispatchers.IO) {
                        runCatching { TorrDownloadDocuments.deletePrefetch(this@MovieLibraryActivity, job) }.isSuccess
                    }
                    if (!removed) {
                        toast(R.string.prefetch_delete_failed)
                        return@launch
                    }
                    try {
                        TorrPrefetch.refillAfterDelete(this@MovieLibraryActivity, job) {
                            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                        }
                    }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Deletion succeeded; refill can be retried on playback. */ }
                }
            }.create()
        dialog.setOnDismissListener { deleteFolderReturnFocus = job.id }
        dialog.show()
    }

    private val emulatorInstall: EmulatorInstall = EmulatorInstall(this, updateNotice = { message ->
        if (!videoPlayer.isOpen && message.isNotBlank()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    })

    override fun attachBaseContext(base: Context) { super.attachBaseContext(Language.context(base)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        emulatorInstall.restore(savedInstanceState)
        if (!PortableRestoreStartup.ready || PortableMaintenance.running) { finish(); return }
        lifecycleScope.launch { TorrDownloadStartup.prepare(applicationContext) }
        refresh()
        pendingFileId = savedInstanceState?.getString(STATE_PENDING_FILE_ID)
        pendingRestoreTorrent = savedInstanceState?.getString(STATE_PENDING_RESTORE_SOURCE)?.let(MovieTorrentRef::parse)
            ?: savedInstanceState?.getString(STATE_PENDING_RESTORE_HASH)?.let { MovieTorrentRef.parse("torrserver://$it") }
        pendingSourceSwitch = savedInstanceState?.getBundle(STATE_SOURCE_SWITCH)?.let { state ->
            val movieId = state.getString(EXTRA_MOVIE_ID) ?: return@let null
            val uri = state.getString("uri")?.takeIf { MovieTorrentRef.parse(it) != null } ?: return@let null
            SourceSwitchRequest(movieId, MovieSource(state.getString("label").orEmpty(), uri,
                state.getInt("fileIndex", -1).takeIf { it >= 0 },
                state.getLong("sizeBytes", -1).takeIf { it > 0 }, state.getString("filenameHint")))
        }
        pendingBundledFolder = savedInstanceState?.getBundle(STATE_BUNDLED_FOLDER)?.let { state ->
            val movieId = state.getString(EXTRA_MOVIE_ID)?.takeIf { it.isNotBlank() && it.length <= 256 }
            val torrent = state.getString("source")?.let(MovieTorrentRef::parse)?.takeIf { it.backend == TorrBackend.BUNDLED }
            val fileId = state.getInt("fileId")
            if (movieId != null && torrent != null && fileId > 0)
                BundledFolderRequest(movieId, torrent, fileId, state.getBoolean("choosePlayer")) else null
        }
        folderAccessRequest = savedInstanceState?.getStringArrayList(STATE_FOLDER_ACCESS_REQUEST)?.takeIf { it.size == 5 }
        folderAccessReturnFocus = savedInstanceState?.getString(STATE_FOLDER_ACCESS_FOCUS)?.takeIf { it.isNotBlank() && it.length <= 256 }
        lastPreparedFileId = savedInstanceState?.getInt("buffer.file")?.takeIf { it > 0 }
        lastPreparedMovie = savedInstanceState?.getString("buffer.movie")
        lastPreparedTorrent = savedInstanceState?.getString("buffer.source")?.let(MovieTorrentRef::parse)
            ?: savedInstanceState?.getString("buffer.hash")?.let { MovieTorrentRef.parse("torrserver://$it") }
        val hash = if (savedInstanceState == null) intent.getStringExtra(EXTRA_TORRENT_HASH) else savedInstanceState.getString(EXTRA_TORRENT_HASH)
        val engine = if (savedInstanceState == null) intent.getStringExtra(EXTRA_TORRENT_BACKEND)
            else savedInstanceState.getString(EXTRA_TORRENT_BACKEND)
        val backend = if (engine == null) TorrBackend.EXTERNAL else TorrBackend.entries.firstOrNull { it.wireName == engine }
        pendingTorrent = hash?.takeIf { it.matches(Regex("(?i)[0-9a-f]{40}")) }
            ?.let { value -> backend?.let { MovieTorrentRef(value.lowercase(java.util.Locale.ROOT), it) } }
        val title = if (savedInstanceState == null) intent.getStringExtra(EXTRA_TORRENT_TITLE) else savedInstanceState.getString(EXTRA_TORRENT_TITLE)
        pendingTorrentTitle = title.orEmpty().take(256)
        if (savedInstanceState == null) {
            // Prepare an editable title locally. Only an explicit search contacts the catalog.
            if (pendingTorrent != null) navigation.query = TorrentArtworkPolicy.query(pendingTorrentTitle).take(150)
            val id = intent.getStringExtra(EXTRA_MOVIE_ID)
            saved.firstOrNull { it.id == id }?.let { openMovie(it.catalogItem()) }
        } else {
            restoreNavigation(savedInstanceState)
        }
        navigation.initialized = true
        setContent { MovieScreen(); videoPlayer.Render() }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_PLAY_SINGLE, false)) {
            selected?.id?.let { id ->
                val sources = saved.firstOrNull { it.id == id }?.sources.orEmpty()
                val preferred = preferredAceSource(id)
                val aceSource = sources.singleOrNull { it.uri == preferred && canDefaultToAce(it) }
                if (aceSource != null) openTorrentInAce(aceSource)
                else sources.singleOrNull()?.let { play(it, quickLaunch = true) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Permissions can be revoked in system settings while the library is in the background.
        refreshFolderGrants()
    }

    override fun onStop() {
        bufferDialog?.dismiss()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        emulatorInstall.save(outState)
        outState.putString(STATE_PAGE, navigation.page)
        outState.putString(STATE_QUERY, navigation.query)
        if (navigation.page == "detail") {
            outState.putString(STATE_SAVED_MOVIE_ID, selected?.id?.takeIf { id -> saved.any { it.id == id } })
        }
        outState.putString(STATE_PENDING_FILE_ID, pendingFileId)
        outState.putString(STATE_PENDING_RESTORE_SOURCE, pendingRestoreTorrent?.uri)
        pendingSourceSwitch?.let { request ->
            outState.putBundle(STATE_SOURCE_SWITCH, Bundle().apply {
                putString(EXTRA_MOVIE_ID, request.movieId)
                putString("uri", request.source.uri)
                putString("label", request.source.label)
                request.source.fileIndex?.let { putInt("fileIndex", it) }
                request.source.sizeBytes?.let { putLong("sizeBytes", it) }
                putString("filenameHint", request.source.filenameHint)
            })
        }
        pendingBundledFolder?.let { request ->
            outState.putBundle(STATE_BUNDLED_FOLDER, Bundle().apply {
                putString(EXTRA_MOVIE_ID, request.movieId)
                putString("source", request.torrent.uri)
                putInt("fileId", request.fileId)
                putBoolean("choosePlayer", request.choosePlayer)
            })
        }
        outState.putStringArrayList(STATE_FOLDER_ACCESS_REQUEST, folderAccessRequest)
        outState.putString(STATE_FOLDER_ACCESS_FOCUS, folderAccessReturnFocus)
        outState.putString("buffer.movie", lastPreparedMovie)
        lastPreparedFileId?.let { outState.putInt("buffer.file", it) }
        outState.putString("buffer.source", lastPreparedTorrent?.uri)
        outState.putString(EXTRA_TORRENT_HASH, pendingTorrent?.hash)
        outState.putString(EXTRA_TORRENT_BACKEND, pendingTorrent?.backend?.wireName)
        outState.putString(EXTRA_TORRENT_TITLE, pendingTorrentTitle)
        super.onSaveInstanceState(outState)
    }

    private fun restoreNavigation(state: Bundle) {
        val savedId = state.getString(STATE_SAVED_MOVIE_ID)?.takeIf { it.isNotBlank() && it.length <= 256 }
        val movie = savedId?.let { id -> saved.firstOrNull { it.id == id } }
        // The ViewModel retains catalog metadata across size changes. A new process restores only
        // the saved collection entry or a search that the user can explicitly submit again.
        if (navigation.initialized) {
            if (navigation.page == "detail" && savedId != null) {
                val previous = selected
                navigation.selected = movie?.catalogItem()?.let { current ->
                    val description = previous?.takeIf { it.id == current.id && it.mediaType == current.mediaType }
                        ?.description.orEmpty()
                    current.copy(description = description)
                }
                if (movie == null) navigation.page = "saved"
            }
            return
        }
        navigation.query = state.getString(STATE_QUERY).orEmpty().trim().take(150)
        navigation.page = when (state.getString(STATE_PAGE)) {
            "addons" -> "addons"
            "results" -> if (navigation.query.isNotEmpty()) "results" else "saved"
            "detail" -> if (movie != null) "detail" else "saved"
            else -> "saved"
        }
        if (navigation.page == "detail") navigation.selected = movie?.catalogItem()
    }

    companion object {
        private const val STATE_PENDING_FILE_ID = "pending_file_id"
        private const val STATE_PENDING_RESTORE_HASH = "pending_restore_hash"
        private const val STATE_PENDING_RESTORE_SOURCE = "pending_restore_source"
        private const val STATE_SOURCE_SWITCH = "media.source_switch"
        private const val STATE_BUNDLED_FOLDER = "media.bundled_folder"
        private const val STATE_FOLDER_ACCESS_REQUEST = "media.folder_access_request"
        private const val STATE_FOLDER_ACCESS_FOCUS = "media.folder_access_focus"
        private const val STATE_PAGE = "media.page"
        private const val STATE_QUERY = "media.query"
        private const val STATE_SAVED_MOVIE_ID = "media.saved_movie_id"
        internal const val EXTRA_MOVIE_ID = "movie_id"
        internal const val EXTRA_PLAY_SINGLE = "play_single"
        internal const val EXTRA_TORRENT_HASH = "torrent_hash"
        internal const val EXTRA_TORRENT_TITLE = "torrent_title"
        internal const val EXTRA_ORDERED_SERIES = "torrent_ordered_series"
        internal const val EXTRA_TORRENT_BACKEND = "torrent_backend"
    }

    private fun toast(resource: Int) = Toast.makeText(this, resource, Toast.LENGTH_LONG).show()
    private fun refresh() {
        val library = runCatching { MovieLibraryStore.read(this) }
        val available = runCatching { MovieAddonPreferences.read(this) }
        readFailed = library.isFailure || available.isFailure
        if (library.isSuccess) saved = library.getOrThrow()
        if (available.isSuccess) addons = available.getOrThrow()
        if (readFailed) error = getString(R.string.movies_corrupt)
    }

    private fun input(title: Int, hint: Int, initialValue: String = "", onSubmit: (String) -> Unit) {
        val field = EditText(this).apply {
            setSingleLine(true)
            setHint(hint)
            if (initialValue.isNotEmpty()) {
                setText(initialValue)
                setSelection(length())
            }
        }
        AlertDialog.Builder(this).setTitle(title).setView(field)
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(if (title == R.string.movies_search) R.string.movies_search else R.string.movies_add) { _, _ ->
                onSubmit(field.text.toString())
            }.show()
    }

    private fun search() = input(R.string.movies_search, R.string.movies_search, navigation.query, ::searchFor)

    private fun searchFor(input: String) {
        val query = input.trim().take(150)
        if (query.isEmpty()) return
        stopSourceLookup()
        val generation = ++requestGeneration
        navigation.query = query
        navigation.results = emptyList()
        navigation.searchCompleted = false
        navigation.page = "results"
        busy = true; progressMessage = ""; error = ""
        lifecycleScope.launch {
            val fetched = withContext(Dispatchers.IO) { runCatching {
                val films = runCatching { MovieCatalogClient.search(query, type = "movie") }
                val series = runCatching { MovieCatalogClient.search(query, type = "series") }
                if (films.isFailure && series.isFailure) throw java.io.IOException("Catalog unavailable")
                val term = TorrentArtworkPolicy.normalized(query)
                (films.getOrDefault(emptyList()) + series.getOrDefault(emptyList())).distinctBy { it.mediaType to it.id }
                    .sortedBy { item ->
                        val title = TorrentArtworkPolicy.normalized(item.title)
                        when { title == term -> 0; title.startsWith(term) -> 1; term in title -> 2; else -> 3 }
                    }
            } }
            if (generation != requestGeneration || isFinishing) return@launch
            busy = false
            if (fetched.isSuccess) {
                navigation.results = fetched.getOrThrow()
                navigation.searchCompleted = true
            } else error = getString(R.string.movies_catalog_unavailable)
        }
    }

    private fun openMovie(item: MovieCatalogItem) {
        stopSourceLookup()
        val generation = ++requestGeneration
        navigation.detailFromSearch = navigation.page == "results"
        navigation.page = "detail"
        navigation.selected = item
        discoverSavedSources = true
        sources = emptyList(); error = ""; searchedSources = false; sourceEpisode = null; missingTorrent = null
        if (!item.id.matches(Regex("tt[0-9]{1,16}"))) return
        lifecycleScope.launch {
            val details = withContext(Dispatchers.IO) { runCatching { MovieCatalogClient.details(item.id, type = item.mediaType) } }
            if (generation == requestGeneration && selected?.id == item.id && details.isSuccess) navigation.selected = details.getOrThrow()
        }
    }

    private fun saveSelected(): SavedMovie? {
        if (readFailed) { toast(R.string.movies_corrupt); return null }
        val movie = selected ?: return null
        val old = saved.firstOrNull { it.id == movie.id }
        val updated = SavedMovie(movie.id, movie.title, movie.year, movie.poster ?: old?.poster,
            old?.sources.orEmpty(), movie.durationSeconds ?: old?.durationSeconds, movie.mediaType)
        return if (runCatching { MovieLibraryStore.save(this, updated) }.getOrDefault(false)) {
            refresh(); updated
        } else { toast(R.string.movies_source_failed); null }
    }

    private fun attachPendingTorrent() {
        val torrent = pendingTorrent ?: return
        val item = selected ?: return
        if (readFailed) { toast(R.string.movies_corrupt); return }
        val previous = saved.firstOrNull { it.id == item.id }
        val uri = torrent.uri
        val source = MovieSource(pendingTorrentTitle.ifBlank { getString(R.string.movies_torrent_source) }.take(256), uri)
        val updated = SavedMovie(item.id, item.title, item.year, item.poster ?: previous?.poster,
            previous?.sources.orEmpty().filterNot { it.uri.equals(uri, ignoreCase = true) } + source,
            item.durationSeconds ?: previous?.durationSeconds, item.mediaType)
        if (runCatching { MovieLibraryStore.save(this, updated) }.getOrDefault(false)) {
            pendingTorrent = null
            toast(R.string.movies_torrent_attached)
            finish()
        } else toast(R.string.movies_source_failed)
    }

    private fun localMediaEditor(initialTitle: String, initialType: String, editing: Boolean, onSave: (String, String) -> Boolean) {
        val title = EditText(this).apply {
            setSingleLine(true)
            setHint(R.string.movies_local_title)
            setText(initialTitle)
            filters = arrayOf(android.text.InputFilter.LengthFilter(256))
        }
        val movieId = android.view.View.generateViewId()
        val seriesId = android.view.View.generateViewId()
        val types = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            addView(android.widget.RadioButton(context).apply { id = movieId; setText(R.string.movies_type_movie) })
            addView(android.widget.RadioButton(context).apply { id = seriesId; setText(R.string.movies_type_series) })
            check(if (initialType == "series") seriesId else movieId)
        }
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(title); addView(types)
        }
        val dialog = AlertDialog.Builder(this).setTitle(if (editing) R.string.movies_local_edit else R.string.movies_local_create).setView(content)
            .setNegativeButton(R.string.movies_cancel, null).setPositiveButton(if (editing) R.string.movies_local_save else R.string.movies_add, null).create()
        val readyTitle = !editing && title.text.isNotBlank()
        if (readyTitle) dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.setOnShowListener {
            if (readyTitle) types.findViewById<android.widget.RadioButton>(types.checkedRadioButtonId)?.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = title.text.toString().trim()
                if (readFailed) { toast(R.string.movies_corrupt); return@setOnClickListener }
                if (name.isBlank()) { toast(R.string.movies_local_title_required); return@setOnClickListener }
                val mediaType = if (types.checkedRadioButtonId == seriesId) "series" else "movie"
                if (onSave(name, mediaType)) dialog.dismiss() else toast(R.string.movies_source_failed)
            }
        }
        dialog.show()
    }

    private fun createLocalTorrentCard() {
        if (pendingTorrent == null || readFailed) return
        val suggestion = if (intent.getBooleanExtra(EXTRA_ORDERED_SERIES, false)) "series" else "movie"
        localMediaEditor(TorrentArtworkPolicy.query(pendingTorrentTitle), suggestion, editing = false) { name, mediaType ->
            val torrent = pendingTorrent ?: return@localMediaEditor false
            val label = TorrentArtworkPolicy.query(pendingTorrentTitle).ifBlank { getString(R.string.movies_torrent_source) }
            val movie = SavedMovie("local:${java.util.UUID.randomUUID()}", name, "", null,
                listOf(MovieSource(label.take(256), torrent.uri)), mediaType = mediaType)
            val saved = runCatching { MovieLibraryStore.save(this, movie) }.getOrDefault(false)
            if (saved) { pendingTorrent = null; toast(R.string.movies_torrent_attached); finish() }
            saved
        }
    }

    private fun editLocalCard(movie: MovieCatalogItem) {
        if (readFailed || !movie.id.startsWith("local:")) return
        localMediaEditor(movie.title, movie.mediaType, editing = true) { name, mediaType ->
            val saved = runCatching { MovieLibraryStore.editLocal(this, movie.id, name, mediaType) }.getOrDefault(false)
            if (saved) { navigation.selected = movie.copy(title = name, mediaType = mediaType); refresh() }
            saved
        }
    }

    private fun addLink() = input(R.string.movies_add_link, R.string.movies_link_hint) { value ->
        val source = value.trim()
        if (!MovieLibraryStore.validSource(source)) { toast(R.string.movies_source_failed); return@input }
        val movie = saveSelected()
        if (movie == null || !runCatching {
            MovieLibraryStore.save(this, movie.copy(sources = movie.sources.filterNot { it.uri == source } + MovieSource(getString(R.string.movies_add_link), source)))
        }.getOrDefault(false)) toast(R.string.movies_source_failed) else refresh()
    }

    private fun addFile(restore: MovieTorrentRef? = null) {
        val movie = saveSelected() ?: return
        pendingFileId = movie.id
        pendingRestoreTorrent = restore
        openTorrentPicker()
    }

    private fun openTorrentPicker() {
        runCatching { torrentPicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-bittorrent", "application/octet-stream"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }) }.onFailure {
            pendingFileId = null
            pendingRestoreTorrent = null
            pendingSourceSwitch = null
            toast(R.string.movies_file_error)
        }
    }

    private fun switchTorrentSource(request: SourceSwitchRequest, file: Uri? = null) {
        val (movieId, source) = request
        val original = MovieTorrentRef.parse(source.uri) ?: return
        val target = original.copy(backend = when (original.backend) {
            TorrBackend.EXTERNAL -> TorrBackend.BUNDLED
            TorrBackend.BUNDLED -> TorrBackend.EXTERNAL
        })
        if (busy || readFailed || selected?.id != movieId || PortableMaintenance.running) return
        if (saved.firstOrNull { it.id == movieId }?.sources?.contains(source) != true) {
            toast(R.string.movies_switch_torrserver_failed)
            return
        }
        val generation = ++requestGeneration
        fun stillSelected() = generation == requestGeneration && selected?.id == movieId && !isFinishing && !isDestroyed
        busy = true
        progressMessage = getString(R.string.movies_restore_working)
        error = ""
        lifecycleScope.launch {
            try {
                withDownloadTorrServer(this@MovieLibraryActivity, target.backend) { port, authorize ->
                    if (file == null) TorrServerCatalog.get(target.hash, port, authorize)
                    else contentResolver.openInputStream(file)?.use { TorrServerCatalog.restoreFromFile(it, target.hash, port, authorize) }
                        ?: throw java.io.IOException("Cannot open torrent")
                }
                if (!stillSelected()) return@launch
                if (PortableMaintenance.running || !MovieLibraryStore.switchTorrentSource(this@MovieLibraryActivity, movieId, source, target)) {
                    error = getString(R.string.movies_switch_torrserver_failed)
                    return@launch
                }
                if (missingTorrent == original) missingTorrent = null
                clearPreparedSource(movieId, source)
                sourceSwitchFocus = SourceSwitchRequest(movieId, source.copy(uri = target.uri))
                refresh()
                toast(R.string.movies_switch_torrserver_done)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (!stillSelected()) return@launch
                when {
                    failure is TorrEntryMissing && file == null -> AlertDialog.Builder(this@MovieLibraryActivity)
                        .setMessage(R.string.movies_switch_torrserver_need_file)
                        .setNegativeButton(R.string.movies_cancel, null)
                        .setPositiveButton(R.string.movies_switch_torrserver_pick_file) { _, _ ->
                            if (stillSelected() && !PortableMaintenance.running) {
                                pendingSourceSwitch = request
                                openTorrentPicker()
                            }
                        }.show()
                    failure is TorrentIdentityMismatch -> error = getString(R.string.movies_restore_file_mismatch)
                    else -> error = getString(R.string.movies_switch_torrserver_failed)
                }
            } finally { if (generation == requestGeneration) busy = false }
        }
    }

    private fun restoreTorrentFile(movieId: String, torrent: MovieTorrentRef, uri: Uri) {
        if (busy) return
        val generation = ++requestGeneration
        busy = true; progressMessage = getString(R.string.movies_restore_working); error = ""
        lifecycleScope.launch {
            try {
                withDownloadTorrServer(this@MovieLibraryActivity, torrent.backend) { port, authorize ->
                    contentResolver.openInputStream(uri)?.use { TorrServerCatalog.restoreFromFile(it, torrent.hash, port, authorize) }
                        ?: throw java.io.IOException("Cannot open torrent")
                }
                if (generation != requestGeneration || selected?.id != movieId || isFinishing || isDestroyed) return@launch
                missingTorrent = null
                sourceRemovalVersion++
                toast(R.string.movies_restore_file_done)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (generation == requestGeneration && selected?.id == movieId && !isFinishing && !isDestroyed)
                    error = getString(if (failure is TorrentIdentityMismatch) R.string.movies_restore_file_mismatch else R.string.movies_torrent_error)
            } finally { if (generation == requestGeneration) busy = false }
        }
    }

    private fun clearPreparedSource(movieId: String, source: MovieSource? = null) {
        if (lastPreparedMovie != movieId) return
        val ref = lastPreparedTorrent ?: return
        if (source != null) {
            val direct = MovieTorrentRef.parse(source.uri)
            if (direct != null && direct != ref) return
            if (direct == null && !isTorrentSource(source)) return
        }
        lastPreparedMovie = null
        lastPreparedTorrent = null
        lastPreparedFileId = null
    }

    private fun confirmRemoveMovie(movie: SavedMovie, onRemoved: () -> Unit) {
        cancelPendingTorrentPlayback()
        val dialog = AlertDialog.Builder(this, R.style.MovieTransfer)
            .setTitle(R.string.movies_remove)
            .setMessage(getString(R.string.movies_remove_confirm, movie.title))
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(R.string.movies_remove) { _, _ ->
                if (isFinishing || isDestroyed || selected?.id != movie.id || PortableMaintenance.running) return@setPositiveButton
                val removed = !readFailed && runCatching { MovieLibraryStore.remove(this, movie) }.getOrDefault(false)
                refresh()
                if (!removed) {
                    toast(R.string.movies_remove_failed)
                    return@setPositiveButton
                }
                clearPreparedSource(movie.id)
                onRemoved()
            }.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply { isFocusableInTouchMode = true; requestFocus() }
        }
        dialog.show()
    }

    private fun confirmRemoveSource(movieId: String, source: MovieSource) {
        AlertDialog.Builder(this)
            .setTitle(R.string.movies_remove_source)
            .setMessage(R.string.movies_remove_source_confirm)
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(R.string.movies_remove_source) { _, _ ->
                if (!readFailed && runCatching { MovieLibraryStore.removeSource(this, movieId, source) }.getOrDefault(false)) {
                    clearPreparedSource(movieId, source)
                    if (MovieTorrentRef.parse(source.uri) == missingTorrent) missingTorrent = null
                    if (preferredAceSource(movieId) == source.uri)
                        getSharedPreferences("orbit", MODE_PRIVATE).edit().remove(preferredAceKey(movieId)).apply()
                    refresh()
                    sourceRemovalVersion++
                } else toast(R.string.movies_source_failed)
            }.show()
    }

    private fun confirmRemoveAddon(entry: ConfiguredMovieAddon) {
        AlertDialog.Builder(this)
            .setTitle(R.string.movies_remove_addon)
            .setMessage(getString(R.string.movies_remove_addon_confirm, entry.addon.name))
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(R.string.movies_remove_addon) { _, _ ->
                if (!readFailed && runCatching { MovieAddonPreferences.remove(this, entry.addon.manifestUrl) }.getOrDefault(false)) {
                    refresh()
                    sourceRemovalVersion++
                } else toast(R.string.movies_source_failed)
            }.show()
    }

    private fun addAddon() = input(R.string.movies_add_addon, R.string.movies_addon_hint) { value ->
        stopSourceLookup()
        val generation = ++requestGeneration
        busy = true; progressMessage = ""; error = ""
        lifecycleScope.launch {
            val inspected = withContext(Dispatchers.IO) { runCatching { MovieAddonClient.inspect(value) } }
            if (generation != requestGeneration || isFinishing) return@launch
            busy = false
            if (inspected.isSuccess && !readFailed && runCatching {
                    MovieAddonPreferences.save(this@MovieLibraryActivity, ConfiguredMovieAddon(inspected.getOrThrow(), true))
                }.getOrDefault(false)) refresh() else error = getString(R.string.movies_source_failed)
        }
    }

    private fun chooseEpisode() {
        val movie = selected ?: return
        stopSourceLookup()
        if (addons.none { it.enabled }) { error = getString(R.string.movies_no_active_addons); return }
        val generation = ++requestGeneration
        busy = true; progressMessage = getString(R.string.movies_loading_episodes); error = ""; sources = emptyList(); searchedSources = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { MovieCatalogClient.episodes(movie.id) } }
            if (generation != requestGeneration || selected?.id != movie.id || isFinishing || isDestroyed) return@launch
            busy = false
            val episodes = result.getOrElse { error = getString(R.string.movies_source_failed); return@launch }
            if (episodes.isEmpty()) { error = getString(R.string.movies_no_episodes); return@launch }
            val seasons = episodes.map { it.season }.distinct()
            AlertDialog.Builder(this@MovieLibraryActivity).setTitle(R.string.movies_choose_season)
                .setItems(seasons.map { getString(R.string.movies_season_number, it) }.toTypedArray()) { _, index ->
                    val seasonEpisodes = episodes.filter { it.season == seasons[index] }
                    AlertDialog.Builder(this@MovieLibraryActivity).setTitle(R.string.movies_choose_episode)
                        .setItems(seasonEpisodes.map { episodeLabel(it) }.toTypedArray()) { _, episodeIndex ->
                            findSources(seasonEpisodes[episodeIndex])
                        }.setNegativeButton(R.string.movies_cancel, null).show()
                }.setNegativeButton(R.string.movies_cancel, null).show()
        }
    }

    private fun episodeLabel(episode: MovieEpisode): String =
        listOf(getString(R.string.movies_episode_number, episode.episode), episode.title).filter { it.isNotBlank() }.joinToString(" · ")

    private fun stopSourceLookup() {
        sourceLookupJob?.cancel()
        sourceLookupJob = null
        requestGeneration++
        busy = false
    }

    private fun leaveMoviePage(destination: String) {
        stopSourceLookup()
        sourceSwitchFocus = null
        navigation.selected = null
        discoverSavedSources = false
        error = ""
        navigation.page = destination
    }

    private fun findSources(episode: MovieEpisode? = null) {
        val movie = selected ?: return
        stopSourceLookup()
        missingTorrent = null
        val active = addons.filter { it.enabled }
        if (active.isEmpty()) { error = getString(R.string.movies_no_active_addons); return }
        val generation = ++requestGeneration
        busy = true; progressMessage = ""; error = ""; sources = emptyList(); searchedSources = false; sourceEpisode = episode
        sourceLookupJob = lifecycleScope.launch {
            val fetched = withContext(Dispatchers.IO) {
                lookupAddons(active, onResult = { result ->
                    withContext(Dispatchers.Main.immediate) {
                        if (generation == requestGeneration && selected?.id == movie.id && !isFinishing && !isDestroyed) {
                            sources = sources + result.getOrDefault(emptyList())
                        }
                    }
                }) { entry -> MovieAddonClient.streams(entry.addon, episode?.id ?: movie.id, movie.mediaType) }
            }
            if (generation != requestGeneration || selected?.id != movie.id || isFinishing) return@launch
            busy = false; searchedSources = true
            if (fetched.all { it.isFailure }) error = getString(R.string.movies_source_failed)
            else {
                if (fetched.any { it.isFailure }) error = getString(R.string.movies_partial_sources)
            }
        }
    }

    private fun play(source: MovieSource, episode: MovieEpisode? = null, choosePlayer: Boolean = false,
        quickLaunch: Boolean = false) {
        if (busy && sourceLookupJob?.isActive != true) return
        if (sourceLookupJob?.isActive == true) stopSourceLookup()
        missingTorrent = null
        if (!MovieLibraryStore.validSource(source.uri)) { toast(R.string.movies_source_failed); return }
        val uri = Uri.parse(source.uri)
        if (isTorrentSource(source)) {
            prepareTorrent(uri, episode, choosePlayer, source.filenameHint,
                quickLaunch = quickLaunch && source.fileIndex == null && source.filenameHint.isNullOrBlank(),
                offerPartials = episode == null && source.fileIndex == null && source.filenameHint.isNullOrBlank())
            return
        }
        val intent = if (uri.scheme.equals("acestream", true)) Intent(Intent.ACTION_VIEW, uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*")
        val id = selected?.id ?: return
        startMovieIntent(intent, episode, choosePlayer, reopen = MovieVideo(id, uri, intent.type, episode))
    }

    private fun startMovieIntent(intent: Intent, episode: MovieEpisode? = null, choosePlayer: Boolean = false,
        reopen: VideoChoiceSource, onStarted: () -> Unit = {}, onReturned: () -> Unit = {}, onCompleted: (() -> Unit)? = null, episodeOrderUnknown: Boolean = false, resumeIdentity: String? = null, fromStart: Boolean = false, askResume: Boolean = true, preferredPackage: String? = null, canPrevious: Boolean = false, canNext: Boolean = false, onNavigate: ((Int) -> Unit)? = null, onClosed: () -> Unit = {}) {
        val id = selected?.id ?: return
        val scopedIntent = Intent(intent)
        if (selected?.mediaType == "series") scopedIntent.putExtra("tv.gostex.extra.SERIES_ID", id)
        if (onNavigate != null) {
            scopedIntent.putExtra("tv.gostex.extra.HAS_PREVIOUS", canPrevious)
            scopedIntent.putExtra("tv.gostex.extra.HAS_NEXT", canNext)
        }
        videoPlayer.open(scopedIntent, force = choosePlayer, reopen = reopen,
            onStarted = { MoviePlaybackReceipt.mark(this, id, episode?.id); onStarted() },
            onError = { toast(R.string.movies_player_missing) }, onReturned = onReturned, onCompleted = onCompleted, episodeOrderUnknown = episodeOrderUnknown, resumeIdentity = resumeIdentity, fromStart = fromStart, askResume = askResume, preferredPackage = preferredPackage, onNavigate = onNavigate, onClosed = onClosed)
    }

    // A torrent's order is fixed by its info hash. Keep it for this playback session only.
    // A journal-only order can open only the exact documents selected from the saved rows.
    private data class EpisodeOrder(val entry: TorrCatalogEntry, val savedRows: List<TorrDownloadJob> = emptyList())

    /** Open the retained document itself; Ace asks the user which file to play. */
    private fun preferredAceKey(movieId: String): String {
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(movieId.toByteArray(Charsets.UTF_8))
        return "movies.ace_source." + bytes.joinToString("") { "%02x".format(it) }
    }

    private fun preferredAceSource(movieId: String): String? =
        getSharedPreferences("orbit", MODE_PRIVATE).getString(preferredAceKey(movieId), null)

    private fun canDefaultToAce(source: MovieSource): Boolean =
        Uri.parse(source.uri).scheme.equals("content", ignoreCase = true) &&
            source.fileIndex == null && source.filenameHint == null

    private fun openTorrentInAce(source: MovieSource) {
        val uri = Uri.parse(source.uri)
        if (!uri.scheme.equals("content", ignoreCase = true)) return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/x-bittorrent")
            clipData = android.content.ClipData.newRawUri("torrent", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra("org.acestream.EXTRA_SELECTED_PLAYER", "{\"type\":3}")
        }
        // Ace Stream also shipped its Android player under the older media package.
        for (packageName in listOf("org.acestream.node", "org.acestream.media")) {
            intent.component = android.content.ComponentName(packageName, "org.acestream.engine.ContentStartActivity")
            try {
                startActivity(intent)
                selected?.id?.let { MoviePlaybackReceipt.mark(this, it) }
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // Try the other official package before suggesting installation.
            } catch (_: RuntimeException) {
                toast(R.string.movies_player_missing)
                return
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.movies_ace_install_title)
            .setMessage(R.string.movies_ace_install_message)
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(R.string.movies_ace_install_button) { _, _ ->
                val market = Uri.parse("market://details").buildUpon().appendQueryParameter("id", "org.acestream.node").build()
                val web = Uri.parse("https://play.google.com/store/apps/details").buildUpon().appendQueryParameter("id", "org.acestream.node").build()
                if (!runCatching { startActivity(Intent(Intent.ACTION_VIEW, market)) }.isSuccess &&
                    !runCatching { startActivity(Intent(Intent.ACTION_VIEW, web)) }.isSuccess)
                    toast(R.string.movies_player_missing)
            }.show()
    }

    // A saved server reference owns its engine. Resolve standalone links and files once per request.
    private fun torrentBackend(address: MovieTorrentRef?): TorrBackend =
        address?.backend ?: TorrDownloadBackendOptions.read(this)

    private suspend fun loadTorrentEntry(uri: Uri, address: MovieTorrentRef?, backend: TorrBackend): TorrCatalogEntry =
        withDownloadTorrServer(this@MovieLibraryActivity, backend) { port, authorize ->
            val added = when {
                address != null -> TorrServerCatalog.get(address.hash, port, authorize)
                uri.scheme.equals("magnet", true) -> TorrServerCatalog.addMagnet(uri.toString(), port, authorize)
                uri.scheme.equals("content", true) -> contentResolver.openInputStream(uri)
                    ?.use { TorrServerCatalog.upload(it, port, authorize) }
                    ?: throw java.io.IOException("Cannot open torrent")
                else -> TorrServerCatalog.addTorrentUrl(uri.toString(), port, authorize)
            }
            TorrServerCatalog.loadFiles(added.hash, port, authorize = authorize).also {
                require(it.hash.equals(added.hash, ignoreCase = true))
            }
        }

    private fun isTorrentSource(source: MovieSource): Boolean {
        val uri = Uri.parse(source.uri)
        return MovieTorrentRef.parse(source.uri) != null || uri.scheme.equals("magnet", true) || uri.scheme.equals("content", true) ||
            ((uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && uri.path?.endsWith(".torrent", ignoreCase = true) == true)
    }

    /** Explicitly keep one video of a torrent source on the card, including single-file movies. */
    private fun saveTorrentOffline(source: MovieSource) {
        if (busy || PortableMaintenance.running) return
        val movieId = selected?.id ?: return
        if (!MovieLibraryStore.validSource(source.uri) || !isTorrentSource(source)) { toast(R.string.movies_source_failed); return }
        if (!TorrPrefetch.destinationAvailable(this)) {
            if (canOpenFolderPicker(report = false)) toast(R.string.offline_save_folder)
            else {
                val generation = requestGeneration
                chooseLocalDownloads(current = { generation == requestGeneration && !busy && selected?.id == movieId }) {
                    saveTorrentOffline(source)
                }
            }
            return
        }
        val uri = Uri.parse(source.uri)
        val address = MovieTorrentRef.parse(source.uri)
        val backend = torrentBackend(address)
        val generation = ++requestGeneration
        busy = true; progressMessage = getString(R.string.offline_save_preparing); error = ""
        fun stillSelected() = generation == requestGeneration && !isFinishing && !isDestroyed && selected?.id == movieId
        lifecycleScope.launch {
            val entry = try { loadTorrentEntry(uri, address, backend) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if (stillSelected()) error = getString(if (failure is TorrMetadataTimeout) R.string.movies_torrent_timeout else R.string.movies_torrent_error)
                    return@launch
                } finally {
                    // A newer request owns the busy state; otherwise release it even if the card changed.
                    if (generation == requestGeneration) busy = false
                }
            if (!stillSelected()) return@launch
            val videos = entry.files.filter { TorrPlayback.isVideo(it.path) && it.size > 0 }
            if (videos.isEmpty()) { toast(R.string.movies_no_video); return@launch }
            /** Returns the message for one file; a stale record of a deleted copy is forgotten and re-queued. */
            suspend fun saveOne(file: TorrCatalogFile): Int {
                suspend fun request() = TorrPrefetch.start(this@MovieLibraryActivity, movieId, entry, listOf(file), file.id,
                    backend = backend, request = TorrPrefetch.Request.SAVE_OFFLINE, canStart = ::stillSelected)
                return try {
                    val first = request() ?: return R.string.offline_save_failed
                    // An existing manual download of this file is reused; it is listed in Downloads, not on this card.
                    if (first.prefetchMovieId != movieId) return R.string.offline_save_in_downloads
                    if (first.state != "done") return R.string.offline_save_queued
                    val context = this@MovieLibraryActivity
                    val retry = withContext(Dispatchers.IO) {
                        when {
                            TorrPrefetch.savedStatus(context, first) == SavedVideoIntegrity.Result.VALID -> {
                                if (!first.pinned && TorrDownloadStore.pinEpisode(context, first, movieId) == null) null
                                else false
                            }
                            first.prefetchMovieId == movieId && TorrDownloadDocuments.confirmedMissing(context, first) -> {
                                TorrDownloadDocuments.deletePrefetch(context, first)
                                true
                            }
                            else -> null
                        }
                    }
                    when (retry) {
                        false -> R.string.offline_save_already
                        null -> R.string.prefetch_missing
                        true -> if (stillSelected() && request()?.state?.let { it != "done" } == true)
                            R.string.offline_save_queued else R.string.offline_save_failed
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { R.string.offline_save_failed }
            }
            fun save(files: List<TorrCatalogFile>) {
                if (!stillSelected()) return
                busy = true; progressMessage = getString(R.string.offline_save_preparing)
                lifecycleScope.launch {
                    val outcomes = mutableListOf<Int>()
                    try {
                        for (file in files) {
                            if (!stillSelected()) break
                            outcomes += saveOne(file)
                        }
                    } finally { if (generation == requestGeneration) busy = false }
                    if (!stillSelected() || outcomes.isEmpty()) return@launch
                    if (files.size == 1) toast(outcomes.single())
                    else android.widget.Toast.makeText(this@MovieLibraryActivity, getString(R.string.offline_save_all_result,
                        outcomes.count { it == R.string.offline_save_queued },
                        outcomes.count { it == R.string.offline_save_already },
                        outcomes.count { it != R.string.offline_save_queued && it != R.string.offline_save_already && it != R.string.offline_save_in_downloads },
                        outcomes.count { it == R.string.offline_save_in_downloads }),
                        android.widget.Toast.LENGTH_LONG).show()
                }
            }
            if (videos.size == 1) { save(videos); return@launch }
            val paths = videos.map { it.path }
            val suggested = suggestFilename(paths, source.filenameHint)
            val dialog = AlertDialog.Builder(this@MovieLibraryActivity).setTitle(R.string.offline_save_choose)
                .setItems(mediaFileLabels(videos).toTypedArray()) { _, index -> save(listOf(videos[index])) }
                .setNeutralButton(getString(R.string.offline_save_all, videos.size)) { _, _ -> save(videos) }
                .setNegativeButton(R.string.movies_cancel, null).create()
            dialog.show()
            suggested?.let { dialog.listView?.apply { setSelection(it); requestFocus() } }
        }
    }

    private suspend fun savedEpisodeOrder(
        movieId: String, address: MovieTorrentRef, backend: TorrBackend, fileId: Int?, jobId: String?,
        partialsOnly: Boolean,
    ): EpisodeOrder? {
        if (!TorrDownloadStartup.prepare(applicationContext)) return null
        val saved = withContext(Dispatchers.IO) {
            TorrPrefetch.savedVideos(movieId, address.hash, backend)
        }
        if (saved.isEmpty()) return null
        val clicked = jobId?.let { id -> saved.singleOrNull { it.id == id && it.index == fileId } ?: return null }
        fun localOrder(): EpisodeOrder {
            val rows = if (clicked != null && saved.count { it.index == fileId } != 1) listOf(clicked) else saved
            return EpisodeOrder(TorrCatalogEntry(address.hash, "", rows.map {
                TorrCatalogFile(it.index, it.finalName, it.total)
            }), rows)
        }
        // A stopped transfer can have a playable prefix even when /torrents never answers.
        if (saved.any { it.state != "done" } && clicked?.state != "done") return localOrder()
        if (partialsOnly) return null
        // A saved row needs only the cached order. Opening /stream here can wait for peers.
        val cached = try {
            withDownloadTorrServer(this, backend) { port, authorize ->
                TorrServerCatalog.status(address.hash, port, timeoutMs = 1000, authorize = authorize)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        // Keep all online choices, including episodes that have not yet been downloaded.
        if (cached != null) {
            val sizes = cached.files.filter { TorrPlayback.isVideo(it.path) }.associate { it.id to it.size }
            val required = if (clicked == null) saved else listOf(clicked)
            if (required.all { sizes[it.index] == it.total }) return EpisodeOrder(cached)
        }
        return localOrder()
    }

    private fun cancelPendingTorrentPlayback() {
        // The file check can still be running after the progress message has gone.
        // Leave the download itself and unrelated requests (e.g. Save for offline) alone.
        if (torrentPlaybackGeneration != requestGeneration) return
        requestGeneration++
        torrentPlaybackGeneration = null
        busy = false
        progressMessage = ""
    }

    private fun prepareTorrent(
        uri: Uri, episode: MovieEpisode?, choosePlayer: Boolean, filenameHint: String?,
        afterFileId: Int? = null, preferredPackage: String? = null, step: Int = 1,
        exactFileId: Int? = null, exactJobId: String? = null, previousOrder: EpisodeOrder? = null,
        quickLaunch: Boolean = false, offerPartials: Boolean = false,
    ) {
        if (busy) return
        val address = MovieTorrentRef.parse(uri.toString())
        val backend = torrentBackend(address)
        val requestedMovieId = selected?.id
        val generation = ++requestGeneration
        torrentPlaybackGeneration = generation
        busy = true; progressMessage = getString(R.string.movies_torrent_preparing); error = ""
        lifecycleScope.launch {
            try {
                val order = when {
                    previousOrder != null && afterFileId != null && address != null &&
                        address.hash.equals(previousOrder.entry.hash, true) -> previousOrder
                    address != null && requestedMovieId != null &&
                        (quickLaunch || offerPartials || exactJobId != null && exactFileId != null) ->
                        savedEpisodeOrder(requestedMovieId, address, backend, exactFileId, exactJobId,
                            partialsOnly = !quickLaunch && exactJobId == null)
                    else -> null
                } ?: EpisodeOrder(loadTorrentEntry(uri, address, backend))
                val entry = order.entry
                val torrent = MovieTorrentRef(entry.hash, backend)
                if (generation != requestGeneration || isFinishing || isDestroyed) return@launch
                val videos = entry.files.filter { TorrPlayback.isVideo(it.path) }
                if (entry.files.isEmpty()) { busy = false; toast(R.string.movies_metadata_unavailable); return@launch }
                if (videos.isEmpty()) { busy = false; toast(R.string.movies_no_video); return@launch }
                val paths = videos.map { it.path }
                val movieId = requestedMovieId
                val seriesId = selected?.takeIf { it.mediaType == "series" }?.id
                if (seriesId != null && exactJobId == null && order.savedRows.isEmpty()) withContext(Dispatchers.IO) {
                    try { TorrPrefetch.recoverEntry(applicationContext, seriesId, entry, backend) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Optional discovery must not block streaming. */ }
                }
                if (generation != requestGeneration || isFinishing || isDestroyed || selected?.id != movieId) return@launch
                val orderedSeries = seriesId != null && if (order.savedRows.isEmpty()) orderedEpisodeFiles(paths)
                    else TorrPrefetch.consecutiveSavedVideos(order.savedRows)
                busy = false; error = ""
                fun open(index: Int) {
                    val row = order.savedRows.getOrNull(index)
                    if (order.savedRows.isNotEmpty() && row == null) return
                    val requestedJobId = row?.id ?: exactJobId
                    fun stillSelected() = generation == requestGeneration && !isFinishing && !isDestroyed &&
                        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && selected?.id == movieId
                    fun offer(localUri: Uri? = null, jobId: String? = null) {
                        if (movieId == null) {
                            localUri?.let { TorrGrowingVideo.close(this@MovieLibraryActivity, it) }
                            return
                        }
                        val identified = episode?.takeIf { episodeFileMatchesHistory(paths, it.season, it.episode, index) }
                        val choice = TorrentVideo(movieId, seriesId, order, videos, index, backend, identified,
                            orderedSeries, afterFileId == null, localUri, jobId)
                        offerTorrentVideo(choice, generation, choosePlayer, preferredPackage)
                    }
                    lifecycleScope.launch {
                        val file = videos[index]
                        val job = try {
                            if (requestedJobId != null) {
                                withContext(Dispatchers.IO) {
                                    movieId?.let {
                                        TorrPrefetch.exactPlaybackJob(applicationContext, it, entry.hash, file.id,
                                            backend, requestedJobId, file.size, expected = row)?.takeIf { current ->
                                            row == null || current.document == row.document &&
                                                (current.state == "done" || TorrLocalPlayback.eligible(current))
                                        }
                                    }
                                }
                            } else {
                                val existingExternal = if (backend == TorrBackend.EXTERNAL && seriesId != null) {
                                    withContext(Dispatchers.IO) {
                                        TorrPrefetch.existingExternalPlaybackJob(applicationContext, seriesId, entry, file)
                                    }
                                } else null
                                val currentJob = existingExternal ?: when {
                                    backend == TorrBackend.BUNDLED && movieId != null -> TorrPrefetch.start(
                                        this@MovieLibraryActivity, movieId, entry, if (seriesId == null) listOf(file) else videos,
                                        file.id, backend = backend, request = TorrPrefetch.Request.PLAY_SELECTED, canStart = ::stillSelected,
                                    )
                                    seriesId != null -> TorrPrefetch.start(this@MovieLibraryActivity, seriesId, entry,
                                        videos, file.id, canStart = ::stillSelected)
                                    else -> TorrPreparationDialog.matchingDownload(this@MovieLibraryActivity, entry.hash, file.id, file.size, backend)
                                }
                                currentJob ?: if (address != null && movieId != null && backend == TorrBackend.EXTERNAL) {
                                    TorrPrefetch.start(this@MovieLibraryActivity, movieId, entry, listOf(file), file.id,
                                        backend = backend, request = TorrPrefetch.Request.REUSE_ONLY, canStart = ::stillSelected)
                                } else null
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        if (!stillSelected()) return@launch
                        val savedEpisode = job?.takeIf { it.state == "done" } ?: TorrDownloadStore.jobs.value.firstOrNull {
                            requestedJobId == null && seriesId != null && it.prefetchMovieId == seriesId && it.backend == backend &&
                                it.hash.equals(entry.hash, true) && it.index == file.id && it.total == file.size && it.state == "done"
                        }
                        val integrity = savedEpisode?.let { withContext(Dispatchers.IO) { TorrPrefetch.savedStatus(this@MovieLibraryActivity, it) } }
                        if (!stillSelected()) return@launch
                        when {
                            integrity == SavedVideoIntegrity.Result.VALID &&
                                (requestedJobId == null || savedEpisode in TorrDownloadStore.jobs.value) ->
                                offer(Uri.parse(savedEpisode.document), savedEpisode.id)
                            job != null && job.state != "done" -> showTorrentGrowing(job, { offer(it, job.id) }) {
                                if (seriesId != null && requestedJobId == null && job.backend == TorrBackend.EXTERNAL &&
                                    backend == TorrBackend.EXTERNAL && orderedSeries) {
                                    lifecycleScope.launch {
                                        try {
                                            TorrPrefetch.start(this@MovieLibraryActivity, seriesId, entry, videos,
                                                file.id, resumedJobId = job.id, canStart = ::stillSelected)
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                        catch (_: Exception) { /* Optional prefetch must not cancel the resumed file. */ }
                                    }
                                }
                            }
                            requestedJobId != null -> error = getString(if (integrity == SavedVideoIntegrity.Result.INVALID)
                                R.string.prefetch_damaged else R.string.torr_download_failed)
                            backend == TorrBackend.BUNDLED -> {
                                if (job == null && movieId != null && !TorrPrefetch.destinationAvailable(this@MovieLibraryActivity)) {
                                    chooseBundledFolder(movieId, torrent, file.id, choosePlayer)
                                } else error = getString(if (integrity == SavedVideoIntegrity.Result.INVALID) R.string.prefetch_damaged
                                    else R.string.torr_download_failed)
                            }
                            else -> showTorrentBuffer(entry.hash, file.id, trackDownload = seriesId != null,
                                damagedLocalCopy = integrity == SavedVideoIntegrity.Result.INVALID) { offer() }
                        }
                    }
                }
                if (afterFileId != null) {
                    if (!orderedSeries) return@launch
                    val previous = videos.indexOfFirst { it.id == afterFileId }
                    if (previous >= 0 && previous + step in videos.indices) open(previous + step)
                } else if (exactFileId != null) {
                    val index = videos.indexOfFirst { it.id == exactFileId }
                    if (index >= 0) open(index) else toast(R.string.movies_no_video)
                } else if (videos.size == 1 && order.savedRows.isEmpty()) open(0)
                else {
                    val lastFile = if (episode == null && filenameHint.isNullOrBlank() && seriesId != null)
                        TorrPlaybackPreferences.lastFileIndex(this@MovieLibraryActivity, seriesId, entry.hash, paths) else null
                    val suggested = suggestFilename(paths, filenameHint) ?: episode?.let { suggestEpisodeFile(paths, it.season, it.episode) } ?: lastFile
                    val partialMenu = order.savedRows.any { it.state != "done" }
                    val labels = mediaFileLabels(videos).mapIndexed { index, label ->
                        val row = order.savedRows.getOrNull(index)
                        val ready = if (row != null) row.state == "done" else TorrDownloadStore.jobs.value.any { it.prefetchMovieId == seriesId && it.backend == backend && it.hash.equals(entry.hash, true) && it.index == videos[index].id && it.state == "done" }
                        val decorated = when {
                            ready -> getString(R.string.prefetch_downloaded_label, label)
                            row != null -> {
                                val offset = downloadDisplayOffset(row, TorrDownloadLiveProgress.current.value)
                                val percent = transferPercent(offset, row.total)?.let { " · $it%" }.orEmpty()
                                "$label$percent · ${downloadSizeLabel(this@MovieLibraryActivity, offset)} / ${downloadSizeLabel(this@MovieLibraryActivity, row.total)}"
                            }
                            else -> label
                        }
                        when {
                            index == lastFile -> getString(R.string.movies_last_played_file, decorated)
                            index == suggested -> getString(R.string.movies_suggested_file, decorated)
                            else -> decorated
                        }
                    }
                    val title = when {
                        order.savedRows.isEmpty() || partialMenu -> R.string.movies_choose_video
                        seriesId != null -> R.string.prefetch_saved_episodes
                        else -> R.string.offline_saved_files
                    }
                    lifecycle.withResumed {
                        if (generation != requestGeneration || selected?.id != movieId || isFinishing || isDestroyed) return@withResumed
                        val dialog = AlertDialog.Builder(this@MovieLibraryActivity).setTitle(title)
                            .setItems(labels.toTypedArray()) { _, index -> open(index) }
                            .apply {
                                if (partialMenu) setNeutralButton(R.string.movies_torrent_source) { _, _ ->
                                    prepareTorrent(uri, episode, choosePlayer, filenameHint)
                                }
                            }
                            .setNegativeButton(R.string.movies_cancel, null).create()
                        dialog.show()
                        suggested?.let { dialog.listView?.apply { setSelection(it); requestFocus() } }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                fun stillSelected() = generation == requestGeneration && !isFinishing && !isDestroyed && selected?.id == requestedMovieId
                if (stillSelected()) {
                    // Preserve offline playback even if the torrent engine is unavailable.
                    val saved = when {
                        exactJobId != null && requestedMovieId != null && address != null && exactFileId != null ->
                            withContext(Dispatchers.IO) {
                                TorrPrefetch.exactPlaybackJob(applicationContext, requestedMovieId, address.hash, exactFileId,
                                    backend, exactJobId)
                            }
                        exactJobId == null && exactFileId != null -> TorrDownloadStore.jobs.value.firstOrNull {
                            address != null && it.prefetchMovieId == requestedMovieId && it.backend == backend &&
                                it.hash.equals(address.hash, true) && it.index == exactFileId && it.state == "done"
                        }
                        else -> null
                    }
                    val integrity = saved?.let { withContext(Dispatchers.IO) { TorrPrefetch.savedStatus(this@MovieLibraryActivity, it) } }
                    if (!stillSelected()) return@launch
                    if (saved != null) {
                        fun openSaved(document: Uri) {
                            if (!stillSelected()) { TorrGrowingVideo.close(this@MovieLibraryActivity, document); return }
                            val id = requestedMovieId ?: return TorrGrowingVideo.close(this@MovieLibraryActivity, document)
                            showMovieDocument(MovieVideo(id, document, "video/*", null, saved.id,
                                TorrPlayback.url(saved.hash, saved.index)), choosePlayer)
                        }
                        if (integrity == SavedVideoIntegrity.Result.VALID &&
                            (exactJobId == null || saved in TorrDownloadStore.jobs.value)) {
                            busy = false
                            openSaved(Uri.parse(saved.document))
                            return@launch
                        }
                        if (saved.state != "done") {
                            busy = false
                            showTorrentGrowing(saved, ::openSaved)
                            return@launch
                        }
                    }
                    missingTorrent = address?.takeIf { failure is TorrEntryMissing }
                    busy = false; error = getString(when (failure) {
                        is TorrMetadataTimeout -> R.string.movies_torrent_timeout
                        is TorrEntryMissing -> R.string.movies_torrent_missing
                        else -> R.string.movies_torrent_error
                    })
                    if (integrity == SavedVideoIntegrity.Result.INVALID) {
                        error = getString(R.string.prefetch_damaged) + "\n" + error
                    }
                }
            }
        }
    }

    /** Rebind only the selected item. Never rerun catalog discovery or enqueue another transfer. */
    private class MovieVideo(
        val movieId: String, val uri: Uri, val type: String?, val episode: MovieEpisode?,
        val jobId: String? = null, val resumeIdentity: String? = null,
    ) : VideoChoiceSource {
        override fun reopen(owner: ComponentActivity) {
            val activity = owner as? MovieLibraryActivity ?: return
            if (activity.selected?.id != movieId || activity.busy) return
            if (jobId == null) {
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                activity.startMovieIntent(intent, episode, choosePlayer = true, reopen = this)
            } else if (activity.currentVideoDocument(jobId, uri)) {
                activity.showMovieDocument(this, choosePlayer = true)
            }
        }
    }

    private fun showMovieDocument(video: MovieVideo, choosePlayer: Boolean) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(video.uri, "video/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startMovieIntent(intent, choosePlayer = choosePlayer, reopen = video, resumeIdentity = video.resumeIdentity,
            onClosed = { TorrGrowingVideo.close(this, video.uri) })
    }

    private fun currentVideoDocument(jobId: String, uri: Uri): Boolean {
        val row = TorrDownloadStore.jobs.value.singleOrNull { it.id == jobId } ?: return false
        if (row.http != null || row.error == "video_invalid") return false
        if (uri.authority == "$packageName.growing-video") {
            return row.state in setOf("queued", "running", "finalizing", "done", "paused", "error") &&
                TorrGrowingVideo.reservedFor(jobId, uri)
        }
        return row.state == "done" && row.offset == row.total && row.document == uri.toString()
    }

    private data class TorrentVideo(
        val movieId: String, val seriesId: String?, val order: EpisodeOrder, val videos: List<TorrCatalogFile>,
        val index: Int, val backend: TorrBackend, val identified: MovieEpisode?, val orderedSeries: Boolean,
        val askResume: Boolean, val localUri: Uri?, val jobId: String?,
    ) : VideoChoiceSource {
        override fun reopen(owner: ComponentActivity) {
            val activity = owner as? MovieLibraryActivity ?: return
            if (activity.selected?.id != movieId || activity.busy) return
            if (localUri != null && (jobId == null || !activity.currentVideoDocument(jobId, localUri))) return
            activity.offerTorrentVideo(this, ++activity.requestGeneration, choosePlayer = true, preferredPackage = null)
        }
    }

    private fun offerTorrentVideo(
        choice: TorrentVideo, generation: Long, choosePlayer: Boolean, preferredPackage: String?,
    ) {
        val (movieId, seriesId, order, videos, index, backend, identified, orderedSeries) = choice
        val entry = order.entry
        val torrent = MovieTorrentRef(entry.hash, backend)
        fun stillSelected() = generation == requestGeneration && !isFinishing && !isDestroyed &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && selected?.id == movieId
        fun afterPlayerReturn(action: (String?) -> Unit) {
            val playerPackage = videoPlayer.takeCompletedPlayerPackage()
            lifecycleScope.launch {
                lifecycle.withResumed { if (stillSelected()) action(playerPackage) }
            }
        }
        fun adjacent(direction: Int, playerPackage: String?) {
            if (direction != 1 && direction != -1) return
            if (index + direction !in videos.indices) return
            val targetJob = order.savedRows.getOrNull(index + direction)?.id
            if (order.savedRows.isNotEmpty() && targetJob == null) return
            prepareTorrent(Uri.parse(torrent.uri), null, false, null, afterFileId = videos[index].id,
                preferredPackage = playerPackage, step = direction, exactJobId = targetJob, previousOrder = order)
        }
        fun launchPlayer(localUri: Uri?, jobId: String?) {
            if (!stillSelected()) { localUri?.let { TorrGrowingVideo.close(this@MovieLibraryActivity, it) }; return }
            if (backend == TorrBackend.BUNDLED && localUri == null) return
            val file = videos[index]
            // A prefetch can start while the buffer dialog is open or VLC is away.
            // Reuse the writer on explicit replay as well as the initial handoff.
            if (localUri == null) {
                val active = TorrPrefetch.activeBeforeStream(movieId, entry, file)
                if (active != null) {
                    showTorrentGrowing(active, { launchPlayer(it, active.id) })
                    return
                }
            }
            val url = TorrPlayback.url(entry.hash, file.id)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(localUri ?: Uri.parse(url), "video/*")
                .addFlags(if (localUri != null) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0)
            startMovieIntent(intent, identified, choosePlayer,
                reopen = choice.copy(localUri = localUri, jobId = jobId),
                onStarted = {
                    lastPreparedMovie = movieId
                    lastPreparedTorrent = torrent.takeIf { localUri == null }
                    lastPreparedFileId = file.id
                    // A local filename may omit folders in the original torrent path.
                    if (seriesId != null && order.savedRows.isEmpty()) {
                        TorrPlaybackPreferences.rememberFile(this@MovieLibraryActivity, seriesId, entry.hash, file.path)
                    }
                },
                onReturned = {
                    if (localUri == null) afterPlayerReturn {
                        showTorrentBuffer(entry.hash, file.id, startPreload = false, trackDownload = seriesId != null) { launchPlayer(null, null) }
                    } else if (jobId != null) afterPlayerReturn {
                        // The writer may have finished while VLC was open, replacing the focused row.
                        playerReturnFocus = jobId
                    }
                }, onCompleted = if (orderedSeries) ({
                    afterPlayerReturn { playerPackage ->
                        if (TorrPlaybackPreferences.autoNext(this@MovieLibraryActivity)) adjacent(1, playerPackage)
                    }
                }) else null,
                episodeOrderUnknown = localUri == null && seriesId != null && videos.size > 1 && !orderedSeries,
                resumeIdentity = if (localUri != null) url else null, askResume = choice.askResume, preferredPackage = preferredPackage,
                canPrevious = orderedSeries && index > 0,
                canNext = orderedSeries && index + 1 < videos.size,
                onNavigate = if (orderedSeries) ({ direction ->
                    afterPlayerReturn { playerPackage -> adjacent(direction, playerPackage) }
                }) else null,
                onClosed = { localUri?.let { TorrGrowingVideo.close(this@MovieLibraryActivity, it) } })
        }
        launchPlayer(choice.localUri, choice.jobId)
    }

    private fun showTorrentGrowing(job: TorrDownloadJob, openPlayer: (Uri) -> Unit, onResumed: () -> Unit = {}) {
        bufferDialog?.dismiss()
        var dialog: AlertDialog? = null
        dialog = TorrPreparationDialog.showGrowing(this, job, openPlayer, onResumed = onResumed) {
            if (bufferDialog === dialog) bufferDialog = null
        }
        bufferDialog = dialog
    }

    private fun showTorrentBuffer(hash: String, fileId: Int, startPreload: Boolean = true, trackDownload: Boolean = false, downloadPreparation: Job? = null,
                                  damagedLocalCopy: Boolean = false, openPlayer: () -> Unit) {
        val movieId = selected?.id
        bufferDialog?.dismiss()
        var dialog: AlertDialog? = null
        // Keep the attempt visible even when preparation failed before a player was selected.
        dialog = TorrPreparationDialog.show(this, hash, fileId, onOpen = openPlayer,
            onDismiss = {
                if (bufferDialog === dialog) {
                    bufferDialog = null
                    lastPreparedMovie = movieId
                    lastPreparedTorrent = MovieTorrentRef(hash, TorrBackend.EXTERNAL)
                    lastPreparedFileId = fileId
                }
            },
            startPreload = startPreload, trackDownload = trackDownload,
            downloadPreparation = downloadPreparation, damagedLocalCopy = damagedLocalCopy)
        bufferDialog = dialog
    }

    /** An explicit snapshot of the last prepared torrent; it does not resume or start playback. */
    private fun showLastTorrentStatus(torrent: MovieTorrentRef) {
        val dialog = AlertDialog.Builder(this, R.style.MovieTransfer)
            .setTitle(R.string.movies_status_title)
            .setMessage(R.string.movies_status_loading)
            .setNegativeButton(R.string.movies_cancel, null)
            .setPositiveButton(R.string.movies_status_refresh, null)
            .create()
        var request: Job? = null
        bufferDialog?.dismiss()
        bufferDialog = dialog
        dialog.setOnDismissListener { request?.cancel(); if (bufferDialog === dialog) bufferDialog = null }
        dialog.show()
        fun refreshStatus() {
            if (request?.isActive == true) return
            dialog.setMessage(getString(R.string.movies_status_loading))
            request = lifecycleScope.launch {
                val result = runCatching {
                    withDownloadTorrServer(this@MovieLibraryActivity, torrent.backend) { port, authorize ->
                        TorrServerCatalog.status(torrent.hash, port, authorize = authorize)
                    }
                }
                if (!isActive || !dialog.isShowing) return@launch
                val entry = result.getOrNull()
                if (entry == null) {
                    dialog.setMessage(getString(R.string.movies_status_unavailable))
                    return@launch
                }
                dialog.setMessage(torrentStatusText(this@MovieLibraryActivity, entry))
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { refreshStatus() }
        refreshStatus()
    }

    private fun restoreMissingTorrent(torrent: MovieTorrentRef) {
        if (busy || torrent != missingTorrent) return
        val movieId = selected?.id ?: return
        val generation = ++requestGeneration
        busy = true; progressMessage = getString(R.string.movies_restore_working); error = ""
        lifecycleScope.launch {
            try {
                withDownloadTorrServer(this@MovieLibraryActivity, torrent.backend) { port, authorize ->
                    TorrServerCatalog.restoreByHash(torrent.hash, port, authorize)
                }
                if (generation != requestGeneration || selected?.id != movieId || isFinishing || isDestroyed) return@launch
                missingTorrent = null
                sourceRemovalVersion++
                toast(R.string.movies_restore_sent)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == requestGeneration && selected?.id == movieId && !isFinishing && !isDestroyed)
                    error = getString(R.string.movies_torrent_error)
            } finally {
                if (generation == requestGeneration) busy = false
            }
        }
    }

    private fun chooseStream(stream: MovieStreamOption, choosePlayer: Boolean = false) {
        if (busy && sourceLookupJob?.isActive != true) return
        if (stream.external) {
            if (sourceLookupJob?.isActive == true) stopSourceLookup()
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(stream.uri)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                .onFailure { toast(R.string.movies_external_unavailable) }
            return
        }
        val movie = saveSelected() ?: return
        val label = listOf(stream.name, stream.description).filter { it.isNotBlank() }.joinToString(" · ").take(256)
        val source = MovieSource(label, stream.uri, stream.fileIndex, stream.sizeBytes, stream.filenameHint)
        if (movie.mediaType == "series") { play(source, sourceEpisode, choosePlayer); return }
        val updated = movie.copy(sources = movie.sources.filterNot { it.uri == source.uri && it.fileIndex == source.fileIndex } + source)
        if (runCatching { MovieLibraryStore.save(this, updated) }.getOrDefault(false)) { refresh(); play(source, choosePlayer = choosePlayer) }
        else toast(R.string.movies_source_failed)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable private fun MovieScreen() {
        val page = navigation.page
        val downloads by TorrDownloadStore.jobs.collectAsStateWithLifecycle()
        val journalState by TorrDownloadStartup.state.collectAsStateWithLifecycle()
        val playFocus = remember { FocusRequester() }
        val savedFocus = remember { FocusRequester() }
        val returnCardFocus = remember { FocusRequester() }
        val savedScroll = rememberLazyListState()
        val resultsScroll = key(navigation.query) { rememberLazyListState() }
        val pageScroll = when (page) {
            "saved" -> savedScroll
            "results" -> resultsScroll
            else -> key(page) { rememberLazyListState() }
        }
        var returnListPlaced by remember(page) { mutableStateOf(false) }
        // A nonempty value identifies a saved card or search result; an empty value returns to the toolbar.
        var listReturnTarget by rememberSaveable { mutableStateOf<String?>(null) }
        val currentSaved by rememberUpdatedState(saved)
        val offerCatalogLookup = pendingTorrent != null && navigation.query.isNotBlank()
        fun goBack() {
            if (navigation.page == "saved") {
                stopSourceLookup()
                finish()
            } else if (navigation.page == "detail" && navigation.detailFromSearch && navigation.results.isNotEmpty()) {
                listReturnTarget = selected?.let { "${it.mediaType}:${it.id}" }.orEmpty()
                leaveMoviePage("results")
            } else {
                listReturnTarget = if (navigation.page == "detail") selected?.id.orEmpty() else ""
                leaveMoviePage("saved")
            }
        }
        BackHandler(enabled = page != "saved" && !videoPlayer.isOpen, onBack = ::goBack)
        LaunchedEffect(page, listReturnTarget) {
            if (page != "saved" && page != "results") return@LaunchedEffect
            val id = listReturnTarget ?: return@LaunchedEffect
            if (id.isNotEmpty()) snapshotFlow { returnListPlaced }.first { it }
            val index = when {
                id.isEmpty() -> -1
                page == "results" -> navigation.results.indexOfFirst { "${it.mediaType}:${it.id}" == id }
                else -> currentSaved.indexOfFirst { it.id == id }
            }
            val focus = if (index < 0) savedFocus else {
                val layout = pageScroll.layoutInfo
                val visible = layout.visibleItemsInfo.any { item ->
                    item.key == id && item.offset >= layout.viewportStartOffset &&
                        item.offset + item.size <= layout.viewportEndOffset
                }
                val headerRows = when {
                    page == "saved" && offerCatalogLookup -> 2
                    pendingTorrent != null -> 1
                    else -> 0
                }
                if (!visible) pageScroll.scrollToItem(index + headerRows)
                returnCardFocus
            }
            withFrameNanos { }
            val restored = runCatching { focus.requestFocus() }.getOrDefault(false)
            if (!restored && focus !== savedFocus) runCatching { savedFocus.requestFocus() }
            listReturnTarget = null
        }
        val lastEpisode = rememberLastEpisode(selected?.takeIf { it.mediaType == "series" }?.id)
        val recoveryMovie = selected?.takeIf { page == "detail" && discoverSavedSources }
        val recoverySources = saved.firstOrNull { it.id == recoveryMovie?.id }?.sources
        // Keep this outside LazyColumn: scrolling the title out of view must not restart discovery.
        LaunchedEffect(recoveryMovie?.id, recoverySources) {
            val movie = recoveryMovie ?: return@LaunchedEffect
            if (!TorrDownloadStartup.prepare(applicationContext)) return@LaunchedEffect
            val hashes = recoverySources.orEmpty().mapNotNull { source ->
                MovieTorrentRef.parse(source.uri)?.takeIf { it.backend == TorrBackend.EXTERNAL }?.hash
            }
            if (hashes.isNotEmpty()) try {
                withContext(Dispatchers.IO) { TorrPrefetch.recoverSaved(applicationContext, movie.id, hashes) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Discovery is optional; an unreadable journal or unavailable server must not close the card.
            }
        }
        val offlineFocus = remember { FocusRequester() }
        val returnToDelete = deleteFolderReturnFocus != null
        val returnEpisodeFocus = deleteFolderReturnFocus ?: folderAccessReturnFocus ?: playerReturnFocus
        // The file keeps its job ID when it moves from the active section into saved episodes.
        LaunchedEffect(returnEpisodeFocus, returnToDelete, downloads, journalState, page) {
            val id = returnEpisodeFocus ?: return@LaunchedEffect
            val present = page == "detail" && downloads.any {
                it.id == id && (it.state == "done" || id == playerReturnFocus) && it.prefetchMovieId == selected?.id
            }
            if (present) {
                withFrameNanos { }
                runCatching { offlineFocus.requestFocus() }
            } else if (page == "detail" && journalState != TorrDownloadStartupState.READY &&
                journalState != TorrDownloadStartupState.FAILED) {
                return@LaunchedEffect
            }
            if (returnToDelete) deleteFolderReturnFocus = null else folderAccessReturnFocus = null
            playerReturnFocus = null
        }
        LaunchedEffect(sourceRemovalVersion) {
            if (sourceRemovalVersion > 0) {
                withFrameNanos { }
                runCatching { savedFocus.requestFocus() }
            }
        }
        val pixels = LocalWindowInfo.current.containerSize
        val viewport = with(LocalDensity.current) { DpSize(pixels.width.toDp(), pixels.height.toDp()) }
        val wide = viewport.width >= 800.dp
        val horizontalPadding = if (viewport.width < 600.dp) 16.dp else 36.dp
        // Request focus once on entry. A progress tick or a change of source must never steal it.
        LaunchedEffect(page, selected?.id) {
            if (page != "detail" || returnEpisodeFocus != null || sourceSwitchFocus != null ||
                pendingTorrent != null || videoPlayer.isOpen) return@LaunchedEffect
            withFrameNanos { }
            runCatching { playFocus.requestFocus() }
        }
        Column(Modifier.fillMaxSize().background(Color(0xFF0A0A0A)).padding(horizontal = horizontalPadding, vertical = 22.dp)) {
            Text(tr(R.string.media_tab_title), color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MovieButton(tr(R.string.movies_saved), Modifier.focusRequester(savedFocus)) {
                    listReturnTarget = null
                    leaveMoviePage("saved")
                }
                MovieButton(tr(R.string.movies_search)) {
                    listReturnTarget = null
                    search()
                }
                MovieButton(tr(R.string.movies_addons)) {
                    listReturnTarget = null
                    leaveMoviePage("addons")
                }
                MovieButton(tr(R.string.back), onClick = ::goBack)
            }
            if (pendingTorrent != null && page in setOf("saved", "results")) {
                Text(tr(R.string.movies_attach_help), color = Color.LightGray, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
            }
            if (busy) Text(progressMessage.ifBlank { tr(R.string.movies_searching) }, color = Color(0xFFCCFF00), modifier = Modifier.padding(vertical = 8.dp))
            if (error.isNotBlank()) Text(error, color = Color(0xFFFFA69A), modifier = Modifier.padding(vertical = 8.dp))
            Spacer(Modifier.height(10.dp))
            val poster = if (page == "detail") saved.firstOrNull { it.id == selected?.id } else null
            val movieDownloads = remember(downloads, page, selected?.id, journalState) {
                if (page == "detail" && selected != null && journalState == TorrDownloadStartupState.READY)
                    downloads.filter { it.prefetchMovieId == selected?.id } else emptyList()
            }
            MediaPageContent(poster, viewport, pageScroll,
                modifier = Modifier.weight(1f).then(
                    if (page == "saved" || page == "results") Modifier.onGloballyPositioned { returnListPlaced = true } else Modifier
                )) {
                if (pendingTorrent != null && page in setOf("saved", "results")) item(key = "create-local-torrent-card") {
                    SettingRow(tr(R.string.movies_local_create), tr(R.string.movies_local_hint), onClick = { createLocalTorrentCard() })
                }
                when (page) {
                    "saved" -> {
                        if (offerCatalogLookup) item(key = "search-pending-torrent") {
                            SettingRow(tr(R.string.movies_catalog_lookup), navigation.query, onClick = { searchFor(navigation.query) })
                        }
                        if (saved.isEmpty() && pendingTorrent == null) item { Text(tr(R.string.movies_empty), color = Color.LightGray) }
                        items(saved, key = { it.id }) { movie ->
                            SettingRow(movie.title, movie.year,
                                modifier = if (movie.id == listReturnTarget) Modifier.focusRequester(returnCardFocus) else Modifier,
                                onClick = {
                                    listReturnTarget = null
                                    openMovie(movie.catalogItem())
                                })
                        }
                    }
                    "results" -> {
                        if (!busy && navigation.results.isEmpty()) item {
                            if (navigation.searchCompleted) Text(tr(R.string.movies_no_results), color = Color.LightGray)
                            else SettingRow(tr(R.string.movies_search), navigation.query, onClick = { search() })
                        }
                        items(navigation.results, key = { "${it.mediaType}:${it.id}" }) { movie ->
                            SettingRow(movie.title, listOf(movie.year,
                                tr(if (movie.mediaType == "series") R.string.movies_type_series else R.string.movies_type_movie)
                            ).filter { it.isNotBlank() }.joinToString(" · "),
                                modifier = if ("${movie.mediaType}:${movie.id}" == listReturnTarget)
                                    Modifier.focusRequester(returnCardFocus) else Modifier,
                                onClick = { listReturnTarget = null; openMovie(movie) })
                        }
                    }
                    "addons" -> {
                        item { Text(tr(R.string.movies_addon_privacy), color = Color.LightGray, fontSize = 13.sp) }
                        item { SettingRow(tr(R.string.movies_add_addon), onClick = { addAddon() }) }
                        items(addons, key = { it.addon.manifestUrl }) { entry ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SettingRow(entry.addon.name, tr(if (entry.enabled) R.string.movies_disable else R.string.movies_enable), modifier = Modifier.weight(1f), onClick = {
                                    if (!readFailed && runCatching { MovieAddonPreferences.save(this@MovieLibraryActivity, entry.copy(enabled = !entry.enabled)) }.getOrDefault(false)) refresh()
                                    else toast(R.string.movies_source_failed)
                                })
                                SettingRow(tr(R.string.movies_remove_addon), modifier = Modifier.widthIn(max = 180.dp), onClick = { confirmRemoveAddon(entry) })
                            }
                        }
                    }
                    "detail" -> {
                        val movie = selected
                        if (movie != null) {
                            val stored = poster
                            item {
                                Text(movie.title, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                                val type = tr(if (movie.mediaType == "series") R.string.movies_type_series else R.string.movies_type_movie)
                                Text(listOf(type, movie.year).filter { it.isNotBlank() }.joinToString("  ·  "),
                                    color = Color.LightGray, fontSize = 14.sp)
                            }
                            val linked = movieDownloads
                            val preparedTorrent = lastPreparedTorrent?.takeIf { ref ->
                                lastPreparedMovie == movie.id && ref.backend == TorrBackend.EXTERNAL &&
                                    linked.none { it.hash.equals(ref.hash, true) && it.backend == ref.backend && it.index == lastPreparedFileId }
                            }
                            if (preparedTorrent != null) item(key = "last-torrent-status") {
                                val inView by remember(pageScroll) { derivedStateOf {
                                    pageScroll.layoutInfo.visibleItemsInfo.any { it.key == "last-torrent-status" }
                                } }
                                MovieStreamStatus(preparedTorrent.hash, lastPreparedFileId,
                                    visible = inView && !busy && bufferDialog == null && !videoPlayer.isOpen) { showLastTorrentStatus(preparedTorrent) }
                            }
                            if (movie.description.isNotBlank()) item {
                                Text(movie.description, color = Color.LightGray, fontSize = 14.sp)
                            }
                            val (offlineEpisodes, partialEpisodes) = linked.partition { it.state == "done" }
                            if (journalState != TorrDownloadStartupState.READY) item {
                                if (journalState == TorrDownloadStartupState.FAILED) SettingRow(
                                    tr(R.string.torr_download_failed), tr(R.string.torr_download_refresh), onClick = {
                                        lifecycleScope.launch { TorrDownloadStartup.prepare(applicationContext) }
                                    })
                                else Text(tr(R.string.torr_download_loading), color = Color.LightGray, fontSize = 14.sp)
                            }
                            if (journalState == TorrDownloadStartupState.READY && movie.mediaType == "series" && offlineEpisodes.isEmpty() && partialEpisodes.isEmpty()) item {
                                val message = when {
                                    TorrPrefetch.count(this@MovieLibraryActivity) == 0 -> R.string.prefetch_status_disabled
                                    !TorrPrefetch.destinationAvailable(this@MovieLibraryActivity) -> R.string.prefetch_status_folder
                                    else -> R.string.prefetch_status_waiting
                                }
                                Text(tr(message), color = Color.LightGray, fontSize = 14.sp)
                            }
                            if (partialEpisodes.isNotEmpty()) item { Text(tr(if (movie.mediaType == "series") R.string.prefetch_in_progress else R.string.offline_in_progress), color = Color.LightGray, fontSize = 14.sp) }
                            items(partialEpisodes, key = { "offline-partial:${it.id}" }) { job ->
                                val live = if (job.state == "running")
                                    TorrDownloadLiveProgress.current.collectAsStateWithLifecycle().value else null
                                val displayOffset = downloadDisplayOffset(job, live)
                                val speed = rememberDownloadSpeed(job)
                                val status = when (job.state) {
                                    "queued" -> if (job.error == TORR_WAITING_SERVER) R.string.torr_download_waiting_server else R.string.torr_download_queued
                                    "running" -> job.runningStatus()
                                    "paused" -> R.string.torr_download_paused
                                    "finalizing" -> R.string.torr_download_finalizing
                                    else -> when (job.error) {
                                        "space" -> R.string.torr_download_low_space
                                        "space_unavailable" -> R.string.torr_download_space_unknown
                                        "storage" -> R.string.torr_download_storage_error
                                        "video_invalid" -> R.string.torr_download_video_invalid
                                        "source_timeout" -> R.string.torr_download_source_timeout
                                        "source_connect" -> R.string.torr_download_source_connect
                                        "source_response" -> R.string.torr_download_source_response
                                        "source_changed" -> R.string.torr_download_source_changed
                                        else -> R.string.torr_download_error
                                    }
                                }
                                val canPause = job.state == "queued" || job.state == "running"
                                val canDelete = job.state == "paused" || job.state == "error"
                                val canResume = canDelete && job.error != "video_invalid"
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val meter = fileMeter(job, displayOffset, status, speed)
                                    TransferRow(meter.copy(label = job.name.ifBlank { meter.label }), play = true,
                                        modifier = Modifier.weight(1f)
                                            .then(if (job == partialEpisodes.first()) Modifier.focusRequester(playFocus) else Modifier)
                                            .then(if (job.id == playerReturnFocus) Modifier.focusRequester(offlineFocus) else Modifier)) {
                                        prepareTorrent(Uri.parse(MovieTorrentRef(job.hash, job.backend).uri), null, false, null,
                                            exactFileId = job.index, exactJobId = job.id)
                                    }
                                    if (canPause || canResume) CompactIconButton(
                                        if (canPause) CompactIcon.Pause else CompactIcon.Download,
                                        tr(if (canPause) R.string.prefetch_pause_download else R.string.prefetch_resume_download),
                                    ) {
                                        runCatching {
                                            if (canPause) TorrDownloadActions.pause(this@MovieLibraryActivity, job.id)
                                            else TorrDownloadActions.start(this@MovieLibraryActivity, job.id)
                                        }.onFailure { toast(R.string.torr_download_failed) }
                                    }
                                    if (canDelete) CompactIconButton(CompactIcon.Trash, tr(R.string.prefetch_delete)) {
                                        AlertDialog.Builder(this@MovieLibraryActivity).setTitle(R.string.prefetch_delete)
                                            .setMessage(getString(R.string.prefetch_delete_partial_confirm, job.name))
                                            .setPositiveButton(R.string.prefetch_delete) { _, _ ->
                                                lifecycleScope.launch {
                                                    val ok = withContext(Dispatchers.IO) { runCatching { TorrDownloadDocuments.discard(this@MovieLibraryActivity, job.id) }.isSuccess }
                                                    if (!ok) toast(R.string.prefetch_delete_failed)
                                                }
                                            }.setNegativeButton(R.string.cancel, null).show()
                                    }
                                }
                            }
                            if (offlineEpisodes.isNotEmpty()) item { Text(tr(if (movie.mediaType == "series") R.string.prefetch_saved_episodes else R.string.offline_saved_files), color = Color.LightGray, fontSize = 14.sp) }
                            items(offlineEpisodes, key = { "offline:${it.id}" }) { job ->
                                val restoreAccess = needsFolderAccess(job)
                                val integrity by produceState<SavedVideoIntegrity.Result?>(null, job, restoreAccess) {
                                    // Without a folder grant the file cannot be read; the row below offers restoration.
                                    value = if (restoreAccess) null
                                        else withContext(Dispatchers.IO) { TorrPrefetch.savedStatus(this@MovieLibraryActivity, job) }
                                }
                                val status = when {
                                    restoreAccess -> R.string.prefetch_missing
                                    integrity == SavedVideoIntegrity.Result.VALID -> R.string.torr_download_done
                                    integrity == SavedVideoIntegrity.Result.INVALID -> R.string.prefetch_damaged
                                    integrity == SavedVideoIntegrity.Result.UNAVAILABLE -> R.string.prefetch_missing
                                    else -> R.string.prefetch_checking
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    SettingRow(job.name, tr(status), trailing = "", leadingIcon = CompactIcon.Play,
                                        modifier = Modifier.weight(1f).then(
                                            if (partialEpisodes.isEmpty() && job == offlineEpisodes.first())
                                                Modifier.focusRequester(playFocus) else Modifier
                                        ).then(
                                            if (!returnToDelete && !restoreAccess && job.id == returnEpisodeFocus) Modifier.focusRequester(offlineFocus) else Modifier)) {
                                        if (folderAccessBusy) return@SettingRow
                                        if (restoreAccess) restoreFolderAccess(job)
                                        else prepareTorrent(Uri.parse(MovieTorrentRef(job.hash, job.backend).uri), null, false, null,
                                            exactFileId = job.index, exactJobId = job.id)
                                    }
                                    CompactIconButton(CompactIcon.Trash, tr(R.string.prefetch_delete),
                                        modifier = if (returnToDelete && job.id == returnEpisodeFocus) Modifier.focusRequester(offlineFocus) else Modifier) {
                                        requestEpisodeDeletion(job)
                                    }
                                }
                                if (restoreAccess) SettingRow(tr(R.string.torr_folder_access_restore), tr(R.string.torr_folder_access_finished_hint),
                                    modifier = if (!returnToDelete && job.id == returnEpisodeFocus) Modifier.focusRequester(offlineFocus) else Modifier,
                                    onClick = { restoreFolderAccess(job) })
                            }
                            missingTorrent?.let { torrent -> item(key = "restore-torrent") {
                                SettingRow(tr(R.string.movies_restore_torrent), tr(R.string.movies_restore_hint), onClick = { restoreMissingTorrent(torrent) })
                            }; item(key = "restore-torrent-file") {
                                SettingRow(tr(R.string.movies_restore_file), tr(R.string.movies_restore_file_hint), onClick = { addFile(torrent) })
                            } }
                            if (pendingTorrent != null) item { SettingRow(tr(R.string.movies_attach_torrent), pendingTorrentTitle, onClick = { attachPendingTorrent() }) }
                            if (movie.id.matches(Regex("tt[0-9]{1,16}"))) item {
                                SettingRow(tr(if (movie.mediaType == "series") R.string.movies_find_episode_sources else R.string.movies_sources),
                                    onClick = { if (movie.mediaType == "series") chooseEpisode() else findSources() })
                            }
                            if (lastEpisode != null) item(key = "last-episode") {
                                SettingRow(tr(R.string.movies_last_episode), getString(R.string.movies_episode_selected, lastEpisode.season, episodeLabel(lastEpisode)),
                                    onClick = { findSources(lastEpisode) })
                            }
                            stored?.sources?.let { savedSources ->
                                items(savedSources, key = { "saved:${it.uri}:${it.fileIndex}" }) { source ->
                                    val optionsFocus = remember { FocusRequester() }
                                    val focusAfterSwitch = sourceSwitchFocus?.let { it.movieId == movie.id && it.source == source } == true
                                    LaunchedEffect(focusAfterSwitch) {
                                        if (focusAfterSwitch) {
                                            withFrameNanos { }
                                            runCatching { optionsFocus.requestFocus() }
                                            sourceSwitchFocus = null
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        val sourceLabel = if (source.uri.startsWith("content:", ignoreCase = true) && source.label.startsWith("raw:/"))
                                            source.label.substringAfterLast('/').ifBlank { source.label }
                                        else source.label
                                        SettingRow(tr(R.string.movies_play), sourceLabel, modifier = Modifier.weight(1f).then(
                                            if (linked.isEmpty() && source == savedSources.first())
                                                Modifier.focusRequester(playFocus) else Modifier),
                                            leadingIcon = CompactIcon.Play, trailing = "", onClick = {
                                            if (canDefaultToAce(source) && preferredAceSource(movie.id) == source.uri) openTorrentInAce(source)
                                            else play(source)
                                        })
                                        CompactIconButton(CompactIcon.Settings, tr(R.string.movies_source_options),
                                            modifier = Modifier.focusRequester(optionsFocus), onClick = {
                                            cancelPendingTorrentPlayback()
                                            val canOpenInAce = Uri.parse(source.uri).scheme.equals("content", ignoreCase = true)
                                            val canPreferAce = canDefaultToAce(source)
                                            val isPreferredAce = canPreferAce && preferredAceSource(movie.id) == source.uri
                                            val torrent = MovieTorrentRef.parse(source.uri)
                                            val options = buildList<Pair<Int, () -> Unit>> {
                                                add(R.string.movies_choose_player to { play(source, choosePlayer = true) })
                                                if (isTorrentSource(source)) add(R.string.offline_save to { saveTorrentOffline(source) })
                                                if (canOpenInAce) add(R.string.movies_open_in_ace to { openTorrentInAce(source) })
                                                if (canPreferAce) {
                                                    val label = if (isPreferredAce) R.string.movies_ace_clear_default else R.string.movies_ace_make_default
                                                    add(label to {
                                                        val editor = getSharedPreferences("orbit", MODE_PRIVATE).edit()
                                                        if (isPreferredAce) editor.remove(preferredAceKey(movie.id))
                                                        else editor.putString(preferredAceKey(movie.id), source.uri)
                                                        editor.apply()
                                                    })
                                                }
                                                if (torrent != null && (torrent.backend == TorrBackend.BUNDLED || ManagedTorrServer.isAvailable(this@MovieLibraryActivity))) {
                                                    val label = if (torrent.backend == TorrBackend.BUNDLED) R.string.movies_use_external_torrserver
                                                        else R.string.movies_use_bundled_torrserver
                                                    add(label to { switchTorrentSource(SourceSwitchRequest(movie.id, source)) })
                                                }
                                                add(R.string.movies_remove_source to { confirmRemoveSource(movie.id, source) })
                                            }
                                            AlertDialog.Builder(this@MovieLibraryActivity).setTitle(R.string.movies_source_options)
                                                .setItems(options.map { getString(it.first) }.toTypedArray()) { _, index -> options[index].second() }
                                                .setNegativeButton(R.string.movies_cancel, null).show()
                                        })
                                    }
                                    val estimate = source.sizeBytes?.let { size -> movie.durationSeconds?.let { MoviePlaybackEstimator.estimate(size, it, null) } }
                                    if (estimate != null) Text(tr(R.string.movies_estimate_average, String.format(java.util.Locale.ROOT, "%.1f", estimate.averageBitsPerSecond / 1_000_000)), color = Color.LightGray)
                                }
                            }
                            item(key = "movie-management") {
                                FlowRow(Modifier.fillMaxWidth().padding(top = 10.dp), maxItemsInEachRow = if (wide) 2 else 1,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SettingRow(tr(R.string.movies_add_link), modifier = Modifier.weight(1f),
                                        leadingIcon = CompactIcon.Add, onClick = { addLink() })
                                    SettingRow(tr(R.string.movies_add_file), modifier = Modifier.weight(1f),
                                        leadingIcon = CompactIcon.Folder, onClick = { addFile() })
                                    if (movie.id.startsWith("local:")) SettingRow(tr(R.string.movies_local_edit),
                                        modifier = Modifier.weight(1f), leadingIcon = CompactIcon.Settings, onClick = { editLocalCard(movie) })
                                    SettingRow(tr(if (stored == null) R.string.movies_save else R.string.movies_remove),
                                        modifier = Modifier.weight(1f), leadingIcon = if (stored == null) CompactIcon.Add else CompactIcon.Close) {
                                        if (stored == null) saveSelected() else confirmRemoveMovie(stored, ::goBack)
                                    }
                                }
                            }
                            if (!busy && !searchedSources && sources.isEmpty() && stored?.sources.isNullOrEmpty() && (movie.mediaType == "series" || addons.isEmpty()))
                                item { Text(tr(if (movie.mediaType == "series") R.string.movies_no_series_sources else R.string.movies_no_sources), color = Color.LightGray) }
                            sourceEpisode?.let { episode -> item { Text(getString(R.string.movies_episode_selected, episode.season, episodeLabel(episode)), color = Color.LightGray) } }
                            if (searchedSources && !busy && sources.isEmpty() && error.isBlank()) item { Text(tr(R.string.movies_search_empty), color = Color.LightGray) }
                            itemsIndexed(sources, key = { index, _ -> "found:$index" }) { _, stream ->
                                val hint = if (stream.external) listOf(tr(R.string.movies_external_open), stream.description).filter { it.isNotBlank() }.joinToString(" · ") else stream.description
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SettingRow(stream.name.ifBlank { tr(if (stream.external) R.string.movies_external_open else R.string.movies_play) }, hint, modifier = Modifier.weight(1f), onClick = { chooseStream(stream) })
                                    if (!stream.external) SettingRow(tr(R.string.movies_choose_player), modifier = Modifier.widthIn(max = 180.dp), onClick = { chooseStream(stream, choosePlayer = true) })
                                }
                                val estimate = stream.sizeBytes?.let { size -> movie.durationSeconds?.let { MoviePlaybackEstimator.estimate(size, it, null) } }
                                if (estimate != null) Text(tr(R.string.movies_estimate_average, String.format(java.util.Locale.ROOT, "%.1f", estimate.averageBitsPerSecond / 1_000_000)), color = Color.LightGray)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable private fun rememberLastEpisode(seriesId: String?): MovieEpisode? {
        val prefs = remember { getSharedPreferences("orbit", MODE_PRIVATE) }
        fun read(): MovieEpisode? = seriesId?.let { id ->
            runCatching { decodeEpisodeHistory(id, prefs.getString(episodeHistoryKey(id), null)) }.getOrNull()
        }
        var episode by remember(seriesId) { mutableStateOf(read()) }
        DisposableEffect(prefs, seriesId) {
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (seriesId != null && (key == null || key == episodeHistoryKey(seriesId))) episode = read()
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            episode = read()
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        return episode
    }
}

@Composable private fun MovieButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    androidx.tv.material3.Surface(
        onClick = onClick, modifier = modifier.touchSurface(onClick = onClick),
        shape = androidx.tv.material3.ClickableSurfaceDefaults.shape(androidx.compose.foundation.shape.RoundedCornerShape(4.dp)),
        colors = androidx.tv.material3.ClickableSurfaceDefaults.colors(
            containerColor = Color(0xFF1F1F21), contentColor = Color(0xFFF5F5F5),
            focusedContainerColor = Color(0xFFCCFF00), focusedContentColor = Color(0xFF0A0A0A)),
        scale = androidx.tv.material3.ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Text(label, Modifier.padding(horizontal = 18.dp, vertical = 11.dp), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}
