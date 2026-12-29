package tv.orbit.shield

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Text
import java.security.MessageDigest

private fun isGostexVlc(packageName: String?) = packageName == "tv.gostex.vlc" || packageName == "tv.gostex.vlc.debug"

internal fun playerCanReportEpisodeEnd(packageName: String, torrentStream: Boolean): Boolean =
    isGostexVlc(packageName) || (!torrentStream && packageName == "org.videolan.vlc")

private val tvFrameworkStubPackages = setOf(
    "com.android.tv.frameworkpackagestubs",
    "com.google.android.tv.frameworkpackagestubs",
)

private fun vlcInstallTitle(status: OfficialEmulatorApk.InstallStatus?): Int? = when (status) {
    OfficialEmulatorApk.InstallStatus.MISSING -> R.string.vlc_install_title
    OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE -> R.string.vlc_install_update
    else -> null
}

private enum class ChooserFocus { DEFAULT, INSTALL, VLC, CLOSE }

private fun chooserFocus(
    status: OfficialEmulatorApk.InstallStatus?, hasPlayers: Boolean, hasVlc: Boolean, returning: Boolean,
): ChooserFocus = when {
    returning && status == OfficialEmulatorApk.InstallStatus.CURRENT && hasVlc -> ChooserFocus.VLC
    vlcInstallTitle(status) != null && (returning || !hasPlayers) -> ChooserFocus.INSTALL
    hasPlayers -> ChooserFocus.DEFAULT
    else -> ChooserFocus.CLOSE
}

internal class VideoPlayerChooser(private val activity: ComponentActivity, private val installer: () -> EmulatorInstall) {
    private fun isVlc(packageName: String) = packageName == "org.videolan.vlc" || isGostexVlc(packageName)
    private val prefs by lazy { activity.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    private val pendingKey = "video.pending." + activity.javaClass.simpleName
    private val pendingUriKey = "$pendingKey.uri"
    private val pendingPlayerKey = "$pendingKey.player"
    private var request by mutableStateOf<Request?>(null)
    private val memory by activity.viewModels<VideoChoiceMemory> {
        viewModelFactory { initializer { VideoChoiceMemory(activity.application) } }
    }
    private var restoring: VideoChoiceState? = null
    private var resumePrompt by mutableStateOf<Pair<AlertDialog, Request>?>(null)
    val isOpen: Boolean get() = request != null || resumePrompt != null
    private var onPlayerReturned: (() -> Unit)? = null
    private var onPlayerClosed: (() -> Unit)? = null
    private var onPlayerCompleted: (() -> Unit)? = null
    private var onPlayerNavigate: ((Int) -> Unit)? = null
    private var completedPlayerPackage: String? = null
    private var activeLaunchStartedAtMs: Long? = null
    private var resumeSeek: Job? = null
    private var pausedCache: Job? = null
    private val result = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
        val returnedAtMs = SystemClock.elapsedRealtime()
        val launchedAtMs = activeLaunchStartedAtMs.also { activeLaunchStartedAtMs = null }
        val expected = prefs.getString(pendingKey, null)
        val expectedUri = prefs.getString(pendingUriKey, null) ?: expected
        val playerPackage = prefs.getString(pendingPlayerKey, null)
        prefs.edit().remove(pendingKey).remove(pendingUriKey).remove(pendingPlayerKey).apply()
        val data = response.data
        val uri = data?.getStringExtra("extra_uri")
        resumeSeek?.cancel(); resumeSeek = null
        pausedCache?.cancel(); pausedCache = null
        val playedKey = if (uri != null && expected != null && digest(uri) == expectedUri) expected else null
        val callback = onPlayerReturned.also { onPlayerReturned = null }
        val completed = onPlayerCompleted.also { onPlayerCompleted = null }
        val success = response.resultCode == android.app.Activity.RESULT_OK
        val patchedVlc = isGostexVlc(playerPackage)
        val explicitEnd = patchedVlc && data?.getBooleanExtra("tv.gostex.extra.PLAYBACK_FINISHED", false) == true
        val position = data?.getLongExtra("extra_position", -1L) ?: -1L
        val duration = data?.getLongExtra("extra_duration", 0L) ?: 0L
        // A single video also owns a resume point, even without a next-episode callback.
        val reportsEnd = if (patchedVlc) explicitEnd else videoActuallyCompleted(position, duration)
        val sourceComplete = success && reportsEnd && playedKey != null && uri != null &&
            TorrGrowingVideo.playbackSourceComplete(activity, Uri.parse(uri))
        val ended = videoShouldAdvanceAfterLaunch(
            success = success,
            exactItem = playedKey != null,
            requiresExplicitEnd = patchedVlc,
            explicitEnd = explicitEnd,
            hasPosition = data?.hasExtra("extra_position") == true,
            hasDuration = data?.hasExtra("extra_duration") == true,
            position = position,
            duration = duration,
            launchedAtMs = launchedAtMs,
            returnedAtMs = returnedAtMs,
            sourceComplete = sourceComplete,
        )
        if (playedKey != null && success) {
            val editor = prefs.edit()
            when (videoResumeAction(patchedVlc, explicitEnd, ended, position, duration)) {
                VideoResumeAction.CLEAR -> editor.remove("video.position.$playedKey").apply()
                VideoResumeAction.SAVE -> {
                    if (duration > 0) editor.putLong("video.duration.$playedKey", duration)
                    editor.putLong("video.position.$playedKey", position).apply()
                }
                VideoResumeAction.KEEP -> Unit
            }
        }
        onPlayerClosed.also { onPlayerClosed = null }?.invoke()
        val navigate = onPlayerNavigate.also { onPlayerNavigate = null }
        if (!activity.isFinishing && !activity.isDestroyed) {
            val step = data?.getIntExtra("tv.gostex.extra.EPISODE_STEP", 0) ?: 0
            if (patchedVlc && success && playedKey != null && step in listOf(-1, 1) && navigate != null) {
                completedPlayerPackage = playerPackage
                navigate(step)
            } else if (ended && completed != null) {
                completedPlayerPackage = playerPackage
                completed()
            } else callback?.invoke()
        }
    }
    init {
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> restoreChoice()
                Lifecycle.Event.ON_DESTROY -> {
                    val pending = request ?: resumePrompt?.second
                    val state = pending?.selection
                    if (state != null && activity.isChangingConfigurations && !activity.isFinishing) {
                        memory.hold(state, pending.intent.data)
                        request = null
                        resumePrompt.also { resumePrompt = null }?.first?.dismiss()
                    } else clearPending()
                }
                else -> Unit
            }
        })
    }

    private fun restoreChoice() {
        val state = memory.take() ?: return
        try {
            if (isOpen || activity.isFinishing || activity.isDestroyed ||
                !PortableRestoreStartup.ready || PortableMaintenance.running) return
            restoring = state
            state.source.reopen(activity)
            if (request?.selection === state) memory.handedOff()
        } finally {
            restoring = null
            memory.discard()
        }
    }

    private data class Player(val component: ComponentName, val label: String)
    private data class Choices(val players: List<Player>, val vlcStatus: OfficialEmulatorApk.InstallStatus?)
    private data class Request(
        val intent: Intent,
        val choices: Choices,
        val onStarted: () -> Unit,
        val onError: () -> Unit,
        val onReturned: () -> Unit,
        val onCompleted: (() -> Unit)?,
        val episodeOrderUnknown: Boolean,
        val resumeIdentity: String?,
        val fromStart: Boolean,
        val askResume: Boolean,
        val onNavigate: ((Int) -> Unit)?,
        val onClosed: () -> Unit,
        val selection: VideoChoiceState?,
    )

    fun takeCompletedPlayerPackage(): String? = completedPlayerPackage.also { completedPlayerPackage = null }

    private fun resolvePlayers(intent: Intent, fromStart: Boolean): List<Player> =
        activity.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { item ->
                val info = item.activityInfo ?: return@mapNotNull null
                if (info.packageName in tvFrameworkStubPackages) return@mapNotNull null
                if (!info.exported || !info.enabled || !info.applicationInfo.enabled) return@mapNotNull null
                Player(ComponentName(info.packageName, info.name), item.loadLabel(activity.packageManager).toString())
            }.distinctBy { it.component }.filter { !fromStart || isVlc(it.component.packageName) }.sortedBy { it.label.lowercase() }

    private fun vlcStatus(intent: Intent): OfficialEmulatorApk.InstallStatus? =
        if (intent.type?.startsWith("video/") == true)
            OfficialEmulatorApk.installStatus(activity, OfficialEmulatorApk.VLC_PACKAGE)
        else null

    private fun clearPending() {
        request.also { request = null }?.onClosed?.invoke()
        resumePrompt.also { resumePrompt = null }?.let { (dialog, req) ->
            dialog.dismiss()
            req.onClosed()
        }
    }

    fun open(
        intent: Intent,
        force: Boolean = false,
        onStarted: () -> Unit = {},
        onError: () -> Unit = {},
        onReturned: () -> Unit = {},
        onCompleted: (() -> Unit)? = null,
        episodeOrderUnknown: Boolean = false,
        resumeIdentity: String? = null,
        fromStart: Boolean = false,
        askResume: Boolean = false,
        preferredPackage: String? = null,
        onNavigate: ((Int) -> Unit)? = null,
        reopen: VideoChoiceSource? = null,
        onClosed: () -> Unit = {},
    ) {
        val players = resolvePlayers(intent, fromStart)
        val preferred = prefs.getString("video.default_player", null)
        val selected = when {
            // Neither installing a player nor rotating the display is consent to play.
            force || restoring != null -> null
            preferredPackage != null -> players.firstOrNull { it.component.packageName == preferredPackage }
            else -> players.firstOrNull { it.component.flattenToString() == preferred }
        }
        val status = if (selected == null) vlcStatus(intent) else null
        if (players.isEmpty() && vlcInstallTitle(status) == null) {
            if (restoring != null) memory.handedOff()
            onClosed()
            onError()
            return
        }
        clearPending()
        val next = Request(Intent(intent), Choices(players, status), onStarted, onError, onReturned, onCompleted,
            episodeOrderUnknown, resumeIdentity, fromStart, askResume, onNavigate, onClosed,
            restoring ?: reopen?.let(::VideoChoiceState))
        if (selected != null) launch(next, selected, null) else request = next
    }

    private fun launch(req: Request, player: Player, rememberDefault: Boolean?) {
        // VLC's StartActivity can demand broad file access even for network
        // streams. Its exported video activity can open a stream directly.
        val directVlc = ComponentName(player.component.packageName, "org.videolan.vlc.gui.video.VideoPlayerActivity")
        val isNetworkStream = req.intent.data?.scheme in setOf("http", "https")
        val canOpenDirectly = isVlc(player.component.packageName) && (isNetworkStream || req.intent.data?.scheme == "content") && runCatching {
            activity.packageManager.getActivityInfo(directVlc, 0).let { it.exported && it.enabled && it.applicationInfo.enabled }
        }.getOrDefault(false)
        val uriKey = req.intent.dataString?.let(::digest)
        val key = (req.resumeIdentity ?: req.intent.dataString)?.let(::digest)
        val savedPosition = key?.let { prefs.getLong("video.position.$it", 0L) } ?: 0L
        val knownDuration = key?.let { prefs.getLong("video.duration.$it", 0L) } ?: 0L
        if (req.askResume && !req.fromStart && isVlc(player.component.packageName) &&
            savedPosition >= 10_000L && videoResumePosition(savedPosition, knownDuration, TorrPlaybackPreferences.restartNearEnd(activity)) > 0L) {
            fun decide(choice: Request?) {
                if (resumePrompt?.second !== req) return
                resumePrompt = null
                if (choice == null) req.onClosed() else launch(choice, player, rememberDefault)
            }
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.prefetch_resume_question)
                .setPositiveButton(R.string.prefetch_resume) { _, _ -> decide(req.copy(askResume = false)) }
                .setNeutralButton(R.string.prefetch_from_start) { _, _ -> decide(req.copy(fromStart = true, askResume = false)) }
                .setNegativeButton(R.string.cancel) { _, _ -> decide(null) }
                .setOnCancelListener { decide(null) }
                .create()
            resumePrompt = dialog to req
            dialog.show()
            return
        }
        // Activate only after choosing the player and answering the resume prompt.
        req.intent.data?.let { source ->
            if (!TorrGrowingVideo.activateForLaunch(activity, source)) {
                req.onClosed()
                unavailableDownload()
                return
            }
        }
        val position = if (req.fromStart) 0L else videoResumePosition(savedPosition, knownDuration, TorrPlaybackPreferences.restartNearEnd(activity))
        val wasFinished = savedPosition > 0 && position == 0L
        if (req.episodeOrderUnknown && isVlc(player.component.packageName) && TorrPlaybackPreferences.autoNext(activity)) {
            android.widget.Toast.makeText(activity, R.string.movies_next_not_ordered, android.widget.Toast.LENGTH_LONG).show()
        }
        val intent = Intent(req.intent).setComponent(if (canOpenDirectly) directVlc else player.component)
        val source = intent.data
        // VLC checks for disable_hardware by presence. Omit unused extras even when false.
        if (canOpenDirectly && isGostexVlc(player.component.packageName) && source != null &&
            TorrGrowingVideo.metadata(source) != null &&
            !TorrGrowingVideo.playbackSourceComplete(activity, source)) {
            if (TorrPlaybackPreferences.softwareWhileDownloading(activity)) {
                intent.putExtra("disable_hardware", true)
            } else if (TorrPlaybackPreferences.recoverWhileDownloading(activity)) {
                intent.putExtra("tv.gostex.extra.RECOVER_VIDEO", true)
            }
        }
        if (isVlc(player.component.packageName) && key != null) {
            if (position > 0 || wasFinished || req.fromStart) intent.putExtra("position", position)
            if (req.fromStart || wasFinished) intent.putExtra("from_start", true)
            prefs.edit().putString(pendingKey, key).putString(pendingUriKey, uriKey).putString(pendingPlayerKey, player.component.packageName).apply()
        } else prefs.edit().remove(pendingKey).remove(pendingUriKey).remove(pendingPlayerKey).apply()
        try {
            onPlayerReturned = req.onReturned
            onPlayerClosed = req.onClosed
            val stream = localTorrentStreamIdentity(req.intent.dataString)
            // Stock VLC cannot confirm that a direct stream reached its natural end.
            onPlayerCompleted = req.onCompleted.takeIf { playerCanReportEpisodeEnd(player.component.packageName, stream != null) }
            onPlayerNavigate = if (isGostexVlc(player.component.packageName)) req.onNavigate else null
            val launchTime = SystemClock.elapsedRealtime()
            activeLaunchStartedAtMs = launchTime
            result.launch(intent)
            if (req.fromStart && key != null) prefs.edit().remove("video.position.$key").apply()
            if (canOpenDirectly && stream != null && MediaAccess.isGranted(activity))
                keepPausedTorrent(stream, launchTime, player.component.packageName)
            if (canOpenDirectly && !req.fromStart && savedPosition > 0 && knownDuration <= 0 && MediaAccess.isGranted(activity) && key != null)
                guardLegacySingle(req.intent.data, key, savedPosition, launchTime, player.component.packageName)
            if (rememberDefault == true) prefs.edit().putString("video.default_player", player.component.flattenToString()).apply()
            else if (rememberDefault == false && prefs.getString("video.default_player", null) == player.component.flattenToString())
                prefs.edit().remove("video.default_player").apply()
            req.onStarted()
        } catch (_: Exception) {
            onPlayerReturned = null
            onPlayerClosed = null
            onPlayerCompleted = null
            onPlayerNavigate = null
            resumeSeek?.cancel(); resumeSeek = null
            pausedCache?.cancel(); pausedCache = null
            activeLaunchStartedAtMs = null
            prefs.edit().remove(pendingKey).remove(pendingUriKey).remove(pendingPlayerKey).apply()
            req.onClosed()
            req.onError()
        }
    }

    private fun unavailableDownload() {
        android.widget.Toast.makeText(activity, R.string.movies_growing_retry_open, android.widget.Toast.LENGTH_LONG).show()
    }

    /** Keep only the selected paused VLC stream alive, with a bounded idle budget. */
    private fun keepPausedTorrent(stream: Pair<String, Int>, launchTime: Long, playerPackage: String) {
        pausedCache?.cancel()
        pausedCache = activity.lifecycleScope.launch {
            val manager = activity.getSystemService(MediaSessionManager::class.java)
            var pausedAt = 0L
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val controller = runCatching { manager?.getActiveSessions(MediaAccess.component(activity)) }.getOrNull()
                    ?.firstOrNull { session ->
                        val state = session.playbackState
                        val title = session.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                        val mediaUri = session.metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
                        val sameStream = localTorrentStreamIdentity(mediaUri) == stream || vlcTorrentTitleIdentity(title) == stream
                        session.packageName == playerPackage && state != null &&
                            state.lastPositionUpdateTime >= launchTime && sameStream
                    }
                if (controller != null) {
                    val state = controller.playbackState
                    val title = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    val mediaUri = controller.metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
                    val exact = localTorrentStreamIdentity(mediaUri) == stream || vlcTorrentTitleIdentity(title) == stream
                    if (exact && state != null && state.state in setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED)) {
                        val duration = controller.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                        val checkpoint = videoCheckpoint(state.position, duration, TorrPlaybackPreferences.restartNearEnd(activity))
                        if (checkpoint != null) {
                            val key = digest(TorrPlayback.url(stream.first, stream.second))
                            val editor = prefs.edit()
                            if (duration > 0L) editor.putLong("video.duration.$key", duration)
                            if (checkpoint == 0L) editor.putLong("video.position.$key", state.position)
                            else editor.putLong("video.position.$key", checkpoint)
                            editor.apply()
                        }
                    }
                }
                if (controller?.playbackState?.state == PlaybackState.STATE_PAUSED) {
                    if (pausedAt == 0L) pausedAt = now
                    if (now - pausedAt < 10 * 60_000L) {
                        runCatching { withContext(Dispatchers.IO) { TorrServerCatalog.loadFiles(stream.first, readTimeoutMs = 4000) } }
                    }
                } else pausedAt = 0L
                delay(15_000)
            }
        }
    }

    /** Old saves have no duration. Only correct a directly opened torrent when
     * VLC reports the exact same stream and its duration is known. */
    private fun guardLegacySingle(uri: Uri?, key: String, position: Long, launchTime: Long, playerPackage: String) {
        val hash = uri?.getQueryParameter("link") ?: return
        val index = uri.getQueryParameter("index") ?: return
        resumeSeek?.cancel()
        resumeSeek = activity.lifecycleScope.launch {
            val manager = activity.getSystemService(MediaSessionManager::class.java)
            repeat(50) {
                val controller = runCatching { manager?.getActiveSessions(MediaAccess.component(activity)) }.getOrNull()
                    ?.firstOrNull { session ->
                        val state = session.playbackState
                        val title = session.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                        val sameStream = title?.let { runCatching {
                            Uri.parse(it).let { stream -> stream.getQueryParameter("link").equals(hash, true) && stream.getQueryParameter("index") == index }
                        }.getOrDefault(false) } ?: false
                        session.packageName == playerPackage && state?.state == PlaybackState.STATE_PLAYING &&
                            state.lastPositionUpdateTime >= launchTime && (state.actions and PlaybackState.ACTION_SEEK_TO) != 0L &&
                            sameStream
                    }
                val duration = controller?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                if (controller != null && duration > 0) {
                    val editor = prefs.edit().putLong("video.duration.$key", duration)
                    if (videoIsNearlyFinished(position, duration, TorrPlaybackPreferences.restartNearEnd(activity)))
                        runCatching { controller.transportControls.seekTo(0L) }
                    editor.apply()
                    return@launch
                }
                delay(300)
            }
        }
    }

    @Composable fun Render() {
        val current = request ?: return
        val install = installer()
        val pkg = OfficialEmulatorApk.VLC_PACKAGE
        val revision = install.revision
        var waitingForInstall by remember(current) { mutableStateOf(current.selection?.waitingForInstall == true) }
        var choices by remember(current) { mutableStateOf(current.choices) }
        var installRequested by remember(current) { mutableStateOf(waitingForInstall) }
        var initiallyFocused by remember(current) { mutableStateOf(false) }
        var rememberDefault by remember(current) { mutableStateOf(current.selection?.rememberDefault == true) }
        val defaultFocus = remember(current) { FocusRequester() }
        val installFocus = remember(current) { FocusRequester() }
        val installedPlayerFocus = remember(current) { FocusRequester() }
        val closeFocus = remember(current) { FocusRequester() }
        val playerList = rememberLazyListState()
        val firstVlc = choices.players.firstOrNull { it.component.packageName == pkg }
        val downloading = install.downloadingPackage == pkg
        val installing = install.installingPackage == pkg
        val permission = install.permissionPackage == pkg
        val busy = downloading || installing || permission

        fun dismiss(cancelled: Boolean = true): Boolean {
            if (request !== current) return false
            request = null
            if (waitingForInstall) {
                install.abandonPermission(pkg)
                install.cancelDownload(pkg)
            }
            if (cancelled) current.onClosed()
            return true
        }

        Dialog(onDismissRequest = { dismiss() }) {
            Column(Modifier.fillMaxWidth(0.85f).background(Color(0xFF161E24)).padding(20.dp)) {
                Text(activity.getString(R.string.video_choose_player), color = Color.White, fontSize = 22.sp)
                Spacer(Modifier.height(12.dp))
                if (choices.players.isNotEmpty()) {
                    SettingRow(activity.getString(R.string.video_remember_player), modifier = Modifier.focusRequester(defaultFocus),
                        isSelected = rememberDefault, trailing = if (rememberDefault) "☑" else "☐") {
                        if (request !== current) return@SettingRow
                        rememberDefault = !rememberDefault
                        current.selection?.rememberDefault = rememberDefault
                    }
                    Spacer(Modifier.height(8.dp))
                }
                val offeredStatus = choices.vlcStatus
                val actionTitle = vlcInstallTitle(offeredStatus)
                if (actionTitle != null || (waitingForInstall && busy)) {
                    val hint = vlcInstallHint(offeredStatus, downloading, installing, permission,
                        if (downloading) install.downloadPercent else -1)
                    val title = if (busy || actionTitle == null) R.string.vlc_install_name else actionTitle
                    SettingRow(tr(title), hint, Modifier.focusRequester(installFocus)) {
                        if (request !== current) return@SettingRow
                        when {
                            downloading -> install.cancelDownload(pkg)
                            installing -> Unit
                            permission -> install.abandonPermission(pkg)
                            offeredStatus != null && actionTitle != null -> {
                                install.clearReturnFocus(pkg)
                                install.download(pkg, offeredStatus)
                            }
                            else -> return@SettingRow
                        }
                        installRequested = true
                        waitingForInstall = true
                        current.selection?.waitingForInstall = true
                    }
                    Spacer(Modifier.height(8.dp))
                } else if (choices.players.isEmpty()) {
                    SettingRow(tr(R.string.cancel), modifier = Modifier.focusRequester(closeFocus)) {
                        dismiss()
                    }
                }
                if (installRequested && !busy && install.message.isNotEmpty()) {
                    Text(install.message, color = Color.White, fontSize = 14.sp, modifier = Modifier.padding(bottom = 8.dp))
                }
                LazyColumn(Modifier.heightIn(max = 360.dp), state = playerList, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(choices.players, key = { it.component.flattenToString() }) { player ->
                        val isDefault = prefs.getString("video.default_player", null) == player.component.flattenToString()
                        val modifier = if (player == firstVlc) Modifier.focusRequester(installedPlayerFocus) else Modifier
                        SettingRow(player.label, value = if (isDefault) activity.getString(R.string.video_current_default) else "", modifier = modifier, trailing = "▶") {
                            if (dismiss(cancelled = false)) launch(current, player, rememberDefault)
                        }
                    }
                }
            }
        }
        // Cancellation and network failures can end a download without an installer revision.
        // A permission result can also increment the revision while the download is still active.
        val returning = waitingForInstall && !busy
        LaunchedEffect(current, revision, busy, returning) {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (request !== current || (busy && initiallyFocused)) return@repeatOnLifecycle
                val refreshed = Choices(resolvePlayers(current.intent, current.fromStart), vlcStatus(current.intent))
                val rowRemoved = vlcInstallTitle(choices.vlcStatus) != null && vlcInstallTitle(refreshed.vlcStatus) == null
                val emptyStateChanged = choices.players.isEmpty() != refreshed.players.isEmpty()
                choices = refreshed
                if (initiallyFocused && !returning && !rowRemoved && !emptyStateChanged) return@repeatOnLifecycle

                val index = refreshed.players.indexOfFirst { it.component.packageName == pkg }
                val target = chooserFocus(refreshed.vlcStatus, refreshed.players.isNotEmpty(), index >= 0,
                    returning || rowRemoved)
                val vlcIndex = if (target == ChooserFocus.VLC) index else -1
                val fallbackFocus = when (target) {
                    ChooserFocus.INSTALL -> installFocus
                    ChooserFocus.CLOSE -> closeFocus
                    else -> defaultFocus
                }
                withFrameNanos { }
                if (vlcIndex >= 0) {
                    playerList.scrollToItem(vlcIndex)
                    withFrameNanos { }
                }
                if (request !== current || revision != install.revision) return@repeatOnLifecycle
                initiallyFocused = (vlcIndex >= 0 && runCatching { installedPlayerFocus.requestFocus() }.getOrDefault(false)) ||
                    runCatching { fallbackFocus.requestFocus() }.getOrDefault(false)
                if (initiallyFocused && returning) {
                    waitingForInstall = false
                    current.selection?.waitingForInstall = false
                    install.clearReturnFocus(pkg)
                }
            }
        }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
