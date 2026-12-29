package tv.orbit.shield

import android.content.Context
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** One optional, user-triggered lookup per newly added torrent; no background catalog scan. */
internal object TorrentArtwork {
    const val KEY = "downloads.autoCover"
    fun enabled(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE).readBooleanOrDefault(KEY, true)
    fun enabled(context: Context, value: Boolean) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply() }
    fun id(hash: String): String { require(hash.matches(Regex("[a-fA-F0-9]{40}"))); return "torrent:${hash.lowercase(java.util.Locale.ROOT)}" }
    data class Found(val bytes: ByteArray, val sourceName: String, val sourceUrl: String)
    suspend fun find(context: Context, title: String): Found? = withContext(Dispatchers.IO) {
        val q = TorrentArtworkPolicy.query(title)
        if (q.length < 3 || !enabled(context)) return@withContext null
        val prefs = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
        val lookup = coroutineContext.job
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY || key == "covers.onlineSources" || key == "covers.steamgriddbKey") {
                lookup.cancel()
            }
        }
        // Preference callbacks run on Main and can arrive after a blocking catalog call returns.
        fun checkAccess() {
            lookup.ensureActive()
            if (!enabled(context)) throw CancellationException()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            suspend fun search(type: String) = runInterruptible {
                checkAccess()
                MovieCatalogClient.search(q, type = type)
            }
            val results = (search("movie") + search("series"))
                .filter { TorrentArtworkPolicy.normalized(it.title) == TorrentArtworkPolicy.normalized(q) && it.poster != null }
                .distinctBy { it.id }
            checkAccess()
            val options = OnlineCoverPreferences.read(context)
            val client = if (options.apiKey.isNotEmpty() && CoverProvider.STEAMGRIDDB in options.providers)
                OnlineCoverClient(context, options.apiKey, options.landscapeFirst) else null
            // Await separately so cancellation can close a blocked SteamGridDB request from IO.
            try {
                async {
                    checkAccess()
                    val games = client?.search(CoverProvider.STEAMGRIDDB, "all", q)?.games.orEmpty()
                        .filter { TorrentArtworkPolicy.normalized(it.title) == TorrentArtworkPolicy.normalized(q) }
                    checkAccess()
                    when (TorrentArtworkPolicy.uniqueSource(results.size, games.size)) {
                        "game" -> {
                            val image = client?.grids(games.single())?.firstOrNull() ?: return@async null
                            checkAccess()
                            Found(client.image(image, preview = false), image.provider.label, image.sourceUrl)
                        }
                        "movie" -> results.single().poster?.let { loadPoster(it) }
                        else -> null
                    }
                }.await().also { checkAccess() }
            } finally { client?.close() }
        } finally { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    internal suspend fun loadPoster(poster: String): Found? {
        val url = URL(poster)
        if (url.protocol != "https" || url.host != "images.metahub.space" || url.userInfo != null || url.port !in listOf(-1, 443)) return null
        val bytes = readMediaPoster(url.openConnection() as HttpsURLConnection) ?: return null
        return Found(bytes, "Cinemeta", poster)
    }
}

@Composable internal fun rememberTorrentAutoCover(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var enabled by remember(context) { mutableStateOf(TorrentArtwork.enabled(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TorrentArtwork.KEY) enabled = TorrentArtwork.enabled(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = TorrentArtwork.enabled(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
