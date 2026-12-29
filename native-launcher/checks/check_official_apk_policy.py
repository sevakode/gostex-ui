"""Exercise real APK release policy and staging/status code without network or Android devices."""
import argparse
from pathlib import Path
import re
import subprocess
import tempfile
from kotlin_toolchain import ROOT, JAVA, COMPILER, jar

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--vlc-kit", type=Path, help="Also rehearse the signed VLC .3 to .8 update")
parser.add_argument("--build-tools", type=Path, help="Android build-tools directory containing aapt2 and apksigner")
args = parser.parse_args()
candidate = []
if args.vlc_kit or args.build_tools:
    if not (args.vlc_kit and args.build_tools):
        parser.error("--vlc-kit and --build-tools must be supplied together")
    import check_vlc_release as vlc
    vlc.check_artifacts(args.vlc_kit)
    apk_path = args.vlc_kit / vlc.APK
    vlc.check_apk(apk_path, args.build_tools / "aapt2", args.build_tools / "apksigner")
    vlc.check_source(args.vlc_kit / vlc.SOURCE)
    version, revision = vlc.VERSION.split("-gostex.")
    candidate = [str(apk_path), f"vlc-gostex-{version}-{revision}", str(vlc.CODE), vlc.ARTIFACTS[vlc.APK][1]]

jsonjar = jar("org.json", "json", "20180813")
base = ROOT / "native-launcher/app/src/main/java/tv/orbit/shield"


# A second press in the VLC menu cancels the action while Android still owns the result.
vlc_setting = (base / "VlcGostexInstall.kt").read_text()
assert "permission -> installer.abandonPermission(pkg)" in vlc_setting
installer = (base / "EmulatorInstall.kt").read_text()
catalog = (base / "InstallableAppCatalogUi.kt").read_text()
catalog_cancel = catalog.split("installer.permissionPackage == pkg ->", 1)[1].split("checkingPackage !=", 1)[0].strip()
assert 'installer.installingPackage == pkg -> Unit' in catalog
assert 'act(entry, snapshot?.status)' in catalog and 'act(entry, snapshot.status, updateOnly = true)' in catalog
action = catalog.split('if (canAct()) when {', 1)[1].split('refreshVersion++', 1)[0]
assert 'section == "services" && pendingFocus == OfficialEmulatorApk.VLC_PACKAGE' in (base / 'MainActivity.kt').read_text()


def section(start, end):
    offset = installer.index(start)
    return installer[offset:installer.index(end, offset)]


# Execute the catalog branch, request gate and result handler. Stop at the Android
# intent and download boundaries so the fixture cannot launch an app or fetch an APK.
permission_result = section("private val permissionLauncher", "private val apkLauncher").split(") {", 1)[1]
handoff = section("lifecycle.withResumed {", "apkLauncher.launch(install)")
assert handoff.index("OfficialEmulatorApk.checkRequest(activity, pkg, requested)") < handoff.index("stagedApk = file")
assert 'state.putBoolean("pendingEmulatorUpdate", pendingUpdate)' in installer
assert 'state.getBoolean("pendingEmulatorUpdate")' in installer
permission = r'''
private object PortableMaintenance { const val running = false }
private object Activity { const val RESULT_CANCELED = 0; const val RESULT_OK = -1 }
private object TermuxFirstRun { fun begin(activity: Context) = Unit }
private class Bundle {
    private val data = mutableMapOf<String, Any?>()
    fun getString(key: String) = data[key] as? String
    fun getBoolean(key: String) = data[key] == true
    fun putString(key: String, value: String?) { data[key] = value }
    fun putBoolean(key: String, value: Boolean) { data[key] = value }
}
private fun Context.getString(id: String, vararg values: String) = id
private data class Snapshot(val status: OfficialEmulatorApk.InstallStatus, val launch: String? = "open",
                            val unavailableRes: String = "app_catalog_no_screen")
private class PermissionTest(val activity: Context) {
    private var pendingPermissionPackage: String? = null
    private var pendingUpdate = false
    private var permissionAbandoned = false
    private val downloadJob: Job? = null
    var installingPackage: String? = null
    var stagedApk: File? = null
    var returnFocusPackage: String? = null
    var revision = 0
    var notice = ""
    val requests = mutableListOf<String>()
    val downloads = mutableListOf<String>()
    private fun showMessage(value: String) { notice = value }
    private fun replaceMessage(previous: String, value: String) { if (notice == previous) notice = value }
    val started = mutableListOf<String>()
    private fun Context.startActivity(intent: String) { started += intent }
    fun click(pkg: String, displayed: OfficialEmulatorApk.InstallStatus, current: Snapshot, updateOnly: Boolean = false): String {
        val installer = this
        val entry = object { val titleRes = "title" }
        var error = ""
        when {
''' + action + r'''
        return error
    }
    fun onResult(code: Int) = finishInstall(code)
''' + section("fun restore(state:", "fun clearReturnFocus(") + section(
    "private fun finishInstall(", "    /** Only the Android result") + r'''
    fun catalogClick(pkg: String) {
        val installer = this
        var error = ""
        when {
            installer.permissionPackage == pkg -> ''' + catalog_cancel + r'''
            else -> download(pkg)
        }
    }
    fun result() = run registerForActivityResult@ {
''' + permission_result + section("val permissionPackage:", "var returnFocusPackage") + section(
    "fun abandonPermission(", "private fun showMessage") + section(
    "private fun finishPermission(", "\n    }\n") + "\n    }\n" + section(
    "fun download(pkg: String,", "val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES") + r'''
            requests += pkg
            return
        }
        downloads += pkg
    }
}
'''
permission = re.sub(r'R\.string\.(\w+)', r'"\1"', permission)

packages = r'''package android.content.pm
class Signature(private val bytes:ByteArray) { fun toByteArray()=bytes }
class SigningInfo(val apkContentsSigners:Array<Signature>)
class ApplicationInfo(val minSdkVersion:Int=17)
class PackageInfo(val packageName:String,val longVersionCode:Long=1,val signingInfo:SigningInfo?=null,
                  val applicationInfo:ApplicationInfo?=ApplicationInfo())
class PackageManager {
 var allowed = false
 fun canRequestPackageInstalls() = allowed
 companion object { const val GET_SIGNING_CERTIFICATES=0x08000000 }
 class NameNotFoundException:Exception()
 var installed:PackageInfo?=null
 var inaccessible=false
 fun getPackageInfo(pkg:String,flags:Int):PackageInfo {
  if(inaccessible)error("Cannot inspect package")
  return installed?.takeIf { it.packageName==pkg } ?: throw NameNotFoundException()
 }
 var archive:PackageInfo?=null
 fun getPackageArchiveInfo(path:String,flags:Int):PackageInfo?=archive
}
'''
checks = r'''package tv.orbit.shield
import android.content.Context
import android.content.pm.*
import java.io.File
import java.io.RandomAccessFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLStreamHandler
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import java.util.UUID
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.*

''' + permission + r'''
private class Reply(val stall:String="", val redirect:String?=null, val body:ByteArray=byteArrayOf(1,2,3)) {
 val started=CountDownLatch(1)
 val released=CountDownLatch(1)
 val earlyDisconnect=CountDownLatch(1)
 val closing=AtomicInteger()
 val overlap=AtomicInteger()
 val closes=AtomicInteger()
 @Volatile var firstCloseOn:Thread?=null
 @Volatile var closedOn:Thread?=null
 fun block(phase:String) {
  if(stall!=phase)return
  started.countDown()
  released.await(5,TimeUnit.SECONDS)
  throw IOException("blocked $phase")
 }
 fun connection(url:URL)=object:HttpsURLConnection(url) {
  override fun connect()=Unit
  override fun usingProxy()=false
  override fun getCipherSuite()="test"
  override fun getLocalCertificates():Array<java.security.cert.Certificate>?=null
  override fun getServerCertificates()=emptyArray<java.security.cert.Certificate>()
  override fun getResponseCode():Int {
   check(!instanceFollowRedirects)
   if(stall=="connecting") {
    started.countDown()
    check(earlyDisconnect.await(3,TimeUnit.SECONDS))
    // The first disconnect found no socket. The connection comes up afterwards.
    connected=true
   }
   block("headers")
   return if(redirect!=null)302 else 200
  }
  override fun getHeaderField(key:String):String?=if(key=="Location")redirect else null
  override fun getInputStream():InputStream {
   block("stream")
   return object:ByteArrayInputStream(body) {
    override fun read(bytes:ByteArray,offset:Int,length:Int):Int {
     if(available()==0)block("read")
     return super.read(bytes,offset,length)
    }
   }
  }
  override fun disconnect() {
   if(closing.incrementAndGet()!=1)overlap.incrementAndGet()
   try {
    closedOn=Thread.currentThread()
    if(closes.incrementAndGet()==1)firstCloseOn=Thread.currentThread()
    if(stall=="connecting" && !connected) {
     earlyDisconnect.countDown()
     Thread.sleep(50)
     return
    }
    connected=false
    released.countDown()
   } finally {closing.decrementAndGet()}
  }
 }
}

fun main(args:Array<String>)=runBlocking {
 val pkg=OfficialEmulatorApk.VLC_PACKAGE
 val other="com.brouken.player"
 val missing=OfficialEmulatorApk.InstallStatus.MISSING
 val current=OfficialEmulatorApk.InstallStatus.CURRENT
 val update=OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE
 PermissionTest(Context(File(args[0]))).apply {
    for ((display, actual) in listOf(missing to current, current to missing, missing to update, update to missing)) {
        check(click(pkg,display,Snapshot(actual),display==update)=="app_catalog_changed")
    }
    for (unavailable in listOf(Snapshot(current,null),Snapshot(current,null,"app_catalog_disabled"))) {
        check(click(other,current,unavailable)==unavailable.unavailableRes)
    }
    check(requests.isEmpty() && downloads.isEmpty() && started.isEmpty())
    check(click(pkg,update,Snapshot(update),true)=="")
    check(requests.isEmpty() && downloads.isEmpty() && notice=="app_catalog_changed")
    check(click(other,current,Snapshot(current))=="" && started==listOf("open"))
    check(click(pkg,missing,Snapshot(missing))=="" && requests==listOf(pkg))
 }
 println("PASS: catalog retains action across refresh, reports disabled or unavailable apps without launching")
 for (evict in listOf(false,true)) {
    val ctx=Context(File(args[0]))
    val saved=Bundle()
    val stage=OfficialEmulatorApk.createAttempt(ctx).apply { writeText("test") }
    PermissionTest(ctx).apply { installingPackage=pkg;stagedApk=stage;save(saved) }
    if(evict) OfficialEmulatorApk.discard(ctx,stage)
    PermissionTest(ctx).apply {
        restore(saved)
        check(installingPackage==pkg && (stagedApk==null)==evict)
        activity.packageManager.allowed=true
        catalogClick(other)
        check(notice=="app_install_confirm" && requests.isEmpty() && downloads.isEmpty())
        onResult(Activity.RESULT_CANCELED)
        check(notice=="" && !stage.exists() && installingPackage==null && returnFocusPackage==pkg)
        check(revision==1)
        catalogClick(other)
        onResult(Activity.RESULT_OK)
        check(downloads==listOf(other) && revision==1 && notice=="")
    }
 }
 for (conflict in listOf(false,true)) PermissionTest(Context(File(args[0]))).apply {
    installingPackage=pkg
    if(conflict)activity.packageManager.installed=PackageInfo(pkg)
    onResult(Activity.RESULT_OK)
    check(notice==if(conflict)"vlc_install_conflict" else "vlc_install_failed")
 }
 println("PASS: lost staging retains Android result ownership, false success and mismatched signer rejected")
 for (granted in listOf(false, true)) PermissionTest(Context(File(args[0]))).apply {
    catalogClick(pkg)
    check(permissionPackage == pkg)
    catalogClick(pkg) // Home while Android settings are still open, then cancel in the catalog.
    check(permissionPackage == null)
    catalogClick(other)
    check(requests == listOf(pkg) && downloads.isEmpty())
    activity.packageManager.allowed = granted
    result() // The outstanding result still belongs to the cancelled VLC request.
    check(downloads.isEmpty() && permissionPackage == null)
    catalogClick(other)
    if (!granted) {
        check(requests == listOf(pkg, other) && permissionPackage == other)
        activity.packageManager.allowed = true
        result()
    }
    result() // An unsolicited callback with no request cannot trigger a duplicate download.
    check(downloads == listOf(other) && permissionPackage == null)
 }
 println("PASS: catalog cancellation reserves the VLC result slot across a late grant or denial and explicit retry")
 PermissionTest(Context(File(args[0]))).apply {
    catalogClick(other)
    check(permissionPackage == other)
    activity.packageManager.installed = PackageInfo(other)
    activity.packageManager.allowed = true
    result()
    check(permissionPackage == null && downloads.isEmpty())
    activity.packageManager.installed = null
    catalogClick(other)
    check(downloads == listOf(other))
 }
 // Keep the installed baseline independent of which release the launcher currently offers.
 val baseline=OfficialApkPolicy.Pin(
    tag="vlc-gostex-3.7.2-3", name="VLC-GOSTEX-3.7.2-android.apk", bytes=122063874L, versionCode=13070220L,
    sha256="d7e1f309ba1c0230a5483eef8fb82696500d5b599d06907560f3353bc4c294f1",
    certificateSha256="9340af47ef933a86522ef340fd33045a874deafe6ddbd02049d3d42a2f6e74c8")
 val next=baseline.copy(tag="vlc-gostex-3.7.2-8", bytes=122067970L, versionCode=13070270L,
    sha256="65c9264bd7d901ab34c659043f29f1fa74f57a26b7720680f2fc3afe299a7527")
 val sources=OfficialApkPolicy.sources as MutableMap<String,OfficialApkPolicy.Source>
 val original=sources.getValue(pkg)
 val pin=original.pin!!
 check(pkg=="tv.gostex.vlc" && (pin==baseline || pin==next))
 check(OfficialApkPolicy.MAX_BYTES==160L*1024*1024)
 check(OfficialApkPolicy.releaseUrl(pkg)=="https://api.github.com/repos/sevakode/gostex-ui/releases/tags/${pin.tag}")
 val latest=mapOf("com.brouken.player" to ("moneytoo/Player" to "Just.Player.v0.200.apk"),
  "me.magnum.melonds" to ("rafaelvcaetano/melonDS-android" to "app-gitHub-prod-release.apk"),
  "com.flycast.emulator" to ("flyinghead/flycast" to "flycast-2.5.apk"),
  "org.azahar_emu.azahar" to ("azahar-emu/azahar" to "azahar-android-vanilla-2121.1.apk"))
 fun asset(repo:String="sevakode/gostex-ui",tag:String=pin.tag,name:String=pin.name,size:Long=pin.bytes,hash:String=pin.sha256)=
  JSONObject().put("name",name).put("size",size).put("digest","sha256:$hash")
   .put("browser_download_url","https://github.com/$repo/releases/download/$tag/$name")
 fun release(vararg assets:JSONObject,tag:String=pin.tag,pre:Boolean=true,draft:Boolean=false)=
  JSONObject().put("tag_name",tag).put("prerelease",pre).put("draft",draft).put("assets",JSONArray(assets.toList())).toString()
 val result=OfficialApkPolicy.artifact(pkg,release(asset()))
 check(result.bytes==pin.bytes && result.sha256==pin.sha256)
 for((name,value)in latest) {
  check(OfficialEmulatorApk.supports(name) && OfficialApkPolicy.sources.getValue(name).pin==null)
  val(repo,filename)=value
  check(OfficialApkPolicy.releaseUrl(name)=="https://api.github.com/repos/$repo/releases/latest")
  check(OfficialApkPolicy.artifact(name,release(asset(repo,"v1",filename,123,"a".repeat(64)),tag="v1",pre=false)).bytes==123L)
  check(runCatching { OfficialApkPolicy.artifact(name,release(asset(repo,"v1",filename,123,"a".repeat(64)),tag="v1")) }.isFailure)
 }
 fun rejected(json:String)=check(runCatching { OfficialApkPolicy.artifact(pkg,json) }.isFailure)
 rejected(release(asset(),draft=true))
 rejected(release(asset(),tag="latest"))
 rejected(release(asset(),tag="../${pin.tag}"))
 rejected(release(asset(name="VLC-GOSTEX-3.7.2-other.apk")))
 rejected(release(asset(),asset()))
 rejected(release(asset(size=0)))
 rejected(release(asset(size=pin.bytes-1)))
 rejected(release(asset(size=OfficialApkPolicy.MAX_BYTES+1)))
 rejected(release(asset(hash="a".repeat(64))))
 rejected(release(asset(hash="invalid")))
 rejected(release(asset(repo="someone/fork")))
 for(url in listOf("http://github.com/release","https://github.com.evil.example/file","https://user@github.com/file",
  "https://github.com:444/file","https://example.com/file","https://github.com/file#fragment","file:///tmp/file","not a URL")) {
  check(!OfficialApkPolicy.allowedUrl(url))
  rejected(release(asset().put("browser_download_url",url)))
 }
 for(url in listOf("https://github.com/file","https://api.github.com/repos/x/y","https://release-assets.githubusercontent.com/file?token=abc",
  "https://objects.githubusercontent.com/file","https://github.com:443/file")) check(OfficialApkPolicy.allowedUrl(url))
 val canonical=result.url
 for(url in listOf("$canonical?download=1","$canonical#ignored",canonical.replace("/download/","/latest/download/"),canonical.replace("https:","http:")))
  rejected(release(asset().put("browser_download_url",url)))
 check(runCatching { OfficialApkPolicy.artifact("unknown",release(asset())) }.isFailure)
 check(OfficialApkPolicy.installedState(pkg,null)==OfficialApkPolicy.InstalledState.MISSING)
 // Exercise both sides of the catalog switch even on CI without the local APK.
 try {
    for (offered in listOf(baseline,next)) {
        sources[pkg]=original.copy(pin=offered)
        for (version in listOf(13070210L,baseline.versionCode,next.versionCode,next.versionCode+1)) {
            val status=OfficialApkPolicy.installedState(pkg,version,listOf(offered.certificateSha256))
            val expected=if(version<offered.versionCode) update else current
            check(status.name==expected.name)
            check(OfficialEmulatorApk.mayInstall(pkg,OfficialEmulatorApk.InstallStatus.valueOf(status.name))==(expected==update))
        }
    }
 } finally { sources[pkg]=original }
 for (app in latest.keys + OfficialApkPolicy.TERMUX_PACKAGE)
    check(!OfficialEmulatorApk.mayInstall(app,OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE))
 println("PASS: late grant never reinstalls an existing app, only an older trusted VLC can be updated")
 for(signers in listOf(emptyList(),listOf("b".repeat(64)),listOf(pin.certificateSha256,pin.certificateSha256)))
  check(OfficialApkPolicy.installedState(pkg,pin.versionCode,signers)==OfficialApkPolicy.InstalledState.UNTRUSTED)
 check(OfficialApkPolicy.installedState(pkg,-1,listOf(pin.certificateSha256))==OfficialApkPolicy.InstalledState.UNTRUSTED)

 val activity=Context(File(args[0]))
 val termux=OfficialApkPolicy.TERMUX_PACKAGE
 val fdroid=OfficialApkPolicy.termuxApk
 val pinned=OfficialApkPolicy.pinFor(termux)!!
 check(termux=="com.termux" && OfficialEmulatorApk.supports(termux))
 check(termux !in OfficialApkPolicy.sources && runCatching { OfficialApkPolicy.releaseUrl(termux) }.isFailure)
 check(fdroid.url=="https://f-droid.org/repo/com.termux_1002.apk" && fdroid.bytes==113880067L)
 check(fdroid.sha256=="e6265a57eb5ca363808488e3b01955958bed93bc0c8a0d281849b363b11027ec")
 check(pinned.tag=="0.118.3" && pinned.versionCode==1002L)
 check(pinned.certificateSha256=="228fb2cfe90831c1499ec3ccaf61e96e8e1ce70766b9474672ce427334d41c42")
 check(!OfficialApkPolicy.allowedUrl(fdroid.url)) // no new GitHub redirect target
 fun canInstall(name:String)=OfficialEmulatorApk.mayInstall(name,OfficialEmulatorApk.installStatus(activity,name))
 check(canInstall(termux))
 for (version in listOf(1000L,1002L,1022L)) {
  check(OfficialApkPolicy.installedState(termux,version,listOf(pinned.certificateSha256))==OfficialApkPolicy.InstalledState.CURRENT)
  activity.packageManager.installed=PackageInfo(termux,version,SigningInfo(arrayOf(Signature(byteArrayOf(1,2,3)))))
  check(!canInstall(termux))
  val stage=OfficialEmulatorApk.createAttempt(activity)
  check(runCatching { OfficialEmulatorApk.download(activity,termux,stage) }.isFailure && !stage.exists())
 }
 activity.packageManager.installed=null
 activity.packageManager.inaccessible=true
 check(!canInstall(termux))
 activity.packageManager.inaccessible=false
 println("PASS: Pi setup offers the pinned F-Droid APK only when Termux is absent")
 check(OfficialEmulatorApk.installStatus(activity,pkg)==OfficialEmulatorApk.InstallStatus.MISSING)
 activity.packageManager.installed=PackageInfo(pkg,pin.versionCode,SigningInfo(arrayOf(Signature(byteArrayOf(1,2,3)))))
 check(OfficialEmulatorApk.installStatus(activity,pkg)==OfficialEmulatorApk.InstallStatus.UNTRUSTED)
 val foreign=activity.packageManager.installed
 val refused=OfficialEmulatorApk.createAttempt(activity)
 check(runCatching { OfficialEmulatorApk.download(activity,pkg,refused) }.isFailure)
 check(!refused.exists() && activity.packageManager.installed===foreign)
 activity.packageManager.inaccessible=true
 check(OfficialEmulatorApk.installStatus(activity,pkg)==OfficialEmulatorApk.InstallStatus.UNTRUSTED)
 activity.packageManager.inaccessible=false
 val first=OfficialEmulatorApk.createAttempt(activity)
 first.writeText("active");first.setLastModified(System.currentTimeMillis()-3L*24*60*60*1000)
 val orphan=File(first.parentFile,"emulator-${UUID.randomUUID()}.apk").apply { writeText("orphan");setLastModified(first.lastModified()) }
 val unrelated=File(first.parentFile,"user.apk").apply { writeText("keep");setLastModified(first.lastModified()) }
 val second=OfficialEmulatorApk.createAttempt(activity)
 check(first!=second && first.exists() && second.exists() && !orphan.exists() && unrelated.exists())
 OfficialEmulatorApk.discard(activity,first)
 check(!first.exists() && second.exists() && unrelated.exists())
 check(OfficialEmulatorApk.restoreAttempt(activity,"../user.apk")==null)
 check(OfficialEmulatorApk.restoreAttempt(activity,"emulator-------------------------------------.apk")==null)
 check(OfficialEmulatorApk.restoreAttempt(activity,second.name)==null) // Empty/incomplete file cannot be restored.
 second.writeText("staged")
 check(OfficialEmulatorApk.restoreAttempt(activity,second.name)==second)
 val restored=File(second.parentFile,"emulator-${UUID.randomUUID()}.apk").apply { writeText("restored");setLastModified(System.currentTimeMillis()-3L*24*60*60*1000) }
 check(OfficialEmulatorApk.restoreAttempt(activity,restored.name)==restored)
 val extra=OfficialEmulatorApk.createAttempt(activity)
 check(restored.exists())
 OfficialEmulatorApk.discard(activity,extra);OfficialEmulatorApk.discard(activity,restored)
 val oversized=File(second.parentFile,"emulator-${UUID.randomUUID()}.apk")
 RandomAccessFile(oversized,"rw").use { it.setLength(OfficialApkPolicy.MAX_BYTES+1) }
 check(OfficialEmulatorApk.restoreAttempt(activity,oversized.name)==null)
 oversized.delete()
 OfficialEmulatorApk.discard(activity,unrelated);check(unrelated.exists())
 val failed=OfficialEmulatorApk.createAttempt(activity)
 check(runCatching { OfficialEmulatorApk.download(activity,"unknown",failed) }.isFailure)
 check(!failed.exists() && second.exists())
 val cancelledTarget=OfficialEmulatorApk.createAttempt(activity)
 val cancelled=launch {
  currentCoroutineContext().cancel()
  OfficialEmulatorApk.download(activity,pkg,cancelledTarget)
 }
 cancelled.join()
 check(cancelled.isCancelled && !cancelledTarget.exists() && second.exists())
 val replies=java.util.concurrent.ConcurrentLinkedQueue<Reply>()
 URL.setURLStreamHandlerFactory { protocol ->
  if(protocol!="https") null else object:URLStreamHandler() {
   override fun openConnection(url:URL)=replies.remove().connection(url)
  }
 }
 val ui=Thread.currentThread()
 val player="com.brouken.player"
 val late=mutableListOf<String>()
 suspend fun interrupt(name:String,app:String,vararg chain:Reply) {
  val target=OfficialEmulatorApk.createAttempt(activity)
  replies.addAll(chain.toList())
  val job=async(Dispatchers.IO){ OfficialEmulatorApk.download(activity,app,target) }
  val blocked=chain.last()
  try {
   check(blocked.started.await(3,TimeUnit.SECONDS)) { "Did not reach $name" }
   job.cancel()
   if(!blocked.released.await(1,TimeUnit.SECONDS))late.add(name)
  } finally {
   blocked.released.countDown()
   withTimeout(2000){job.cancelAndJoin()}
  }
  check(job.isCancelled && replies.isEmpty() && chain.all{it.firstCloseOn!==ui && it.closedOn!==ui && it.overlap.get()==0})
  check(chain.dropLast(1).all{it.closes.get()==1} && blocked.closes.get()==2)
  check(!target.exists() && second.readText()=="staged" && unrelated.readText()=="keep")
 }
 for(phase in listOf("headers","stream","read")) {
  interrupt("Termux $phase",termux,Reply(phase))
  interrupt("metadata $phase",player,Reply(phase))
 }
 interrupt("redirect headers",player,Reply(redirect="https://api.github.com/next"),Reply("headers"))
 interrupt("disconnect before socket opens",termux,Reply("connecting"))
 check(late.isEmpty()) { "Cancellation did not disconnect: $late" }
 println("PASS: early disconnect before socket opens followed by serialized final cleanup")
 println("PASS: blocked headers, stream and body cancelled off UI, redirects and staging cleanup")
 for((app,location) in listOf(termux to "https://github.com/file",player to "https://example.org/file")) {
  val reply=Reply(redirect=location)
  replies.add(reply)
  val target=OfficialEmulatorApk.createAttempt(activity)
  val error=runCatching { OfficialEmulatorApk.download(activity,app,target) }.exceptionOrNull()
  check(error is IllegalArgumentException && !target.exists() && replies.isEmpty())
  check(reply.closes.get()==1 && reply.closedOn!==ui)
 }
 println("PASS: direct Termux redirects and unapproved GitHub redirect targets remain rejected")
 // A retry must use fresh connections and persist exactly the bytes reported to the UI.
 val apk=ByteArrayOutputStream().apply {
  ZipOutputStream(this).use { zip ->
   zip.putNextEntry(ZipEntry("classes.dex"))
   zip.write(kotlin.random.Random(1).nextBytes(90000))
  }
 }.toByteArray()
 val sha=MessageDigest.getInstance("SHA-256").digest(apk).joinToString(""){"%02x".format(it)}
 val(repo,name)=latest.getValue(player)
 val metadata=release(asset(repo,"v1",name,apk.size.toLong(),sha),tag="v1",pre=false).toByteArray()
 interrupt("asset read after redirect",player,Reply(body=metadata),
  Reply(redirect="https://release-assets.githubusercontent.com/retry"),Reply("read"))
 check(late.isEmpty())
 val retry=listOf(Reply(body=metadata),Reply(redirect="https://release-assets.githubusercontent.com/retry"),Reply(body=apk))
 replies.addAll(retry)
 activity.packageManager.archive=PackageInfo(player)
 val fresh=OfficialEmulatorApk.createAttempt(activity)
 val progress=mutableListOf<Long>()
 check(OfficialEmulatorApk.download(activity,player,fresh) { written,total ->
  check(Thread.currentThread()!==ui && written==fresh.length() && total==apk.size.toLong())
  check(written>(progress.lastOrNull()?:0L))
  progress.add(written)
 }==fresh)
 check(progress.size>=3 && progress.last()==apk.size.toLong() && fresh.readBytes().contentEquals(apk))
 check(replies.isEmpty() && retry.all{it.closes.get()==1 && it.closedOn!==ui})
 OfficialEmulatorApk.discard(activity,fresh)
 check(!fresh.exists() && second.exists())
 println("PASS: redirected APK cancellation, retry and synchronous progress after each write")
 val superseded=OfficialEmulatorApk.createAttempt(activity)
 replies.addAll(listOf(Reply(body=metadata),Reply(body=apk)))
 val failure=runCatching {
   OfficialEmulatorApk.download(activity,player,superseded) { written,total ->
     if(written==total) activity.packageManager.installed=PackageInfo(player,2)
   }
 }.exceptionOrNull()
 check(failure is EmulatorApkChanged && replies.isEmpty() && !superseded.exists() && second.exists())
 check(runCatching { OfficialEmulatorApk.checkRequest(activity,player,OfficialEmulatorApk.InstallStatus.MISSING) }
    .exceptionOrNull() is EmulatorApkChanged)
 check(runCatching { OfficialEmulatorApk.checkRequest(activity,pkg,OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE) }
    .exceptionOrNull() is EmulatorApkChanged)
 println("PASS: external install during download drops staging, last check blocks a stale install or removed update target")
 OfficialEmulatorApk.discard(activity,second)
 check(!second.exists() && unrelated.exists())
 println("PASS: exact pinned player/stable upstream descriptors, URL/tag/size/digest/signer constraints, installed status, scoped staging/restore/stale cleanup and cancellation")

 // Offline rehearsal only. Swap only the release descriptor in this disposable test JVM.
 // Keep the production certificate, package, GitHub repository, URL and byte policies.
 if(args.size>1) {
    val path=File(args[1])
    check(path.name==next.name && path.length()==next.bytes && args[2]==next.tag &&
        args[3].toLong()==next.versionCode && args[4]==next.sha256 && next.versionCode>baseline.versionCode)
    val cert=java.util.zip.ZipFile(path).use { zip ->
        val entry=zip.entries().asSequence().single{ it.name.startsWith("META-INF/") && it.name.endsWith(".RSA") }
        zip.getInputStream(entry).use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(it).single().encoded
        }
    }
    val signed=SigningInfo(arrayOf(Signature(cert)))
    val old=PackageInfo(pkg,baseline.versionCode,signed)
    val newer=PackageInfo(pkg,next.versionCode,signed)
    val manager=activity.packageManager
    manager.installed=old
    check(OfficialEmulatorApk.installStatus(activity,pkg)==if(pin==baseline) current else update)
    sources[pkg]=original.copy(pin=next)
    check(OfficialApkPolicy.releaseUrl(pkg).endsWith("/tags/"+next.tag))
    check(OfficialEmulatorApk.installStatus(activity,pkg)==update)
    val proposed=release(asset(tag=next.tag,size=next.bytes,hash=next.sha256),tag=next.tag).toByteArray()
    val bytes=path.readBytes()
    manager.archive=newer
    val test=PermissionTest(activity)
    manager.allowed=true
    test.download(pkg)
    check(test.downloads.isEmpty()) // An old install action cannot become an update.
    test.download(pkg,update)
    check(test.downloads==listOf(pkg))
    val target=OfficialEmulatorApk.createAttempt(activity)
    replies.addAll(listOf(Reply(body=proposed),Reply(body=bytes)))
    check(OfficialEmulatorApk.download(activity,pkg,target,update)==target)
    check(replies.isEmpty() && java.nio.file.Files.mismatch(path.toPath(),target.toPath()) == -1L)
    test.installingPackage=pkg
    test.stagedApk=target
    manager.installed=newer
    test.onResult(Activity.RESULT_OK)
    check(test.notice=="vlc_install_installed" && !target.exists())
    for(version in listOf(next.versionCode,next.versionCode+1)) {
        manager.installed=PackageInfo(pkg,version,signed)
        check(OfficialEmulatorApk.installStatus(activity,pkg)==current)
        check(runCatching { OfficialEmulatorApk.checkRequest(activity,pkg,update) }.exceptionOrNull() is EmulatorApkChanged)
    }
    manager.installed=old
    bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte()
    val bad=OfficialEmulatorApk.createAttempt(activity)
    replies.addAll(listOf(Reply(body=proposed),Reply(body=bytes)))
    check(runCatching { OfficialEmulatorApk.download(activity,pkg,bad,update) }.isFailure)
    check(!bad.exists() && replies.isEmpty())
    // An older launcher opening the updated player must never offer a downgrade.
    sources[pkg]=original.copy(pin=baseline)
    manager.installed=newer
    check(OfficialEmulatorApk.installStatus(activity,pkg)==current)
    check(runCatching { OfficialEmulatorApk.checkRequest(activity,pkg,update) }.exceptionOrNull() is EmulatorApkChanged)
    sources[pkg]=original
    println("PASS: signed VLC ${baseline.versionCode} -> ${next.versionCode}, offline transport, exact staged bytes, corrupt file rejected, no downgrade")
 }
}
'''

with tempfile.TemporaryDirectory(prefix="gostex-official-apk-") as td:
    folder = Path(td)
    bodies = {
        "Packages.kt": packages,
        "Build.kt": "package android.os\nobject Build { object VERSION { const val SDK_INT=28 }; val SUPPORTED_ABIS=arrayOf(\"arm64-v8a\") }\n",
        "Context.kt": "package android.content\nclass Context(val cacheDir:java.io.File) { val packageManager=android.content.pm.PackageManager() }\n",
        "Checks.kt": checks,
    }
    for name, body in bodies.items():
        (folder / name).write_text(body)
    cp = ":".join(map(str, [COMPILER[1], COMPILER[4], jsonjar]))
    command = [str(JAVA), "-cp", ":".join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
               "-no-stdlib", "-no-reflect", "-classpath", cp, "-d", str(folder / "classes"),
               str(base / "OfficialEmulatorApk.kt"), str(base / "OfficialApkPolicy.kt")]
    command += [str(folder / name) for name in bodies]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(result.stderr)
    cache = folder / "cache"
    cache.mkdir()
    result = subprocess.run([str(JAVA), "-cp", f"{folder / 'classes'}:{cp}", "tv.orbit.shield.ChecksKt", str(cache), *candidate], capture_output=True, text=True)
    print(result.stdout, end="")
    if result.returncode:
        raise SystemExit(result.stderr)
