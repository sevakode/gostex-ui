package tv.orbit.shield

import android.content.Context
import android.util.AtomicFile
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** The packaged engine is started only by its users and never shares the external engine's state. */
internal object ManagedTorrServer {
    private const val LOOPBACK = "127.0.0.1"
    private const val ENGINE_FILE = "libgostex_torrserver.so"
    private const val ACCOUNT = "gostex"
    private const val START_TIMEOUT_SECONDS = 15L
    private const val STOP_TIMEOUT_SECONDS = 10L
    private val portLine = Regex("""Internal loopback listener at 127\.0\.0\.1:(\d+) \(TorrServer's own requests only\)$""")

    // The pipe's writer belongs to Android's app process. Its EOF also signals the watchdog
    // when Android kills that process before a caller can release its lease.
    private val launcher = $$"""
        exec 3<&0
        "$@" 3<&- </dev/null &
        engine=$!
        (
            trap 'if [ -n "$delay" ]; then kill "$delay" 2>/dev/null; wait "$delay" 2>/dev/null; fi; exit 0' TERM
            read -r unused <&3
            kill -TERM "$engine" 2>/dev/null || exit 0
            sleep 9 &
            delay=$!
            wait "$delay"
            kill -KILL "$engine" 2>/dev/null
        ) </dev/null &
        watchdog=$!
        exec 3<&-
        wait "$engine"
        result=$?
        kill -TERM "$watchdog" 2>/dev/null
        wait "$watchdog" 2>/dev/null
        exit "$result"
    """.trimIndent()

    private class Instance(
        val process: Process,
        val port: Int,
        val authorization: String,
        var leases: Int = 0,
    )

    private val lock = ReentrantLock()
    private var current: Instance? = null
    private var stopping: Process? = null

    internal class Lease(
        val port: Int,
        private val configure: (HttpURLConnection) -> Unit,
        private val release: () -> Unit,
    ) : Closeable {
        private val closed = AtomicBoolean()

        @Throws(IOException::class)
        fun authorize(connection: HttpURLConnection) {
            if (closed.get()) throw IOException("Managed TorrServer lease is closed")
            configure(connection)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    fun isAvailable(context: Context): Boolean =
        executable(context).let { it.isFile && it.canExecute() }

    /** Call on IO and keep the lease open until every request it authorizes is finished. */
    @Throws(IOException::class, InterruptedException::class)
    fun acquire(context: Context): Lease {
        lock.lockInterruptibly()
        try {
            stopping?.let { process ->
                if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw IOException("Managed TorrServer is still stopping")
                }
                stopping = null
            }
            val instance = current?.takeIf { it.process.isAlive } ?: start(context).also { current = it }
            instance.leases++
            return Lease(
                instance.port,
                configure = { connection ->
                    if (!instance.process.isAlive) throw IOException("Managed TorrServer has stopped")
                    authorize(connection, instance.port, instance.authorization)
                },
                release = { release(instance) },
            )
        } finally {
            lock.unlock()
        }
    }

    private fun release(instance: Instance) = lock.withLock {
        instance.leases--
        if (instance.leases == 0 && current === instance) {
            current = null
            stop(instance.process)
        }
    }

    private fun executable(context: Context) =
        File(context.applicationInfo.nativeLibraryDir, ENGINE_FILE)

    private fun start(context: Context): Instance {
        val executable = executable(context)
        if (!executable.isFile || !executable.canExecute()) throw IOException("Managed TorrServer is unavailable")
        val state = File(context.noBackupFilesDir, "managed-torrserver")
        if (!state.mkdirs() && !state.isDirectory) throw IOException("Cannot open managed TorrServer state")
        prepareSettings(state)
        val nonce = ByteArray(32).also(SecureRandom()::nextBytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce)
        write(File(state, "accs.db"), JSONObject().put(ACCOUNT, secret))
        val authorization = "Basic " + Base64.getEncoder().encodeToString("$ACCOUNT:$secret".toByteArray(Charsets.UTF_8))

        val process = ProcessBuilder(
            "/system/bin/sh", "-c", launcher, "gostex-torrserver", executable.path,
            "--ip", LOOPBACK, "--port", "0", "--path", state.path, "--httpauth",
        ).directory(state).redirectErrorStream(true).start()
        try {
            val port = awaitPort(process)
            checkAccess(process, port, authorization)
            return Instance(process, port, authorization)
        } catch (failure: Exception) {
            stop(process)
            throw failure
        }
    }

    private fun awaitPort(process: Process): Int {
        val ready = CountDownLatch(1)
        val port = AtomicInteger()
        // Read only the startup port. Drain the remaining pipe without retaining engine logs.
        thread(name = "ManagedTorrOutput", isDaemon = true) {
            try {
                process.inputStream.bufferedReader().use { output ->
                    while (true) {
                        val line = output.readLine() ?: return@use
                        val candidate = portLine.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        if (candidate != null && candidate in 1024..65535) {
                            port.set(candidate)
                            ready.countDown()
                            val discard = CharArray(4096)
                            while (output.read(discard) != -1) { /* Drain the child pipe. */ }
                            return@use
                        }
                    }
                }
            } catch (_: IOException) {
                // A stopped process closes the pipe.
            } finally {
                ready.countDown()
            }
        }
        if (!ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS) || port.get() == 0 || !process.isAlive) {
            throw IOException("Managed TorrServer could not start")
        }
        return port.get()
    }

    private fun checkAccess(process: Process, port: Int, authorization: String) {
        // The port comes from the private output of this child after it bound its own socket.
        // An open /echo or /stream identifies an engine that lacks strict request authentication.
        if (probe(port, "/echo") != HttpURLConnection.HTTP_UNAUTHORIZED ||
            probe(port, "/stream") != HttpURLConnection.HTTP_UNAUTHORIZED ||
            !process.isAlive ||
            probe(port, "/echo", authorization) != HttpURLConnection.HTTP_OK
        ) {
            throw IOException("Managed TorrServer does not enforce private API access")
        }
    }

    private fun probe(port: Int, route: String, authorization: String? = null): Int {
        val connection = URL("http://$LOOPBACK:$port$route").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 1_500
            connection.readTimeout = 2_500
            if (authorization != null) authorize(connection, port, authorization)
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun authorize(connection: HttpURLConnection, port: Int, authorization: String) {
        val url = connection.url
        if (url.protocol != "http" || url.host != LOOPBACK || url.port != port || url.userInfo != null) {
            throw IOException("Invalid managed TorrServer endpoint")
        }
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Authorization", authorization)
    }

    private fun stop(process: Process) {
        // Never kill the wrapper before it has signalled the engine.
        stopping = process
        runCatching { process.outputStream.close() }
        try {
            if (process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) stopping = null
        } catch (_: InterruptedException) {
            // The watchdog completes teardown even when the caller is cancelled.
            Thread.currentThread().interrupt()
        }
    }

    private fun prepareSettings(state: File) {
        val file = File(state, "settings.json")
        val config = try {
            JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
        } catch (_: FileNotFoundException) {
            JSONObject()
        } catch (invalid: JSONException) {
            throw IOException("Cannot read managed TorrServer settings", invalid)
        }
        val settings = config.optJSONObject("BitTorr") ?: JSONObject()
            .put("CacheSize", 64L * 1024 * 1024)
            .put("PreloadCache", 50)
            .put("ConnectionsLimit", 25)
            .put("RetrackersMode", 1)
            .put("TorrentDisconnectTimeout", 30)
            .put("ReaderReadAHead", 95)
            .put("ResponsiveMode", true)
            .put("ShowFSActiveTorr", true)
            .put("StoreSettingsInJson", true)
            .also { config.put("BitTorr", it) }
        // Managed mode uses BitTorrent peers but should not advertise its HTTP API to the LAN.
        val managedOnly = mapOf(
            "EnableBonjour" to false, "EnableDLNA" to false, "EnableLPD" to false, "DisableUPNP" to true,
        )
        if (managedOnly.any { (key, expected) -> settings.opt(key) != expected }) {
            managedOnly.forEach { (key, expected) -> settings.put(key, expected) }
            write(file, config)
        }
    }

    private fun write(file: File, value: JSONObject) {
        val atomicFile = AtomicFile(file)
        val output = atomicFile.startWrite()
        try {
            output.write(value.toString().toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(output)
        } catch (failure: IOException) {
            atomicFile.failWrite(output)
            throw failure
        }
    }
}
