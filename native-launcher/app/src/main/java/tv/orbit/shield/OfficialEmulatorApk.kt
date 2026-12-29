package tv.orbit.shield

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

internal class EmulatorApkIncompatible : Exception()
internal class EmulatorApkChanged : Exception()

/** One on-demand transfer path for stable upstream APKs and the independently pinned GOSTEX player. */
internal object OfficialEmulatorApk {
    const val VLC_PACKAGE = OfficialApkPolicy.VLC_PACKAGE
    enum class InstallStatus { MISSING, CURRENT, UPDATE_AVAILABLE, UNTRUSTED }
    private const val STALE_MS = 24L * 60 * 60 * 1000
    private val attempts = ConcurrentHashMap.newKeySet<String>()
    private val filename = Regex("emulator-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.apk")
    fun supports(pkg: String) = OfficialApkPolicy.supports(pkg)
    private fun directory(context: Context) = File(context.cacheDir, "emulator-install")
    private fun owned(context: Context, file: File): Boolean =
        filename.matches(file.name) && file.canonicalFile.parentFile == directory(context).canonicalFile && file.canonicalFile.name == file.name

    /** Recover a staged installer handoff using a managed filename, never an arbitrary saved path. */
    fun restoreAttempt(context: Context, name: String?): File? {
        if (name == null || !filename.matches(name)) return null
        return runCatching { File(directory(context), name).takeIf {
            owned(context, it) && it.isFile && it.length() in 1..OfficialApkPolicy.MAX_BYTES
        }?.also { attempts += it.absolutePath } }.getOrNull()
    }

    /** Allocate before withContext(IO), so cancellation during result delivery cannot lose the file. */
    fun createAttempt(context: Context): File {
        val dir = directory(context).apply { require(isDirectory || mkdirs()) }
        val now = System.currentTimeMillis()
        dir.listFiles()?.take(64)?.forEach { old ->
            if (owned(context, old) && old.isFile && old.absolutePath !in attempts && old.lastModified() > 0 && now - old.lastModified() > STALE_MS) old.delete()
        }
        return File(dir, "emulator-${UUID.randomUUID()}.apk").also {
            require(it.createNewFile())
            attempts += it.absolutePath
        }
    }

    /** Remove only this caller's staging file; an older Activity must never delete a new attempt. */
    fun discard(context: Context, file: File?) {
        if (file != null && owned(context, file)) {
            file.delete()
            attempts -= file.absolutePath
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun signers(info: PackageInfo): List<String> = info.signingInfo?.apkContentsSigners?.map { digest(it.toByteArray()) }.orEmpty()

    @Suppress("DEPRECATION")
    fun installStatus(context: Context, pkg: String): InstallStatus {
        if (!supports(pkg)) return InstallStatus.UNTRUSTED
        val pinned = OfficialApkPolicy.pinFor(pkg)
        return try {
            val info = context.packageManager.getPackageInfo(pkg, if (pinned != null) PackageManager.GET_SIGNING_CERTIFICATES else 0)
            InstallStatus.valueOf(OfficialApkPolicy.installedState(pkg, info.longVersionCode, if (pinned != null) signers(info) else emptyList()).name)
        } catch (_: PackageManager.NameNotFoundException) { InstallStatus.MISSING }
        catch (_: Exception) { InstallStatus.UNTRUSTED }
    }

    /** Each redirect owns a separate cancellation handler, including the metadata request. */
    private suspend fun <T : Any> request(
        url: String, direct: Boolean = false, consume: (HttpsURLConnection, CoroutineContext) -> T,
    ): T = withContext(Dispatchers.IO) {
        var next = url
        repeat(6) {
            coroutineContext.ensureActive()
            require(if (direct) next == OfficialApkPolicy.termuxApk.url else OfficialApkPolicy.allowedUrl(next))
            val connection = URL(next).openConnection() as HttpsURLConnection
            val result = suspendCancellableCoroutine<T?> { continuation ->
                val closeLock = Any()
                var finished = false
                fun close(finalCleanup: Boolean) {
                    synchronized(closeLock) {
                        if (finished) return
                        // Cancellation can race connection setup and disconnect an unopened socket.
                        // Always clean up once the request exits. Ignore late cancellation callbacks.
                        finished = finalCleanup
                        runCatching { connection.disconnect() }
                    }
                }
                continuation.invokeOnCancellation {
                    // Job.cancel() may run on the UI thread. Android's disconnect can block.
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) { close(finalCleanup = false) }
                }
                try {
                    continuation.resumeWith(runCatching {
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 15000
                        connection.readTimeout = 30000
                        if (!direct) connection.setRequestProperty("Accept", "application/vnd.github+json")
                        connection.setRequestProperty("User-Agent", "GOSTEX")
                        continuation.context.ensureActive()
                        val status = connection.responseCode
                        continuation.context.ensureActive()
                        if (!direct && status in 300..399) {
                            next = URL(connection.url, connection.getHeaderField("Location") ?: error("Missing redirect")).toString()
                            null
                        } else {
                            require(status == 200)
                            consume(connection, continuation.context)
                        }
                    })
                } finally {
                    close(finalCleanup = true)
                }
            }
            if (result != null) return@withContext result
        }
        error("Too many redirects")
    }

    private suspend fun githubArtifact(pkg: String): OfficialApkPolicy.Artifact {
        val json = request(OfficialApkPolicy.releaseUrl(pkg)) { api, scope ->
            api.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
                while (true) {
                    scope.ensureActive()
                    val n = input.read(buf); if (n < 0) break
                    scope.ensureActive()
                    require(out.size() + n <= 1024 * 1024); out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
        }
        return OfficialApkPolicy.artifact(pkg, json)
    }

    fun mayInstall(pkg: String, status: InstallStatus): Boolean = supports(pkg) &&
        (status == InstallStatus.MISSING || (pkg == VLC_PACKAGE && status == InstallStatus.UPDATE_AVAILABLE))

    /** An install and an update are distinct user choices, even when they use the same APK. */
    fun checkRequest(context: Context, pkg: String, expected: InstallStatus) {
        if (!mayInstall(pkg, expected) || installStatus(context, pkg) != expected) throw EmulatorApkChanged()
    }

    @Suppress("DEPRECATION")
    suspend fun download(
        context: Context, pkg: String, target: File = createAttempt(context),
        expected: InstallStatus = InstallStatus.MISSING,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): File {
        require(owned(context, target) && target.absolutePath in attempts && target.isFile && target.length() == 0L)
        try {
            coroutineContext.ensureActive()
            checkRequest(context, pkg, expected)
            val pinned = OfficialApkPolicy.pinFor(pkg)
            val direct = pkg == OfficialApkPolicy.TERMUX_PACKAGE
            val asset = if (direct) OfficialApkPolicy.termuxApk else githubArtifact(pkg)
            return request(asset.url, direct) { conn, scope ->
                val hash = MessageDigest.getInstance("SHA-256"); var total = 0L
                conn.inputStream.use { input -> target.outputStream().use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        scope.ensureActive()
                        val n = input.read(buf); if (n < 0) break
                        scope.ensureActive()
                        total += n; require(total <= asset.bytes && total <= OfficialApkPolicy.MAX_BYTES)
                        hash.update(buf, 0, n); output.write(buf, 0, n)
                        scope.ensureActive()
                        onProgress?.invoke(total, asset.bytes)
                    }
                } }
                scope.ensureActive()
                require(total == asset.bytes && hash.digest().joinToString("") { "%02x".format(it) } == asset.sha256)
                val info = context.packageManager.getPackageArchiveInfo(target.path, if (pinned != null) PackageManager.GET_SIGNING_CERTIFICATES else 0) ?: error("Invalid APK")
                require(info.packageName == pkg)
                pinned?.let { pin ->
                    require(info.longVersionCode == pin.versionCode && OfficialApkPolicy.trustedSigners(pin, signers(info)))
                }
                if ((info.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) > Build.VERSION.SDK_INT) throw EmulatorApkIncompatible()
                val abis = ZipFile(target).use { zip ->
                    zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                        .mapNotNull { it.split('/').getOrNull(1) }.toSet()
                }
                if (abis.isNotEmpty() && Build.SUPPORTED_ABIS.none { it in abis }) throw EmulatorApkIncompatible()
                scope.ensureActive()
                checkRequest(context, pkg, expected)
                target
            }
        } catch (error: Throwable) { runCatching { discard(context, target) }; throw error }
    }
}
