"""Check that torrent episodes reach VLC as single items and advance only on verified completion."""

from pathlib import Path
import re
import subprocess
import tempfile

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

checks = r'''
fun main() {
    val patched = "tv.gostex.vlc"
    val debug = "tv.gostex.vlc.debug"
    val stock = "org.videolan.vlc"
    val other = "player.other"
    val hash = "ab".repeat(20)
    val stream = "http://127.0.0.1:8090/stream?link=$hash&index=7&play=1"
    val local = "content://tv.orbit.shield.growing-video/synthetic-grant"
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
    kotlin.write_text('package tv.orbit.shield\n\n' + policy + checks, encoding='utf-8')
    classes = folder / 'classes'
    subprocess.run([
        str(JAVA), '-cp', ':'.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-classpath', str(COMPILER[1]), '-d', str(classes),
        str(sources / 'TorrPlaybackLogic.kt'), str(sources / 'VideoResumeLogic.kt'), str(kotlin),
    ], check=True)
    subprocess.run([str(JAVA), '-cp', f'{classes}:{COMPILER[1]}', 'tv.orbit.shield.ChecksKt'], check=True)
