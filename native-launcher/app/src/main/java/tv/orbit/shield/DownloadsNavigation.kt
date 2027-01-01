package tv.orbit.shield

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

internal data class DownloadIndicator(val running: TorrDownloadJob?, val queued: Boolean) {
    fun percent(progress: TorrDownloadProgress? = null): Int? =
        running?.let { transferPercent(downloadDisplayOffset(it, progress), it.total) }
}

internal fun downloadIndicator(jobs: List<TorrDownloadJob>) =
    DownloadIndicator(jobs.firstOrNull { it.state == "running" }, jobs.any { it.state == "queued" })

internal object DownloadsNavigation {
    const val KEY = "downloads.tabVisible"
    fun visible(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE).readBooleanOrDefault(KEY, true)
    fun visible(context: Context, value: Boolean) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply() }
}

@Composable internal fun rememberDownloadsVisible(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var value by remember(context) { mutableStateOf(DownloadsNavigation.visible(context)) }
    LifecycleStartEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == DownloadsNavigation.KEY) value = DownloadsNavigation.visible(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = DownloadsNavigation.visible(context)
        onStopOrDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return value
}

@Composable internal fun DownloadsVisibilitySetting(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val visible = rememberDownloadsVisible()
    SettingRow(tr(R.string.downloads_tab_visibility), tr(if (visible) R.string.enabled else R.string.disabled), modifier,
        onClick = { DownloadsNavigation.visible(context, !visible) })
}

/** Uses the existing transfer state; no additional polling or background service. */
@Composable internal fun DownloadsShortcut(active: Boolean, onClick: () -> Unit) {
    val jobs by TorrDownloadStore.jobs.collectAsStateWithLifecycle()
    val journalState by TorrDownloadStartup.state.collectAsStateWithLifecycle()
    // Progress reports must not rescan the journal or recompose the icon for every write.
    val state = remember(jobs, journalState) {
        downloadIndicator(if (journalState == TorrDownloadStartupState.READY) jobs else emptyList())
    }
    val percent = if (state.running == null) null else {
        val progress = TorrDownloadLiveProgress.current.collectAsStateWithLifecycle()
        remember(state, progress) { derivedStateOf { state.percent(progress.value) } }.value
    }
    val description = when {
        journalState == TorrDownloadStartupState.FAILED -> tr(R.string.torr_download_failed)
        journalState != TorrDownloadStartupState.READY -> tr(R.string.torr_download_loading)
        percent != null -> tr(R.string.downloads_indicator_progress, percent)
        state.running != null -> tr(R.string.downloads_indicator_active)
        state.queued -> tr(R.string.downloads_indicator_queued)
        else -> tr(R.string.torr_download_channel)
    }
    // Retain one focus target as the arrow turns into a meter and back.
    val lime = Color(0xFFCCFF00)
    Surface(
        onClick = onClick,
        modifier = Modifier.size(40.dp).touchSurface(onClick = onClick).semantics { contentDescription = description },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(4.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) Color(0xFF303034) else Color(0xFF202024),
            contentColor = if (active || state.running != null || state.queued) lime else Color(0xFFF5F5F5),
            focusedContainerColor = lime, focusedContentColor = Color(0xFF0A0A0A),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, lime))),
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            val tint = LocalContentColor.current
            if (percent == null) CompactGlyph(CompactIcon.Download, Modifier.size(20.dp), tint)
            else {
                // The accessible label already includes the number. Fit the visual glyph inside the ring.
                val size = with(LocalDensity.current) { (if (percent == 100) 11.dp else 13.dp).toSp() }
                Text("$percent%", Modifier.clearAndSetSemantics {}, color = tint, fontWeight = FontWeight.Bold,
                    fontSize = size, lineHeight = size, maxLines = 1)
            }
            if (state.running != null || state.queued) Canvas(Modifier.size(36.dp)) {
                if (percent != null) {
                    val width = 2.dp.toPx()
                    val inset = width / 2
                    drawCircle(tint.copy(alpha = .24f), radius = size.minDimension / 2 - inset, style = Stroke(width))
                    drawArc(tint, startAngle = -90f, sweepAngle = 360f * percent / 100,
                        useCenter = false, topLeft = Offset(inset, inset),
                        size = Size(size.width - width, size.height - width), style = Stroke(width))
                }
                if (state.queued || percent == null) drawCircle(tint, radius = 2.5.dp.toPx(),
                    center = Offset(size.width - 2.5.dp.toPx(), 2.5.dp.toPx()))
            }
        }
    }
}
