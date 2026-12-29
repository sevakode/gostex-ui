"""Check that torrent episodes reach VLC as single items and advance only on verified completion."""

from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import COMPILER, JAVA, ROOT


sources = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
for name in ('MovieLibraryActivity.kt', 'VideoPlayerChooser.kt', 'TorrServerCatalog.kt', 'TorrPlayback.kt'):
    body = (sources / name).read_text(encoding='utf-8')
    assert not re.search(r'VlcSeriesPlaylist|playlistMatchesVideos|isSafeTorrentPlaylist|\.m3u|\bm3u=', body, re.I), name

library = (sources / 'MovieLibraryActivity.kt').read_text(encoding='utf-8')
handoff = library[library.index('fun afterPlayerReturn('):library.index('fun launchPlayer(localUri:')]
assert handoff.index('videoPlayer.takeCompletedPlayerPackage()') < handoff.index('lifecycle.withResumed')
assert 'if (stillSelected()) action(playerPackage)' in handoff
callbacks = library[library.index('onReturned = {', library.index('fun launchPlayer(localUri:')):]
for start, end in (('onReturned = {', 'onCompleted ='), ('onCompleted =', 'episodeOrderUnknown ='),
                   ('onNavigate =', 'onClosed =')):
    callback = callbacks[callbacks.index(start):callbacks.index(end, callbacks.index(start))]
    assert 'afterPlayerReturn {' in callback, start

chooser = (sources / 'VideoPlayerChooser.kt').read_text(encoding='utf-8')
assert 'val intent = Intent(req.intent).setComponent(' in chooser
assert 'val stream = localTorrentStreamIdentity(req.intent.dataString)' in chooser
assert 'onPlayerCompleted = req.onCompleted.takeIf { playerCanReportEpisodeEnd(player.component.packageName, stream != null) }' in chooser
start = chooser.index('private fun isGostexVlc(')
end = chooser.index('private val tvFrameworkStubPackages', start)
policy = chooser[start:end]
start = chooser.index('        val source = intent.data', chooser.index('private fun launch('))
decoder = chooser[start:chooser.index('        if (isVlc(', start)]

preferences = (sources / 'TorrPlaybackPreferences.kt').read_text(encoding='utf-8')
decoder_preferences = preferences[preferences.index('internal object TorrPlaybackPreferences'):preferences.index('    private fun fileKey(')]

recovery_hint = preferences[preferences.index('internal const val VLC_RECOVERY_VERSION'):preferences.index('@Composable internal fun VideoDownloadDecoderSetting')]
decoder_setting = preferences[preferences.index('@Composable internal fun VideoDownloadDecoderSetting'):preferences.index('@Composable internal fun VideoRestartNearEndSetting')]
assert 'tr(videoRecoveryHint(recover, enabled, vlcVersion))' in decoder_setting
assert decoder_setting.index('repeatOnLifecycle(Lifecycle.State.RESUMED)') < decoder_setting.index('withContext(Dispatchers.IO)') < decoder_setting.index('getPackageInfo(OfficialEmulatorApk.VLC_PACKAGE, 0)')
for locale in ('values', 'values-en', 'values-es', 'values-ru'):
    movies = ET.parse(ROOT / 'native-launcher/app/src/main/res' / locale / 'movies.xml')
    hints = movies.findall("string[@name='movies_recover_video_required']")
    assert len(hints) == 1 and 'VLC · GOSTEX 3.7.2-gostex.5' in hints[0].text, locale
    enabled = movies.findall("string[@name='movies_recover_video_on']")
    assert len(enabled) == 1 and 'VLC · GOSTEX' in enabled[0].text, locale
    assert not re.search(r'\.\d+', enabled[0].text), locale  # Applies to every supported version.
    once = {'values-ru': 'один раз', 'values-es': 'una vez'}.get(locale, 'once')
    assert once in enabled[0].text, locale

# Run the actual Downloads navigation code with a synthetic player and dialogs.
# The next episode can enter the queue while VLC still owns its direct HTTP stream.
main = (sources / 'MainActivity.kt').read_text(encoding='utf-8')
growing = (sources / 'TorrPreparationDialog.kt').read_text(encoding='utf-8')
assert 'TorrPreparationDialog.showGrowing(this, job, allowAutoOpen = allowAutoOpen,' in main
assert 'if (allowAutoOpen && readable && TorrPlaybackPreferences.autoPlay(activity))' in growing
assert 'if (canRead(now)) open(now)' in growing
route = main[main.index('    internal fun prepareTorrPlayback('):main.index('    internal fun findTorrentCover(')]
route = route.replace('android.app.AlertDialog', 'Dialog')
fixture = r'''
private object PortableMaintenance { const val running = false }
private object R { object string {
    const val torr_play_failed = 1
    const val movies_recover_video_off = 2
    const val movies_recover_video_forced = 3
    const val movies_recover_video_required = 4
    const val movies_recover_video_on = 5
} }
''' + recovery_hint + r'''
private object TorrPlayback { fun url(hash: String, id: Int) = hash + id }
private object Uri { fun parse(value: String) = value }
private class Intent(action: String) {
    companion object { const val ACTION_VIEW = "view" }
    fun setDataAndType(url: String, type: String) = this
    var data: String? = null
    val extras = mutableMapOf<String, Boolean>()
    fun putExtra(key: String, value: Boolean) { extras[key] = value }
}
class Context(val values: Map<String, Any>) {
    companion object { const val MODE_PRIVATE = 0 }
    fun getSharedPreferences(name: String, mode: Int): Context {
        check(name == "orbit" && mode == MODE_PRIVATE)
        return this
    }
    fun readBooleanOrDefault(key: String, fallback: Boolean) = values[key] as? Boolean ?: fallback
}
''' + decoder_preferences + r'''
}
private object TorrGrowingVideo {
    fun metadata(source: String) = source.takeIf { it == "active" || it == "complete" }
    fun playbackSourceComplete(activity: Context, source: String) = source == "complete"
}
private fun checkDecoder(packageName: String, uri: String?, software: Any?, recover: Any?, canOpenDirectly: Boolean) {
    val activity = Context(buildMap {
        if (software != null) put("movies.video.softwareWhileDownloading", software)
        if (recover != null) put("movies.video.recoverWhileDownloading", recover)
    })
    val player = object { val component = object { val packageName = packageName } }
    val intent = Intent(Intent.ACTION_VIEW).apply { data = uri }
''' + decoder + r'''
    val eligible = canOpenDirectly && uri == "active" &&
        packageName in setOf("tv.gostex.vlc", "tv.gostex.vlc.debug")
    // A false extra is different from an absent extra in VLC.
    val expected = when {
        !eligible -> emptyMap()
        software == true -> mapOf("disable_hardware" to true)
        recover != false -> mapOf("tv.gostex.extra.RECOVER_VIDEO" to true)
        else -> emptyMap()
    }
    check(intent.extras == expected) { "Decoder extras mismatch: $packageName $uri $software $recover $canOpenDirectly" }
}
private class Dialog(val preload: Boolean, val open: () -> Unit, val dismiss: () -> Unit)
private object TorrPreparationDialog {
    fun matchingDownload(owner: Downloads, hash: String, id: Int, size: Long): String? {
        check(hash == "hash" && id == 3 && size == 123L)
        return owner.local
    }
    fun show(owner: Downloads, hash: String, id: Int, onOpen: () -> Unit, onDismiss: () -> Unit,
             startPreload: Boolean) = Dialog(startPreload, onOpen, onDismiss)
}
private class Downloads {
    val isFinishing = false
    val isDestroyed = false
    var torrDownloadMessage = 0
    fun getString(id: Int) = id
    var torrentPlaybackDialog: Dialog? = null
    var local: String? = null
    var localDialog: Pair<String, Boolean>? = null
    var streamStarts = 0
    lateinit var back: () -> Unit
    val videoPlayer = this
    fun open(intent: Intent, onError: () -> Unit, onReturned: () -> Unit) {
        streamStarts++
        back = onReturned
    }
    fun playTorrentJob(job: String, allowAutoOpen: Boolean = true) {
        localDialog = job to allowAutoOpen
    }
''' + route + r'''
}
private fun checkPlayerReturn() {
    fun stream() = Downloads().apply {
        prepareTorrPlayback("hash", 3, 123)
        check(torrentPlaybackDialog!!.preload)
        torrentPlaybackDialog!!.open()
        check(streamStarts == 1)
    }
    stream().apply {
        local = "episode3"
        back()
        check(localDialog == ("episode3" to false)) { "Back permitted a second launch via the new local copy" }
        check(streamStarts == 1)
    }
    stream().apply {
        back()
        check(!torrentPlaybackDialog!!.preload && streamStarts == 1)
        local = "episode3"
        torrentPlaybackDialog!!.open()
        check(localDialog?.first == local && streamStarts == 1) { "Explicit replay bypassed the local job" }
    }
    stream().apply {
        back()
        torrentPlaybackDialog!!.open()
        check(streamStarts == 2) // explicit replay without a local job
    }
    Downloads().apply {
        local = "episode3"
        prepareTorrPlayback("hash", 3, 123)
        check(localDialog == ("episode3" to true)) // fresh selection respects the autoplay preference
    }
    println("PASS: Back keeps the new local job manual, explicit replay rechecks the queue")
}
'''

checks = r'''
fun main() {
    checkPlayerReturn()
    // Absent, published .3, .4, first supported .5, .6, local .8, then removed on return.
    for ((version, supported) in listOf(0L to false, 13070220L to false, 13070230L to false,
            13070240L to true, 13070250L to true, 13070270L to true, 0L to false)) {
        check(videoRecoveryHint(true, false, version) ==
            if (supported) R.string.movies_recover_video_on else R.string.movies_recover_video_required)
        check(videoRecoveryHint(true, true, version) == R.string.movies_recover_video_forced)
        for (software in listOf(false, true))
            check(videoRecoveryHint(false, software, version) == R.string.movies_recover_video_off)
    }
    println("PASS: recovery hint respects installed VLC version and forced software decoding")
    val patched = "tv.gostex.vlc"
    val debug = "tv.gostex.vlc.debug"
    val stock = "org.videolan.vlc"
    val other = "player.other"
    val hash = "ab".repeat(20)
    val stream = "http://127.0.0.1:8090/stream?link=$hash&index=7&play=1"
    val local = "content://tv.orbit.shield.growing-video/synthetic-grant"
    for (pkg in listOf(patched, debug, stock, other))
        for (uri in listOf("active", "complete", "content://documents/movie", stream, local, null))
            for (software in listOf(null, false, true, "invalid"))
                for (recover in listOf(null, false, true, "invalid"))
                    for (direct in listOf(false, true)) checkDecoder(pkg, uri, software, recover, direct)
    println("PASS: recovery and forced software decoding are exclusive and limited to active GOSTEX VLC downloads")
    check(localTorrentStreamIdentity(stream) == (hash to 7))
    check(localTorrentStreamIdentity(local) == null)

    fun advance(player: String, uri: String, explicitEnd: Boolean = true,
                completeSource: Boolean = true, success: Boolean = true, exact: Boolean = true): Boolean =
        playerCanReportEpisodeEnd(player, localTorrentStreamIdentity(uri) != null) && videoShouldAdvanceAfterLaunch(
            success = success, exactItem = exact, requiresExplicitEnd = isGostexVlc(player),
            explicitEnd = explicitEnd, hasPosition = true, hasDuration = true,
            position = 89_500L, duration = 90_000L, launchedAtMs = 1000L, returnedAtMs = 91_000L,
            sourceComplete = completeSource,
        )

    check(!advance(stock, stream))
    check(!advance(other, stream) && !advance(other, local))
    check(advance(patched, stream) && advance(debug, stream))
    check(!advance(patched, stream, explicitEnd = false))
    check(!advance(patched, stream, success = false))
    check(!advance(patched, stream, exact = false))
    check(!advance(patched, local, completeSource = false))
    check(!advance(stock, local, explicitEnd = false, completeSource = false))
    check(advance(stock, local, explicitEnd = false))
    println("PASS: single-item routing and verified completion for patched VLC, stock VLC, and local files")
}
'''
with tempfile.TemporaryDirectory(prefix='gostex-torr-player-route-') as td:
    folder = Path(td)
    kotlin = folder / 'Checks.kt'
    kotlin.write_text('package tv.orbit.shield\n\n' + policy + fixture + checks, encoding='utf-8')
    classes = folder / 'classes'
    subprocess.run([
        str(JAVA), '-cp', ':'.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-classpath', str(COMPILER[1]), '-d', str(classes),
        str(sources / 'TorrPlaybackLogic.kt'), str(sources / 'VideoResumeLogic.kt'), str(kotlin),
    ], check=True)
    subprocess.run([str(JAVA), '-cp', f'{classes}:{COMPILER[1]}', 'tv.orbit.shield.ChecksKt'], check=True)
