"""Check linked media counting without touching a user's library or TorrServer."""
from pathlib import Path
import subprocess
import tempfile
from kotlin_toolchain import JAVA, COMPILER, ROOT
src = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
model = (src / 'MovieLibraryStore.kt').read_text()
model = model[model.index('internal data class MovieSource('):model.index('/** User collection')]
logic = (src / 'MovieTorrentLinks.kt').read_text()
activity = (src / 'MovieLibraryActivity.kt').read_text()
resolver = activity[activity.index('    private fun torrentBackend('):activity.index('    private suspend fun loadTorrentEntry(')]
for handler in ('saveTorrentOffline', 'prepareTorrent'):
    before_load = activity.split(f'private fun {handler}(', 1)[1].split('loadTorrentEntry(uri, address, backend)', 1)[0]
    assert 'val backend = torrentBackend(address)' in before_load.split('lifecycleScope.launch', 1)[0]
cover_model = (src / 'ManagedCoverModel.kt').read_text()
cover_model = cover_model[cover_model.index('internal data class ManagedCover('):cover_model.index('internal data class CoverUpdate(')]
artwork = (src / 'MediaTorrentArtwork.kt').read_text().replace('package tv.orbit.shield', '')
checks = '''
internal enum class TorrBackend { EXTERNAL, BUNDLED }
private object TorrDownloadBackendOptions { fun read(owner: Library) = owner.selected }
private class Library(val selected: TorrBackend) {
''' + resolver + '''
    fun route(uri: String) = torrentBackend(MovieTorrentRef.parse(uri))
}

fun main() {
    val hash = "a".repeat(40)
    val direct = MovieSource("one", "torrserver://$hash")
    val same = MovieSource("two", "TORRSERVER://${hash.uppercase()}")
    val other = MovieSource("other", "torrserver://${"b".repeat(40)}")
    val magnet = MovieSource("magnet", "magnet:?xt=urn:btih:$hash")
    val builtIn = MovieTorrentRef(hash, TorrBackend.BUNDLED)
    val bundled = MovieSource("bundled", builtIn.uri)
    val movies = listOf(
        SavedMovie("a", "A", "", null, listOf(direct, same)),
        SavedMovie("b", "B", "", null, listOf(same, other)),
        SavedMovie("c", "C", "", null, listOf(magnet, other)),
        SavedMovie("d", "D", "", null),
        SavedMovie("e", "E", "", null, listOf(bundled, bundled.copy(uri = bundled.uri.uppercase()))))
    check(MovieTorrentRef.parse(same.uri) == MovieTorrentRef(hash, TorrBackend.EXTERNAL))
    check(MovieTorrentRef.parse(bundled.uri.uppercase()) == builtIn && builtIn.uri == "torrserver-bundled://$hash")
    check(MovieTorrentRef(hash.uppercase(), TorrBackend.BUNDLED).uri == builtIn.uri)
    check(listOf(magnet.uri, "torrserver-bundled://user@$hash", "${builtIn.uri}/path", "${builtIn.uri}?x=1",
        "${builtIn.uri}#fragment", "${builtIn.uri} ", "torrserver-bundled://%61" + hash.drop(1),
        "torrserver-bundled://${hash.drop(1)}").all { MovieTorrentRef.parse(it) == null })
    check(linkedTorrentHashes(movies) == setOf(hash, "b".repeat(40)))
    check(linkedTorrentHashes(movies, TorrBackend.BUNDLED) == setOf(hash))
    check(linkedTorrentHashes(listOf(movies.last())).isEmpty())
    val independent = listOf(SavedMovie("x", "X", "", null, listOf(
        MovieSource("encoded", "magnet:?xt=urn%3Abtih%3A${"c".repeat(40)}"),
        MovieSource("base32", "magnet:?xt=urn:btih:${"A".repeat(32)}"),
        MovieSource("multiple", "magnet:?xt=urn:btih:bad&xt=urn:btih:${"d".repeat(40)}"),
        MovieSource("invalid", "magnet:?xt=urn:btih:bad"))))
    val standalone = setOf("c".repeat(40), "0".repeat(40), "d".repeat(40))
    for (selected in TorrBackend.entries) {
        val library = Library(selected)
        check(library.route(direct.uri) == TorrBackend.EXTERNAL)
        check(library.route(bundled.uri) == TorrBackend.BUNDLED)
        for (uri in listOf(magnet.uri, "content://documents/video.torrent", "https://example.org/video.torrent"))
            check(library.route(uri) == selected)
        check(linkedTorrentHashes(independent, selected) == standalone)
        check(linkedTorrentMovieCount(independent, "c".repeat(40), selected) == 0)
        val pinned = if (selected == TorrBackend.BUNDLED) setOf(hash) else setOf(hash, "b".repeat(40))
        check(linkedTorrentHashes(movies + independent, selected) == pinned + standalone)
    }
    check(linkedTorrentHashes(listOf(movies.first()), TorrBackend.BUNDLED).isEmpty())
    check(linkedTorrentHashes(emptyList()).isEmpty())
    check(linkedTorrentMovieCount(movies, hash) == 2)
    check(linkedTorrentMovieCount(movies, hash, TorrBackend.BUNDLED) == 1)
    check(linkedTorrentMovieCount(movies, "b".repeat(40)) == 2)
    check(linkedTorrentMovieCount(movies, "c".repeat(40)) == 0)
    check(runCatching { linkedTorrentMovieCount(movies, "bad") }.isFailure)
    val covers = mapOf("torrent:$hash" to ManagedCover(manual="manual-art", original="automatic-art"))
    check(mediaTorrentArtwork(movies[0], covers, emptyMap()) == "manual-art")
    check(mediaTorrentArtwork(movies[0], covers, mapOf("torrent:$hash" to CoverChoice.MANUAL)) == "manual-art")
    check(mediaTorrentArtwork(movies[0], covers, mapOf("torrent:$hash" to CoverChoice.ORIGINAL)) == "automatic-art")
    check(mediaTorrentArtwork(movies[1], covers, emptyMap()).isEmpty())
    check(mediaTorrentArtwork(movies[3], covers, emptyMap()).isEmpty())
    println("PASS: strict engine references, case, engine-scoped maps/counts and independent magnet sources")
}
'''
with tempfile.TemporaryDirectory(prefix='gostex-movie-links-') as td:
    folder = Path(td); source = folder / 'Links.kt'; source.write_text(logic + '\n' + model + cover_model + artwork + checks)
    subprocess.run([str(JAVA), '-cp', ':'.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', str(COMPILER[1]), '-d', str(folder / 'classes'), str(source)], check=True)
    subprocess.run([str(JAVA), '-cp', f'{folder / "classes"}:{COMPILER[1]}', 'tv.orbit.shield.LinksKt'], check=True)
