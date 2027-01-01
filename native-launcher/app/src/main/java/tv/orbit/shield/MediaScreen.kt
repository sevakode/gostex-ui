package tv.orbit.shield

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.*

internal object MediaNavigation {
    const val KEY = "media.tabVisible"
    const val AUTO_COVER_KEY = "media.autoCover"
    fun visible(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE).readBooleanOrDefault(KEY, true)
    fun visible(context: Context, value: Boolean) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply() }
}

@Composable internal fun rememberMediaAutoCover(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var enabled by remember(context) { mutableStateOf(prefs.readBooleanOrDefault(MediaNavigation.AUTO_COVER_KEY, true)) }
    DisposableEffect(context) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == MediaNavigation.AUTO_COVER_KEY) enabled = prefs.readBooleanOrDefault(MediaNavigation.AUTO_COVER_KEY, true)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = prefs.readBooleanOrDefault(MediaNavigation.AUTO_COVER_KEY, true)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

@Composable internal fun MediaAutoCoverSetting() {
    val context = LocalContext.current
    val enabled = rememberMediaAutoCover()
    SettingRow(tr(R.string.media_auto_cover), tr(if (enabled) R.string.enabled else R.string.disabled), onClick = {
        context.getSharedPreferences("orbit", Context.MODE_PRIVATE).edit().putBoolean(MediaNavigation.AUTO_COVER_KEY, !enabled).apply()
    })
}

@Composable internal fun rememberMediaTabVisible(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var visible by remember(context) { mutableStateOf(MediaNavigation.visible(context)) }
    DisposableEffect(context) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == MediaNavigation.KEY) visible = MediaNavigation.visible(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        visible = MediaNavigation.visible(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return visible
}

@Composable internal fun MediaVisibilitySetting() {
    val context = LocalContext.current
    val visible = rememberMediaTabVisible()
    SettingRow(tr(R.string.media_tab_visibility), tr(if (visible) R.string.enabled else R.string.disabled),
        onClick = { MediaNavigation.visible(context, !visible) })
}

internal fun openMediaLibrary(context: Context, id: String? = null, playIfSingle: Boolean = false) {
    context.startActivity(Intent(context, MovieLibraryActivity::class.java).apply {
        if (id != null) putExtra(MovieLibraryActivity.EXTRA_MOVIE_ID, id)
        if (playIfSingle) putExtra(MovieLibraryActivity.EXTRA_PLAY_SINGLE, true)
    })
}

@Composable private fun MediaBadgeLabel(movieId: String, badge: MediaDownloadBadge, modifier: Modifier) {
    val value = when (badge) {
        is MediaDownloadBadge.Running -> {
            val active by remember(movieId) { MediaDownloadBadges.activeJob(movieId) }
                .collectAsStateWithLifecycle(initialValue = null)
            val percent = badge.percent?.let { tr(R.string.prefetch_progress_badge, it) }
                ?: tr(R.string.downloads_indicator_active)
            val speed = active?.let { job ->
                val rate = rememberDownloadSpeed(job)
                if (job.runningStatus() != R.string.torr_download_running) tr(job.runningStatus())
                else rate?.let { downloadSpeedLabel(LocalContext.current, it) }
            }
            listOfNotNull(percent, speed).joinToString("  ·  ")
        }
        is MediaDownloadBadge.Paused -> badge.percent?.let { "$it%" } ?: tr(R.string.torr_download_paused)
        is MediaDownloadBadge.Completed -> tr(R.string.prefetch_badge, badge.count)
    }
    Row(modifier.background(Color(0xEF101010)).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (badge is MediaDownloadBadge.Paused) {
            val label = tr(R.string.torr_download_paused)
            CompactGlyph(CompactIcon.Pause, Modifier.size(15.dp).semantics { contentDescription = label }, Color.White)
        }
        Text(value, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable internal fun MediaTile(
    movie: SavedMovie, modifier: Modifier = Modifier, onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null, onFocus: () -> Unit = {}, favorite: Boolean = false, portrait: Boolean = false
) {
    var focused by remember { mutableStateOf(false) }
    val downloadBadge = remember(movie.id) { MediaDownloadBadges.observe(movie.id) }
    val badge by downloadBadge.collectAsStateWithLifecycle(initialValue = null)
    Column(modifier) {
        Surface(onClick = onClick, onLongClick = onLongClick,
            modifier = Modifier.fillMaxWidth().aspectRatio(if (portrait) 2f / 3f else TileLayout.aspectRatio)
                .semantics { contentDescription = movie.title }
                .touchSurface(onLongClick = onLongClick, onClick = onClick)
                .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = ClickableSurfaceDefaults.colors(containerColor = Color(0xFF1F1F21), focusedContainerColor = Color(0xFF1F1F21)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
            border = ClickableSurfaceDefaults.border(border = Border(BorderStroke(1.dp, Color(0xFF424244))), focusedBorder = Border(BorderStroke(2.dp, Color(0xFFCCFF00))))
        ) {
            Box(Modifier.fillMaxSize()) {
                MediaArtwork(movie, Modifier.fillMaxSize())
                val progress = (badge as? MediaDownloadBadge.Running)?.percent
                    ?: (badge as? MediaDownloadBadge.Paused)?.percent
                progress?.let { percent ->
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0xCE101010))) {
                        Spacer(Modifier.fillMaxHeight().fillMaxWidth(percent / 100f).background(Color(0xFFCCFF00)))
                    }
                }
                if (favorite) FavoriteBadge(Modifier.align(Alignment.TopEnd).padding(7.dp))
                badge?.let { MediaBadgeLabel(movie.id, it, Modifier.align(Alignment.BottomStart).padding(8.dp)) }
            }
        }
        Spacer(Modifier.height(TileLayout.titleGap))
        Text(movie.title, modifier = Modifier.clearAndSetSemantics { }, color = if (focused) Color(0xFFCCFF00) else Color.White,
            fontWeight = FontWeight.Bold, fontSize = TileLayout.titleSize, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable internal fun MediaScreen(activity: MainActivity, movies: List<SavedMovie>, ready: Boolean, failed: Boolean,
    addFocus: FocusRequester, inputEnabled: Boolean, favorites: Set<String>, onMenu: (SavedMovie, FocusRequester) -> Unit, modifier: Modifier = Modifier) {
    val firstFocus = remember { FocusRequester() }
    val autoCover = rememberMediaAutoCover()
    var lastId by remember { mutableStateOf<String?>(null) }
    val selectedId = remember(movies, lastId) {
        lastId?.takeIf { id -> movies.any { it.id == id } } ?: movies.firstOrNull()?.id
    }
    var focusedOnce by remember(movies.isEmpty()) { mutableStateOf(false) }
    LaunchedEffect(inputEnabled, ready, movies.isEmpty()) {
        if (ready && inputEnabled && !focusedOnce) {
            withFrameNanos { }
            focusedOnce = runCatching { (if (movies.isEmpty()) addFocus else firstFocus).requestFocus() }.getOrDefault(false)
        }
    }
    val empty = ready && !failed && movies.isEmpty()
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 42.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.media_tab_title).uppercase(), color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            if (!empty) {
                Spacer(Modifier.weight(1f))
                SettingRow(tr(R.string.media_manage), modifier = Modifier.widthIn(max = 240.dp).focusRequester(addFocus),
                    onClick = { openMediaLibrary(activity) })
            }
        }
        if (!ready) Text(tr(R.string.movies_searching), color = Color.LightGray, modifier = Modifier.padding(42.dp))
        else if (failed) Text(tr(R.string.movies_corrupt), color = Color(0xFFFFA69A), modifier = Modifier.padding(42.dp))
        else if (empty) LauncherEmptyState(
            media = true, title = tr(R.string.launcher_media_empty_title), description = tr(R.string.media_library_empty),
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            SettingRow(tr(R.string.media_manage), modifier = Modifier.widthIn(max = 280.dp).focusRequester(addFocus),
                leadingIcon = CompactIcon.Add, onClick = { openMediaLibrary(activity) })
        }
        else BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            LazyVerticalGrid(columns = GridCells.Fixed(((maxWidth - (TileLayout.screenInset + TileLayout.focusInset) * 2 + TileLayout.gap) / (100.dp + TileLayout.gap)).toInt().coerceIn(1, LocalTileSize.current.columns + 2)),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = TileLayout.screenInset + TileLayout.focusInset, end = TileLayout.screenInset + TileLayout.focusInset, top = 8.dp, bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(TileLayout.gap), verticalArrangement = Arrangement.spacedBy(TileLayout.gap)) {
                items(movies, key = { it.id }) { movie ->
                    LaunchedEffect(movie.id, movie.poster, autoCover) { if (autoCover) activity.fetchMediaCover(movie) }
                    val cardFocus = remember(movie.id) { FocusRequester() }
                    MediaTile(movie, modifier = Modifier.fillMaxWidth().then(if (movie.id == selectedId) Modifier.focusRequester(firstFocus) else Modifier).focusRequester(cardFocus),
                        onFocus = { lastId = movie.id }, onClick = { openMediaLibrary(activity, movie.id, playIfSingle = true) },
                        onLongClick = { onMenu(movie, cardFocus) }, favorite = homeMovieKey(movie.id) in favorites, portrait = true)
                }
            }
        }
    }
}
