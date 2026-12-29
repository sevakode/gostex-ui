"""Exercise the production scan launch policy and refresh queue on a host JVM.

This checks coroutine cleanup deterministically; real Activity transitions need device QA.
"""
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

MAIN = ROOT / "native-launcher/app/src/main/java/tv/orbit/shield/MainActivity.kt"
source = MAIN.read_text()
policy = re.search(r"importJob = importScope\.launch\(start = CoroutineStart\.(\w+)\)", source)
assert policy, "Library scan must enter its cleanup region before lifecycle cancellation"
stop = source.split("override fun onStop()", 1)[1].split("override fun onDestroy()", 1)[0]
validation = source.split("private val gameFilePicker", 1)[1].split("fun chooseFolder", 1)[0]
refresh = source.split("fun refreshLibrary(manual:", 1)[1].split("private val picker", 1)[0]
queue = re.search(r"if \(!libraryVisible \|\| scanning \|\| validatingLibraryFile\).*?manualRefreshPending = false",
                  refresh, re.S)
stop_queue = re.search(r"if \(!validatingLibraryFile\)\s*\{\s*refreshPending = false\s*manualRefreshPending = false\s*\}\s*fileValidationJob\?\.cancel\(\)\s*importJob\?\.cancel\(\)", stop)
drain = source.split("private fun drainPendingLibraryRefresh()", 1)[1].split("private val picker", 1)[0]
drain = "private fun drainPendingLibraryRefresh()" + drain.strip()
assert queue and stop_queue and drain, "Missing production validation gate or pending refresh queue"
cleanup = re.search(r"finally\s*\{\s*scanning = false\s*drainPendingLibraryRefresh\(\)\s*\}", refresh)
cancel = re.search(r"catch \(e: kotlinx.coroutines.CancellationException\)\s*\{[^{}]*manualRefreshPending[^{}]*\}", refresh)
assert cleanup and cancel, "Missing full-scan cancellation or cleanup"
assert re.search(r"launch\(start = CoroutineStart\.UNDISPATCHED\)\s*\{\s*validatingLibraryFile = true", validation)
assert re.search(r"libraryVisible = true\s*resumeFileValidation\(\).*?if \(returnedFromStop\) refreshLibrary\(\)", source, re.S)
validation = validation[validation.index("private fun resumeFileValidation"):]
validation = validation.replace("this@MainActivity", "this@RefreshQueue").replace("Dispatchers.IO", "io")
# Exercise the actual retry and identity checks. Substitute the Android document
# provider and the post-commit UI only, with independent IO and main queues.
download_fields = source[source.index("private var torrGameValidationJob"):source.index("internal fun addDownloadedGame")]
download = source[source.index("private fun resumeTorrGameValidation"):source.index("internal fun startTorrDownloads")]
assert "torrGameValidationJob?.cancel()" in stop
assert re.search(r"libraryVisible = true\s+resumeFileValidation\(\)\s+resumeTorrGameValidation\(\)", source)
assert "currentCoroutineContext().ensureActive()" in download
download = download[:download.index("val tree = Uri.parse(job.tree)")] + """
                    reads += job.document
                    LibraryImport.Root(job.document)
""" + download[download.index("                }\n                check(libraryVisible"):]
download = download[:download.index("val added = LibraryImport.addRoot")] + """
                LibraryImport.addRoot(this@RefreshQueue, root)
""" + download[download.index("            } catch (cancelled:"):]
download = download.replace("Dispatchers.IO", "io")
CHECKS = r'''
import kotlinx.coroutines.*
import kotlin.coroutines.CoroutineContext
class QueueDispatcher : CoroutineDispatcher() {
 val pending = java.util.ArrayDeque<Runnable>()
 override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
 fun drain() { repeat(50) { (pending.pollFirst() ?: return).run() }; error("queue did not settle") }
}
fun scenario(start: CoroutineStart): Triple<Boolean, Boolean, Boolean> {
 val main = QueueDispatcher(); val io = QueueDispatcher()
 val scope = CoroutineScope(SupervisorJob() + main)
 var scanning = true; var entered = false; var finished = false
 val job = scope.launch(start = start) {
  entered = true
  try { withContext(io) { yield() } }
  finally { scanning = false; finished = true }
 }
 job.cancel()
 repeat(4) { io.drain(); main.drain() }
 check(job.isCompleted)
 scope.cancel()
 return Triple(scanning, entered, finished)
}
object PortableMaintenance { var running = false }
object Uri { fun parse(uri: String) = uri }
object Intent { const val FLAG_GRANT_READ_URI_PERMISSION = 1 }
object R { object string {
 const val import_file_unavailable = "unavailable"
 const val torr_game_checking = "checking"
 const val torr_game_failed = "failed"
} }
data class TorrDownloadJob(val id: String = "a", val tree: String = "tree", val document: String = "game",
 val parentId: String = "folder", val state: String = "done", val finalName: String = "game.nes", val total: Long = 24592)
object TorrDownloadStore { val jobs = kotlinx.coroutines.flow.MutableStateFlow(listOf(TorrDownloadJob())) }
object LibraryImport {
 data class Root(val uri: String)
 fun scan(activity: RefreshQueue, root: Root, catalog: Unit, showHints: Boolean): List<String> {
  activity.reads += root.uri
  if (activity.providerCancels) throw CancellationException("provider canceled independently")
  return if (activity.reject) emptyList() else listOf(root.uri)
 }
 fun addRoot(activity: RefreshQueue, root: Root) { activity.registered += root.uri to activity.libraryVisible }
}
class RefreshQueue {
 val main = QueueDispatcher()
 val io = QueueDispatcher()
 val reads = mutableListOf<String>()
 val grants = mutableListOf<Pair<String, Boolean>>()
 val registered = mutableListOf<Pair<String, Boolean>>()
 var providerCancels = false
 var reject = false
 var fileValidationJob: Job? = null
 var importJob: Job? = null
 var interruptedFile: LibraryImport.Root? = null
 var notice = ""
 val bundled = Unit
 val contentResolver = this
 data class Grant(val uri: String, val isReadPermission: Boolean)
 val persistedUriPermissions = emptyList<Grant>()
 fun takePersistableUriPermission(uri: String, flags: Int) { grants += uri to libraryVisible }
 fun releasePersistableUriPermission(uri: String, flags: Int) = Unit
 fun getString(value: String) = value
 fun beginGameImport(root: LibraryImport.Root) = Unit
 fun pick() = validateLibraryFile(LibraryImport.Root("selected"))
 fun settle() {
  repeat(8) {
   io.drain(); main.drain()
   if (io.pending.isEmpty() && main.pending.isEmpty()) return
  }
  error("unexpected retry loop")
 }
 __VALIDATION__
 __DOWNLOAD_FIELDS__
 __DOWNLOAD__
 var torrDownloadMessage = ""
 fun addDownload() = validateDownloadedGame(TorrDownloadJob(), "nes")
 fun busy() = torrGameImporting
 var libraryVisible = false
 var scanning = false
 var validatingLibraryFile = false
 var refreshPending = false
 var manualRefreshPending = false
 val importRoot = SupervisorJob()
 val importScope = CoroutineScope(importRoot + main)
 var isDestroyed = false
 val scans = mutableListOf<Boolean>()
 var pendingLibraryFolderScan: String? = null
 val folderScans = mutableListOf<String>()

 fun scanSavedLibraryFolder(root: String) {
  folderScans += root
  scanning = true
 }

 fun refreshLibrary(manual: Boolean = false) {
  __QUEUE__
  scanning = true
  scans += reportManualResult
  importJob = importScope.launch(start = CoroutineStart.__PRODUCTION_POLICY__) {
   try { withContext(io) { yield() } }
   __CANCEL__
   __CLEANUP__
  }
 }
 __DRAIN__
 fun resume() {
  val returnedFromStop = !libraryVisible
  libraryVisible = true
  resumeFileValidation()
  resumeTorrGameValidation()
  if (returnedFromStop) refreshLibrary()
 }
 fun stop() {
  libraryVisible = false
  __STOP_QUEUE__
  torrGameValidationJob?.cancel()
 }
}
fun checkDownloadedGame() {
 val job = TorrDownloadJob()
 for (early in listOf(false, true)) {
  val q = RefreshQueue()
  q.libraryVisible = true
  q.addDownload()
  q.io.drain()
  q.stop()
  if (early) q.resume()
  q.main.drain()
  check(q.registered.isEmpty() && q.busy())
  if (!early) q.resume()
  q.settle()
  check(!q.busy() && q.reads.size == 2 && q.registered == listOf("game" to true))
 }
 for (replacement in listOf(null, job.copy(state="error"), job.copy(tree="other"), job.copy(document="other"),
      job.copy(parentId="other"), job.copy(finalName="other.nes"), job.copy(total=1L), job.copy(id="b"))) {
  val q = RefreshQueue()
  q.libraryVisible = true
  q.addDownload()
  q.io.drain()
  TorrDownloadStore.jobs.value = listOfNotNull(replacement)
  q.settle()
  check(!q.busy() && q.registered.isEmpty() && q.torrDownloadMessage == "failed")
  TorrDownloadStore.jobs.value = listOf(job)
 }
 println("PASS: downloaded file is rechecked on return, stale results cannot register a source")
}
fun checkRefreshQueue() {
 for (earlyResume in listOf(false, true)) {
  val q = RefreshQueue()
  q.libraryVisible = true
  q.pick()
  q.refreshLibrary(manual = true)
  q.io.drain() // Result queued for main when Activity stops.
  q.stop()
  check(q.fileValidationJob?.isCancelled == true)
  if (earlyResume) q.resume()
  q.main.drain()
  check(q.grants.isEmpty() && q.registered.isEmpty() && q.scans.isEmpty())
  if (!earlyResume) {
   q.settle()
   check(q.interruptedFile?.uri == "selected" && q.reads.size == 1)
   q.resume()
  }
  q.resume()
  q.settle()
  check(q.reads == listOf("selected", "selected") && q.interruptedFile == null)
  check(q.grants == listOf("selected" to true) && q.registered == q.grants)
  check(q.scans == listOf(true) && !q.scanning && !q.validatingLibraryFile)

  val manual = RefreshQueue()
  manual.libraryVisible = true
  manual.refreshLibrary(manual = true)
  manual.stop()
  if (earlyResume) manual.resume()
  manual.settle()
  if (!earlyResume) {
   check(manual.scans == listOf(true) && manual.manualRefreshPending)
   manual.resume()
  }
  manual.resume()
  manual.settle()
  check(manual.scans == listOf(true, true) && !manual.manualRefreshPending && !manual.scanning)
 }
 println("PASS: return before/after cleanup retries validation once, persists only in foreground and preserves manual scan")

 for (providerCancels in listOf(false, true)) {
  val rejected = RefreshQueue()
  rejected.providerCancels = providerCancels
  rejected.reject = !providerCancels
  rejected.pick()
  rejected.resume()
  rejected.settle()
  check(rejected.reads.size == 1 && rejected.interruptedFile == null && !rejected.validatingLibraryFile)
  check(rejected.grants.isEmpty() && rejected.registered.isEmpty() && rejected.scans == listOf(false))
 }
 println("PASS: rejected file and provider cancellation without Job cancellation never retry or acquire a grant")

 val targeted = RefreshQueue()
 targeted.libraryVisible = true
 targeted.pendingLibraryFolderScan = "selected folder"
 targeted.reject = true
 targeted.pick()
 targeted.settle()
 check(targeted.folderScans == listOf("selected folder") && targeted.scans.isEmpty())
 println("PASS: explicit saved folder scan drains once without a full refresh")

 for (blockDrain in listOf<(RefreshQueue) -> Unit>(
  { it.importRoot.cancel() }, { it.isDestroyed = true }, { PortableMaintenance.running = true }
 )) {
  val canceled = RefreshQueue()
  canceled.pick()
  canceled.resume()
  canceled.pendingLibraryFolderScan = "selected folder"
  blockDrain(canceled)
  canceled.stop()
  canceled.resume()
  canceled.settle()
  check(canceled.interruptedFile == null && canceled.grants.isEmpty())
  check(canceled.scans.isEmpty() && canceled.folderScans.isEmpty())
  PortableMaintenance.running = false
 }
 println("PASS: canceled scope, destroyed activity and maintenance block queued refresh")
}
fun main() {
 val old = scenario(CoroutineStart.DEFAULT)
 check(old == Triple(true, false, false)); println("PASS: old queued launch reproduces permanent scanning flag: $old")
 val fixed = scenario(CoroutineStart.__PRODUCTION_POLICY__)
 check(fixed == Triple(false, true, true)); println("PASS: undispatched launch runs cleanup after immediate cancellation: $fixed")
 checkRefreshQueue()
 checkDownloadedGame()
}
'''
CHECKS = CHECKS.replace("__PRODUCTION_POLICY__", policy.group(1))
CHECKS = CHECKS.replace("__QUEUE__", queue.group(0)).replace("__STOP_QUEUE__", stop_queue.group(0))
CHECKS = CHECKS.replace("__DRAIN__", drain).replace("__VALIDATION__", validation)
CHECKS = CHECKS.replace("__DOWNLOAD_FIELDS__", download_fields).replace("__DOWNLOAD__", download)
CHECKS = CHECKS.replace("__CANCEL__", cancel.group(0)).replace("__CLEANUP__", cleanup.group(0))
runtime = os.pathsep.join(map(str, [COMPILER[1], COMPILER[4]]))
report = {"policy": policy.group(1), "sourceSha256": hashlib.sha256(MAIN.read_bytes()).hexdigest(), "scope": __doc__}
with tempfile.TemporaryDirectory(prefix="gostex-library-cancel-") as directory:
    folder = Path(directory)
    test = folder / "CancelBeforeStart.kt"; test.write_text(CHECKS)
    result = subprocess.run([str(JAVA), "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-classpath", runtime, "-d", str(folder / "classes"), str(test)], capture_output=True, text=True)
    report.update({"compileCode": result.returncode, "compileOutput": result.stderr})
    if result.returncode == 0:
        result = subprocess.run([str(JAVA), "-cp", str(folder / "classes") + os.pathsep + runtime, "CancelBeforeStartKt"], capture_output=True, text=True)
        report.update({"runCode": result.returncode, "stdout": result.stdout, "stderr": result.stderr})
out = ROOT / ".reports/library24"; out.mkdir(parents=True, exist_ok=True)
(out / "cancel-before-start.json").write_text(json.dumps(report, indent=2) + "\n")
print(json.dumps(report))
raise SystemExit(result.returncode)
