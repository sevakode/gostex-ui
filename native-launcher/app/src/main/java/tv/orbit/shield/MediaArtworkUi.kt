package tv.orbit.shield

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun MediaArtwork(movie: SavedMovie, modifier: Modifier, showMetadata: Boolean = true) {
    val key = "movie:${movie.id}"
    val covers = LocalManagedCovers.current
    val choices = LocalManagedCoverOptions.current.choices
    val path = remember(movie, covers, choices) {
        val cover = covers[key]
        cover?.manual?.takeIf { it.isNotEmpty() } ?: cover?.original?.takeIf { it.isNotEmpty() }
            ?: mediaTorrentArtwork(movie, covers, choices)
    }
    CoverArtwork(path, modifier, key) { MediaPlaceholder(movie, showMetadata) }
}

private val accents = listOf(Color(0xFFACDE48), Color(0xFF50CDBD), Color(0xFFAD93FF),
    Color(0xFFFF9961), Color(0xFF55ABFA), Color(0xFFFF758E))

// Always available offline. Keep the title in the real label, even on an empty poster.
@Composable private fun MediaPlaceholder(movie: SavedMovie, showMetadata: Boolean) {
    val seed = movie.id.hashCode()
    val accent = accents[Math.floorMod(seed, accents.size)]
    Box(Modifier.fillMaxSize().drawWithCache {
        val unit = size.minDimension
        val origin = Offset(size.width * (if (seed and 8 == 0) .06f else .94f), size.height * .85f)
        val background = Brush.radialGradient(listOf(accent.copy(alpha = .55f), Color(0xFF13141A)),
            center = origin, radius = size.maxDimension * .81f)
        val tint = Brush.linearGradient(listOf(accent.copy(alpha = .08f), accent.copy(alpha = .75f)))
        val r = unit * .16f
        val midpoint = Offset(size.width / 2f, size.height / 2f)
        val mark = Path().apply {
            moveTo(midpoint.x - r * .35f, midpoint.y - r * .59f)
            lineTo(midpoint.x + r * .62f, midpoint.y)
            lineTo(midpoint.x - r * .35f, midpoint.y + r * .59f)
            close()
        }
        onDrawBehind {
            drawRect(background)
            repeat(13) { i ->
                drawCircle(tint, unit * (.18f + i * .09f), origin, style = Stroke(unit * (.055f - i * .004f)))
            }
            drawCircle(Color(0xED101114), r, center)
            drawCircle(accent, r, center, style = Stroke(unit * .009f))
            drawPath(mark, Color.White)
        }
    }) {
        if (!showMetadata) return@Box
        val type = tr(if (movie.mediaType == "series") R.string.movies_type_series else R.string.movies_type_movie)
        Text(listOf(type, movie.year).filter { it.isNotBlank() }.joinToString("  ·  "),
            Modifier.padding(10.dp).fillMaxWidth(.83f), color = Color.White, fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable private fun MediaDetailPoster(movie: SavedMovie, modifier: Modifier) {
    val context = LocalContext.current
    val covers by produceState<Map<String, ManagedCover>>(emptyMap(), context) {
        value = withContext(Dispatchers.IO) { ManagedCoverStore.read(context) }
    }
    CompositionLocalProvider(LocalManagedCovers provides covers,
        LocalManagedCoverOptions provides rememberManagedCoverOptions(),
        LocalCoverStyle provides rememberCoverOptions().style) {
        MediaArtwork(movie, modifier, showMetadata = false)
    }
}

@Composable internal fun MediaPageContent(
    poster: SavedMovie?, window: DpSize, state: LazyListState, modifier: Modifier, content: LazyListScope.() -> Unit
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        if (poster != null && window.width >= 800.dp && window.height >= 480.dp) {
            val width = minOf(310.dp, window.width * .22f, window.height * .44f)
            MediaDetailPoster(poster, Modifier.width(width).aspectRatio(2f / 3f))
        }
        LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f).fillMaxHeight(), content = content)
    }
}
