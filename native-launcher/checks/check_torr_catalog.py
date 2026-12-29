"""Test the actual TorrServer catalog adapter using a controlled HTTP server."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
import json
import subprocess
import sys
import tempfile
import time
from urllib.parse import parse_qs, urlparse
from kotlin_toolchain import CACHE, COMPILER, JAVA, ROOT

json_candidates = list((CACHE / 'org.json/json').glob('*/*/*.jar'))
json_candidates += list((Path.home() / '.gradle/caches/modules-2/files-2.1/org.json/json').glob('*/*/*.jar'))
json_jar = next(p for p in json_candidates if not p.name.endswith(('-sources.jar', '-javadoc.jar')))
ENTRY = {'hash':'a'*40, 'title':'test', 'file_stats':[{'id':1,'path':'dir/game.bin','length':4096}], 'download_speed':259364.74951573115, 'connected_seeders':3, 'preloaded_bytes':4194304, 'preload_size':33554432, 'stat':2}
class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_GET(self):
        parsed = urlparse(self.path)
        query = parse_qs(parsed.query)
        if parsed.path == '/stream' and query.get('play') == ['1']:
            index = int(query['index'][0]); total = 10_000 if index == 11 else 200_000
            assert query['link'] == ['a'*40]
            start, end = map(int, self.headers['Range'].removeprefix('bytes=').split('-'))
            self.server.ranges.append((index, start, end))
            self.send_response(200 if index == 8 else 206)
            self.send_header('Content-Range', f'bytes {start}-{end}/{total if index != 9 else total+1}')
            self.send_header('Content-Length', str(end-start+1))
            self.end_headers()
            self.wfile.write(b'x' * (3 if index == 10 else end-start+1))
            self.close_connection = True
            return
        if parsed.path == '/stream' and '&preload&stat' in self.path:
            index = int(query['index'][0])
            assert query['link'] == ['a'*40] and self.headers['Connection'] == 'close'
            if index == 3:
                self.send_response(302)
                self.send_header('Location', '/unexpected-redirect')
                self.end_headers()
                return
            payload = json.dumps(dict(ENTRY, hash='f'*40) if index == 4 else ENTRY).encode()
            self.send_response(200); self.send_header('Content-Length', str(3*1024*1024 if index == 5 else len(payload)))
            self.end_headers()
            if index != 5: self.wfile.write(payload)
            return
        if parsed.path == '/unexpected-redirect':
            self.server.followed_redirect = True
            self.send_response(500); self.end_headers(); return
        if self.path == '/stream?link=' + 'b'*40 + '&stat=1':
            time.sleep(0.6)
            self.send_response(200); self.send_header('Content-Length', '2'); self.end_headers()
            try: self.wfile.write(b'{}')
            except (BrokenPipeError, ConnectionResetError): pass
            return
        assert self.path in ('/stream?link=' + 'a'*40 + '&stat=1', '/stream?link=' + 'A'*40 + '&stat=1', '/stream?link=' + 'f'*40 + '&stat=1')
        payload = json.dumps(ENTRY).encode()
        self.send_response(200); self.send_header('Content-Length', str(len(payload))); self.end_headers(); self.wfile.write(payload)
    def do_POST(self):
        body = self.rfile.read(int(self.headers['Content-Length']))
        if self.path == '/torrents':
            request = json.loads(body)
            self.server.events.append(request)
            assert request['action'] in ('list', 'get', 'add', 'rem')
            if request['action'] == 'get' and request.get('hash') == '4'*40:
                time.sleep(0.6)
                self.send_response(200); self.send_header('Content-Length', '2'); self.end_headers()
                try: self.wfile.write(b'{}')
                except (BrokenPipeError, ConnectionResetError): pass
                return
            if request['action'] == 'add': assert request['save_to_db'] and (request['link'].startswith('magnet:?') or request['link'] == 'https://example.com/file.torrent')
            if request['action'] == 'rem': assert request == {'action': 'rem', 'hash': 'a'*40}
            if request['action'] == 'get' and request.get('hash') in ('e'*40, '1'*40, '3'*40):
                self.server.fail_next_list = request['hash'] == '1'*40
                self.send_response(404); self.end_headers(); return
            if request['action'] == 'list' and getattr(self.server, 'fail_next_list', False):
                self.server.fail_next_list = False
                self.send_response(404); self.end_headers(); return
            if request['action'] == 'get' and request.get('hash') == '2'*40:
                self.send_response(500); self.end_headers(); return
            result = ENTRY
            if request['action'] == 'add' and request.get('link') == 'magnet:?xt=urn:btih:' + 'e'*40:
                result = {'hash':'e'*40, 'title':'restored'}
            if request['action'] == 'get' and request.get('hash') == 'b'*40:
                result = {'hash':'b'*40,'title':'unknown'}
            if request['action'] == 'get' and request.get('hash') == 'c'*40:
                result = {'hash':'c'*40,'title':'bad','download_speed':-1,'connected_seeders':3.5,'preloaded_bytes':-1,'preload_size':0,'stat':99}
            if request['action'] == 'get' and request.get('hash') == 'd'*40:
                result = {'hash':'d'*40,'file_stats':[{'id':1,'path':'first.mkv','length':5},{'id':1,'path':'second.mkv','length':6}]}
            payload = b'' if request['action'] == 'rem' else json.dumps([result] if request['action'] == 'list' else result).encode()
        elif self.path == '/torrent/upload':
            assert b'name="save"\r\n\r\ntrue' in body and b'name="file"' in body
            self.server.uploads.append(body)
            if b'fixture-bytes' in body: result = ENTRY
            else:
                assert b'd4:infod4:name5:helloee' in body
                result = {'hash':'ceff46bbeb156d9d8ebecb01d6f8bbb8213bb97b', 'title':'restored'}
            payload = json.dumps(result).encode()
        else: raise AssertionError(self.path)
        self.send_response(200); self.send_header('Content-Length', str(len(payload))); self.end_headers(); self.wfile.write(payload)
# Exercise the actual button handler and return effect. Delay execution and delivery
# independently so both races are deterministic without sleeping or a real device.
sources = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
controls = (sources / 'TorrDownloadControlsUi.kt').read_text()
queue = (sources / 'TorrDownloadUi.kt').read_text()
submit = controls.split('SettingRow(tr(R.string.torr_download_add_magnet)', 1)[1].split('onClick = {', 1)[1].split('\n    })', 1)[0]
restore = queue[queue.index('    val returnId = httpRebindReturnId'):queue.index('    val recoveryHold by')]
ready = queue[queue.index('    val journalReady ='):queue.index('    val activeJobs = availableJobs')]
clamp = queue[queue.index('    if (journalReady) LaunchedEffect(visibleJobs.size'):queue.index('    fun canResumeInBatch')]
page = (sources / 'TorrDownloadHistory.kt').read_text().split('internal fun torrDownloadHistoryPage', 1)[1]
entry = next(line for line in queue.splitlines() if line.startswith('private enum class DownloadEntry'))
assert 'rebindFocus.takeIf { job.id == returnId }' in queue and 'Modifier.focusRequester(rebindFocus)' in queue

checks = '''package tv.orbit.shield
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
private object R { object string {
    const val torr_download_torrent_added = "added"
    const val torr_download_failed = "failed"
} }
private class MagnetForm(val backend: Int) {
    var magnet = ""
    var busy = false
    var torrDownloadMessage = ""
    var changes = 0
    var beforeDelivery: () -> Unit = {}
    private var task: (() -> Unit)? = null
    private val activity get() = this
    private val scope get() = this
    private fun getString(id: String) = id
    private fun torrCatalogChanged() { changes++ }
    private fun findTorrentCover(entry: TorrCatalogEntry) {}
    private fun launch(action: () -> Unit) { check(task == null); task = action }
    fun complete() { val action = checkNotNull(task); task = null; action() }
    private fun withDownloadTorrServer(activity: MagnetForm, port: Int,
        request: (Int, ((java.net.HttpURLConnection) -> Unit)?) -> TorrCatalogEntry
    ) = request(port, null).also { beforeDelivery() }
    fun press() {
''' + submit + '''
    }
}
private class Lifecycle {
    enum class State { STARTED, RESUMED; fun isAtLeast(other: State) = this >= other }
    var currentState = State.RESUMED
}
private class Focus {
    var ready = 1
    var attempts = 0
    fun requestFocus() = ++attempts >= ready
}
''' + entry + '''
private fun torrDownloadHistoryPage''' + page + '''
private class Job(val id: String, val state: String = "paused")
private class Queue {
    var jobPage = 1
    var journalLoading = false
    var journalFailed = false
    var showFinished = false
    var showHttpDownload = false
    var httpEntry: DownloadEntry? = null
    var finishedFocusId: String? = null
    var hiddenFinished = emptySet<String>()
    val finishedTabFocus = Focus()
    val httpLinkFocus = Focus()
    var httpRebindReturnId: String? = "21"
    val rebindFocus = Focus()
    val browserFocus = Focus()
    val lifecycle = Lifecycle()
    val resumeVersion = 1
    var frame: () -> Unit = {}
    private val activity get() = this
    var beforeEffect: () -> Unit = {}
    private fun LaunchedEffect(vararg keys: Any?, block: () -> Unit) {
        beforeEffect()
        block()
    }
    private fun withFrameNanos(block: () -> Unit) { frame(); block() }
    fun render(all: List<Job>) {
        val jobsState = object { val value = all }
        val jobs = all
''' + ready + '''
        val visibleJobs = availableJobs.filter {
            if (showFinished) it.state == "done" && it.id !in hiddenFinished else it.state != "done"
        }
''' + clamp + '''
''' + restore + '''
    }
}
private fun checkBrowserReturn(port: Int) {
    val first = "magnet:?xt=urn:btih:" + "b".repeat(40)
    val second = "magnet:?xt=urn:btih:" + "c".repeat(40)
    MagnetForm(port).apply {
        magnet = " $first "
        press()
        magnet = second
        press() // busy
        complete()
        check(magnet == second && !busy && changes == 1)
        press()
        beforeDelivery = { magnet = first }
        complete()
        check(magnet == first && changes == 2)
        beforeDelivery = {}
        press()
        complete()
        check(magnet.isEmpty() && changes == 3)
        magnet = "invalid"
        press()
        complete()
        check(magnet == "invalid" && !busy && changes == 3 && torrDownloadMessage == "failed")
    }
    val jobs = (1..22).map { Job(it.toString()) }
    Queue().apply {
        journalLoading = true
        render(emptyList())
        check(jobPage == 1 && httpRebindReturnId == "21" && browserFocus.attempts == 0)
        journalLoading = false
        render(jobs.drop(1)) // Job 21 moved to the last row of page zero.
        check(jobPage == 0 && rebindFocus.attempts == 0 && httpRebindReturnId == "21")
        rebindFocus.ready = 2
        render(jobs.drop(1))
        check(rebindFocus.attempts == 2 && httpRebindReturnId == null)
    }
    Queue().apply {
        jobPage = 0
        render(jobs)
        check(jobPage == 1 && rebindFocus.attempts == 0)
        lifecycle.currentState = Lifecycle.State.STARTED
        render(jobs)
        check(httpRebindReturnId == "21" && rebindFocus.attempts == 0)
        lifecycle.currentState = Lifecycle.State.RESUMED
        render(jobs.filterNot { it.id == "21" })
        render(jobs)
        check(browserFocus.attempts == 1 && rebindFocus.attempts == 0 && httpRebindReturnId == null)
    }
    Queue().apply {
        frame = { httpRebindReturnId = "22" }
        render(jobs)
        check(httpRebindReturnId == "22" && rebindFocus.attempts == 0)
        rebindFocus.ready = 10
        render(jobs)
        check(httpRebindReturnId == null && rebindFocus.attempts == 3)
    }
    val completed = jobs.map { Job(it.id, "done") }
    Queue().apply {
        httpRebindReturnId = null
        showFinished = true
        journalLoading = true
        // The initial placeholder has already been composed when startup finishes.
        beforeEffect = { journalLoading = false }
        render(completed)
        check(jobPage == 1) { "Placeholder reset the saved page after journal startup" }
        journalLoading = false
        render(completed)
        check(jobPage == 1)
    }
    Queue().apply {
        jobPage = 0
        showHttpDownload = true
        render(completed)
        check(!showFinished && httpRebindReturnId == "21" && browserFocus.attempts == 0)
        showHttpDownload = false
        render(completed)
        check(showFinished && rebindFocus.attempts == 0)
        render(completed)
        check(jobPage == 1 && rebindFocus.attempts == 0)
        render(completed)
        check(rebindFocus.attempts == 1 && httpRebindReturnId == null)
        journalLoading = true
        render(emptyList())
        check(jobPage == 1)
        journalLoading = false
        journalFailed = true
        render(emptyList())
        check(jobPage == 1)
        journalFailed = false
        render(completed.take(20))
        check(jobPage == 0)
    }
    Queue().apply {
        hiddenFinished = setOf("21")
        render(completed)
        check(!showFinished && browserFocus.attempts == 1 && httpRebindReturnId == null)
    }
    for (button in DownloadEntry.values()) Queue().apply {
        httpRebindReturnId = null
        httpEntry = button
        journalLoading = true
        showHttpDownload = true
        render(emptyList())
        check(browserFocus.attempts + httpLinkFocus.attempts == 0)
        showHttpDownload = false
        render(emptyList())
        render(emptyList())
        check(httpEntry == null && browserFocus.attempts + httpLinkFocus.attempts == 1)
        check((httpLinkFocus.attempts == 1) == (button == DownloadEntry.LINK))
    }
    println("PASS: magnet submission during edits, queue page changes, missing and stale browser targets, completed jobs and link form focus, late journal startup")
}
fun main(args: Array<String>) {
    val port = args[0].toInt()
    if (args.size > 1) {
        val entries = TorrServerCatalog.list(port)
        println("PASS: live catalog: ${entries.size} torrents, ${entries.sumOf { it.files.size }} files")
        if (entries.isNotEmpty()) check(TorrServerCatalog.get(entries.first().hash, port).hash == entries.first().hash)
        return
    }
    checkBrowserReturn(port)
    val hash = "a".repeat(40)
    val entry = TorrServerCatalog.list(port).single()
    check(entry.hash == hash && entry.title == "test" && entry.files.single() == TorrCatalogFile(1,"dir/game.bin",4096))
    check(entry.downloadBytesPerSecond == 259364L && entry.connectedSeeders == 3)
    val buffer = runBlocking { TorrServerCatalog.preload(hash,2,port) }
    check(buffer.cachedBytes == 4194304L && buffer.preloadBytes == 33554432L && buffer.serverState == 2)
    for ((id, error) in listOf(3 to "Cannot prepare torrent", 4 to "Unexpected torrent identity", 5 to "Server response too large")) {
        val failure = runCatching { runBlocking { TorrServerCatalog.preload(hash,id,port) } }.exceptionOrNull()
        check(failure is java.io.IOException && failure.message == error)
    }
    check(runCatching { runBlocking { TorrServerCatalog.preload(hash,0,port) } }.isFailure)
    check(TorrServerCatalog.canReadVideoEdges(hash, 7, 200_000, port))
    check(!TorrServerCatalog.canReadVideoEdges(hash, 8, 200_000, port))
    check(!TorrServerCatalog.canReadVideoEdges(hash, 9, 200_000, port))
    check(!TorrServerCatalog.canReadVideoEdges(hash, 10, 200_000, port))
    check(TorrServerCatalog.canReadVideoEdges(hash, 11, 10_000, port))
    check(runCatching { TorrServerCatalog.canReadVideoEdges(hash, 0, 1, port) }.isFailure)
    val unknown = TorrServerCatalog.get("b".repeat(40),port)
    check(unknown.downloadBytesPerSecond == null && unknown.connectedSeeders == null)
    check(unknown.cachedBytes == null && unknown.preloadBytes == null && unknown.serverState == null)
    val malformed = TorrServerCatalog.get("c".repeat(40),port)
    check(malformed.downloadBytesPerSecond == null && malformed.connectedSeeders == null)
    check(malformed.cachedBytes == null && malformed.preloadBytes == null && malformed.serverState == null)
    check(runCatching { TorrServerCatalog.get("d".repeat(40),port) }.isFailure)
    check(runCatching { TorrServerCatalog.get("e".repeat(40),port) }.exceptionOrNull() is TorrEntryMissing)
    check(runCatching { TorrServerCatalog.get("f".repeat(40),port) }.exceptionOrNull() is java.io.IOException)
    val endpointFailure = runCatching { TorrServerCatalog.get("1".repeat(40),port) }.exceptionOrNull()
    check(endpointFailure is java.io.IOException && endpointFailure !is TorrEntryMissing)
    val serverFailure = runCatching { TorrServerCatalog.get("2".repeat(40),port) }.exceptionOrNull()
    check(serverFailure is java.io.IOException && serverFailure !is TorrEntryMissing)
    check(TorrServerCatalog.status(hash,port) == entry)
    check(runCatching { TorrServerCatalog.status("4".repeat(40),port,100) }.exceptionOrNull() is java.net.SocketTimeoutException)
    check(runCatching { TorrServerCatalog.status("f".repeat(40),port) }.isFailure)
    check(runCatching { TorrServerCatalog.status("e".repeat(40),port) }.isFailure)
    check(TorrServerCatalog.get(hash,port) == entry)
    check(TorrServerCatalog.restoreByHash(hash,port) == entry)
    check(TorrServerCatalog.restoreByHash("E".repeat(40),port).hash == "e".repeat(40))
    check(runCatching { TorrServerCatalog.restoreByHash("3".repeat(40),port) }.exceptionOrNull() is java.io.IOException)
    check(runCatching { TorrServerCatalog.restoreByHash("1".repeat(40),port) }.exceptionOrNull() is java.io.IOException)
    check(runCatching { TorrServerCatalog.restoreByHash("2".repeat(40),port) }.exceptionOrNull() is java.io.IOException)
    check(runCatching { TorrServerCatalog.restoreByHash("invalid",port) }.isFailure)
    check(TorrServerCatalog.loadFiles(hash,port) == entry)
    check(TorrServerCatalog.loadFiles(hash.uppercase(),port) == entry)
    check(runCatching { TorrServerCatalog.loadFiles("f".repeat(40),port) }.exceptionOrNull() is java.io.IOException)
    check(runCatching { TorrServerCatalog.loadFiles("b".repeat(40),port,100) }.exceptionOrNull() is TorrMetadataTimeout)
    check(TorrServerCatalog.addMagnet("magnet:?xt=urn:btih:$hash",port) == entry)
    check(TorrServerCatalog.addTorrentUrl("https://example.com/file.torrent",port) == entry)
    check(runCatching { TorrServerCatalog.addTorrentUrl("https://user:secret@example.com/file.torrent",port) }.isFailure)
    check(runCatching { TorrServerCatalog.addTorrentUrl("file:///tmp/file.torrent",port) }.isFailure)
    check(runCatching { TorrServerCatalog.addTorrentUrl("https://example.com/movie.mp4",port) }.isFailure)
    check(TorrServerCatalog.upload(ByteArrayInputStream("fixture-bytes".toByteArray()),port) == entry)
    val torrent = "d4:infod4:name5:helloee".toByteArray()
    val fileHash = "ceff46bbeb156d9d8ebecb01d6f8bbb8213bb97b"
    check(TorrentFileIdentity.infoHash(torrent) == fileHash)
    check(runCatching { TorrServerCatalog.restoreFromFile(ByteArrayInputStream(torrent),hash,port) }.exceptionOrNull() is TorrentIdentityMismatch)
    check(TorrServerCatalog.restoreFromFile(ByteArrayInputStream(torrent),fileHash.uppercase(),port).hash == fileHash)
    for (invalid in listOf("", "d4:info3:abce", "d4:infode4:infodee", "d4:infodeeEXTRA", "d4:infod1:xi-0eee", "d4:infod1:x01:aee", "d4:infod1:x999999999999:aee"))
        check(runCatching { TorrentFileIdentity.infoHash(invalid.toByteArray()) }.isFailure)
    check(runCatching { TorrentFileIdentity.infoHash(ByteArray(4*1024*1024+1)) }.isFailure)
    check(runCatching { TorrentFileIdentity.infoHash(("d4:infod1:x" + "l".repeat(70) + "e".repeat(72)).toByteArray()) }.isFailure)
    TorrServerCatalog.remove(hash,port)
    check(runCatching { TorrServerCatalog.remove("invalid", port) }.isFailure)
    check(runCatching { TorrServerCatalog.get("invalid", port) }.isFailure)
    check(runCatching { TorrServerCatalog.addMagnet("http://example.com", port) }.isFailure)
    check(runCatching { TorrServerCatalog.upload(ByteArrayInputStream(ByteArray(4*1024*1024+1)),port) }.isFailure)
    println("PASS: catalog list, file metadata, magnet, torrent upload and input bounds")
}
'''
server = ThreadingHTTPServer(('127.0.0.1', 0), Handler); server.events = []; server.uploads = []; server.ranges = []; server.followed_redirect = False; thread = Thread(target=server.serve_forever,daemon=True); thread.start()
try:
    with tempfile.TemporaryDirectory(prefix='gostex-catalog-test-') as td:
        folder=Path(td); (folder/'Checks.kt').write_text(checks); cp=f'{COMPILER[1]}:{COMPILER[4]}:{json_jar}'
        source=sources/'TorrServerCatalog.kt'
        result=subprocess.run([str(JAVA),'-cp',':'.join(map(str,COMPILER)),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
            '-no-stdlib','-no-reflect','-classpath',cp,'-d',str(folder/'classes'),str(source),str(source.parent/'TorrentFileIdentity.kt'),str(folder/'Checks.kt')],capture_output=True,text=True,timeout=60)
        if result.returncode: raise SystemExit(result.stderr)
        result=subprocess.run([str(JAVA),'-cp',f'{folder / "classes"}:{cp}','tv.orbit.shield.ChecksKt',str(server.server_port)],capture_output=True,text=True,timeout=30)
        print(result.stdout,end='')
        if result.returncode: raise SystemExit(result.stderr)
        assert not server.followed_redirect
        assert (7, 0, 65535) in server.ranges and (7, 134464, 199999) in server.ranges
        assert [r for r in server.ranges if r[0] == 11] == [(11, 0, 9999)]
        events = server.events
        assert len(server.uploads) == 2  # ordinary upload plus matching restore; mismatch did not reach server
        assert any(e == {'action':'get', 'hash':'e'*40} and events[i+1] == {'action':'get', 'hash':'a'*40} for i,e in enumerate(events[:-1]))  # status 404 has no list fallback
        adds = [event['link'] for event in server.events if event.get('action') == 'add']
        assert adds[:3] == ['magnet:?xt=urn:btih:' + char*40 for char in 'bcb']
        assert adds.count('magnet:?xt=urn:btih:' + 'e'*40) == 1
        assert 'magnet:?xt=urn:btih:' + '1'*40 not in adds and 'magnet:?xt=urn:btih:' + '2'*40 not in adds
        assert adds.count('magnet:?xt=urn:btih:' + 'a'*40) == 1  # explicit existing add, not restore
        if len(sys.argv) == 3 and sys.argv[1] == '--live-port':
            result=subprocess.run([str(JAVA),'-cp',f'{folder / "classes"}:{cp}','tv.orbit.shield.ChecksKt',sys.argv[2],'live'],capture_output=True,text=True)
            print(result.stdout,end='')
            if result.returncode: raise SystemExit(result.stderr)
finally:
    server.shutdown(); server.server_close(); thread.join()
