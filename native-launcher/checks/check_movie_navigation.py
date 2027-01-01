"""Exercise the activity's Back and focus restoration code on the JVM without Android."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

source = (ROOT / "native-launcher/app/src/main/java/tv/orbit/shield/MovieLibraryActivity.kt").read_text()


def section(start, stop):
    offset = source.index(start)
    return source[offset:source.index(stop, offset)]


# The hardware and toolbar Back actions must run the same code. The key used
# for scrolling must identify the very row which owns the focus requester.
assert 'BackHandler(enabled = page != "saved" && !videoPlayer.isOpen, onBack = ::goBack)' in source
assert 'MovieButton(tr(R.string.back), onClick = ::goBack)' in source
for rows, key in [('saved', 'it.id'), ('navigation.results', '"${it.mediaType}:${it.id}"')]:
    binding = section('items(' + rows + ', key = { ' + key + ' })', 'onClick =')
    target = key.replace('it.', 'movie.')
    assert f'modifier = if ({target} == listReturnTarget) Modifier.focusRequester(returnCardFocus)' in ' '.join(binding.split())

# Run the real state transitions, omitting catalog IO. Supply synchronous
# test doubles only for Android/Compose and unrelated activity state.
test = """
import kotlin.properties.Delegates

private open class ViewModel
private class TorrDownloadJob
private data class MovieCatalogItem(val id: String, val mediaType: String)
private fun <T> mutableStateOf(value: T) = Delegates.observable(value) { _, _, _ -> }
""" + section("private class MovieNavigation", "private fun SavedMovie.catalogItem") + """
private data class Row(val key: String, val offset: Int, val size: Int = 30)
private class Scroll {
    val layoutInfo get() = this
    val viewportStartOffset = 0
    val viewportEndOffset = 100
    var visibleItemsInfo = emptyList<Row>()
    val jumps = mutableListOf<Int>()
    fun scrollToItem(index: Int) { jumps.add(index) }
}
private class Focus {
    var calls = 0
    var accepts = true
    fun requestFocus(): Boolean { calls++; return accepts }
}
private class Lookup {
    var cancelled = false
    fun cancel() { cancelled = true }
}
private class Screen {
    val navigation = MovieNavigation()
    val page get() = navigation.page
    val selected get() = navigation.selected
    val savedFocus = Focus()
    val returnCardFocus = Focus()
    val pageScroll = Scroll()
    var currentSaved = emptyList<MovieCatalogItem>()
    var pendingTorrent: String? = null
    var listReturnTarget: String? = null
    var sourceLookupJob: Lookup? = null
    var sourceSwitchFocus: String? = null
    var error = ""
    var discoverSavedSources = false
    var requestGeneration = 0
    var busy = false
    var finished = false
    fun finish() { finished = true }
    fun open(movie: MovieCatalogItem) {
        openMovie(movie)
        check(page == "detail" && selected == movie)
    }
""" + section("private fun openMovie(item:", "sources = emptyList()") + """
    }
""" + section("private fun stopSourceLookup()", "private fun findSources") + section(
    "fun goBack()", "BackHandler(enabled = page"
) + """
    fun restore() {
        val returnListPlaced = true
        fun snapshotFlow(read: () -> Boolean) = listOf(read())
        fun withFrameNanos(frame: () -> Unit) = frame()
        fun LaunchedEffect(page: String, target: String?, run: () -> Unit) = run()
""" + section("val offerCatalogLookup =", "fun goBack()") + section(
    "LaunchedEffect(page, listReturnTarget)", "val lastEpisode ="
) + """
        check(listReturnTarget == null)
    }
}

fun main() {
    val film = MovieCatalogItem("tt1", "movie")
    val series = MovieCatalogItem("tt1", "series")
    val other = MovieCatalogItem("tt2", "movie")
    for (item in listOf(film, series)) with(Screen()) {
        navigation.page = "results"
        navigation.results = listOf(film, series)
        navigation.query = "name"
        pendingTorrent = "pending"
        open(item)
        val lookup = Lookup()
        sourceLookupJob = lookup
        busy = true
        val generation = requestGeneration
        goBack()
        check(page == "results" && listReturnTarget == item.mediaType + ":tt1")
        check(selected == null && navigation.query == "name" && !finished)
        check(!busy && lookup.cancelled && requestGeneration > generation)
        restore()
        check(pageScroll.jumps == listOf(if (item == film) 1 else 2))
        restore()
        check(returnCardFocus.calls == 1 && savedFocus.calls == 0)
        goBack()
        check(page == "saved" && !finished)
        restore()
        check(savedFocus.calls == 1)
        open(other)
        goBack()
        check(page == "saved" && listReturnTarget == "tt2")
        restore() // Saved card removed while its detail page was open.
        check(savedFocus.calls == 2 && returnCardFocus.calls == 1)
        goBack()
        check(finished)
    }
    for (headers in 0..2) with(Screen()) {
        if (headers > 0) pendingTorrent = "pending"
        if (headers == 2) navigation.query = "name"
        currentSaved = listOf(other, film)
        open(film)
        goBack()
        check(page == "saved" && listReturnTarget == film.id)
        pageScroll.visibleItemsInfo = listOf(Row(film.id, 90))
        restore()
        check(pageScroll.jumps == listOf(1 + headers) && returnCardFocus.calls == 1)
    }
    with(Screen()) {
        navigation.page = "results"
        navigation.results = listOf(film, series)
        open(series)
        goBack()
        pageScroll.visibleItemsInfo = listOf(Row("series:tt1", 70))
        returnCardFocus.accepts = false
        restore()
        check(pageScroll.jumps.isEmpty() && returnCardFocus.calls == 1 && savedFocus.calls == 1)
    }
    with(Screen()) {
        navigation.page = "results"
        navigation.results = listOf(film, series)
        open(series)
        navigation.results = listOf(film)
        goBack()
        restore()
        check(page == "results" && returnCardFocus.calls == 0 && savedFocus.calls == 1)
    }
    println("PASS movie navigation: Back, typed IDs, lookup cancellation, headers, visibility and fallback focus")
}
"""

with tempfile.TemporaryDirectory(prefix="gostex-movie-navigation-") as directory:
    folder = Path(directory)
    script = folder / "Test.kt"
    script.write_text(test)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", COMPILER[1], "-d", folder / "out", script], check=True)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, [folder / "out", COMPILER[1]])), "TestKt"], check=True)
