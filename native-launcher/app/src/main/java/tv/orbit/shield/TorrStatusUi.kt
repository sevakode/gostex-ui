package tv.orbit.shield

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal data class TorrMeter(
    val label: String, val state: String, val percent: Int?, val speed: String, val detail: String,
)

internal fun torrentStateLabel(state: Int?) = when (state) {
    0 -> R.string.movies_state_added
    1 -> R.string.movies_state_metadata
    2 -> R.string.movies_state_preload
    3 -> R.string.movies_state_working
    4 -> R.string.movies_state_closed
    5 -> R.string.movies_state_stored
    else -> R.string.movies_buffer_unknown
}

internal fun Context.bufferMeter(entry: TorrCatalogEntry?, fileId: Int?, state: Int): TorrMeter {
    val selected = entry?.files?.singleOrNull { it.id == fileId }
    val target = torrentBufferTarget(entry?.preloadBytes, selected?.size)
    fun size(bytes: Long?) = bytes?.let { downloadSizeLabel(this, it) } ?: "—"
    val cache = getString(R.string.movies_status_cache, size(entry?.cachedBytes), size(target))
    val seeds = entry?.connectedSeeders?.let { getString(R.string.movies_status_seeds, it.toString()) }
    return TorrMeter(getString(R.string.movies_status_buffer), getString(state),
        transferPercent(entry?.cachedBytes, target), downloadSpeedLabel(this, entry?.downloadBytesPerSecond),
        listOfNotNull(cache, seeds).joinToString("  ·  "))
}

internal fun Context.fileMeter(job: TorrDownloadJob, offset: Long, state: Int, speed: Long?) =
    TorrMeter(getString(R.string.movies_status_file),
        getString(if (speed == 0L && offset < job.total && state == R.string.torr_download_running)
            R.string.movies_status_waiting_bytes else state), transferPercent(offset, job.total),
        if (job.state == "running") downloadSpeedLabel(this, speed) else "",
        downloadSizeLabel(this, offset) + " / " + (if (job.total > 0) downloadSizeLabel(this, job.total) else "—"))

private val meterPanel = Color(0xFF1F1F21)
private val meterLime = Color(0xFFCCFF00)
private val meterInk = Color(0xFF0A0A0A)

@Composable
private fun TransferMeter(meter: TorrMeter, focused: Boolean = false, play: Boolean = false) {
    val text = if (focused) meterInk else Color(0xFFF5F5F5)
    val accent = if (focused) meterInk else meterLime
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (play) CompactGlyph(CompactIcon.Play, Modifier.size(20.dp), text)
            Text(meter.label, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = text,
                maxLines = if (play) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
            if (meter.speed.isNotEmpty()) Text(meter.speed, fontSize = 16.sp, color = text)
            Text(meter.percent?.let { "$it%" } ?: "—", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = accent)
        }
        val fraction = meter.percent?.div(100f)
        Box(Modifier.fillMaxWidth().height(5.dp).background(text.copy(alpha = .22f)).semantics {
            progressBarRangeInfo = if (fraction == null) ProgressBarRangeInfo.Indeterminate
                else ProgressBarRangeInfo(fraction, 0f..1f)
        }) {
            if (fraction != null) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(accent))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(meter.state, color = text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(meter.detail, color = if (focused) meterInk else Color(0xFFCECED2), fontSize = 14.sp)
        }
    }
}

/** AlertDialog has its own window. Keep native remote buttons and use the activity owners. */
internal fun android.app.AlertDialog.showTransfer(activity: ComponentActivity) {
    create()
    window?.decorView?.apply {
        setViewTreeLifecycleOwner(activity)
        setViewTreeSavedStateRegistryOwner(activity)
    }
    show()
}

internal fun ComponentActivity.transferView(content: @Composable () -> Unit) = ComposeView(this).apply {
    setContent {
        Column(Modifier.fillMaxWidth().background(meterPanel).padding(vertical = 4.dp)) { content() }
    }
}

@Composable
internal fun TransferBody(meter: TorrMeter?, hint: String) {
    if (meter != null) TransferMeter(meter)
    if (hint.isNotEmpty()) Text(hint, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        color = Color(0xFFCECED2), fontSize = 14.sp, lineHeight = 19.sp)
}

/** A running torrent is not evidence of playback. Require an exact matching session. */
private fun Context.exactPlayerState(hash: String, fileId: Int?): Int? {
    if (fileId == null || !MediaAccess.isGranted(this)) return null
    val stream = hash.lowercase() to fileId
    val manager = getSystemService(MediaSessionManager::class.java) ?: return null
    val session = manager.getActiveSessions(MediaAccess.component(this)).singleOrNull {
        if (it.packageName !in setOf(OfficialApkPolicy.VLC_PACKAGE, "tv.gostex.vlc.debug", "org.videolan.vlc"))
            return@singleOrNull false
        val metadata = it.metadata ?: return@singleOrNull false
        val uri = localTorrentStreamIdentity(metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI))
        val title = vlcTorrentTitleIdentity(metadata.getString(MediaMetadata.METADATA_KEY_TITLE))
        (uri ?: title) == stream
    }
    return when (session?.playbackState?.state) {
        PlaybackState.STATE_PLAYING -> R.string.movies_status_playing
        PlaybackState.STATE_PAUSED -> R.string.movies_status_paused
        PlaybackState.STATE_BUFFERING -> R.string.movies_status_buffering
        else -> null
    }
}

/** Only the visible card polls. Never acquire the bundled engine or renew a stream here. */
@Composable
internal fun ComponentActivity.MovieStreamStatus(hash: String, fileId: Int?, visible: Boolean, details: () -> Unit) {
    var meter by remember(hash, fileId) { mutableStateOf(bufferMeter(null, fileId, R.string.movies_status_connecting)) }
    LaunchedEffect(hash, fileId, visible) {
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val (entry, player) = withContext(Dispatchers.IO) {
                    runCatching { TorrServerCatalog.status(hash) }.getOrNull() to
                        runCatching { exactPlayerState(hash, fileId) }.getOrNull()
                }
                val label = player ?: if (entry == null) R.string.movies_status_unavailable_short else torrentStateLabel(entry.serverState)
                meter = bufferMeter(entry, fileId, label)
                delay(if (entry?.serverState in 1..3 || player != null) 2000L else 8000L)
            }
        }
    }
    TransferRow(meter, onClick = details)
}

@Composable internal fun TransferRow(
    meter: TorrMeter, modifier: Modifier = Modifier, play: Boolean = false, onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Surface(onClick = onClick, modifier = modifier.fillMaxWidth().touchSurface(onClick = onClick)
        .onFocusChanged { focused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
        colors = ClickableSurfaceDefaults.colors(containerColor = meterPanel, focusedContainerColor = meterLime),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f)) {
        TransferMeter(meter, focused, play)
    }
}
