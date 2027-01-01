"""Exercise production download discovery and creation against a counting SAF provider."""
from pathlib import Path
import subprocess
import tempfile
from kotlin_toolchain import JAVA, COMPILER, ROOT, CACHE

base = ROOT / "native-launcher/app/src/main/java/tv/orbit/shield"
library = (base / "MovieLibraryActivity.kt").read_text(encoding="utf-8")
save = library[library.index("private fun saveTorrentOffline("):library.index("private suspend fun savedEpisodeOrder(")]
assert "request = TorrPrefetch.Request.SAVE_OFFLINE" in save
assert save.index("TorrPrefetch.savedStatus(context, first)") < save.index("TorrDownloadStore.pinEpisode(context, first, movieId)")
assert library.count("TorrPrefetch.Request.SAVE_OFFLINE") == 1
partial_rows = library[library.index("items(partialEpisodes,"):library.index("items(offlineEpisodes,")]
saved_rows = library[library.index("items(offlineEpisodes,"):library.index("missingTorrent?.let", library.index("items(offlineEpisodes,"))]
for rows in (partial_rows, saved_rows):
    assert "exactFileId = job.index, exactJobId = job.id" in rows
order = library[library.index("private suspend fun savedEpisodeOrder("):library.index("private fun prepareTorrent(")]
assert "TorrServerCatalog.status(" in order and "timeoutMs = 1000" in order
assert "loadTorrentEntry(" not in order and "loadFiles(" not in order
assert order.index("TorrDownloadStartup.prepare(") < order.index("TorrPrefetch.savedVideos(") < order.index("TorrServerCatalog.status(")
assert "required.all { sizes[it.index] == it.total }" in order
assert "sources.singleOrNull()?.let { play(it, quickLaunch = true) }" in library
assert "quickLaunch && source.fileIndex == null && source.filenameHint.isNullOrBlank()" in library
assert "offerPartials = episode == null && source.fileIndex == null && source.filenameHint.isNullOrBlank()" in library
offline_order = order[:order.index("private fun cancelPendingTorrentPlayback(")]
prepare = library[library.index("private fun prepareTorrent("):library.index("private fun showTorrentGrowing(")]
cancel = library[library.index("private fun cancelPendingTorrentPlayback("):library.index("private fun prepareTorrent(")]
options = library[library.index("CompactIconButton(CompactIcon.Settings, tr(R.string.movies_source_options)"):]
assert options.index("cancelPendingTorrentPlayback()") < options.index("AlertDialog.Builder")
begin = prepare[prepare.index("val generation = ++requestGeneration"):prepare.index("busy = true;")]
assert "torrentPlaybackGeneration = generation" in begin
assert prepare.index("if (generation != requestGeneration") < prepare.index("fun open(index: Int)")
assert "fun stillSelected() = generation == requestGeneration" in prepare
assert "if (!stillSelected()) return@launch" in prepare[prepare.index("val integrity = savedEpisode"):prepare.index("showTorrentGrowing(job,")]
assert "previousOrder = order" in prepare and "exactJobId = targetJob" in prepare
assert "seriesId != null && order.savedRows.isEmpty()" in prepare
assert "videos.size == 1 && order.savedRows.isEmpty()" in prepare
assert "val row = order.savedRows.getOrNull(index)" in prepare and "val requestedJobId = row?.id ?: exactJobId" in prepare
assert "if (partialMenu) setNeutralButton(R.string.movies_torrent_source)" in prepare
assert "prepareTorrent(uri, episode, choosePlayer, filenameHint)" in prepare
assert "exactJobId == null && order.savedRows.isEmpty()" in prepare
handoff = prepare[prepare.index("fun launchPlayer(localUri:"):prepare.index("startMovieIntent(intent, identified")]
assert handoff.index("if (localUri == null)") < handoff.index("TorrPrefetch.activeBeforeStream(")
assert handoff.index("TorrPrefetch.activeBeforeStream(") < handoff.index("showTorrentGrowing(active, { launchPlayer(it, active.id) })")
restore = prepare[prepare.index("private data class TorrentVideo("):prepare.index("private fun offerTorrentVideo(")]
assert "activity.selected?.id != movieId" in restore and "currentVideoDocument(jobId, localUri)" in restore
assert "activity.offerTorrentVideo(this," in restore and "choosePlayer = true" in restore
assert "prepareTorrent(" not in restore and "TorrPrefetch.start(" not in restore
assert "reopen = choice.copy(localUri = localUri, jobId = jobId)" in prepare
exact = prepare[prepare.index("if (requestedJobId != null) {"):prepare.index("val existingExternal")]
assert "TorrPrefetch.exactPlaybackJob" in exact and "TorrPrefetch.start(" not in exact
assert "current.document == row.document" in exact and 'current.state == "done"' in exact
assert "expected = row" in exact and "TorrLocalPlayback.eligible(current)" in exact
assert prepare.index("requestedJobId != null -> error") < prepare.index("backend == TorrBackend.BUNDLED -> {")
selection = prepare[prepare.index("val existingExternal"):prepare.index("else -> showTorrentBuffer(")]
assert selection.index("TorrPrefetch.existingExternalPlaybackJob(") < selection.index("val savedEpisode = job?.takeIf")
assert selection.index("TorrPrefetch.savedStatus(") < selection.index("integrity == SavedVideoIntegrity.Result.VALID") < selection.index("offer(Uri.parse(savedEpisode.document), savedEpisode.id)")
assert "showTorrentGrowing(job, { offer(it, job.id) })" in selection
offline = prepare[prepare.index("// Preserve offline playback"):prepare.index("private class MovieVideo(")]
assert "TorrPrefetch.exactPlaybackJob" in offline and "exactJobId == null && exactFileId != null" in offline
assert "showTorrentGrowing(saved, ::openSaved)" in offline and "showTorrentBuffer(" not in offline
json_candidates = list((CACHE / "org.json/json").glob("*/*/*.jar"))
json_candidates += list((Path.home() / ".gradle/caches/modules-2/files-2.1/org.json/json").glob("*/*/*.jar"))
jsonjar = next(p for p in json_candidates if not p.name.endswith(("-sources.jar", "-javadoc.jar")))

uri = r'''package android.net
data class Uri(val raw: String) {
 val scheme: String? get()=raw.substringBefore(":", "").ifBlank { null }
 val authority: String? get()=raw.substringAfter("://", "").substringBefore('/').ifBlank { null }
 override fun toString()=raw
 companion object { fun parse(value:String?)=Uri(value ?: "") }
}
'''
context = r'''package android.content
import android.net.Uri
import java.io.Closeable
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
data class FakeDocument(val id:String, val parent:String, val name:String, val size:Long?, val mime:String)
class FakeExtras(private val values:Map<String,Any>) {
 fun getBoolean(key:String,default:Boolean=false)=values[key] as? Boolean ?: default
 fun getString(key:String)=values[key] as? String
 fun containsKey(key:String)=values.containsKey(key)
}
class FakeCursor(private val rows:List<List<Any?>>,private val cursorExtras:((Boolean)->Map<String,Any>)? = null):Closeable {
 private var index=-1
 val extras get()=FakeExtras(cursorExtras?.invoke(index>=rows.size) ?: emptyMap())
 fun moveToNext():Boolean { index++;return index<rows.size }
 fun moveToFirst():Boolean { index=0;return rows.isNotEmpty() }
 fun getString(i:Int)=rows[index][i]?.toString()
 fun isNull(i:Int)=rows[index][i]==null
 fun getLong(i:Int)=(rows[index][i] as Number).toLong()
 override fun close() {}
}
class FakeDescriptor:Closeable { override fun close() {} }
data class Permission(val uri:Uri,val isReadPermission:Boolean=true,val isWritePermission:Boolean=true)
class ContentResolver {
 val documents=linkedMapOf<String,FakeDocument>()
 val lists=mutableMapOf<String,Int>()
 val documentQueries=mutableListOf<Uri>()
 var opens=0;var creates=0;var deletes=0
 var writeOpens=0
 var availableBytes=Long.MAX_VALUE
 var onCreate:((FakeDocument)->Uri)?=null
 var allowDelete=false
 var afterQuery:((String)->Unit)?=null
 var afterRead:(()->Unit)?=null
 var headerBytesRead=0;var chunkSize=4096
 val deniedDocuments=mutableSetOf<String>()
 val deniedChildren=mutableSetOf<String>()
 val childExtras=mutableMapOf<String,(Boolean)->Map<String,Any>>()
 val bodies=mutableMapOf<String,ByteArray>()
 val failedReads=mutableSetOf<String>()
 val unavailableBodies=mutableSetOf<String>()
 val persistedUriPermissions=mutableListOf<Permission>()
 val requestedGrants=mutableListOf<Uri>()
 fun takePersistableUriPermission(uri:Uri, flags:Int) { requestedGrants+=uri }
 fun openAssetFileDescriptor(uri:Uri,mode:String):FakeDescriptor? {
  check(mode=="r");opens++;return if(uri.raw.substringAfterLast('/') in documents) FakeDescriptor() else null
 }
 fun openInputStream(uri:Uri):InputStream? {
  opens++
  val id=uri.raw.substringAfterLast('/')
  val document=documents[id] ?: return null
  if(id in unavailableBodies) return null
  val body=bodies[id] ?: ByteArray(minOf(document.size ?: 0,4096L).toInt()).also { bytes ->
   val ebml=byteArrayOf(0x1A,0x45,0xDF.toByte(),0xA3.toByte())
   ebml.copyInto(bytes,endIndex=minOf(ebml.size,bytes.size))
  }
  return object:ByteArrayInputStream(body) {
   override fun read(buffer:ByteArray,offset:Int,length:Int):Int {
    if(id in failedReads) throw IOException("Fixture read error")
    val count=super.read(buffer,offset,minOf(length,chunkSize))
    if(count>0) headerBytesRead+=count
    afterRead?.invoke()
    return count
   }
  }
 }
 fun query(uri:Uri,columns:Array<String>,selection:String?,args:Array<String>?,sort:String?):FakeCursor? {
  val id=uri.raw.substringAfterLast('/')
  val isChildQuery="/children/" in uri.raw
  val docs=if (isChildQuery) {
   lists[id]=(lists[id] ?: 0)+1;documents.values.filter { it.parent==id }
  } else {
   documentQueries+=uri
   if(id in deniedDocuments)return null
   listOfNotNull(documents[id])
  }
  val rows=docs.map { d -> columns.map { when(it) { "id"->d.id;"name"->d.name;"size"->d.size;"mime"->d.mime;else->error(it) } } }
  afterQuery?.invoke(id)
  return FakeCursor(rows,if (isChildQuery) childExtras[id] else null)
 }
}
open class Context {
 companion object { const val MODE_PRIVATE=0 }
 val contentResolver=ContentResolver()
 val prefs=SharedPreferences()
 fun getSharedPreferences(name:String,mode:Int)=prefs
}
class SharedPreferences {
 val values=mutableMapOf<String,Any>()
 fun getString(key:String,default:String?):String?=values[key] as String? ?: default
 fun getInt(key:String,default:Int)=values[key] as Int? ?: default
 fun edit()=Editor(values)
 class Editor(private val values:MutableMap<String,Any>) {
  private val pending=mutableMapOf<String,Any>()
  fun putInt(key:String,value:Int):Editor { pending[key]=value;return this }
  fun putString(key:String,value:String):Editor { pending[key]=value;return this }
  fun commit():Boolean { values.putAll(pending);return true }
 }
}
class Intent { companion object { const val FLAG_GRANT_READ_URI_PERMISSION=1;const val FLAG_GRANT_WRITE_URI_PERMISSION=2 } }
'''
documents = r'''package android.provider
import android.content.ContentResolver
import android.content.FakeDocument
import android.net.Uri
object DocumentsContract {
 const val EXTRA_LOADING="loading";const val EXTRA_ERROR="error"
 object Document {
  const val COLUMN_DOCUMENT_ID="id";const val COLUMN_DISPLAY_NAME="name"
  const val COLUMN_SIZE="size";const val COLUMN_MIME_TYPE="mime";const val MIME_TYPE_DIR="dir"
 }
 fun getTreeDocumentId(tree:Uri)=tree.raw.substringAfter("/tree/").substringBefore('/')
 fun getDocumentId(uri:Uri)=uri.raw.substringAfterLast('/')
 fun buildChildDocumentsUriUsingTree(tree:Uri,id:String)=Uri("content://${tree.authority}/tree/${getTreeDocumentId(tree)}/children/$id")
 fun buildDocumentUriUsingTree(tree:Uri,id:String)=Uri("content://${tree.authority}/tree/${getTreeDocumentId(tree)}/document/$id")
 fun createDocument(resolver:ContentResolver,parent:Uri,mime:String,name:String):Uri? {
  resolver.creates++
  return checkNotNull(resolver.onCreate) { "Recovery must not create documents" }(FakeDocument("partial",getDocumentId(parent),name,0,mime))
 }
 fun deleteDocument(resolver:ContentResolver,document:Uri):Boolean {
  resolver.deletes++
  check(resolver.allowDelete) { "Unexpected deletion" }
  return resolver.documents.remove(getDocumentId(document))!=null
 }
 fun isChildDocument(resolver:ContentResolver,parent:Uri,child:Uri):Boolean {
  val parentId=getDocumentId(parent);var id=getDocumentId(child)
  if(id in resolver.deniedChildren)return false
  repeat(40) { id=resolver.documents[id]?.parent ?: return false;if(id==parentId)return true }
  return false
 }
}
'''
playback = (base / "TorrLocalPlayback.kt").read_text(encoding="utf-8")
eligible = playback[playback.index("fun eligible("):playback.index("fun stillMatches(")]
engine = (base / "TorrDownloadEngine.kt").read_text(encoding="utf-8")
strong_etag = engine[engine.index("internal fun isStrongEtag("):engine.index("\n}", engine.index("internal fun isStrongEtag("))]
stubs = r'''package tv.orbit.shield
import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import kotlinx.coroutines.flow.MutableStateFlow
data class TorrCatalogFile(val id:Int,val path:String,val size:Long)
data class TorrCatalogEntry(val hash:String,val title:String,val files:List<TorrCatalogFile>)
object TorrServerCatalog {
 var entry=TorrCatalogEntry("a".repeat(40),"Show",emptyList())
 var cachedRequests=0;var peerRequests=0
 var allowPeerRequests=false
 fun status(hash:String,timeoutMs:Int):TorrCatalogEntry { check(timeoutMs in 1..1000);cachedRequests++;check(hash==entry.hash);return entry }
 fun status(hash:String,port:Int,timeoutMs:Int,authorize:((HttpURLConnection)->Unit)?)=status(hash,timeoutMs)
 fun loadFiles(hash:String,port:Int,authorize:((HttpURLConnection)->Unit)?):TorrCatalogEntry {
  peerRequests++
  check(allowPeerRequests && hash.equals(entry.hash,true))
  check(port==26801 && authorize!=null) { "Bundled follow-up left the opted-in engine" }
  return entry
 }
}
internal data class TorrDownloadJob(val id:String,val hash:String,val index:Int,val total:Long,val name:String,
 val tree:String,val document:String,val finalName:String,val offset:Long=0,val state:String="paused",
 val parentId:String="",val grouped:Boolean=false,val prefetchMovieId:String="",val http:HttpDownloadOrigin?=null,
 val backend:TorrBackend=TorrBackend.EXTERNAL,val error:String="",val pinned:Boolean=false,val etag:String?=null)
internal enum class TorrBackend { EXTERNAL, BUNDLED }
internal object TorrGrowingVideo { const val START_BYTES=64L * 1024 }
internal object TorrDownloadEngine {
''' + strong_etag + r'''
}
internal object TorrLocalPlayback {
''' + eligible + r'''
}
internal suspend fun <T> withDownloadTorrServer(context:Context,backend:TorrBackend,call:(Int,((HttpURLConnection)->Unit)?)->T):T {
 check(backend==TorrBackend.BUNDLED)
 return call(26801,{})
}
internal object TorrDownloadStore {
 val jobs=MutableStateFlow<List<TorrDownloadJob>>(emptyList())
 var broken=false
 var allowHttpAdmission=false
 fun recover(context:Context) { if(broken) throw IOException("Damaged journal") }
 fun requireActiveCapacity(context:Context, additional:Int) { recover(context); require(jobs.value.count { it.state != "done" } + additional <= 100) }
 fun requireHttpAdmission(context:Context,tree:String,resourceKey:String) { check(allowHttpAdmission) { "Unexpected HTTP admission" } }
 @Synchronized fun add(context:Context,job:TorrDownloadJob,admission:HttpDownloadAdmissionResult?=null) { check(jobs.value.none { it.document==job.document });jobs.value=jobs.value+job }
 fun beginDeleteCompleted(context:Context,expected:TorrDownloadJob)=jobs.value.singleOrNull { it==expected && it.state=="done" }
 fun finishDeleteCompleted(context:Context,expected:TorrDownloadJob) { check(expected in jobs.value);jobs.value=jobs.value-expected }
 fun endDiscard(id:String) {}
 fun beginDiscard(context:Context,id:String):TorrDownloadJob?=jobs.value.singleOrNull { it.id==id && it.state=="paused" }
 fun finishDiscard(context:Context,id:String) { jobs.value=jobs.value.filterNot { it.id==id } }
 fun queue(context:Context,ids:List<String>) {}
 fun pinEpisode(context:Context,expected:TorrDownloadJob,movieId:String):TorrDownloadJob? {
  check(expected in jobs.value && expected.prefetchMovieId==movieId && movieId.isNotBlank())
  val selected=expected.copy(pinned=true)
  jobs.value=jobs.value.map { if(it.id==expected.id) selected else it }
  return selected
 }
}
object PortableMaintenance { var running=false }
object TorrDownloadSpace { fun read(context:Context)=0 }
object TorrDownloadActions {
 var starts=0
 var lastStarted=emptyList<String>()
 var reject=false
 fun startMany(context:Context,ids:List<String>) {
  if(reject) throw IOException("Cannot start foreground worker")
  starts++;lastStarted=ids
  TorrDownloadStore.jobs.value=TorrDownloadStore.jobs.value.map { if(it.id in ids) it.copy(state="queued") else it }
 }
}
class TorrSafTarget(private val bytes:Long,private val free:Long):Closeable {
 fun size()=bytes
 fun availableBytes()=free
 override fun close() {}
 companion object {
  fun open(resolver:ContentResolver,uri:Uri):TorrSafTarget {
   resolver.writeOpens++
   return TorrSafTarget(resolver.documents[uri.raw.substringAfterLast('/')]?.size ?: throw IOException("Unseekable document"),resolver.availableBytes)
  }
 }
}
'''
checks = r'''package tv.orbit.shield
import android.content.ContentResolver
import android.content.Context
import android.content.FakeDocument
import android.content.Permission
import android.net.Uri
import android.provider.DocumentsContract as Docs
import kotlinx.coroutines.*

private data class MovieTorrentRef(val hash:String)
private object TorrDownloadStartup { fun prepare(context:Context)=true }
private class OfflineLibrary(val applicationContext:Context) {
 private data class EpisodeOrder(val entry:TorrCatalogEntry,val savedRows:List<TorrDownloadJob> = emptyList())
 private suspend fun <T> withDownloadTorrServer(context:OfflineLibrary,backend:TorrBackend,
     block:(Int,((java.net.HttpURLConnection)->Unit)?)->T):T = throw AssertionError("Contacted unavailable torrent server")
''' + offline_order + r'''
 suspend fun rows(hash:String,clicked:TorrDownloadJob?=null,partialsOnly:Boolean=false) =
  savedEpisodeOrder("movie",MovieTorrentRef(hash),TorrBackend.EXTERNAL,clicked?.index,clicked?.id,partialsOnly)?.savedRows
}

// Run the same request invalidation as the activity at both asynchronous boundaries.
private class Playback {
 var requestGeneration = 0L
 var torrentPlaybackGeneration: Long? = null
 var busy = false
 var progressMessage = ""
 fun beginPlayback(): Long {
''' + begin + r'''
  busy = true
  progressMessage = "Preparing"
  return generation
 }
''' + cancel + r'''
 fun options() = cancelPendingTorrentPlayback()
}

fun main()=runBlocking {
 for (checkingFile in listOf(false, true)) {
  val screen = Playback()
  val old = screen.beginPlayback()
  if (checkingFile) screen.busy = false
  screen.options()
  check(screen.requestGeneration != old && !screen.busy && screen.progressMessage.isEmpty())
  val save = ++screen.requestGeneration
  screen.busy = true
  screen.progressMessage = "Saving"
  screen.options()
  check(screen.requestGeneration == save && screen.busy && screen.progressMessage == "Saving")
 }
 val superseded = Playback()
 superseded.beginPlayback()
 val newer = ++superseded.requestGeneration
 superseded.options()
 check(superseded.requestGeneration == newer && superseded.busy)
 println("PASS: source options supersede pending playback only, including the late file check")
 val hash="a".repeat(40);val tree=Uri.parse("content://provider/tree/root")
 fun fixture(treeUri:Uri=tree):Context {
  val tree=treeUri
  TorrDownloadStore.jobs.value=emptyList();TorrDownloadStore.broken=false
  TorrDownloadStore.allowHttpAdmission=false
  TorrServerCatalog.cachedRequests=0;TorrServerCatalog.peerRequests=0;PortableMaintenance.running=false
  TorrServerCatalog.allowPeerRequests=false;TorrDownloadActions.starts=0;TorrDownloadActions.lastStarted=emptyList();TorrDownloadActions.reject=false
  val ctx=Context();if(tree.toString()!=LOCAL_DOWNLOAD_TREE)ctx.contentResolver.persistedUriPermissions+=Permission(tree)
  ctx.prefs.values["downloads.folder"]=tree.toString()
  ctx.prefs.values["downloads.torrserver.groups"]="""[{"tree":"$tree","hash":"$hash","id":"group","name":"Managed"}]"""
  val docs=ctx.contentResolver.documents
  docs["group"]=FakeDocument("group",Docs.getTreeDocumentId(tree),"Managed",null,"dir")
  docs["season"]=FakeDocument("season","group","Season",null,"dir")
  docs["disc"]=FakeDocument("disc","season","Disc",null,"dir")
  TorrServerCatalog.entry=TorrCatalogEntry(hash,"Show",(1..40).map { id ->
   val name="Show.S01E${id.toString().padStart(2,'0')}.mkv"
   docs["file$id"]=FakeDocument("file$id","disc",name,100,"video")
   TorrCatalogFile(id,"Season/Disc/$name",100)
  })
  return ctx
 }
 var ctx=fixture()
 TorrPrefetch.recoverSaved(ctx,"movie",listOf(hash,hash.uppercase()))
 check(TorrServerCatalog.cachedRequests==1 && TorrServerCatalog.peerRequests==0)
 check(TorrDownloadStore.jobs.value.size==40 && TorrDownloadStore.jobs.value.all {
  it.state=="done" && it.prefetchMovieId=="movie" && it.backend==TorrBackend.EXTERNAL
 })
 check(ctx.contentResolver.lists==mapOf("root" to 1,"group" to 1,"season" to 1,"disc" to 1)) { ctx.contentResolver.lists }
 check(ctx.contentResolver.opens==40 && ctx.contentResolver.creates==0 && ctx.contentResolver.deletes==0)
 val before=ctx.contentResolver.lists.toMap()
 TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry)
 check(ctx.contentResolver.lists==before) // All known files: no SAF scan at all.

 fun mixedFixture()=fixture().also {
  it.contentResolver.documents["direct"]=FakeDocument("direct","season","direct.mkv",100,"video")
  it.contentResolver.documents["nested"]=FakeDocument("nested","disc","nested.mkv",100,"video")
 }
 ctx=mixedFixture()
 val mixedDepth=ctx.contentResolver
 val mixedEntry=TorrCatalogEntry(hash,"Mixed-depth season",listOf(
  TorrCatalogFile(1,"Season/direct.mkv",100),
  TorrCatalogFile(2,"Season/Disc/nested.mkv",100),
 ))
 TorrPrefetch.recoverEntry(ctx,"movie",mixedEntry)
 check(TorrDownloadStore.jobs.value.associate { it.index to it.document }==mapOf(
  1 to Docs.buildDocumentUriUsingTree(tree,"direct").toString(),
  2 to Docs.buildDocumentUriUsingTree(tree,"nested").toString(),
 ))
 val mixedLists=mapOf("root" to 1,"group" to 1,"season" to 1,"disc" to 1)
 check(mixedDepth.lists==mixedLists) { "Mixed-depth recovery enumerations: ${mixedDepth.lists}" }
 check(mixedDepth.opens==2 && mixedDepth.creates==0 && mixedDepth.deletes==0)
 TorrPrefetch.recoverEntry(ctx,"movie",mixedEntry)
 check(mixedDepth.lists==mixedLists && mixedDepth.opens==2)
 println("PASS: mixed-depth recovery enumerates the shared Season folder once")

 for (extras in listOf<(Boolean)->Map<String,Any>>(
  { exhausted -> if (!exhausted) mapOf(Docs.EXTRA_LOADING to true) else emptyMap() },
  { exhausted -> if (exhausted) mapOf(Docs.EXTRA_ERROR to "Fixture cursor failed") else emptyMap() },
 )) {
  ctx=mixedFixture()
  val partial=ctx.contentResolver
  partial.childExtras["season"]=extras
  TorrPrefetch.recoverEntry(ctx,"movie",mixedEntry)
  check(TorrDownloadStore.jobs.value.isEmpty() && partial.opens==0)
  partial.childExtras.clear()
  TorrPrefetch.recoverEntry(ctx,"movie",mixedEntry)
  check(TorrDownloadStore.jobs.value.size==2 && partial.opens==2)
 }
 println("PASS: incomplete cursor extras block recovery until a fresh complete enumeration")

 ctx=fixture();val provider=ctx.contentResolver
 provider.documents["file1"]=provider.documents.getValue("file1").copy(size=99)
 provider.documents["duplicate"]=provider.documents.getValue("file2").copy(id="duplicate")
 provider.documents.remove("file3")
 TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry)
 check(TorrDownloadStore.jobs.value.size==37 && TorrDownloadStore.jobs.value.none { it.index in 1..3 })
 check(provider.creates==0 && provider.deletes==0)

 ctx=fixture()
 val files=ctx.contentResolver
 files.bodies["file7"]=ByteArray(100) // Matching metadata with a zero-filled prefix.
 files.bodies["file9"]=ByteArray(3)
 files.failedReads+="file10"
 files.unavailableBodies+="file11"
 TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry)
 check(TorrDownloadStore.jobs.value.size==36 && TorrDownloadStore.jobs.value.none { it.index in setOf(7,9,10,11) })
 val validJob=TorrDownloadStore.jobs.value.single { it.index==8 }
 val badJob=validJob.copy(document=Docs.buildDocumentUriUsingTree(tree,"file7").toString(),finalName="Show.S01E07.mkv")
 check(TorrPrefetch.playable(ctx,validJob) && !TorrPrefetch.playable(ctx,badJob))
 check(TorrPrefetch.savedStatus(ctx,badJob)==SavedVideoIntegrity.Result.INVALID)
 check(TorrPrefetch.savedStatus(ctx,badJob.copy(document=Docs.buildDocumentUriUsingTree(tree,"file10").toString()))==SavedVideoIntegrity.Result.UNAVAILABLE)
 check(TorrPrefetch.savedStatus(ctx,validJob.copy(total=99))==SavedVideoIntegrity.Result.INVALID)
 check(TorrPrefetch.savedStatus(ctx,validJob.copy(state="paused"))==SavedVideoIntegrity.Result.UNAVAILABLE)
 var cancelledStatus=false
 val priorOpens=files.opens
 files.afterQuery={ cancelledStatus=true }
 check(runCatching { TorrPrefetch.savedStatus(ctx,validJob) { if(cancelledStatus) throw CancellationException() } }
  .exceptionOrNull() is CancellationException && files.opens==priorOpens)
 files.afterQuery=null
 fun checkFile(extension:String,size:Long):SavedVideoIntegrity.Result = SavedVideoIntegrity.check(files,Uri.parse(validJob.document),"video.$extension",size)
 files.bodies["file8"]=ByteArray(8192).also { it[0]=1 }
 files.headerBytesRead=0;files.chunkSize=200
 check(checkFile("mpg",8192)==SavedVideoIntegrity.Result.VALID && files.headerBytesRead==4096)
 check(checkFile("mkv",8192)==SavedVideoIntegrity.Result.INVALID)
 check(checkFile("WEBM",8192)==SavedVideoIntegrity.Result.INVALID)
 files.bodies["file8"]=ByteArray(8192)
 check(checkFile("m2ts",8192)==SavedVideoIntegrity.Result.INVALID)
 val opens=files.opens
 check(checkFile("zip",8192)==SavedVideoIntegrity.Result.VALID && files.opens==opens)
 check(files.creates==0 && files.deletes==0)

 val httpDocument=Docs.buildDocumentUriUsingTree(tree,"attachment")
 val httpJob=validJob.copy(document=httpDocument.toString(),parentId="root",grouped=false,finalName="attachment.mkv",
  http=HttpDownloadOrigin(null,"fixture",null))
 files.documents["attachment"]=FakeDocument("attachment","root","attachment.mkv",100,"video")
 check(TorrDownloadDocuments.verifyCompletedHttp(ctx,httpJob)==httpDocument)
 files.bodies["attachment"]=ByteArray(100)
 check(runCatching { TorrDownloadDocuments.verifyCompletedHttp(ctx,httpJob) }.isFailure)
 files.documents["attachment"]=FakeDocument("attachment","root","attachment.zip",100,"archive")
 val beforeZip=files.opens
 check(TorrDownloadDocuments.verifyCompletedHttp(ctx,httpJob.copy(finalName="attachment.zip"))==httpDocument && files.opens==beforeZip)

 val url=HttpDownloadUrl.parse("https://example.invalid/movie.mkv")
 val admission=HttpDownloadAdmissionResult(url,url.resourceKey(),100,null)
 val partialUri=Docs.buildDocumentUriUsingTree(tree,"partial")
 fun downloadFixture(afterCreate:(ContentResolver,FakeDocument)->Uri={ _,_ -> partialUri }):Context = fixture().also { download ->
  TorrDownloadStore.allowHttpAdmission=true
  val resolver=download.contentResolver
  resolver.onCreate={ file ->
   resolver.documents[file.id]=file
   afterCreate(resolver,file)
  }
 }
 fun enqueueHttp(download:Context)=TorrDownloadDocuments.enqueueHttp(download,tree,admission,"movie.mkv")
 val newFile=TorrCatalogFile(41,"Season/Disc/new-episode.mkv",100)
 for (backend in TorrBackend.entries) {
  ctx=downloadFixture()
  val entry=TorrServerCatalog.entry.copy(files=listOf(newFile))
  val jobs=if(backend==TorrBackend.EXTERNAL) TorrDownloadDocuments.enqueueAll(ctx,tree,entry,listOf(newFile))
    else TorrDownloadDocuments.enqueueAll(ctx,tree,entry,listOf(newFile),backend)
  val job=jobs.single()
  check(TorrDownloadStore.jobs.value==jobs && job.backend==backend && job.parentId=="disc" && job.document==partialUri.toString())
 }
 fun rejectBeforeOwnership(download:Context) {
  check(runCatching { enqueueHttp(download) }.isFailure)
  check(download.contentResolver.writeOpens==0 && download.contentResolver.deletes==0 && TorrDownloadStore.jobs.value.isEmpty())
 }
 ctx=downloadFixture()
 val queued=enqueueHttp(ctx)
 check(ctx.contentResolver.requestedGrants==listOf(tree))
 check(queued.document==partialUri.toString() && TorrDownloadStore.jobs.value==listOf(queued))
 check(ctx.contentResolver.lists==mapOf("root" to 2)) { ctx.contentResolver.lists }
 check(ctx.contentResolver.documentQueries==listOf(partialUri) && ctx.contentResolver.writeOpens==1 && ctx.contentResolver.deletes==0)

 ctx=downloadFixture()
 ctx.contentResolver.documents["existing"]=FakeDocument("existing","root","MOVIE.MKV",100,"video")
 check(runCatching { enqueueHttp(ctx) }.exceptionOrNull() is TorrDownloadDestinationExists)
 check(ctx.contentResolver.lists==mapOf("root" to 1) && ctx.contentResolver.creates==0 && ctx.contentResolver.documents.containsKey("existing"))

 val otherUri=Docs.buildDocumentUriUsingTree(tree,"other")
 ctx=downloadFixture { _,_ -> otherUri }
 ctx.contentResolver.documents["other"]=FakeDocument("other","root","existing.mkv",100,"video")
 rejectBeforeOwnership(ctx)
 check(ctx.contentResolver.lists==mapOf("root" to 1) && ctx.contentResolver.documents.containsKey("other"))
 ctx=downloadFixture { resolver,file ->
  resolver.documents["other"]=file.copy(id="other",name="another.partial")
  otherUri
 }
 rejectBeforeOwnership(ctx)
 check(ctx.contentResolver.lists==mapOf("root" to 2) && ctx.contentResolver.documents.containsKey("other"))

 for (duplicateId in listOf(false,true)) {
  ctx=downloadFixture { resolver,file ->
   resolver.documents["duplicate"]=if(duplicateId) file.copy(name="alias.partial") else file.copy(id="duplicate")
   partialUri
  }
  rejectBeforeOwnership(ctx)
 }
 ctx=downloadFixture();ctx.contentResolver.deniedDocuments+="partial"
 rejectBeforeOwnership(ctx)
 check(ctx.contentResolver.documentQueries==listOf(partialUri))
 ctx=downloadFixture();ctx.contentResolver.deniedChildren+="partial"
 rejectBeforeOwnership(ctx)
 ctx=downloadFixture { resolver,file ->
  resolver.documents[file.id]=file.copy(size=1)
  partialUri
 }
 ctx.contentResolver.allowDelete=true
 check(runCatching { enqueueHttp(ctx) }.isFailure)
 check(ctx.contentResolver.writeOpens==1 && ctx.contentResolver.deletes==1 && !ctx.contentResolver.documents.containsKey("partial"))
 check(TorrDownloadStore.jobs.value.isEmpty())
 println("PASS: two directory queries and one tree-rooted child identity query for creation, with ownership checks before write or cleanup")

 ctx=fixture()
 val cancelledOnRead=launch {
  val job=currentCoroutineContext()[Job]!!
  ctx.contentResolver.afterRead={ job.cancel() }
  TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry)
 }
 cancelledOnRead.join()
 check(cancelledOnRead.isCancelled && TorrDownloadStore.jobs.value.isEmpty() && ctx.contentResolver.opens==1)

 ctx=fixture();ctx.prefs.values["downloads.torrserver.groups"]="[]"
 TorrPrefetch.recoverSaved(ctx,"movie",listOf(hash))
 check(TorrServerCatalog.cachedRequests==0 && ctx.contentResolver.lists.isEmpty() && TorrDownloadStore.jobs.value.isEmpty())
 ctx=fixture();TorrDownloadStore.broken=true
 check(runCatching { TorrPrefetch.recoverSaved(ctx,"movie",listOf(hash)) }.isFailure)
 check(TorrServerCatalog.cachedRequests==0 && ctx.contentResolver.lists.isEmpty())

 ctx=fixture();val entry=TorrServerCatalog.entry
 withContext(Dispatchers.Default) {
  awaitAll(async { TorrPrefetch.recoverEntry(ctx,"movie",entry) },async { TorrPrefetch.recoverEntry(ctx,"movie",entry) })
 }
 check(TorrDownloadStore.jobs.value.size==40 && ctx.contentResolver.lists.values.all { it==1 })

 ctx=fixture()
 val cancelled=launch {
  val job=currentCoroutineContext()[Job]!!
  ctx.contentResolver.afterQuery={ if(it=="disc")job.cancel() }
  TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry)
 }
 cancelled.join()
 check(cancelled.isCancelled && TorrDownloadStore.jobs.value.isEmpty() && ctx.contentResolver.opens==0)
 ctx=fixture();ctx.contentResolver.afterQuery={ if(it=="disc")PortableMaintenance.running=true }
 check(runCatching { TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry) }.exceptionOrNull() is CancellationException)
 check(TorrDownloadStore.jobs.value.isEmpty())
 ctx=fixture();ctx.contentResolver.afterQuery={ if(it=="disc")ctx.prefs.values["downloads.folder"]="content://provider/tree/other" }
 check(runCatching { TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry) }.exceptionOrNull() is CancellationException)
 check(TorrDownloadStore.jobs.value.isEmpty())
 check(TorrServerCatalog.peerRequests==0 && ctx.contentResolver.creates==0 && ctx.contentResolver.deletes==0)

 ctx=fixture()
 val currentEntry=TorrServerCatalog.entry
 val paused=validJob.copy(hash=hash.uppercase(),state="paused",offset=20)
 fun store(vararg jobs:TorrDownloadJob) { TorrDownloadStore.jobs.value=jobs.toList() }
 suspend fun selected(canStart:()->Boolean={true}) =
  TorrPrefetch.start(ctx,"movie",currentEntry,currentEntry.files,paused.index,canStart=canStart)
 store(paused)
 check(selected()==paused && TorrDownloadActions.starts==0)
 check(selected { false }==null)
 TorrPrefetch.setCount(ctx,0)
 val running=paused.copy(state="running")
 val firstSaved=paused.copy(id="one",index=7,finalName="Title.S01E01.mp4",state="done",
  error="",prefetchMovieId="movie",backend=TorrBackend.EXTERNAL,hash=hash,total=100,offset=100)
 val secondSaved=firstSaved.copy(id="two",index=8,finalName="Title.S01E02.mp4")
 fun saved()=TorrPrefetch.savedVideos("movie",hash.uppercase(),TorrBackend.EXTERNAL)
 store(firstSaved)
 check(saved()==listOf(firstSaved) && !TorrPrefetch.consecutiveSavedVideos(saved()))
 store(secondSaved,firstSaved)
 check(saved()==listOf(firstSaved,secondSaved) && TorrPrefetch.consecutiveSavedVideos(saved()))
 check(TorrPrefetch.exactPlaybackJob(ctx,"movie",hash,7,TorrBackend.EXTERNAL,"absent")==null)
 check(TorrPrefetch.exactPlaybackJob(ctx,"movie",hash,8,TorrBackend.EXTERNAL,"one")==null)
 for (other in listOf(secondSaved.copy(state="paused"),secondSaved.copy(error="video_invalid"),
   secondSaved.copy(prefetchMovieId="other"),secondSaved.copy(backend=TorrBackend.BUNDLED),
   secondSaved.copy(hash="f".repeat(40)),secondSaved.copy(total=0),secondSaved.copy(finalName="readme.txt"))) {
  store(firstSaved,other)
  check(saved()==listOf(firstSaved))
 }
 for (other in listOf(secondSaved.copy(index=9),secondSaved.copy(finalName="Title.S01E03.mp4"),
   secondSaved.copy(finalName="Title.S02E01.mp4"),secondSaved.copy(finalName="Title.S02E02.mp4"))) {
  store(firstSaved,other)
  check(saved()==listOf(firstSaved,other) && !TorrPrefetch.consecutiveSavedVideos(saved()))
 }
 store(firstSaved,secondSaved,secondSaved.copy(id="duplicate"))
 check(!TorrPrefetch.consecutiveSavedVideos(saved()))
 PortableMaintenance.running=true
 check(saved().isEmpty())
 PortableMaintenance.running=false
 println("PASS: exact offline series order, matching episode and job, no mixed, duplicate or missing records")
 suspend fun checkPartials() {
  val library=OfflineLibrary(ctx)
  val part=secondSaved.copy(offset=880000L,total=1000000L,state="error",error="source_timeout",document="partial",etag="\"sample\"")
  fun resolve(row:TorrDownloadJob)=TorrPrefetch.exactPlaybackJob(ctx,"movie",hash,row.index,TorrBackend.EXTERNAL,
      row.id,row.total,expected=row)
  for (phase in listOf("paused","queued","running","error")) {
   val row=part.copy(state=phase)
   store(row,firstSaved)
   check(library.rows(hash)==listOf(firstSaved,row))
   check(library.rows(hash,row)==listOf(firstSaved,row) && resolve(row)==row)
   check(library.rows(hash,partialsOnly=true)==listOf(firstSaved,row))
   check(TorrPrefetch.consecutiveSavedVideos(saved()))
  }
  store(firstSaved)
  check(library.rows(hash,partialsOnly=true)==null)
  val manualPart=part.copy(prefetchMovieId="")
  store(manualPart)
  check(library.rows(hash)==listOf(manualPart) && resolve(manualPart)==manualPart)
  check(TorrPrefetch.exactPlaybackJob(ctx,"movie",hash,manualPart.index,TorrBackend.EXTERNAL,manualPart.id)==null)
  TorrPrefetch.recoverSaved(ctx,"movie",listOf(hash))
  check(TorrServerCatalog.cachedRequests==0 && TorrServerCatalog.peerRequests==0 && TorrDownloadActions.starts==0)
  store(manualPart,manualPart.copy(id="duplicate",document="duplicate"))
  check(library.rows(hash)==null && resolve(manualPart)==null)
  for (other in listOf(part.copy(prefetchMovieId="another"),part.copy(backend=TorrBackend.BUNDLED),
      part.copy(error="video_invalid"),part.copy(hash="b".repeat(40)),part.copy(offset=0),
      part.copy(error="source_changed"),part.copy(etag=null),part.copy(etag="W/\"sample\""))) {
   store(other)
   check(library.rows(hash)==null)
  }
  for (replacement in listOf(part.copy(document="foreign"),part.copy(tree="foreign"),part.copy(parentId="foreign"),
      part.copy(prefetchMovieId=""),part.copy(finalName="other.mkv"),part.copy(total=1000100),
      part.copy(offset=part.offset-1),part.copy(etag="\"changed\""))) {
   store(replacement)
   check(resolve(part)==null)
  }
  val advanced=part.copy(offset=part.offset+1,state="running",error="",pinned=true)
  store(advanced)
  check(resolve(part)==advanced)
  println("PASS: saved prefix and exact manual copy offline, no server, wrong destination, duplicate or second transfer")
 }
 checkPartials()
 store(running)
 check(selected()==running)
 val manual=running.copy(prefetchMovieId="")
 store(manual)
 check(selected()==manual)
 store(manual, manual.copy(id="duplicate"))
 check(selected()==null)
 store(paused.copy(prefetchMovieId="other-movie"))
 check(selected()==null)
 store(paused.copy(tree="content://provider/tree/other"))
 check(selected()==null)
 store(paused.copy(total=99), paused.copy(index=9))
 check(selected()==null)
 store(paused)
 PortableMaintenance.running=true
 check(selected()==null && TorrDownloadActions.starts==0)
 println("PASS: cached-only discovery, video integrity and exact selected-episode matching, including disabled prefetch and manual pause")

 ctx=fixture()
 val selectedFile=currentEntry.files.single { it.id==running.index }
 fun handoff() = TorrPrefetch.activeBeforeStream("movie",currentEntry,selectedFile)
 store()
 check(handoff()==null)
 for (phase in listOf("queued","running","finalizing")) {
  val active=running.copy(state=phase)
  store(active)
  check(handoff()==active)
  store(active,active.copy(id="other"))
  check(handoff()==null)
 }
 store(manual)
 check(handoff()==manual)
 store(manual.copy(backend=TorrBackend.BUNDLED))
 check(handoff()?.id==manual.id)
 store(paused, running.copy(prefetchMovieId="other"), running.copy(total=99),
  running.copy(index=9), running.copy(hash="other"), running.copy(error="video_invalid"))
 check(handoff()==null && TorrDownloadActions.starts==0)
 println("PASS: late download replaces the pending HTTP handoff without starting another worker")
 val replacementTree=Uri.parse("content://provider/tree/replacement")
 ctx.contentResolver.persistedUriPermissions+=Permission(replacementTree)
 ctx.prefs.values["downloads.folder"]=replacementTree.toString()
 fun external() = TorrPrefetch.existingExternalPlaybackJob(ctx,"movie",currentEntry,selectedFile)
 fun exact(jobId:String,backend:TorrBackend=TorrBackend.EXTERNAL,fileSize:Long?=selectedFile.size) =
     TorrPrefetch.exactPlaybackJob(ctx,"movie",currentEntry.hash,selectedFile.id,backend,jobId,fileSize)
 store(running)
 check(external()==running && exact(running.id)==running)
 val waiting=running.copy(state="queued")
 store(waiting)
 check(external()==waiting)
 store(running)
 ctx.prefs.values.remove("downloads.folder")
 check(external()==running && exact(running.id)==running)
 store(paused)
 check(external()==null && exact(paused.id)==paused)
 store(running, running.copy(id="duplicate", tree=replacementTree.toString()))
 check(external()==null && exact(running.id)==running && exact("missing")==null)
 ctx.prefs.values["downloads.folder"]=replacementTree.toString()
 check(external()==null)
 store(running.copy(prefetchMovieId="other-movie"))
 check(external()==null && exact(running.id)==null)
 store(running.copy(total=99),running.copy(index=9),running.copy(backend=TorrBackend.BUNDLED))
 check(external()==null && exact(running.id)==null)
 store(running)
 ctx.contentResolver.persistedUriPermissions.clear()
 check(external()==null && exact(running.id)==null)
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0)
 println("PASS: external active playback keeps the exact former job across changed or missing default folders")

 ctx=fixture()
 ctx.prefs.values["downloads.folder"]=replacementTree.toString()
 ctx.contentResolver.persistedUriPermissions+=Permission(replacementTree)
 val replacementDocument=Docs.buildDocumentUriUsingTree(replacementTree,"duplicate-file").toString()
 ctx.contentResolver.documents["duplicate-file"]=FakeDocument("duplicate-file","replacement",running.finalName,100,"video")
 for (backend in TorrBackend.entries) {
  for (state in listOf("running","paused","queued","done")) {
   val original=running.copy(id="original",backend=backend,state=state)
   val duplicate=running.copy(id="duplicate",backend=backend,state="done",
    tree=replacementTree.toString(),document=replacementDocument)
   store(duplicate,original)
   check(exact(original.id,backend)?.document==original.document)
   check(exact(duplicate.id,backend)?.document==replacementDocument)
   // A failed catalog lookup has no file size to pass. It must still use the tapped job and no network.
   check(exact(original.id,backend,fileSize=null)==original && exact("missing",backend,fileSize=null)==null)
   if (state=="done") {
    check(TorrPrefetch.savedStatus(ctx,original)==SavedVideoIntegrity.Result.VALID)
    check(TorrPrefetch.savedStatus(ctx,duplicate)==SavedVideoIntegrity.Result.VALID)
    ctx.contentResolver.deniedDocuments+="file8"
    check(TorrPrefetch.savedStatus(ctx,checkNotNull(exact(original.id,backend)))==SavedVideoIntegrity.Result.UNAVAILABLE)
    ctx.contentResolver.deniedDocuments.clear()
   } else {
    ctx.contentResolver.persistedUriPermissions.remove(Permission(tree))
    check(exact(original.id,backend)==null && exact(duplicate.id,backend)==duplicate)
    ctx.contentResolver.persistedUriPermissions+=Permission(tree)
   }
   store(duplicate)
   check(exact(original.id,backend)==null)
  }
 }
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0 && TorrServerCatalog.peerRequests==0)
 println("PASS: exact saved or partial row uses only the tapped job across backends, folders and catalog failure")

 // Manual downloads have no card id. The saved file remains available when the default changes.
 val formerLocal=validJob.copy(prefetchMovieId="",tree=LOCAL_DOWNLOAD_TREE,
  document=Docs.buildDocumentUriUsingTree(Uri.parse(LOCAL_DOWNLOAD_TREE),"file8").toString())
 for (newFolder in listOf("",replacementTree.toString())) {
  ctx=fixture(Uri.parse(LOCAL_DOWNLOAD_TREE))
  if(newFolder.isEmpty()) ctx.prefs.values.remove("downloads.folder") else {
   ctx.prefs.values["downloads.folder"]=newFolder
   ctx.contentResolver.persistedUriPermissions+=Permission(replacementTree)
  }
  store(formerLocal)
  val candidate=checkNotNull(external()) { "Missing completed manual copy after folder change" }
  check(candidate==formerLocal && TorrPrefetch.savedStatus(ctx,candidate)==SavedVideoIntegrity.Result.VALID)
  ctx.contentResolver.bodies["file8"]=ByteArray(100)
  check(TorrPrefetch.savedStatus(ctx,candidate)==SavedVideoIntegrity.Result.INVALID)
  ctx.contentResolver.bodies.clear()
  for (other in listOf(formerLocal.copy(prefetchMovieId="other-movie"),formerLocal.copy(total=99),
      formerLocal.copy(backend=TorrBackend.BUNDLED),formerLocal.copy(index=9))) {
   store(other)
   check(external()==null)
  }
  store(formerLocal,validJob.copy(id="second",prefetchMovieId=""))
  check(external()==null)
  check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0 && TorrServerCatalog.peerRequests==0)
 }
 println("PASS: only an unambiguous completed manual external copy survives folder reset or replacement, subject to video validation")

 // Use the production episode planner with E02 absent from disk, so a premature transfer is observable.
 val pair=currentEntry.copy(files=currentEntry.files.take(2))
 for (owner in listOf("","movie")) for (phase in listOf("paused","error","done")) {
  ctx=downloadFixture()
  TorrPrefetch.setCount(ctx,1)
  val docs=ctx.contentResolver.documents
  docs.remove("file2")
  val complete=phase=="done"
  if (!complete) {
   docs.remove("file1")
   docs["existing-partial"]=FakeDocument("existing-partial","disc",".gostex-${validJob.id}.partial",20,"video")
  }
  val first=validJob.copy(index=1,prefetchMovieId=owner,state=phase,offset=if(complete) 100 else 20,
   finalName="Show.S01E01.mkv",document=Docs.buildDocumentUriUsingTree(tree,if(complete) "file1" else "existing-partial").toString())
  suspend fun play(resumed:String?=null)=TorrPrefetch.start(ctx,"movie",pair,pair.files,1,resumedJobId=resumed) { true }
  fun untouched(expected:TorrDownloadJob) {
   check(TorrDownloadStore.jobs.value==listOf(expected) && ctx.contentResolver.creates==0 && TorrDownloadActions.starts==0) {
    "Unexpected E02 for E01 state=${expected.state} owner=$owner"
   }
  }
  store(first)
  check(play()==first)
  val ready=if (complete) first else {
   untouched(first)
   check(play(first.id)==null)
   untouched(first)
   // The user resumes E01. Only the current queue entry in the original folder can authorize E02.
   val queued=first.copy(state="queued")
   store(queued)
   check(play("another-job")==null)
   untouched(queued)
   ctx.contentResolver.persistedUriPermissions+=Permission(replacementTree)
   ctx.prefs.values["downloads.folder"]=replacementTree.toString()
   check(play(first.id)==null)
   untouched(queued)
   ctx.prefs.values["downloads.folder"]=tree.toString()
   check(play(first.id)==queued)
   queued
  }
  val jobs=TorrDownloadStore.jobs.value
  val second=jobs.single { it.index==2 }
  check(jobs.size==2 && ready in jobs && second.state=="queued" && second.prefetchMovieId=="movie")
  check(play(if(complete) null else first.id)==ready && TorrDownloadStore.jobs.value==jobs)
  check(ctx.contentResolver.creates==1 && TorrDownloadActions.starts==1 && TorrDownloadActions.lastStarted==listOf(second.id))
 }
 println("PASS: paused/error E01 blocks E02 until exact resume, completed or resumed E01 permits one E02 for manual and card jobs")

 val bundled=TorrBackend.BUNDLED
 suspend fun explicit(entry:TorrCatalogEntry,currentId:Int) =
  TorrPrefetch.start(ctx,"movie",entry,entry.files,currentId,bundled,request=TorrPrefetch.Request.SAVE_OFFLINE) { true }
 ctx=downloadFixture()
 TorrPrefetch.setCount(ctx,0)
 val bundledEntry=TorrServerCatalog.entry.copy(files=listOf(newFile,TorrCatalogFile(42,"Season/Disc/other.mkv",100)))
 val created=checkNotNull(explicit(bundledEntry,newFile.id))
 check(created.backend==bundled && created.prefetchMovieId=="movie" && created.state=="queued" && created.pinned)
 check(TorrDownloadActions.lastStarted==listOf(created.id) && ctx.contentResolver.creates==1 && TorrDownloadStore.jobs.value==listOf(created))
 val formerTree=Uri.parse("content://provider/tree/other")
 ctx.prefs.values["downloads.folder"]=formerTree.toString()
 ctx.contentResolver.persistedUriPermissions+=Permission(formerTree)
 val stopped=created.copy(state="paused",offset=20)
 store(stopped)
 val resumed=explicit(bundledEntry,newFile.id)
 check(resumed==stopped.copy(state="queued") && resumed.document==created.document && ctx.contentResolver.creates==1)
 check(TorrDownloadActions.lastStarted==listOf(created.id))

 // An exact external job retains its engine and partial when selected from a bundled source.
 ctx=downloadFixture()
 val externalCopy=stopped.copy(backend=TorrBackend.EXTERNAL)
 val prefetched=externalCopy.copy(state="running",pinned=false)
 store(prefetched)
 check(TorrPrefetch.start(ctx,"movie",bundledEntry,bundledEntry.files,newFile.id,
  bundled,request=TorrPrefetch.Request.PLAY_SELECTED) { true }==prefetched)
 check(TorrDownloadStore.jobs.value==listOf(prefetched))
 check(explicit(bundledEntry,newFile.id)==prefetched.copy(pinned=true))
 check(explicit(bundledEntry,newFile.id)==prefetched.copy(pinned=true))
 check(TorrDownloadStore.jobs.value==listOf(prefetched.copy(pinned=true)))
 val waitingCopyForSave=prefetched.copy(state="queued",error="waiting_torrserver")
 store(waitingCopyForSave)
 check(explicit(bundledEntry,newFile.id)==waitingCopyForSave.copy(pinned=true))
 val manualCopyForSave=prefetched.copy(prefetchMovieId="")
 store(manualCopyForSave)
 check(explicit(bundledEntry,newFile.id)==manualCopyForSave)
 check(TorrDownloadStore.jobs.value==listOf(manualCopyForSave))
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0)
 println("PASS: saving existing prefetch pins only the intended episode without a second worker or file")
 store(externalCopy.copy(pinned=false))
 check(explicit(bundledEntry,newFile.id)==externalCopy.copy(state="queued"))
 check(TorrDownloadActions.starts==1 && ctx.contentResolver.creates==0)
 ctx=downloadFixture()
 store(externalCopy)
 val externalResumed=externalCopy.copy(state="queued")
 check(explicit(bundledEntry,newFile.id)==externalResumed)
 check(TorrDownloadActions.lastStarted==listOf(externalCopy.id) && ctx.contentResolver.creates==0)
 check(TorrDownloadStore.jobs.value==listOf(externalResumed))

 ctx=downloadFixture()
 store(externalCopy, stopped.copy(id="preferred", state="running"))
 check(explicit(bundledEntry,newFile.id)?.id=="preferred")
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0)
 store(externalCopy, externalCopy.copy(id="second", tree=formerTree.toString()))
 check(explicit(bundledEntry,newFile.id)==null)
 store(externalCopy.copy(prefetchMovieId="other-movie"))
 check(explicit(bundledEntry,newFile.id)==null)
 store(externalCopy.copy(total=99))
 check(explicit(bundledEntry,newFile.id)==null)
 store(externalCopy.copy(state="error",error="video_invalid"))
 check(explicit(bundledEntry,newFile.id)==null)
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0)

 ctx.contentResolver.persistedUriPermissions.clear()
 ctx.contentResolver.persistedUriPermissions+=Permission(tree,isWritePermission=false)
 store(externalCopy)
 check(explicit(bundledEntry,newFile.id)==null)
 val externalDone=externalCopy.copy(state="done",offset=externalCopy.total)
 store(externalDone)
 check(explicit(bundledEntry,newFile.id)==externalDone)
 ctx.contentResolver.persistedUriPermissions.clear()
 check(explicit(bundledEntry,newFile.id)==null)
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0)

 ctx=downloadFixture()
 suspend fun reuseFromExternal() = TorrPrefetch.start(ctx,"movie",bundledEntry,bundledEntry.files,newFile.id,
     TorrBackend.EXTERNAL, request=TorrPrefetch.Request.REUSE_ONLY) { true }
 TorrDownloadStore.broken=true
 check(reuseFromExternal()==null && ctx.contentResolver.creates==0)
 TorrDownloadStore.broken=false
 val manualBundled=stopped.copy(prefetchMovieId="")
 store(manualBundled)
 check(TorrPrefetch.start(ctx,"movie",bundledEntry,bundledEntry.files,newFile.id) { true }==null)
 check(TorrDownloadActions.starts==0 && ctx.contentResolver.creates==0)
 check(reuseFromExternal()==manualBundled.copy(state="queued"))
 check(TorrDownloadActions.lastStarted==listOf(manualBundled.id) && ctx.contentResolver.creates==0)
 check(TorrDownloadStore.jobs.value.single().backend==bundled)

 ctx=fixture()
 TorrPrefetch.recoverEntry(ctx,"movie",TorrServerCatalog.entry,bundled)
 check(TorrServerCatalog.peerRequests==0 && ctx.contentResolver.lists.isEmpty() && TorrDownloadStore.jobs.value.isEmpty())
 ctx=downloadFixture()
 val huge=bundledEntry.copy(files=listOf(newFile.copy(size=9L*1024*1024*1024)))
 // The automatic-series space limit does not block a file the user chose explicitly; free space still does.
 check(explicit(huge,newFile.id)?.total==huge.files.single().size && ctx.contentResolver.creates==1)
 // Explicit saves are pinned and stay out of the automatic prefetch quota.
 check(TorrDownloadStore.jobs.value.single().pinned)
 ctx=downloadFixture()
 ctx.contentResolver.availableBytes=99
 ctx.contentResolver.allowDelete=true
 check(explicit(bundledEntry,newFile.id)==null && ctx.contentResolver.creates==1 && ctx.contentResolver.deletes==1)
 check(TorrDownloadStore.jobs.value.isEmpty() && TorrDownloadActions.starts==0)

 ctx=downloadFixture()
 TorrDownloadActions.reject=true
 check(explicit(bundledEntry,newFile.id)==null)
 check(TorrDownloadStore.jobs.value.single().state=="paused")

 ctx=fixture()
 TorrServerCatalog.allowPeerRequests=true
 val completed=validJob.copy(backend=bundled)
 store(completed)
 TorrPrefetch.continueAfter(ctx,completed)
 check(TorrServerCatalog.peerRequests==1)
 store()
 TorrPrefetch.refillAfterDelete(ctx,completed) { true }
 check(TorrServerCatalog.peerRequests==2)
 println("PASS: explicit playback reuses one exact local file across engines and enforces route, grants and free space")

 val local=Uri.parse(LOCAL_DOWNLOAD_TREE)
 ctx=fixture(local)
 check(ctx.contentResolver.persistedUriPermissions.isEmpty() && TorrPrefetch.destinationAvailable(ctx))
 for (other in listOf(tree.raw,LOCAL_DOWNLOAD_TREE+"-other",LOCAL_DOWNLOAD_TREE+"/",LOCAL_DOWNLOAD_TREE+"?q=1")) {
  ctx.prefs.values["downloads.folder"]=other
  check(!TorrPrefetch.destinationAvailable(ctx))
 }
 ctx.prefs.values["downloads.folder"]=LOCAL_DOWNLOAD_TREE
 TorrPrefetch.recoverSaved(ctx,"movie",listOf(hash))
 check(TorrDownloadStore.jobs.value.size==40)
 val localEpisode=TorrDownloadStore.jobs.value.first { it.index==1 }
 check(localEpisode.tree==LOCAL_DOWNLOAD_TREE && TorrPrefetch.playable(ctx,localEpisode))
 check(explicit(TorrServerCatalog.entry,localEpisode.index)==localEpisode)
 ctx.contentResolver.deniedDocuments+="file1"
 check(!TorrPrefetch.playable(ctx,localEpisode))
 ctx.contentResolver.deniedDocuments.clear()
 ctx.contentResolver.allowDelete=true
 TorrDownloadDocuments.deletePrefetch(ctx,localEpisode)
 check("file1" !in ctx.contentResolver.documents && localEpisode !in TorrDownloadStore.jobs.value)
 val nextLocal=TorrDownloadStore.jobs.value.first().copy(backend=bundled)
 store(nextLocal)
 TorrServerCatalog.allowPeerRequests=true
 TorrPrefetch.continueAfter(ctx,nextLocal)
 store()
 TorrPrefetch.refillAfterDelete(ctx,nextLocal) { true }
 check(TorrServerCatalog.peerRequests==2)
 println("PASS: exact app tree discovery, cross-engine playback, missing reads and refill without persisted grants")

 ctx=fixture(local)
 TorrDownloadStore.allowHttpAdmission=true
 val resolver=ctx.contentResolver
 resolver.onCreate={ file -> resolver.documents[file.id]=file; Docs.buildDocumentUriUsingTree(local,file.id) }
 val localHttp=TorrDownloadDocuments.enqueueHttp(ctx,local,admission,"movie.mkv")
 check(localHttp.tree==LOCAL_DOWNLOAD_TREE && resolver.requestedGrants.isEmpty() && resolver.writeOpens==1)
 check(runCatching { TorrDownloadDocuments.deleteLocal(ctx,localHttp) }.isFailure)
 resolver.documents.remove("partial")
 val localDone=localHttp.copy(state="done",offset=localHttp.total,document=Docs.buildDocumentUriUsingTree(local,"saved").toString(),
     http=localHttp.http!!.copy(url=null))
 val savedFile=FakeDocument("saved",LOCAL_DOWNLOAD_ROOT,localDone.finalName,localDone.total,"video")
 resolver.documents["saved"]=savedFile
 resolver.allowDelete=true
 for (wrong in listOf(localDone.copy(tree=tree.raw),localDone.copy(tree=LOCAL_DOWNLOAD_TREE+"-other"),
     localDone.copy(document=Docs.buildDocumentUriUsingTree(tree,"saved").toString()),
     localDone.copy(document=LOCAL_DOWNLOAD_TREE+"-other/document/saved"))) {
  store(wrong)
  check(runCatching { TorrDownloadDocuments.deleteLocal(ctx,wrong) }.isFailure)
  check(resolver.deletes==0 && TorrDownloadStore.jobs.value==listOf(wrong))
 }
 store(localDone)
 check(runCatching { TorrDownloadDocuments.deletePrefetch(ctx,localDone) }.isFailure)
 check(runCatching { TorrDownloadDocuments.deleteLocal(ctx,localDone.copy(total=1)) }.isFailure)
 for (changed in listOf(savedFile.copy(size=1),savedFile.copy(name="changed"),savedFile.copy(parent="disc"))) {
  resolver.documents["saved"]=changed
  check(runCatching { TorrDownloadDocuments.deleteLocal(ctx,localDone) }.isFailure)
  check(resolver.deletes==0 && TorrDownloadStore.jobs.value==listOf(localDone))
 }
 val localManual=localDone.copy(http=null,hash=hash,index=1)
 for (record in listOf(localDone,localManual)) {
  resolver.documents["saved"]=savedFile
  store(record)
  TorrDownloadDocuments.deleteLocal(ctx,record)
  check("saved" !in resolver.documents && TorrDownloadStore.jobs.value.isEmpty())
 }
 check(resolver.deletes==2 && resolver.requestedGrants.isEmpty())
 println("PASS: explicit HTTP and manual local deletion verifies tree, record, document, parent, name and size")

}
'''

with tempfile.TemporaryDirectory(prefix="gostex-completed-discovery-") as td:
    folder = Path(td)
    sources = {"Uri.kt": uri, "Context.kt": context, "Documents.kt": documents,
               "Build.kt": "package android.os\nobject Build { object VERSION { const val SDK_INT=30 } }\n",
               "Stubs.kt": stubs, "Checks.kt": checks}
    for name, body in sources.items():
        (folder / name).write_text(body)
    cp = ":".join(map(str, [COMPILER[1], COMPILER[4], jsonjar]))
    command = [str(JAVA), "-cp", ":".join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
               "-no-stdlib", "-no-reflect", "-classpath", cp, "-d", str(folder / "classes")]
    command += [str(base / name) for name in ("LocalDownloadTree.kt", "TorrPrefetch.kt", "TorrPrefetchPlan.kt", "EpisodeFileSuggestion.kt", "TorrDownloadGroups.kt", "TorrDownloadDocuments.kt", "PortableSafContainment.kt", "TorrDownloadPaths.kt", "HttpDownloadAdmission.kt", "SavedVideoIntegrity.kt", "TorrPlayback.kt")]
    command += [str(folder / name) for name in sources]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(result.stderr)
    result = subprocess.run([str(JAVA), "-cp", f"{folder / 'classes'}:{cp}", "tv.orbit.shield.ChecksKt"], capture_output=True, text=True)
    print(result.stdout, end="")
    if result.returncode:
        raise SystemExit(result.stderr)
