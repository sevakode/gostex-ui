package tv.orbit.shield

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** Local playback choices. File paths are scoped to a title and torrent. */
internal object TorrPlaybackPreferences {
    const val AUTO_KEY = "movies.torrent.autoPlay"
    const val NEXT_KEY = "movies.torrent.autoNext"
    const val RESTART_NEAR_END_KEY = "movies.video.restartNearEnd"
    const val SOFTWARE_DECODING_KEY = "movies.video.softwareWhileDownloading"
    const val RECOVER_VIDEO_KEY = "movies.video.recoverWhileDownloading"
    private fun prefs(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
    fun autoPlay(context: Context) = prefs(context).readBooleanOrDefault(AUTO_KEY, true)
    fun autoNext(context: Context) = prefs(context).readBooleanOrDefault(NEXT_KEY, true)
    fun restartNearEnd(context: Context) = prefs(context).readBooleanOrDefault(RESTART_NEAR_END_KEY, true)
    fun softwareWhileDownloading(context: Context) = prefs(context).readBooleanOrDefault(SOFTWARE_DECODING_KEY, false)
    fun recoverWhileDownloading(context: Context) = prefs(context).readBooleanOrDefault(RECOVER_VIDEO_KEY, true)
    private fun fileKey(series: String, hash: String): String? {
        if (series.isBlank() || series.length > 256 || !hash.matches(Regex("(?i)[0-9a-f]{40}"))) return null
        return "movies.torrent.lastFile:$series:${hash.lowercase(Locale.ROOT)}"
    }
    fun rememberFile(context: Context, series: String, hash: String, path: String) {
        val key = fileKey(series, hash) ?: return
        if (path.isNotBlank() && path.length <= 4096) prefs(context).edit().putString(key, path).apply()
    }
    fun lastFileIndex(context: Context, series: String, hash: String, paths: List<String>): Int? {
        val key = fileKey(series, hash) ?: return null
        val path = runCatching { prefs(context).getString(key, null) }.getOrNull() ?: return null
        return lastTorrentFileIndex(paths, path)
    }
}

// First universal build with RECOVER_VIDEO. The public installer may still offer an older build.
internal const val VLC_RECOVERY_VERSION = 13070240L

private fun videoRecoveryHint(recover: Boolean, software: Boolean, vlcVersion: Long): Int = when {
    !recover -> R.string.movies_recover_video_off
    software -> R.string.movies_recover_video_forced
    vlcVersion < VLC_RECOVERY_VERSION -> R.string.movies_recover_video_required
    else -> R.string.movies_recover_video_on
}

@Composable internal fun VideoDownloadDecoderSetting() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    val key = TorrPlaybackPreferences.SOFTWARE_DECODING_KEY
    var enabled by remember(context) { mutableStateOf(TorrPlaybackPreferences.softwareWhileDownloading(context)) }
    val recoveryKey = TorrPlaybackPreferences.RECOVER_VIDEO_KEY
    var recover by remember(context) { mutableStateOf(TorrPlaybackPreferences.recoverWhileDownloading(context)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed == key) enabled = TorrPlaybackPreferences.softwareWhileDownloading(context)
            if (changed == null || changed == recoveryKey) recover = TorrPlaybackPreferences.recoverWhileDownloading(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = TorrPlaybackPreferences.softwareWhileDownloading(context)
        recover = TorrPlaybackPreferences.recoverWhileDownloading(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(
        tr(R.string.movies_download_decoder),
        tr(if (enabled) R.string.movies_download_decoder_on else R.string.movies_download_decoder_off),
        isSelected = enabled, trailing = if (enabled) "✓" else "—",
        onClick = { prefs.edit().putBoolean(key, !enabled).apply() },
    )
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val vlcVersion by produceState(0L, context, lifecycle, recover && !enabled) {
        if (recover && !enabled) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val info = context.packageManager.getPackageInfo(OfficialEmulatorApk.VLC_PACKAGE, 0)
                    if (info.applicationInfo?.enabled == true) info.longVersionCode else 0L
                }.getOrDefault(0L)
            }
        }
    }
    SettingRow(
        tr(R.string.movies_recover_video),
        tr(videoRecoveryHint(recover, enabled, vlcVersion)),
        isSelected = recover, trailing = if (recover) "✓" else "—",
        onClick = { prefs.edit().putBoolean(recoveryKey, !recover).apply() },
    )
}

@Composable internal fun VideoRestartNearEndSetting() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var enabled by remember(context) { mutableStateOf(TorrPlaybackPreferences.restartNearEnd(context)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TorrPlaybackPreferences.RESTART_NEAR_END_KEY) enabled = TorrPlaybackPreferences.restartNearEnd(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = TorrPlaybackPreferences.restartNearEnd(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(tr(R.string.movies_restart_near_end), tr(if (enabled) R.string.enabled else R.string.disabled), isSelected = enabled, trailing = if (enabled) "✓" else "—", onClick = {
        prefs.edit().putBoolean(TorrPlaybackPreferences.RESTART_NEAR_END_KEY, !enabled).apply()
    })
}

@Composable internal fun TorrAutoPlaySetting(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var enabled by remember(context) { mutableStateOf(TorrPlaybackPreferences.autoPlay(context)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TorrPlaybackPreferences.AUTO_KEY) enabled = TorrPlaybackPreferences.autoPlay(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = TorrPlaybackPreferences.autoPlay(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(tr(R.string.movies_auto_play), tr(if (enabled) R.string.enabled else R.string.disabled), modifier = modifier, isSelected = enabled, trailing = if (enabled) "✓" else "—", onClick = {
        prefs.edit().putBoolean(TorrPlaybackPreferences.AUTO_KEY, !enabled).apply()
    })
}

@Composable internal fun TorrAutoNextSetting() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var enabled by remember(context) { mutableStateOf(TorrPlaybackPreferences.autoNext(context)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TorrPlaybackPreferences.NEXT_KEY) enabled = TorrPlaybackPreferences.autoNext(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = TorrPlaybackPreferences.autoNext(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(tr(R.string.movies_auto_next), tr(if (enabled) R.string.enabled else R.string.disabled), isSelected = enabled, trailing = if (enabled) "✓" else "—", onClick = {
        prefs.edit().putBoolean(TorrPlaybackPreferences.NEXT_KEY, !enabled).apply()
    })
}
