package tv.orbit.shield

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The screen is split into non-restartable children so ART can compile each method; the parent
// keeps every remembered state, so the children read and write the same state objects as before.
@Composable internal fun TorrDownloadUi(activity: MainActivity, initialFocus: FocusRequester, wide: Boolean = false) {
    val backend = TorrDownloadBackendOptions.observe(activity)
    key(backend) { TorrentDownloads(activity, backend, initialFocus, wide) }
}

private enum class DownloadEntry { LINK, BROWSER }

@Composable
private fun TorrentDownloads(activity: MainActivity, backend: TorrBackend, initialFocus: FocusRequester, wide: Boolean) {
    val scope = rememberCoroutineScope()
    val jobsState = TorrDownloadStore.jobs.collectAsStateWithLifecycle()
    val liveProgressState = TorrDownloadLiveProgress.current.collectAsStateWithLifecycle()
    val entriesState = remember { mutableStateOf<List<TorrCatalogEntry>>(emptyList()) }
    var entries by entriesState
    val selectedState = remember { mutableStateOf<TorrCatalogEntry?>(null) }
    var selected by selectedState
    val magnetState = remember { mutableStateOf("") }
    var magnet by magnetState
    val busyState = remember { mutableStateOf(false) }
    var busy by busyState
    val preparingHashState = remember { mutableStateOf<String?>(null) }
    val metadataRetryInFlightState = remember { mutableStateOf(false) }
    var metadataRetryInFlight by metadataRetryInFlightState
    val metadataRetryGenerationState = remember { mutableStateOf(0L) }
    var metadataRetryGeneration by metadataRetryGenerationState
    val failedState = remember { mutableStateOf(false) }
    var failed by failedState
    val journalFailedState = remember { mutableStateOf(false) }
    var journalFailed by journalFailedState
    val journalLoadingState = remember { mutableStateOf(true) }
    var journalLoading by journalLoadingState
    var removingJobId by remember { mutableStateOf<String?>(null) }
    val discardErrorIdState = remember { mutableStateOf<String?>(null) }
    val pageState = remember { mutableStateOf(0) }
    var page by pageState
    val filePageState = remember { mutableStateOf(0) }
    var filePage by filePageState
    val jobPageState = rememberSaveable { mutableStateOf(0) }
    var jobPage by jobPageState
    val showFinishedState = rememberSaveable { mutableStateOf(false) }
    var showFinished by showFinishedState
    val showHttpDownloadState = remember { mutableStateOf(false) }
    var showHttpDownload by showHttpDownloadState
    val httpInitialAddressState = remember { mutableStateOf("") }
    var httpInitialAddress by httpInitialAddressState
    val httpSessionState = remember { mutableStateOf<HttpDownloadSession?>(null) }
    var httpSession by httpSessionState
    // Only the destination survives recreation. The link form and session stay in memory.
    var browserRebindId by rememberSaveable { mutableStateOf<String?>(null) }
    var httpRebindReturnId by rememberSaveable { mutableStateOf<String?>(null) }
    var httpEntry by rememberSaveable { mutableStateOf<DownloadEntry?>(null) }
    val openingHttpState = remember { mutableStateOf(false) }
    val httpLinkFocus = remember { FocusRequester() }
    val browserFocus = remember { FocusRequester() }
    val folderAccessRequestState = rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var folderAccessRequest by folderAccessRequestState
    val folderAccessReturnFocusState = rememberSaveable { mutableStateOf<String?>(null) }
    var folderAccessReturnFocus by folderAccessReturnFocusState
    // Whether the completed row's game button, rather than the row itself, started the restore.
    val folderAccessFromGameState = rememberSaveable { mutableStateOf(false) }
    var folderAccessFromGame by folderAccessFromGameState
    val folderAccessBusyState = remember { mutableStateOf(false) }
    var folderAccessBusy by folderAccessBusyState
    val folderGrantsState = remember { mutableStateOf<Set<TorrDownloadFolderAccess.Identity>?>(null) }
    var folderGrants by folderGrantsState
    // Completed files only need to be read; their recorded folder may hold a read-only grant.
    var folderReadGrants by remember { mutableStateOf<Set<TorrDownloadFolderAccess.Identity>?>(null) }
    fun needsSiteSession(job: TorrDownloadJob) = job.requiresHttpSession && TorrDownloadStore.sessionFor(job.id) == null
    fun needsFolderAccess(job: TorrDownloadJob) =
        TorrDownloadFolderAccess.needsRestore(job.state, job.error, job.tree, folderGrants, folderReadGrants)
    fun captureFolderRequest(job: TorrDownloadJob) =
        TorrDownloadFolderAccess.Request(job.id, job.tree, job.document, job.state, job.error)
    val folderSnapshotGeneration = remember { intArrayOf(0) }
    LaunchedEffect(activity.resumeVersion) {
        val generation = ++folderSnapshotGeneration[0]
        val snapshot = withContext(Dispatchers.IO) { TorrDownloadFolderAccess.snapshotGrants(activity.contentResolver) }
        if (generation == folderSnapshotGeneration[0]) {
            folderGrants = snapshot?.readWrite
            folderReadGrants = snapshot?.read
        }
    }
    val hiddenFinishedState = remember(activity) { mutableStateOf(TorrDownloadHistory.read(activity)) }
    var hiddenFinished by hiddenFinishedState
    LifecycleStartEffect(key1 = activity) {
        val stopObserving = TorrDownloadHistory.observe(activity) { hiddenFinished = it }
        onStopOrDispose { stopObserving() }
    }
    val folderAccessPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val saved = folderAccessRequest
        folderAccessRequest = null
        val request = saved?.takeIf { it.size == 5 }
            ?.let { TorrDownloadFolderAccess.Request(it[0], it[1], it[2], it[3], it[4]) }
        folderAccessBusy = true
        ++folderSnapshotGeneration[0]
        scope.launch {
            try {
                val ready = TorrDownloadStartup.prepare(activity.applicationContext)
                val result = withContext(Dispatchers.IO) {
                    val current = if (ready && !PortableMaintenance.running) TorrDownloadStore.jobs.value
                        .firstOrNull { it.id == request?.id }?.let(::captureFolderRequest) else null
                    TorrDownloadFolderAccess.restore(activity.contentResolver, request, current, uri)
                }
                ++folderSnapshotGeneration[0]
                folderGrants = result.grants
                folderReadGrants = result.readGrants
                activity.torrDownloadMessage = activity.getString(when (result.outcome) {
                    TorrDownloadFolderAccess.Outcome.RESTORED -> {
                        val job = TorrDownloadStore.jobs.value.firstOrNull { it.id == request?.id }
                        when {
                            request?.state == "done" -> if (job != null && downloadGameReadsFolder(job))
                                R.string.torr_folder_access_game_restored else R.string.torr_folder_access_finished_restored
                            job != null && needsSiteSession(job) -> R.string.http_download_session_pick_same
                            job?.requiresHttpRestart == true -> R.string.http_download_restart_access_restored
                            else -> R.string.torr_folder_access_restored
                        }
                    }
                    TorrDownloadFolderAccess.Outcome.CANCELLED -> R.string.torr_folder_access_cancelled
                    TorrDownloadFolderAccess.Outcome.DIFFERENT_FOLDER -> R.string.torr_folder_access_different
                    TorrDownloadFolderAccess.Outcome.STALE -> R.string.torr_folder_access_stale
                    TorrDownloadFolderAccess.Outcome.UNAVAILABLE -> R.string.torr_folder_access_failed
                })
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { activity.torrDownloadMessage = activity.getString(R.string.torr_folder_access_failed) }
            finally {
                folderAccessBusy = false
                folderAccessReturnFocus = request?.id
                val all = TorrDownloadStore.jobs.value
                if (request?.state == "done") {
                    // Return to the same completed row without touching the job, file or default folder.
                    val index = TorrDownloadHistory.completed(all, hiddenFinished).indexOfFirst { it.id == request?.id }
                    if (index >= 0) { showFinished = true; jobPage = index / 20 }
                } else {
                    val index = all.filter { it.state != "done" }.indexOfFirst { it.id == request?.id }
                    if (index >= 0) { showFinished = false; jobPage = index / 20 }
                }
            }
        }
    }
    fun restoreFolderAccess(job: TorrDownloadJob, fromGame: Boolean) {
        if (folderAccessBusy || folderAccessRequest != null || PortableMaintenance.running || !needsFolderAccess(job)) return
        val probe = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE)
        val resolved = runCatching { activity.packageManager.resolveActivity(probe,
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo }.getOrNull()
        if (resolved == null || !resolved.enabled || !resolved.applicationInfo.enabled ||
            resolved.packageName == "com.android.tv.frameworkpackagestubs") {
            activity.torrDownloadMessage = activity.getString(R.string.document_picker_unavailable)
            return
        }
        folderAccessFromGame = fromGame
        folderAccessRequest = arrayListOf(job.id, job.tree, job.document, job.state, job.error)
        activity.torrDownloadMessage = activity.getString(
            if (job.state == "done") finishedFolderAccessHint(job) else R.string.torr_folder_access_hint)
        try { folderAccessPicker.launch(android.net.Uri.parse(job.tree)) }
        catch (_: Exception) {
            folderAccessRequest = null
            folderAccessReturnFocus = job.id
            activity.torrDownloadMessage = activity.getString(R.string.document_picker_unavailable)
        }
    }
    val finishedTabFocus = remember { FocusRequester() }
    val finishedFocusIdState = remember { mutableStateOf<String?>(null) }
    var finishedFocusId by finishedFocusIdState
    val chosenFilesState = remember { mutableStateOf<Set<Int>>(emptySet()) }
    var chosenFiles by chosenFilesState
    val showOptionsState = remember { mutableStateOf(false) }
    val showOptions by showOptionsState
    val showMagnetState = remember { mutableStateOf(false) }
    var showMagnet by showMagnetState
    var focusBrowserMagnet by remember { mutableStateOf(false) }
    val magnetSubmitFocus = remember { FocusRequester() }
    val browser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val rebindId = browserRebindId
        browserRebindId = null
        httpRebindReturnId = rebindId
        httpEntry = if (rebindId == null) DownloadEntry.BROWSER else null
        val sessionId = result.data?.getStringExtra(TvBrowserActivity.RESULT_SESSION)
        val session = sessionId?.let(BrowserDownloadDrafts::take)
        if (result.resultCode == Activity.RESULT_OK && !PortableMaintenance.running) {
            val link = result.data?.getStringExtra(TvBrowserActivity.RESULT_LINK).orEmpty()
            val magnetLink = TvBrowserOptions.magnet(link)
            val webLink = TvBrowserOptions.webUrl(link)
            when {
                session != null -> {
                    httpSession = session
                    showHttpDownload = true
                }
                sessionId != null || rebindId != null -> {
                    activity.torrDownloadMessage = activity.getString(R.string.http_download_session_unavailable)
                }
                magnetLink != null -> {
                    httpEntry = null
                    magnet = magnetLink
                    showMagnet = true
                    focusBrowserMagnet = true
                }
                webLink != null -> {
                    httpInitialAddress = webLink.substringBefore('#')
                    showHttpDownload = true
                }
            }
        }
    }
    fun openBrowser(rebindId: String? = null) {
        if (PortableMaintenance.running) return
        browserRebindId = rebindId
        runCatching {
            browser.launch(Intent(activity, TvBrowserActivity::class.java)
                .putExtra(TvBrowserActivity.RESELECT_DOWNLOAD, rebindId != null))
        }.onFailure {
            browserRebindId = null
            activity.torrDownloadMessage = activity.getString(R.string.browser_error_download)
        }
    }
    LaunchedEffect(focusBrowserMagnet, showMagnet, activity.resumeVersion) {
        if (focusBrowserMagnet && showMagnet && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            withFrameNanos { }
            if (runCatching { magnetSubmitFocus.requestFocus() }.getOrDefault(false)) focusBrowserMagnet = false
        }
    }
    val reserveMiBState = remember { mutableStateOf(TorrDownloadSpace.read(activity)) }
    val prefetchCountState = remember { mutableIntStateOf(TorrPrefetch.count(activity)) }
    val prefetchQuotaState = remember { mutableIntStateOf(TorrPrefetch.quota(activity)) }
    val autoRetryState = remember { mutableStateOf(TorrDownloadRetryOptions.read(activity)) }
    val autoCover = rememberTorrentAutoCover()
    val showMediaTorrents = rememberTorrMediaVisibility()
    val mediaPrefs = remember(activity) { activity.getSharedPreferences("orbit", android.content.Context.MODE_PRIVATE) }
    var mediaRevision by remember { mutableIntStateOf(0) }
    // resumeVersion below also covers library changes made while the launcher was stopped.
    LifecycleStartEffect(mediaPrefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == MovieLibraryStore.KEY) mediaRevision++
        }
        mediaPrefs.registerOnSharedPreferenceChangeListener(listener)
        onStopOrDispose { mediaPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val linkedHashesState = remember { mutableStateOf<Set<String>?>(null) }
    var linkedHashes by linkedHashesState
    val linkCheckFailedState = remember { mutableStateOf(false) }
    var linkCheckFailed by linkCheckFailedState
    LaunchedEffect(activity.resumeVersion, activity.torrCatalogRevision, mediaRevision) {
        linkedHashes = null
        linkCheckFailed = false
        linkedHashes = try {
            withContext(Dispatchers.IO) { linkedTorrentHashes(MovieLibraryStore.read(activity.applicationContext), backend) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { linkCheckFailed = true; null }
    }
    LaunchedEffect(linkedHashes, showMediaTorrents) {
        val currentHash = selected?.hash?.lowercase(java.util.Locale.ROOT)
        if (!showMediaTorrents && currentHash != null && linkedHashes?.contains(currentHash) == true) {
            selected = null
            filePage = 0
            chosenFiles = emptySet()
        }
    }
    val fileFocus = remember { FocusRequester() }
    val revision = activity.torrCatalogRevision

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                entries = withDownloadTorrServer(activity, backend, TorrServerCatalog::list)
                failed = false
                page = page.coerceAtMost(((entries.size - 1).coerceAtLeast(0)) / 20)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { entries = emptyList(); failed = true }
            finally { busy = false }
        }
    }
    LaunchedEffect(revision) {
        journalLoading = true
        journalFailed = try {
            !TorrDownloadStartup.prepare(activity.applicationContext)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { true }
        journalLoading = false
        refresh()
    }
    fun removeJobRecord(id: String, finished: Boolean = false) {
        if (journalLoading || journalFailed || removingJobId != null) return
        removingJobId = id
        scope.launch {
            try {
                withContext(Dispatchers.IO) { TorrDownloadStore.removeRecord(activity.applicationContext, id) }
                if (finished) finishedFocusId = id
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
            finally { removingJobId = null }
        }
    }
    fun hideFinished(job: TorrDownloadJob) {
        if (journalLoading || journalFailed || removingJobId != null) return
        if (job.tree == LOCAL_DOWNLOAD_TREE) {
            // The completed row is also the way back to a file on TVs without a file manager.
            val dialog = android.app.AlertDialog.Builder(activity)
                .setTitle(R.string.local_downloads_delete)
                .setMessage(activity.getString(R.string.local_downloads_delete_note, job.finalName))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.local_downloads_delete) { _, _ ->
                    if (removingJobId != null || PortableMaintenance.running) return@setPositiveButton
                    removingJobId = job.id
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO + NonCancellable) {
                                TorrDownloadDocuments.deleteLocal(activity.applicationContext, job)
                            }
                            finishedFocusId = job.id
                            activity.torrDownloadMessage = activity.getString(R.string.local_downloads_deleted)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { activity.torrDownloadMessage = activity.getString(R.string.local_downloads_failed) }
                        finally { removingJobId = null }
                    }
                }.show()
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).requestFocus()
            return
        }
        if (job.prefetchMovieId.isBlank()) { removeJobRecord(job.id, finished = true); return }
        removingJobId = job.id
        finishedFocusId = job.id
        scope.launch {
            try {
                withContext(Dispatchers.IO) { TorrDownloadHistory.hide(activity.applicationContext, job.id) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                finishedFocusId = null
                activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed)
                if (showFinished && selected == null) {
                    withFrameNanos { }
                    runCatching { finishedTabFocus.requestFocus() }
                }
            }
            finally { removingJobId = null }
        }
    }
    fun leaveSelected() {
        if (metadataRetryInFlight) { metadataRetryGeneration++; busy = false }
        selected = null; filePage = 0; chosenFiles = emptySet()
    }
    BackHandler(enabled = selected != null) { leaveSelected() }
    LaunchedEffect(selected) {
        if (selected == null) {
            withFrameNanos { }
            if (httpEntry == null && httpRebindReturnId == null && !focusBrowserMagnet && !showHttpDownload) {
                runCatching { initialFocus.requestFocus() }
            }
        }
    }


    val current = selected
    if (current != null) {
        TorrDownloadSelectedUi(activity, backend, current, scope, fileFocus, busyState, selectedState, filePageState, chosenFilesState,
            preparingHashState, metadataRetryInFlightState, metadataRetryGenerationState, journalLoadingState, journalFailedState,
            leaveSelected = { leaveSelected() }, refresh = { refresh() })
        return
    }

    TorrDownloadHttpEntryUi(activity, showHttpDownloadState, httpInitialAddressState, httpSessionState,
        httpRebindReturnId, folderGrantsState, showFinishedState, jobPageState)
    fun addHttpLink() {
        if (PortableMaintenance.running) return
        httpRebindReturnId = null
        httpEntry = DownloadEntry.LINK
        showHttpDownload = true
    }
    TorrDownloadAddButtonsUi(activity, wide, initialFocus, httpLinkFocus, browserFocus, showMagnetState, showOptionsState,
        addHttpLink = ::addHttpLink, openBrowser = { openBrowser() })
    if (activity.torrDownloadMessage.isNotBlank()) Text(activity.torrDownloadMessage,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = Color.LightGray, fontSize = 13.sp)
    if (showOptions) {
        TorrDownloadOptionsUi(activity, scope, reserveMiBState, prefetchCountState, prefetchQuotaState, autoRetryState,
            showMediaTorrents, autoCover)
    }
    if (showMagnet) {
        TorrDownloadMagnetUi(activity, backend, scope, magnetState, busyState, magnetSubmitFocus)
    }
    if (failed) {
        Text(tr(R.string.torr_download_unavailable), color = Color.LightGray, fontSize = 13.sp)
        if (backend == TorrBackend.EXTERNAL) SettingRow(tr(R.string.torr_download_open), onClick = activity::openTorrServer)
    }
    val firstJobFocus = remember { FocusRequester() }
    val visibleJobs = torrDownloadQueueHeader(activity, initialFocus, jobsState, journalLoadingState, journalFailedState,
        hiddenFinishedState, folderAccessReturnFocusState, folderAccessBusyState, folderAccessRequestState, showFinishedState,
        jobPageState, finishedFocusIdState, finishedTabFocus, firstJobFocus, needsSiteSession = ::needsSiteSession,
        needsFolderAccess = ::needsFolderAccess)
    // Other downloads may have finished while the browser was open, moving this job to another page.
    val rebindFocus = remember { FocusRequester() }
    val returnId = httpRebindReturnId
    val entry = httpEntry
    if (!showHttpDownload && (entry != null || (returnId != null && !journalLoading))) {
        val index = if (returnId == null) -1 else visibleJobs.indexOfFirst { it.id == returnId }
        val otherTab = if (index < 0 && returnId != null && !journalFailed) {
            jobsState.value.firstOrNull { it.id == returnId && (it.state != "done" || it.id !in hiddenFinished) }
                ?.let { it.state == "done" }?.takeIf { it != showFinished }
        } else null
        val currentPage = jobPage
        LaunchedEffect(returnId, entry, index, otherTab, currentPage, activity.resumeVersion) {
            if (otherTab != null) {
                showFinished = otherTab
                return@LaunchedEffect
            }
            if (index >= 0 && currentPage != index / 20) {
                jobPage = index / 20
                return@LaunchedEffect
            }
            val target = when {
                index >= 0 -> rebindFocus
                entry == DownloadEntry.LINK -> httpLinkFocus
                else -> browserFocus
            }
            repeat(3) {
                withFrameNanos { }
                if (httpRebindReturnId != returnId || httpEntry != entry || showHttpDownload ||
                    (returnId != null && journalLoading) ||
                    !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
                if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                    httpRebindReturnId = null
                    httpEntry = null
                    return@LaunchedEffect
                }
            }
            httpRebindReturnId = null
            httpEntry = null
        }
    }
    val recoveryHold by TorrDownloadStore.recoveryHold.collectAsStateWithLifecycle()
    visibleJobs.drop(jobPage * 20).take(20).forEachIndexed { index, job ->
        val recoveryWait = recoveryHold.reason.takeIf { job.id in recoveryHold.jobIds }
        TorrDownloadJobRowUi(activity, job, recoveryWait, scope, liveProgressState, rebindFocus.takeIf { job.id == returnId }, folderAccessReturnFocusState,
            folderAccessFromGameState, folderAccessBusyState, folderAccessRequestState, busyState, discardErrorIdState,
            openingHttpState, if (index == 0) firstJobFocus else null,
            needsSiteSession = ::needsSiteSession, needsFolderAccess = ::needsFolderAccess,
            restoreFolderAccess = ::restoreFolderAccess, openBrowser = { openBrowser(it) },
            removeJobRecord = { removeJobRecord(it) }, hideFinished = ::hideFinished)
    }
    if (!journalLoading && !journalFailed) TorrDownloadJobPagerUi(jobPageState, visibleJobs.size, firstJobFocus)
    if (visibleJobs.any { it.state == "done" && it.tree != LOCAL_DOWNLOAD_TREE })
        Text(tr(R.string.torr_download_keep_file), color = Color.LightGray, fontSize = 13.sp)
    TorrDownloadCatalogUi(activity, backend, scope, entriesState, linkedHashesState, linkCheckFailedState, showMediaTorrents, failedState,
        busyState, pageState, preparingHashState, metadataRetryInFlightState, selectedState, filePageState, chosenFilesState,
        refresh = { refresh() })
}

/** Download settings; the remembered resume option resets when the section is hidden, as before. */
@Composable @NonRestartableComposable
private fun TorrDownloadOptionsUi(
    activity: MainActivity,
    scope: CoroutineScope,
    reserveMiBState: MutableState<Int>,
    prefetchCountState: MutableIntState,
    prefetchQuotaState: MutableIntState,
    autoRetryState: MutableState<Boolean>,
    showMediaTorrents: Boolean,
    autoCover: Boolean,
) {
    var reserveMiB by reserveMiBState
    var prefetchCount by prefetchCountState
    var prefetchQuota by prefetchQuotaState
    var autoRetry by autoRetryState
    val folder = activity.torrDownloadFolder
    val folderLabel = remember(folder) {
        runCatching { android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(folder)).substringAfterLast('/') }.getOrDefault("")
    }
    SettingRow(tr(R.string.torr_download_choose_folder), if (folder == LOCAL_DOWNLOAD_TREE) tr(R.string.local_downloads_title)
        else folderLabel.ifBlank { tr(R.string.torr_download_folder_hint) }, onClick = activity::chooseTorrFolder)
    SettingRow(tr(R.string.prefetch_setting), if (prefetchCount == 0) tr(R.string.disabled) else tr(R.string.prefetch_count, prefetchCount), onClick = {
        val choices = TorrPrefetch.counts
        val labels = choices.map { if (it == 0) activity.getString(R.string.disabled) else activity.getString(R.string.prefetch_count, it) }.toTypedArray()
        android.app.AlertDialog.Builder(activity).setTitle(R.string.prefetch_setting).setSingleChoiceItems(labels, choices.indexOf(prefetchCount)) { dialog, index ->
            runCatching { TorrPrefetch.setCount(activity, choices[index]) }.onSuccess { prefetchCount = choices[index] }
                .onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
            dialog.dismiss()
        }.setNegativeButton(R.string.cancel, null).show()
    })
    SettingRow(tr(R.string.prefetch_quota), downloadSizeLabel(activity, prefetchQuota.toLong() * 1024 * 1024 * 1024), onClick = {
        val choices = TorrPrefetch.quotas
        val labels = choices.map { downloadSizeLabel(activity, it.toLong() * 1024 * 1024 * 1024) }.toTypedArray()
        android.app.AlertDialog.Builder(activity).setTitle(R.string.prefetch_quota).setSingleChoiceItems(labels, choices.indexOf(prefetchQuota)) { dialog, index ->
            runCatching { TorrPrefetch.setQuota(activity, choices[index]) }.onSuccess { prefetchQuota = choices[index] }
                .onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
            dialog.dismiss()
        }.setNegativeButton(R.string.cancel, null).show()
    })
    Text(tr(R.string.prefetch_folder_hint), color = Color.LightGray, fontSize = 12.sp)
    val reserveLabel = if (reserveMiB == 0) tr(R.string.torr_download_reserve_off)
        else downloadSizeLabel(activity, reserveMiB.toLong() * 1024 * 1024)
    SettingRow(tr(R.string.torr_download_reserve), reserveLabel, onClick = {
        val choices = TorrDownloadSpace.choices
        val labels = choices.map { if (it == 0) activity.getString(R.string.torr_download_reserve_off)
            else downloadSizeLabel(activity, it.toLong() * 1024 * 1024) }.toTypedArray()
        android.app.AlertDialog.Builder(activity).setTitle(R.string.torr_download_reserve)
            .setSingleChoiceItems(labels, choices.indexOf(reserveMiB)) { dialog, index ->
                runCatching { TorrDownloadSpace.write(activity, choices[index]) }
                    .onSuccess { reserveMiB = choices[index] }
                    .onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
                dialog.dismiss()
            }.setNegativeButton(R.string.cancel, null).show()
    })
    SettingRow(tr(R.string.torr_download_auto_retry), tr(if (autoRetry) R.string.enabled else R.string.disabled), onClick = {
        val next = !autoRetry
        runCatching { TorrDownloadRetryOptions.write(activity, next) }
            .onSuccess { autoRetry = next }
            .onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
    })
    val resumePrefs = remember(activity) { activity.getSharedPreferences("orbit", android.content.Context.MODE_PRIVATE) }
    var resumeInterrupted by remember(activity) { mutableStateOf(TorrDownloadResumeOptions.read(activity)) }
    var unmeteredOnly by remember(activity) { mutableStateOf(TorrDownloadResumeOptions.unmeteredOnly(activity)) }
    var externalPowerOnly by remember(activity) { mutableStateOf(TorrDownloadResumeOptions.externalPowerOnly(activity)) }
    var savingResumeOption by remember { mutableStateOf(false) }
    LifecycleStartEffect(activity, resumePrefs) {
        fun refreshResumeOptions() {
            resumeInterrupted = TorrDownloadResumeOptions.read(activity)
            unmeteredOnly = TorrDownloadResumeOptions.unmeteredOnly(activity)
            externalPowerOnly = TorrDownloadResumeOptions.externalPowerOnly(activity)
        }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (TorrDownloadResumeOptions.affects(key)) refreshResumeOptions()
        }
        resumePrefs.registerOnSharedPreferenceChangeListener(listener)
        refreshResumeOptions()
        onStopOrDispose { resumePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun saveResumeOption(save: () -> Unit) {
        if (savingResumeOption) return
        savingResumeOption = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { save() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed)
            } finally {
                savingResumeOption = false
            }
        }
    }
    SettingRow(tr(R.string.torr_download_resume_on_open), tr(if (resumeInterrupted) R.string.enabled else R.string.disabled), onClick = {
        val enabled = !resumeInterrupted
        saveResumeOption { TorrDownloadResumeOptions.write(activity.applicationContext, enabled) }
    })
    Text(tr(R.string.torr_download_resume_on_open_hint), color = Color.LightGray, fontSize = 12.sp)
    if (resumeInterrupted) {
        SettingRow(tr(R.string.torr_download_resume_unmetered_only), tr(if (unmeteredOnly) R.string.enabled else R.string.disabled), onClick = {
            val enabled = !unmeteredOnly
            saveResumeOption { TorrDownloadResumeOptions.writeUnmeteredOnly(activity.applicationContext, enabled) }
        })
        SettingRow(tr(R.string.torr_download_resume_external_power_only), tr(if (externalPowerOnly) R.string.enabled else R.string.disabled), onClick = {
            val enabled = !externalPowerOnly
            saveResumeOption { TorrDownloadResumeOptions.writeExternalPowerOnly(activity.applicationContext, enabled) }
        })
        Text(tr(R.string.torr_download_resume_unmetered_hint), color = Color.LightGray, fontSize = 12.sp)
    }
    SettingRow(tr(R.string.torr_media_show_setting), tr(if (showMediaTorrents) R.string.enabled else R.string.disabled), onClick = {
        TorrMediaVisibility.write(activity, !showMediaTorrents)
    })
    Text(tr(R.string.torr_media_show_hint), color = Color.LightGray, fontSize = 12.sp)
    SettingRow(tr(R.string.downloads_auto_cover), tr(if (autoCover) R.string.enabled else R.string.disabled), onClick = {
        TorrentArtwork.enabled(activity, !autoCover)
    })
    Text(tr(R.string.downloads_auto_cover_hint), color = Color.LightGray, fontSize = 12.sp)
    DownloadWriteLimits(activity)
}

/**
 * Queue page buttons. A page turn can remove the pressed button (first or last page), so focus then moves to the
 * pager button that remains, or to the first row; only a pager press requests focus.
 */
@Composable @NonRestartableComposable
private fun TorrDownloadJobPagerUi(jobPageState: MutableState<Int>, jobCount: Int, firstJobFocus: FocusRequester) {
    var jobPage by jobPageState
    val count by rememberUpdatedState(jobCount)
    val previousFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    val previousInView = remember { BringIntoViewRequester() }
    val nextInView = remember { BringIntoViewRequester() }
    val pagerScope = rememberCoroutineScope()
    // -1 after "‹", 1 after "›", 0 when no pager focus is pending.
    var pagerFocus by remember { mutableIntStateOf(0) }
    LaunchedEffect(pagerFocus) {
        if (pagerFocus == 0) return@LaunchedEffect
        withFrameNanos { }
        val hasPrevious = jobPageState.value > 0
        val hasNext = (jobPageState.value + 1) * 20 < count
        val target = when {
            pagerFocus < 0 && hasPrevious -> previousFocus
            pagerFocus > 0 && hasNext -> nextFocus
            hasPrevious -> previousFocus
            hasNext -> nextFocus
            else -> firstJobFocus
        }
        pagerFocus = 0
        val onFirstRow = !runCatching { target.requestFocus() }.getOrDefault(false)
        if (onFirstRow) runCatching { firstJobFocus.requestFocus() }
        // A button that keeps focus is not scrolled by the focus change, and a page turn changes the
        // content height after the request, so scroll once the new layout is in place. Resetting
        // pagerFocus restarts this effect, so the scroll runs in its own scope.
        else if (target !== firstJobFocus) pagerScope.launch {
            val inView = if (target === previousFocus) previousInView else nextInView
            withFrameNanos { }
            withFrameNanos { }
            runCatching { inView.bringIntoView() }
            delay(150)
            runCatching { inView.bringIntoView() }
        }
    }
    if (jobPage > 0) SettingRow(tr(R.string.clock_previous_page), trailing = "‹",
        modifier = Modifier.bringIntoViewRequester(previousInView).focusRequester(previousFocus),
        onClick = { jobPage--; pagerFocus = -1 })
    if ((jobPage + 1) * 20 < jobCount) SettingRow(tr(R.string.clock_next_page),
        modifier = Modifier.bringIntoViewRequester(nextInView).focusRequester(nextFocus),
        onClick = { jobPage++; pagerFocus = 1 })
}

/** Queue title, tabs and batch controls; returns the jobs of the selected tab for the rows below. */
@Composable @NonRestartableComposable
private fun torrDownloadQueueHeader(
    activity: MainActivity,
    initialFocus: FocusRequester,
    jobsState: State<List<TorrDownloadJob>>,
    journalLoadingState: State<Boolean>,
    journalFailedState: State<Boolean>,
    hiddenFinishedState: State<Set<String>>,
    folderAccessReturnFocusState: MutableState<String?>,
    folderAccessBusyState: State<Boolean>,
    folderAccessRequestState: State<ArrayList<String>?>,
    showFinishedState: MutableState<Boolean>,
    jobPageState: MutableState<Int>,
    finishedFocusIdState: MutableState<String?>,
    finishedTabFocus: FocusRequester,
    firstJobFocus: FocusRequester,
    needsSiteSession: (TorrDownloadJob) -> Boolean,
    needsFolderAccess: (TorrDownloadJob) -> Boolean,
): List<TorrDownloadJob> {
    val jobs by jobsState
    val journalLoading by journalLoadingState
    val journalFailed by journalFailedState
    val hiddenFinished by hiddenFinishedState
    var folderAccessReturnFocus by folderAccessReturnFocusState
    val folderAccessBusy by folderAccessBusyState
    val folderAccessRequest by folderAccessRequestState
    var showFinished by showFinishedState
    var jobPage by jobPageState
    var finishedFocusId by finishedFocusIdState
    Text(tr(R.string.torr_download_queue), color = Color.White, fontSize = 16.sp)
    // Startup can finish between composition and the effect. Use the same snapshot for both.
    val journalReady = !journalLoading && !journalFailed
    val availableJobs = if (journalReady) jobs else emptyList()
    val activeJobs = availableJobs.filter { it.state != "done" }
    val finishedJobs = TorrDownloadHistory.completed(availableJobs, hiddenFinished)
    val folderFocusMissing = journalReady && folderAccessReturnFocus != null &&
        (if (showFinished) finishedJobs else activeJobs).none { it.id == folderAccessReturnFocus }
    LaunchedEffect(folderFocusMissing, folderAccessBusy, journalLoading) {
        if (folderFocusMissing && !folderAccessBusy && !journalLoading) {
            withFrameNanos { }
            runCatching { initialFocus.requestFocus() }
            folderAccessReturnFocus = null
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingRow((if (!showFinished) "✓ " else "") + tr(R.string.torr_download_active_tab, activeJobs.size), modifier = Modifier.weight(1f), isSelected = !showFinished, onClick = { showFinished = false; jobPage = 0 })
        SettingRow((if (showFinished) "✓ " else "") + tr(R.string.torr_download_finished_tab, finishedJobs.size),
            modifier = Modifier.weight(1f).focusRequester(finishedTabFocus).focusProperties {
                // A spatial focus search would select the adjacent Delete or Hide action.
                if (showFinished && jobPage * 20 in finishedJobs.indices) down = firstJobFocus
            }, isSelected = showFinished, onClick = { showFinished = true; jobPage = 0 })
    }
    val visibleJobs = if (showFinished) finishedJobs else activeJobs
    if (journalReady) LaunchedEffect(visibleJobs.size, showFinished, finishedFocusId) {
        jobPage = torrDownloadHistoryPage(jobPage, visibleJobs.size)
        val removed = finishedFocusId
        if (!showFinished) finishedFocusId = null
        else if (removed != null && visibleJobs.none { it.id == removed }) {
            // The clicked control disappeared. A stable D-pad target also handles an empty last page.
            withFrameNanos { }
            runCatching { finishedTabFocus.requestFocus() }
            finishedFocusId = null
        }
    }
    fun canResumeInBatch(job: TorrDownloadJob) = job.state == "paused" && !job.requiresHttpRestart &&
        !needsSiteSession(job) && !needsFolderAccess(job)
    val pausedCount = activeJobs.count(::canResumeInBatch)
    if (!showFinished && !journalLoading && !journalFailed && pausedCount > 1) SettingRow(tr(R.string.torr_download_resume_paused, pausedCount), onClick = {
        if (folderAccessBusy || folderAccessRequest != null) return@SettingRow
        val paused = TorrDownloadStore.jobs.value.filter(::canResumeInBatch).map { it.id }
        if (paused.isNotEmpty()) runCatching { activity.startTorrDownloads(paused) }
            .onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
    })
    if (journalFailed) Text(tr(R.string.torr_download_failed), color = Color.LightGray, fontSize = 13.sp)
    if (journalLoading) Text(tr(R.string.torr_download_loading), color = Color.LightGray, fontSize = 13.sp)
    if (!journalLoading && !journalFailed && visibleJobs.isEmpty()) Text(tr(if (showFinished) R.string.torr_download_empty_finished else R.string.torr_download_empty_queue), color = Color.LightGray, fontSize = 13.sp)
    return visibleJobs
}

/** One queue row with its status, actions and confirmations; per-job state is keyed by the job id as before. */
@Composable @NonRestartableComposable
private fun TorrDownloadJobRowUi(
    activity: MainActivity,
    job: TorrDownloadJob,
    recoveryWait: TorrDownloadRecoveryWait?,
    scope: CoroutineScope,
    liveProgressState: State<TorrDownloadProgress?>,
    rebindFocus: FocusRequester?,
    folderAccessReturnFocusState: MutableState<String?>,
    folderAccessFromGameState: MutableState<Boolean>,
    folderAccessBusyState: State<Boolean>,
    folderAccessRequestState: State<ArrayList<String>?>,
    busyState: MutableState<Boolean>,
    discardErrorIdState: MutableState<String?>,
    openingHttpState: MutableState<Boolean>,
    pageFocus: FocusRequester?,
    needsSiteSession: (TorrDownloadJob) -> Boolean,
    needsFolderAccess: (TorrDownloadJob) -> Boolean,
    restoreFolderAccess: (job: TorrDownloadJob, fromGame: Boolean) -> Unit,
    openBrowser: (String) -> Unit,
    removeJobRecord: (String) -> Unit,
    hideFinished: (TorrDownloadJob) -> Unit,
) {
    val liveProgress = if (job.state == "running") liveProgressState.value else null
    var folderAccessReturnFocus by folderAccessReturnFocusState
    var folderAccessFromGame by folderAccessFromGameState
    val folderAccessBusy by folderAccessBusyState
    val folderAccessRequest by folderAccessRequestState
    var busy by busyState
    var discardErrorId by discardErrorIdState
    var openingHttp by openingHttpState
    val jobFocus = remember(job.id) { FocusRequester() }
    val jobInView = remember(job.id) { BringIntoViewRequester() }
    val gameFocus = remember(job.id) { FocusRequester() }
    val gameInView = remember(job.id) { BringIntoViewRequester() }
    var restartOffset by remember(job.id) { mutableStateOf<Long?>(null) }
    val restoreAccess = needsFolderAccess(job)
    fun dismissRestart() {
        restartOffset = null
        scope.launch {
            withFrameNanos { }
            runCatching { jobFocus.requestFocus() }
        }
    }
    restartOffset?.let { offset ->
        ConfirmHttpDownloadRestart(onDismiss = ::dismissRestart, onConfirm = {
            // A focus/queue refresh may have changed the row while the prompt was open.
            val current = TorrDownloadStore.jobs.value.firstOrNull { it.id == job.id }
            val confirmed = restartOffset == offset
            dismissRestart()
            if (confirmed && current != null && current.requiresHttpRestart && current.offset == offset &&
                current.state in setOf("paused", "error") &&
                !PortableMaintenance.running &&
                !folderAccessBusy && folderAccessRequest == null && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                if (needsFolderAccess(current)) restoreFolderAccess(current, false)
                else {
                    runCatching { activity.startTorrDownload(current.id, restartId = current.id) }
                        .onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
                }
            }
        })
    }
    LaunchedEffect(folderAccessReturnFocus == job.id, folderAccessBusy) {
        if (folderAccessReturnFocus == job.id && !folderAccessBusy) {
            withFrameNanos { }
            // Return to the control that started the restore: the game button or the row itself.
            val game = folderAccessFromGame && job.state == "done" && downloadGameAction(job) != null
            folderAccessFromGame = false
            if (!game || !runCatching { gameFocus.requestFocus() }.getOrDefault(false)) runCatching { jobFocus.requestFocus() }
            // The control may keep focus while a new status line above it pushes it off-screen.
            runCatching { (if (game) gameInView else jobInView).bringIntoView() }
            folderAccessReturnFocus = null
        }
    }
    val label = when (job.state) {
        "queued" -> when {
            recoveryWait != null -> recoveryWait.messageResource()
            job.error == TORR_WAITING_SERVER -> R.string.torr_download_waiting_server
            else -> R.string.torr_download_queued
        }
        "running" -> job.runningStatus()
        "paused" -> R.string.torr_download_paused
        "done" -> R.string.torr_download_done
        "finalizing" -> R.string.torr_download_finalizing
        else -> (if (job.http != null) httpDownloadJobErrorResource(job.error) else null) ?: when (job.error) {
            "space" -> R.string.torr_download_low_space
            "space_unavailable" -> R.string.torr_download_space_unknown
            "storage" -> R.string.torr_download_storage_error
            "video_invalid" -> R.string.torr_download_video_invalid
            "finalize", "finalizing" -> R.string.torr_download_finalize_error
            "source_timeout" -> R.string.torr_download_source_timeout
            "source_connect" -> R.string.torr_download_source_connect
            "source_auth" -> R.string.torr_download_source_auth
            "source_io", "source_incomplete" -> R.string.torr_download_source_interrupted
            "source_response" -> R.string.torr_download_source_response
            "source_changed" -> R.string.torr_download_source_changed
            else -> R.string.torr_download_error
        }
    }
    val displayOffset = downloadDisplayOffset(job, liveProgress)
    val percent = transferPercent(displayOffset, job.total) ?: if (job.state == "done") 100 else null
    val httpTorrent = job.http != null && job.finalName.endsWith(".torrent", ignoreCase = true)
    val torrentVideo = job.http == null && job.total > 0 && TorrPlayback.isVideo(job.finalName) && job.error != "video_invalid"
    val videoControl = if (!torrentVideo || restoreAccess) null else when (job.state) {
        "queued", "running" -> R.string.torr_download_pause
        "paused", "error" -> R.string.torr_download_resume
        else -> null
    }
    var videoControlFocused by remember(job.id) { mutableStateOf(false) }
    LaunchedEffect(videoControl) {
        if (videoControl != null && videoControlFocused) {
            withFrameNanos { }
            if (videoControlFocused && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                jobInView.bringIntoView()
            }
        }
    }
    fun videoControlsAvailable() = !folderAccessBusy && folderAccessRequest == null &&
        !PortableMaintenance.running && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    val action = if (torrentVideo && !restoreAccess) "" else when (job.state) {
        "queued", "running" -> tr(R.string.torr_download_pause)
        "paused", "error" -> if (job.error == "video_invalid") "" else tr(when {
            restoreAccess -> R.string.torr_folder_access_restore
            needsSiteSession(job) -> R.string.http_download_sign_in_again
            job.requiresHttpRestart -> R.string.http_download_restart
            else -> R.string.torr_download_resume
        })
        "done" -> when {
            restoreAccess -> tr(R.string.torr_folder_access_restore)
            httpTorrent -> tr(R.string.browser_import_torrent)
            job.http != null -> tr(R.string.http_download_open)
            else -> ""
        }
        else -> ""
    }
    val play = torrentVideo && !restoreAccess
    val showMeter = job.state in setOf("running", "queued", "paused")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val row = Modifier.weight(1f).bringIntoViewRequester(jobInView).focusRequester(jobFocus)
            .then(if (rebindFocus != null) Modifier.focusRequester(rebindFocus) else Modifier)
            .then(if (pageFocus != null) Modifier.focusRequester(pageFocus) else Modifier)
        val click: () -> Unit = click@{
            if (restoreAccess) { restoreFolderAccess(job, false); return@click }
            if (folderAccessBusy || folderAccessRequest != null) return@click
            runCatching {
                if (torrentVideo) {
                    if (videoControlsAvailable()) activity.playTorrentJob(job)
                    return@runCatching
                }
                when (job.state) {
                    "queued", "running" -> TorrDownloadActions.pause(activity, job.id)
                    "paused", "error" -> when {
                        job.error == "video_invalid" -> Unit // The separate removal action asks for confirmation.
                        needsSiteSession(job) -> openBrowser(job.id)
                        job.requiresHttpRestart -> restartOffset = job.offset
                        else -> activity.startTorrDownload(job.id)
                    }
                    "done" -> if (job.http != null && !openingHttp && !PortableMaintenance.running) {
                        openingHttp = true
                        scope.launch {
                            try {
                                if (httpTorrent) {
                                    val document = withContext(Dispatchers.IO) { TorrDownloadDocuments.verifyCompletedHttp(activity, job) }
                                    activity.importTorrentUri(document)
                                } else openCompletedHttpDownload(activity, job)
                            }
                            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (_: Exception) { activity.torrDownloadMessage = activity.getString(R.string.http_download_open_failed) }
                            finally { openingHttp = false }
                        }
                    } else Unit
                    else -> Unit
                }
            }.onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
        }
        if (showMeter) {
            val meter = activity.fileMeter(job, displayOffset, label, rememberDownloadSpeed(job))
            TransferRow(meter.copy(label = job.name.ifBlank { meter.label },
                detail = if (action.isNotEmpty()) "${meter.detail} · $action" else meter.detail),
                modifier = row, play = play, onClick = click)
        } else {
            val summary = listOfNotNull(tr(label), percent?.let { "$it%" }, action.takeIf { it.isNotEmpty() }).joinToString(" · ")
            SettingRow(job.name, summary, modifier = row, trailing = if (play) "" else "›",
                leadingIcon = CompactIcon.Play.takeIf { play }, onClick = click)
        }
        if (videoControl != null) {
            val pause = videoControl == R.string.torr_download_pause
            CompactIconButton(
                if (pause) CompactIcon.Pause else CompactIcon.Download, tr(videoControl),
                modifier = Modifier.onFocusChanged { videoControlFocused = it.isFocused },
                enabled = !folderAccessBusy && folderAccessRequest == null, onClick = control@{
                    if (!videoControlsAvailable()) return@control
                    val current = TorrDownloadStore.jobs.value.firstOrNull { it.id == job.id } ?: return@control
                    if (current.http != null || current.error == "video_invalid") return@control
                    runCatching {
                        when {
                            pause && current.state in setOf("queued", "running") -> TorrDownloadActions.pause(activity, current.id)
                            !pause && current.state in setOf("paused", "error") -> {
                                if (needsFolderAccess(current)) restoreFolderAccess(current, false)
                                else activity.startTorrDownload(current.id)
                            }
                            else -> Unit
                        }
                    }.onFailure { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
                },
            )
        }
        val hideDescription = tr(R.string.torr_download_hide_finished)
        if (job.state == "done" && job.tree == LOCAL_DOWNLOAD_TREE) {
            CompactIconButton(CompactIcon.Trash, tr(R.string.local_downloads_delete), onClick = { hideFinished(job) })
        } else if (job.state == "done") SettingRow("×", modifier = Modifier.width(72.dp).semantics { contentDescription = hideDescription }, trailing = "", onClick = { hideFinished(job) })
    }
    if (restoreAccess || (job.state == "error" && TorrDownloadFolderAccess.canRestore(job.state, job.error))) Text(
        tr(when {
            restoreAccess && job.state == "done" -> finishedFolderAccessHint(job)
            restoreAccess -> R.string.torr_folder_access_hint
            job.requiresHttpRestart -> R.string.http_download_restart_access_check
            else -> R.string.torr_folder_access_check
        }),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = Color.LightGray, fontSize = 12.sp)
    val gameAction = if (job.state == "done") downloadGameAction(job) else null
    if (gameAction != null) {
        // Without the read grant the import or archive check could only fail; regrant the exact folder first.
        SettingRow(tr(gameAction), if (restoreAccess && downloadGameReadsFolder(job)) tr(R.string.torr_folder_access_restore) else "",
            modifier = Modifier.bringIntoViewRequester(gameInView).focusRequester(gameFocus),
            onClick = {
                if (needsFolderAccess(job) && downloadGameReadsFolder(job)) restoreFolderAccess(job, true)
                else activity.addDownloadedGame(job)
            })
    }
    if (job.tree != LOCAL_DOWNLOAD_TREE && (job.state == "paused" || job.state == "error")) SettingRow(
        tr(R.string.torr_download_remove), tr(R.string.torr_download_keep_partial), onClick = {
            android.app.AlertDialog.Builder(activity)
                .setTitle(R.string.torr_download_remove_incomplete_title)
                .setMessage(R.string.torr_download_remove_incomplete_message)
                .setPositiveButton(R.string.torr_download_remove) { _, _ ->
                    removeJobRecord(job.id)
                }
                .setNegativeButton(R.string.cancel, null).show()
        })
    if (job.state == "paused" || job.state == "error") SettingRow(
        tr(R.string.torr_discard_partial), onClick = {
            if (!busy) android.app.AlertDialog.Builder(activity)
                .setTitle(R.string.torr_discard_title)
                .setMessage(R.string.torr_discard_message)
                .setPositiveButton(R.string.torr_discard_partial) { _, _ ->
                    if (!busy) {
                        busy = true
                        discardErrorId = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO + NonCancellable) { TorrDownloadDocuments.discard(activity.applicationContext, job.id) }
                                activity.torrDownloadMessage = activity.getString(R.string.torr_discard_done)
                            } catch (_: Exception) {
                                activity.torrDownloadMessage = activity.getString(R.string.torr_discard_failed)
                                discardErrorId = job.id
                            } finally { busy = false }
                        }
                    }
                }.setNegativeButton(R.string.cancel, null).show()
        })
    if (discardErrorId == job.id) Text(tr(R.string.torr_discard_failed),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = Color.LightGray, fontSize = 13.sp)
}

/** The completed-row game action, matching [MainActivity.addDownloadedGame]; null when the file is not a game. */
private fun downloadGameAction(job: TorrDownloadJob): Int? = when {
    GameArchiveFormat.supportsName(job.finalName) -> R.string.game_archive_title
    PlatformRegistry.all.any { it.accepts(job.finalName) } -> R.string.torr_game_add
    else -> null
}

/**
 * Archive inspection and single-file import read the recorded document through its download tree, so they need
 * its read grant. Disc sheets (cue/gdi/m3u) instead ask for their own library folder in the picker.
 */
private fun downloadGameReadsFolder(job: TorrDownloadJob): Boolean = downloadGameAction(job) != null &&
    (GameArchiveFormat.supportsName(job.finalName) ||
        job.finalName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) !in setOf("cue", "gdi", "m3u"))

private fun finishedFolderAccessHint(job: TorrDownloadJob): Int =
    if (downloadGameReadsFolder(job)) R.string.torr_folder_access_game_hint else R.string.torr_folder_access_finished_hint

@Composable
private fun DownloadWriteLimits(activity: MainActivity) {
    val context = activity.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("orbit", android.content.Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var regularRate by remember(context) { mutableIntStateOf(TorrDownloadWriteRate.read(context)) }
    var playbackRate by remember(context) { mutableIntStateOf(TorrDownloadWriteRate.readPlayback(context)) }
    var saving by remember { mutableStateOf(false) }
    LifecycleStartEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TorrDownloadWriteRate.KEY) regularRate = TorrDownloadWriteRate.read(context)
            if (key == null || key == TorrDownloadWriteRate.PLAYBACK_KEY) playbackRate = TorrDownloadWriteRate.readPlayback(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        regularRate = TorrDownloadWriteRate.read(context)
        playbackRate = TorrDownloadWriteRate.readPlayback(context)
        onStopOrDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun rateLabel(rate: Int, defaultLabel: Int): String = if (rate == 0) activity.getString(defaultLabel)
        else activity.getString(R.string.torr_status_rate_value, downloadSizeLabel(activity, rate.toLong() * 1024))

    fun pickRate(title: Int, defaultLabel: Int, rate: Int, write: (android.content.Context, Int) -> Unit) {
        if (saving) return
        val choices = TorrDownloadWriteRate.choices
        val labels = choices.map { rateLabel(it, defaultLabel) }.toTypedArray()
        android.app.AlertDialog.Builder(activity).setTitle(title)
            .setSingleChoiceItems(labels, choices.indexOf(rate)) { dialog, index ->
                dialog.dismiss()
                val choice = choices[index]
                saving = true
                scope.launch {
                    try { withContext(Dispatchers.IO) { write(context, choice) } }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { activity.torrDownloadMessage = activity.getString(R.string.torr_download_failed) }
                    finally { saving = false }
                }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    SettingRow(tr(R.string.torr_write_limit), rateLabel(regularRate, R.string.torr_write_unlimited), onClick = {
        pickRate(R.string.torr_write_limit, R.string.torr_write_unlimited, regularRate, TorrDownloadWriteRate::write)
    })
    Text(tr(R.string.torr_write_limit_note), color = Color.LightGray, fontSize = 13.sp)
    SettingRow(tr(R.string.torr_write_playback_limit), rateLabel(playbackRate, R.string.torr_write_playback_regular), onClick = {
        pickRate(R.string.torr_write_playback_limit, R.string.torr_write_playback_regular, playbackRate, TorrDownloadWriteRate::writePlayback)
    })
    Text(tr(R.string.torr_write_playback_hint), color = Color.LightGray, fontSize = 12.sp)
}
