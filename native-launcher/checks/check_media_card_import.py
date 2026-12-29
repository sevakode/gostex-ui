"""Exercise the launcher intent and check local import does not automatically search online."""
import os
from pathlib import Path
import subprocess
import tempfile
from xml.etree import ElementTree

from kotlin_toolchain import COMPILER, JAVA, ROOT


main = ROOT / "native-launcher/app/src/main"
src = main / "java/tv/orbit/shield"
activity = (src / "MainActivity.kt").read_text()
start = activity.index("    internal fun openTorrentMedia(")
handoff = activity[start:activity.index("    internal fun playDownloadTorrent(", start)]
media = (src / "MovieLibraryActivity.kt").read_text()
creation = media[media.index("override fun onCreate("):media.index("override fun onResume()")]
assert "searchFor" not in creation and "MovieCatalogClient.search" not in creation
assert "navigation.query = TorrentArtworkPolicy.query(pendingTorrentTitle)" in creation
assert "searchFor(navigation.query)" in media and "R.string.movies_catalog_unavailable" in media
editor = media[media.index("private fun localMediaEditor("):media.index("private fun editLocalCard(")]
assert "EXTRA_ORDERED_SERIES" in editor and "types.checkedRadioButtonId == seriesId" in editor
assert "onSave(name, mediaType)" in editor and "mediaType = mediaType" in editor
assert "SOFT_INPUT_STATE_ALWAYS_HIDDEN" in editor and "?.requestFocus()" in editor
for suffix in ("", "-en", "-ru", "-es"):
    strings = ElementTree.parse(main / "res" / ("values" + suffix) / "movies.xml")
    for key in ("movies_catalog_lookup", "movies_catalog_unavailable", "movies_local_create"):
        assert strings.find(f"string[@name='{key}']").text.strip(), (suffix, key)

checks = """package tv.orbit.shield
class MovieLibraryActivity {
    companion object {
        const val EXTRA_ORDERED_SERIES = "series"
        const val EXTRA_TORRENT_HASH = "hash"
        const val EXTRA_TORRENT_BACKEND = "backend"
        const val EXTRA_TORRENT_TITLE = "title"
    }
}
class TorrCatalogFile(val path: String)
class TorrCatalogEntry(val hash: String, val title: String, val files: List<TorrCatalogFile>)
class TorrBackend(val wireName: String)
class Intent(owner: Host, destination: Class<*>) {
    val values = mutableMapOf<String, Any>()
    fun putExtra(key: String, value: Any) { values[key] = value }
}
class Host {
    lateinit var saved: Intent
    fun startActivity(intent: Intent) { saved = intent }
""" + handoff + """
}
fun main() {
    fun suggestion(vararg names: String): Boolean {
        val host = Host()
        val entry = TorrCatalogEntry("exact", "Unrelated title", names.map(::TorrCatalogFile))
        host.openTorrentMedia(entry, TorrBackend("external"))
        val fields = host.saved.values
        check(fields["backend"] == "external" && fields["hash"] == "exact")
        check(fields["title"] == "Unrelated title")
        return fields["series"] == true
    }
    check(suggestion("Show/S01E01.mkv", "cover.jpg", "Show/S01E02.MP4"))
    check(suggestion("1x09.mkv", "2x01.mp4"))
    check(!suggestion("S01E01.mkv"))
    check(!suggestion("Film A.mkv", "Film B.mp4"))
    check(!suggestion("S01E02.mkv", "S01E01.mkv"))
    check(!suggestion("S01E01.mkv", "S01E03.mkv"))
    check(!suggestion("S01E01.mkv", "S01E01.mkv"))
    check(!suggestion(*Array(5000) { "S01E" + (it + 1) + ".mkv" }))
    println("PASS: local import, explicit search, editable series suggestion and source identity")
}
"""
with tempfile.TemporaryDirectory() as tmp:
    fixture = Path(tmp) / "Import.kt"
    fixture.write_text(checks)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", COMPILER[1], "-d", tmp, fixture,
                    src / "EpisodeFileSuggestion.kt", src / "TorrPlayback.kt"], check=True, timeout=90)
    subprocess.run([JAVA, "-cp", os.pathsep.join((tmp, str(COMPILER[1]))), "tv.orbit.shield.ImportKt"],
                   check=True, timeout=15)
