"""Run the real torrent cover lookup and poster reader with synthetic preferences and no network."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import JAVA, COMPILER, ROOT

src = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
android = r'''package android.content
import java.util.concurrent.CopyOnWriteArraySet

class Context {
    companion object { const val MODE_PRIVATE = 0 }
    val prefs = SharedPreferences()
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        check(name == "orbit" && mode == MODE_PRIVATE)
        return prefs
    }
}
class SharedPreferences {
    fun interface OnSharedPreferenceChangeListener {
        fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?)
    }
    val listeners = CopyOnWriteArraySet<OnSharedPreferenceChangeListener>()
    @Volatile var value: Boolean? = null
    fun registerOnSharedPreferenceChangeListener(l: OnSharedPreferenceChangeListener) { check(listeners.add(l)) }
    fun unregisterOnSharedPreferenceChangeListener(l: OnSharedPreferenceChangeListener) { check(listeners.remove(l)) }
    fun notifyChange(key: String?) = listeners.forEach { it.onSharedPreferenceChanged(this, key) }
    fun edit() = this
    fun putBoolean(key: String, enabled: Boolean): SharedPreferences {
        check(key == "downloads.autoCover")
        value = enabled
        return this
    }
    fun apply() = notifyChange("downloads.autoCover")
    fun getBoolean(key: String, default: Boolean): Boolean {
        check(key == "downloads.autoCover")
        return value ?: default
    }
}
'''

checks = r'''package tv.orbit.shield
import android.content.Context
import android.content.SharedPreferences
import java.net.URL
import java.net.URLStreamHandler
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*

private const val poster = "https://images.metahub.space/example.jpg"
private val context = Context()
private val prefs = context.prefs
private val calls = CopyOnWriteArrayList<String>()
private var game = false
private var stall = ""
private var disableAfter = ""
private var blocked = CompletableDeferred<Unit>()
private var release = CountDownLatch(1)
private var closed = 0
private var disconnected = 0

private fun reset() {
    check(prefs.listeners.isEmpty())
    calls.clear()
    prefs.value = null
    game = false
    stall = ""
    disableAfter = ""
    blocked = CompletableDeferred()
    release = CountDownLatch(1)
    closed = 0
    disconnected = 0
}

private fun request(stage: String) {
    calls.add(stage)
    if (stage == disableAfter) prefs.value = false // Main listener delivery is still pending
    if (stage == stall) {
        blocked.complete(Unit)
        check(release.await(5, TimeUnit.SECONDS)) { "stalled $stage was not cancelled" }
    }
}

internal data class Movie(val id: String, val title: String, val poster: String?)
internal object MovieCatalogClient {
    fun search(q: String, type: String = "movie"): List<Movie> {
        request(type)
        return if (!game && type == "movie") listOf(Movie("1", q, poster)) else emptyList()
    }
}
internal enum class CoverProvider(val label: String) { STEAMGRIDDB("grid") }
internal object OnlineCoverPreferences {
    val apiKey = "fixture"
    val landscapeFirst = true
    val providers = listOf(CoverProvider.STEAMGRIDDB)
    fun read(c: Context) = this
}
internal data class Game(val title: String)
internal data class Matches(val games: List<Game>)
internal data class Image(val provider: CoverProvider, val sourceUrl: String)
internal class OnlineCoverClient(c: Context, key: String, landscape: Boolean) {
    suspend fun search(provider: CoverProvider, platform: String, q: String): Matches {
        request("grid-search")
        return Matches(if (game) listOf(Game(q)) else emptyList())
    }
    suspend fun grids(g: Game): List<Image> {
        request("grids")
        return listOf(Image(CoverProvider.STEAMGRIDDB,"test"))
    }
    suspend fun image(i: Image, preview: Boolean): ByteArray { request("image"); return byteArrayOf(1) }
    fun close() { closed++; if (stall != "poster") release.countDown() }
}
private class Poster(url: URL): HttpsURLConnection(url) {
    override fun getCipherSuite() = "test"
    override fun getLocalCertificates() = null
    override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
    override fun connect() {}
    override fun usingProxy() = false
    override fun disconnect() { disconnected++; release.countDown() }
    override fun getResponseCode(): Int { request("poster"); return 200 }
    override fun getContentLengthLong() = 1L
    override fun getInputStream() = byteArrayOf(2).inputStream()
}
private suspend fun lookup() = TorrentArtwork.find(context, "Example")

fun main() = runBlocking {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): Poster {
                check(url.toString() == poster)
                return Poster(url)
            }
        }
    }
    check(TorrentArtwork.enabled(context))
    TorrentArtwork.enabled(context, false)
    check(lookup() == null && calls.isEmpty() && prefs.listeners.isEmpty())
    check(TorrentArtwork.loadPoster(poster)!!.bytes.single().toInt() == 2 && calls == listOf("poster"))
    println("PASS: opt-out before lookup, independent media poster")

    val steps = listOf("movie", "series", "grid-search", "grids", "image")
    for ((index, stage) in steps.withIndex()) {
        reset()
        game = true
        disableAfter = stage
        check(runCatching { lookup() }.exceptionOrNull() is CancellationException)
        check(calls == steps.take(index + 1)) { "late request after $stage: $calls" }
        check(prefs.listeners.isEmpty() && closed == if (index >= 2) 1 else 0)
    }
    println("PASS: no subsequent requests or stale results before callback delivery")

    for (stage in steps + "poster") {
        reset()
        game = stage != "poster"
        stall = stage
        val pending = async { lookup() }
        try {
            withTimeout(3000) { blocked.await() }
            check(prefs.listeners.size == 1)
            prefs.notifyChange("media.autoCover")
            check(pending.isActive && release.count == 1L)
            TorrentArtwork.enabled(context, false)
            withTimeout(3000) { pending.join() }
            check(pending.isCancelled && calls.last() == stage && prefs.listeners.isEmpty())
            if (stage in steps.drop(2) || stage == "poster") check(closed == 1)
            if (stage == "poster") check(disconnected == 1)
        } finally { release.countDown(); pending.cancelAndJoin() }
    }
    println("PASS: scoped cancellation during catalog, game and poster requests")

    reset()
    check(lookup()!!.sourceName == "Cinemeta" && disconnected == 1 && closed == 1)
    reset()
    game = true
    check(lookup()!!.sourceName == "grid" && closed == 1 && calls == steps)
    check(prefs.listeners.isEmpty())
    println("PASS: clean retry, movie and game results, no retained listeners")
}
'''

art = (src / 'TorrentArtwork.kt').read_text().split('@Composable internal fun rememberTorrentAutoCover', 1)[0]
art = '\n'.join(line for line in art.splitlines() if not line.startswith('import androidx.compose.'))
reads = (src / 'PreferenceReads.kt').read_text().split('internal fun SharedPreferences.readBooleanOrDefault', 1)[1]
reads = 'internal fun SharedPreferences.readBooleanOrDefault' + reads.split('\n\n', 1)[0]
with tempfile.TemporaryDirectory() as tmp:
    folder = Path(tmp)
    for name, code in [('Android', android), ('Artwork', art + '\n' + reads), ('Check', checks)]:
        (folder / (name + '.kt')).write_text(code)
    runtime = os.pathsep.join(str(COMPILER[i]) for i in (1, -2, -1))
    subprocess.run([str(JAVA), '-cp', os.pathsep.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', runtime, '-d', str(folder / 'classes'),
                    *map(str, folder.glob('*.kt')), str(src / 'MediaPosterRequest.kt'), str(src / 'TorrentArtworkPolicy.kt')], check=True)
    subprocess.run([str(JAVA), '-cp', str(folder / 'classes') + os.pathsep + runtime, 'tv.orbit.shield.CheckKt'],
                   timeout=35, check=True)
