"""Compile production movie source/storage code against a fake Android boundary."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
CACHE = ROOT / '.tools/native/gradle-cache/caches/modules-2/files-2.1'
JAVA = ROOT / '.tools/native/jdk/jdk-21.0.13+9/Contents/Home/bin/java'
JSON = next(path for base in (CACHE, Path.home() / '.gradle/caches/modules-2/files-2.1')
            for path in (base / 'org.json/json/20180813').glob('*/*.jar'))

def jar(group, artifact, version):
    return next((CACHE / group / artifact / version).glob('*/*.jar'))

compiler = [jar('org.jetbrains.kotlin', a, v) for a, v in [
    ('kotlin-compiler-embeddable', '2.4.21'), ('kotlin-stdlib', '2.4.21'),
    ('kotlin-script-runtime', '2.4.21'), ('kotlin-reflect', '1.6.10'),
]] + [jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.9.0'), jar('org.jetbrains', 'annotations', '13.0')]
android = '''package android.content
open class Context(val prefs: SharedPreferences = SharedPreferences()) {
    companion object { const val MODE_PRIVATE = 0 }
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
}
class SharedPreferences {
    var raw: String? = null
    fun getString(key: String, default: String?): String? = raw ?: default
    fun edit(): Editor = Editor(this)
    class Editor(private val prefs: SharedPreferences) {
        private var next: String? = null
        fun putString(key: String, value: String): Editor { next = value; return this }
        fun commit(): Boolean { prefs.raw = next; return true }
    }
}
'''
uri = '''package android.net
class Uri private constructor(private val u: java.net.URI) {
    val scheme get() = u.scheme
    val host get() = u.host
    val userInfo get() = u.userInfo
    val authority get() = u.authority
    val schemeSpecificPart get() = u.schemeSpecificPart
    companion object {
        fun parse(value: String) = Uri(java.net.URI(value))
        fun decode(value: String) = java.net.URLDecoder.decode(value, "UTF-8")
    }
}
'''
checks = '''package tv.orbit.shield
import android.content.Context
import org.json.JSONObject

private fun checkTorrentSourceSwitch() {
    val ctx = Context()
    val hash = "a".repeat(40)
    val original = MovieSource("Episode", "TORRSERVER://${hash.uppercase()}", 3, 100, "Show.S02E03.mkv")
    val target = MovieTorrentRef(hash.uppercase(), TorrBackend.BUNDLED)
    val alternate = MovieSource("Other provider", "https://example.com/video.mp4")
    val movie = SavedMovie("local:switch", "Series", "2026", "https://example.com/poster.png",
        listOf(alternate, original), 2400, "series")
    val unrelated = SavedMovie("local:other", "Another card", "", null, listOf(alternate))
    check(MovieLibraryStore.save(ctx, unrelated))
    check(MovieLibraryStore.save(ctx, movie))

    val beforeSwitch = ctx.prefs.raw
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original, MovieTorrentRef(hash, TorrBackend.EXTERNAL)))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original, MovieTorrentRef("b".repeat(40), TorrBackend.BUNDLED)))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original.copy(fileIndex = 4), target))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, alternate, target))
    check(MovieLibraryStore.reserveTorrentRemoval(ctx, hash, TorrBackend.BUNDLED))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original, target))
    check(ctx.prefs.raw == beforeSwitch)
    MovieLibraryStore.endTorrentRemoval(hash, TorrBackend.BUNDLED)

    val duplicate = MovieSource("Separate link", "torrserver-bundled://${hash.uppercase()}", 1)
    check(MovieLibraryStore.save(ctx, movie.copy(sources = movie.sources + duplicate)))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original, target))
    check(MovieLibraryStore.read(ctx).last().sources == movie.sources + duplicate)
    check(MovieLibraryStore.save(ctx, movie.copy(sources = movie.sources + original)))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original, target))

    val edited = original.copy(label = "Renamed episode")
    val updated = movie.copy(title = "Renamed series", sources = listOf(alternate, edited))
    check(MovieLibraryStore.save(ctx, updated))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, original, target))
    check(MovieLibraryStore.switchTorrentSource(ctx, movie.id, edited, target))
    val switched = edited.copy(uri = target.uri)
    check(MovieLibraryStore.read(ctx) == listOf(unrelated, updated.copy(sources = listOf(alternate, switched))))
    check(!MovieLibraryStore.reserveTorrentRemoval(ctx, hash, TorrBackend.BUNDLED))
    check(MovieLibraryStore.reserveTorrentRemoval(ctx, hash))
    MovieLibraryStore.endTorrentRemoval(hash)

    val confirmed = updated.copy(sources = listOf(alternate, switched))
    check(!MovieLibraryStore.remove(ctx, updated))
    check(!MovieLibraryStore.remove(ctx, confirmed.copy(title = "Stale")))
    check(MovieLibraryStore.read(ctx) == listOf(unrelated, confirmed))
    check(MovieLibraryStore.remove(ctx, confirmed))
    check(!MovieLibraryStore.remove(ctx, confirmed))
    check(!MovieLibraryStore.switchTorrentSource(ctx, movie.id, switched, MovieTorrentRef(hash, TorrBackend.EXTERNAL)))
    check(MovieLibraryStore.read(ctx) == listOf(unrelated))
}

fun main() {
    val ctx = Context()
    val hash = "0123456789abcdef0123456789abcdef01234567"
    checkTorrentSourceSwitch()
    val magnet = "magnet:?xt=urn:btih:$hash&dn=Film"
    check(MovieLibraryStore.validSource(magnet))
    check(MovieLibraryStore.validSource("magnet:?xt=urn%3Abtih%3A$hash"))
    check(!MovieLibraryStore.validSource("magnet:?xt=urn:btih:broken"))
    check(!MovieLibraryStore.validSource("file:///data/private"))
    check(MovieLibraryStore.validSource("torrserver://$hash"))
    check(MovieLibraryStore.validSource("torrserver-bundled://$hash"))
    check(!MovieLibraryStore.validSource("torrserver://$hash/path"))
    check(!MovieLibraryStore.validSource("torrserver://$hash?test=1"))
    check(!MovieLibraryStore.validSource("torrserver-bundled://$hash/path"))
    check(!MovieLibraryStore.validSource("torrserver-bundled://$hash?test=1"))
    check(!MovieLibraryStore.validSource("torrserver://bad"))
    check(MovieLibraryStore.validSource("content://docs/123"))
    val movie = SavedMovie("tt123", "Movie", "2024", null, listOf(MovieSource("My link", magnet)))
    check(MovieLibraryStore.save(ctx, movie))
    check(MovieLibraryStore.read(ctx) == listOf(movie))
    check(MovieLibraryStore.save(ctx, movie.copy(title = "New title")))
    check(MovieLibraryStore.read(ctx).single().sources.single().uri == magnet)
    val series = SavedMovie("tt124", "Series", "2024", null, listOf(MovieSource("Local", "torrserver://$hash")), mediaType = "series")
    check(MovieLibraryStore.save(ctx, series))
    check(MovieLibraryStore.read(ctx).last() == series)
    check(runCatching { MovieLibraryStore.save(ctx, series.copy(mediaType = "other")) }.isFailure)
    val withHint = MovieSource("Hint", magnet, 3, 100, "Show.S02E03.mkv")
    check(MovieLibraryStore.save(ctx, movie.copy(sources = listOf(withHint))))
    check(MovieLibraryStore.read(ctx).first().sources.single().filenameHint == "Show.S02E03.mkv")
    check(runCatching { MovieLibraryStore.save(ctx, movie.copy(sources = listOf(withHint.copy(filenameHint = "x".repeat(513))))) }.isFailure)
    val targetHash = "b".repeat(40)
    check(MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash))
    check(!MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash))
    val linkedDuringRemoval = movie.copy(sources = listOf(MovieSource("Linked", "torrserver://$targetHash")))
    check(runCatching { MovieLibraryStore.save(ctx, linkedDuringRemoval) }.isFailure)
    MovieLibraryStore.endTorrentRemoval(targetHash)
    check(MovieLibraryStore.save(ctx, linkedDuringRemoval))
    check(!MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash))
    check(MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash, TorrBackend.BUNDLED))
    check(MovieLibraryStore.save(ctx, linkedDuringRemoval.copy(title = "External edit")))
    val bundledLink = MovieSource("Bundled", "torrserver-bundled://${targetHash.uppercase()}")
    val bundledMovie = linkedDuringRemoval.copy(sources = listOf(bundledLink))
    check(runCatching { MovieLibraryStore.save(ctx, bundledMovie) }.isFailure)
    MovieLibraryStore.endTorrentRemoval(targetHash)
    check(!MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash, TorrBackend.BUNDLED))
    MovieLibraryStore.endTorrentRemoval(targetHash, TorrBackend.BUNDLED)
    check(MovieLibraryStore.save(ctx, bundledMovie))
    check(MovieLibraryStore.read(ctx).first().sources.single() == bundledLink)
    check(!MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash, TorrBackend.BUNDLED))
    check(MovieLibraryStore.reserveTorrentRemoval(ctx, targetHash))
    MovieLibraryStore.endTorrentRemoval(targetHash)
    check(MovieLibraryStore.save(ctx, movie))
    val one = MovieSource("First", "torrserver://$hash", 0)
    val two = MovieSource("Second", "torrserver://$hash", 1)
    val third = MovieSource("Link", "https://example.com/test.mp4")
    check(MovieLibraryStore.save(ctx, series.copy(sources = listOf(one, two, third))))
    check(MovieLibraryStore.removeSource(ctx, series.id, one))
    check(MovieLibraryStore.read(ctx).last().sources == listOf(two, third))
    check(!MovieLibraryStore.removeSource(ctx, series.id, one))
    check(!MovieLibraryStore.removeSource(ctx, "missing", two))
    check(MovieLibraryStore.read(ctx).first().id == movie.id)
    val local = SavedMovie("local:test", "Old", "", null, listOf(two), mediaType = "movie")
    check(MovieLibraryStore.save(ctx, local))
    check(MovieLibraryStore.editLocal(ctx, local.id, "New", "series"))
    check(MovieLibraryStore.read(ctx).last() == local.copy(title = "New", mediaType = "series"))
    check(!MovieLibraryStore.editLocal(ctx, "local:missing", "New", "movie"))
    check(runCatching { MovieLibraryStore.editLocal(ctx, movie.id, "New", "movie") }.isFailure)
    check(runCatching { MovieLibraryStore.editLocal(ctx, local.id, "", "movie") }.isFailure)
    val legacy = JSONObject().put("schema", 1).put("movies", org.json.JSONArray().put(JSONObject()
        .put("id", "tt125").put("title", "Legacy").put("year", "").put("poster", "").put("sources", org.json.JSONArray())))
    ctx.prefs.raw = legacy.toString()
    check(MovieLibraryStore.read(ctx).single().mediaType == "movie")
    val broken = "{bad"
    ctx.prefs.raw = broken
    check(runCatching { MovieLibraryStore.save(ctx, movie) }.isFailure)
    check(runCatching { MovieLibraryStore.reserveTorrentRemoval(ctx, hash) }.isFailure)
    check(ctx.prefs.raw == broken)
    val addonContext = Context()
    val firstAddon = ConfiguredMovieAddon(MovieAddon("https://example.com/first/manifest.json", "First"), true)
    val secondAddon = ConfiguredMovieAddon(MovieAddon("https://example.com/second/manifest.json", "Second"), false)
    check(MovieAddonPreferences.save(addonContext, firstAddon) && MovieAddonPreferences.save(addonContext, secondAddon))
    check(MovieAddonPreferences.remove(addonContext, firstAddon.addon.manifestUrl))
    check(MovieAddonPreferences.read(addonContext) == listOf(secondAddon))
    addonContext.prefs.raw = "{bad"
    check(runCatching { MovieAddonPreferences.remove(addonContext, secondAddon.addon.manifestUrl) }.isFailure)
    check(addonContext.prefs.raw == "{bad")
    val addon = MovieAddon("https://example.com/plugin/manifest.json", "test")
    check(MovieAddonClient.streamUrl(addon, "movie", "tt123").toString() == "https://example.com/plugin/stream/movie/tt123.json")
    check(MovieAddonClient.streamUrl(addon, "series", "tt123:2:4").toString() == "https://example.com/plugin/stream/series/tt123:2:4.json")
    check(runCatching { MovieAddonClient.streamUrl(addon, "series", "tt123:2:4/../../x") }.isFailure)
    check(runCatching { MovieAddonClient.streamUrl(addon, "movie", "tt123:2:4") }.isFailure)
    val videos = org.json.JSONArray()
        .put(JSONObject().put("id", "tt123:2:4").put("season", 2).put("episode", 4).put("title", "Fourth"))
        .put(JSONObject().put("id", "tt123:1:2").put("season", 1).put("episode", 2).put("name", "Second"))
        .put(JSONObject().put("id", "tt123:2:4").put("season", 2).put("episode", 4))
        .put(JSONObject().put("id", "tt999:1:1").put("season", 1).put("episode", 1))
        .put(JSONObject().put("id", "tt123:1:3/extra").put("season", 1).put("episode", 3))
    val episodes = MovieCatalogClient.parseEpisodes(JSONObject().put("videos", videos), "tt123")
    check(episodes.map { it.id } == listOf("tt123:1:2", "tt123:2:4"))
    check(episodes.first().title == "Second" && episodes.last().title == "Fourth")
    val response = JSONObject().put("streams", org.json.JSONArray()
        .put(JSONObject().put("name", "torrent").put("infoHash", hash).put("fileIdx", 3).put("behaviorHints", JSONObject().put("filename", "Show.S02E03.mkv")))
        .put(JSONObject().put("name", "bad").put("url", "file:///secret"))
        .put(JSONObject().put("name", "http").put("url", "https://example.com/movie.mp4")))
    val streams = MovieAddonClient.parseStreams(response)
    check(streams.size == 2 && streams[0].fileIndex == 3 && streams[0].uri == "magnet:?xt=urn:btih:$hash")
    check(streams[0].filenameHint == "Show.S02E03.mkv")
    check(streams[1].uri == "https://example.com/movie.mp4")
    val badHint = JSONObject().put("streams", org.json.JSONArray().put(JSONObject().put("infoHash", hash).put("behaviorHints", JSONObject().put("filename", "x".repeat(513)))))
    check(MovieAddonClient.parseStreams(badHint).single().filenameHint == null)
    val externalResponse = JSONObject().put("streams", org.json.JSONArray()
        .put(JSONObject().put("name", "Provider").put("externalUrl", "https://example.com/watch?id=1"))
        .put(JSONObject().put("url", "https://example.com/video.mp4").put("externalUrl", "https://example.com/watch"))
        .put(JSONObject().put("infoHash", hash).put("externalUrl", "https://example.com/watch"))
        .put(JSONObject().put("externalUrl", "javascript:alert(1)"))
        .put(JSONObject().put("externalUrl", "stremio:///board"))
        .put(JSONObject().put("externalUrl", "https://user:pass@example.com/watch")))
    val links = MovieAddonClient.parseStreams(externalResponse)
    check(links.size == 3 && links[0].external && links[0].uri == "https://example.com/watch?id=1")
    check(!links[1].external && links[1].uri.endsWith("video.mp4"))
    check(!links[2].external && links[2].uri.startsWith("magnet:"))
    println("PASS: media storage, torrent source switch, add-ons, episodes, streams and validated external service links")
}
'''
with tempfile.TemporaryDirectory(prefix='gostex-movies-') as td:
    folder = Path(td)
    (folder / 'Context.kt').write_text(android)
    (folder / 'Uri.kt').write_text(uri)
    (folder / 'Backend.kt').write_text('package tv.orbit.shield\ninternal enum class TorrBackend { EXTERNAL, BUNDLED }\n')
    (folder / 'Checks.kt').write_text(checks)
    cp = f'{compiler[1]}:{JSON}'
    src = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
    result = subprocess.run([str(JAVA), '-cp', ':'.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-classpath', cp, '-d', str(folder / 'classes'),
        str(src / 'MovieLibraryStore.kt'), str(src / 'MovieTorrentLinks.kt'), str(src / 'MovieAddonClient.kt'), str(src / 'MovieCatalogClient.kt'),
        str(src / 'MovieAddonPreferences.kt'), str(folder / 'Backend.kt'), str(folder / 'Context.kt'),
        str(folder / 'Uri.kt'), str(folder / 'Checks.kt')], capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(result.stderr)
    result = subprocess.run([str(JAVA), '-cp', f'{folder / "classes"}:{cp}', 'tv.orbit.shield.ChecksKt'], capture_output=True, text=True)
    print(result.stdout, end='')
    if result.returncode:
        raise SystemExit(result.stderr)
