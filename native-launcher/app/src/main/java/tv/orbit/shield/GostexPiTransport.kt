package tv.orbit.shield

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener

/** One foreground request, one authenticated loopback connection. No resident server. */
internal object GostexPiTransport {
    private const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val START_MS = 20_000L
    private const val FRAME_MS = 120_000L
    private const val MAX_BYTES = 256 * 1024
    private val service = GostexPiTermux.service

    enum class TermuxStatus { MISSING, DISABLED, UNSUPPORTED, SUPPORTED, UNKNOWN }

    // A package can be installed without exposing the external command service.
    // Only a missing package may lead to the installer, and only SUPPORTED to a command.
    @Suppress("DEPRECATION")
    fun termuxStatus(context: Context): TermuxStatus {
        val pm = context.packageManager
        return try {
            val app = pm.getApplicationInfo("com.termux", 0)
            if (!app.enabled) return TermuxStatus.DISABLED
            val info = try {
                pm.getServiceInfo(service, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return TermuxStatus.UNSUPPORTED
            }
            when {
                !info.applicationInfo.enabled -> TermuxStatus.DISABLED
                !info.enabled || !info.exported || info.permission != PERMISSION -> TermuxStatus.UNSUPPORTED
                else -> TermuxStatus.SUPPORTED
            }
        } catch (_: PackageManager.NameNotFoundException) {
            TermuxStatus.MISSING
        } catch (_: Exception) {
            TermuxStatus.UNKNOWN
        }
    }

    fun supportsCommands(context: Context) = termuxStatus(context) == TermuxStatus.SUPPORTED

    fun permitted(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun fail(reason: GostexAgentError = GostexAgentError.RESPONSE): Nothing = throw GostexAgentException(reason)

    private fun start(context: Context, port: Int, nonce: String) {
        val script = context.resources.openRawResource(R.raw.gostex_pi).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val intent = Intent("com.termux.RUN_COMMAND").apply {
            component = service
            putExtra("com.termux.RUN_COMMAND_PATH", "${GostexPiTermux.BIN}/node")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("--input-type=module", "-"))
            putExtra("com.termux.RUN_COMMAND_WORKDIR", GostexPiTermux.ROOT)
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            putExtra("com.termux.RUN_COMMAND_STDIN", "const GOSTEX_PORT=$port;const GOSTEX_NONCE='$nonce';\n$script")
        }
        if (context.startService(intent) != service) fail(GostexAgentError.PI_SETUP)
    }

    // Closing, not just interrupting, unblocks Java socket accept/read/write. Always called on IO.
    private suspend fun <T> blocking(resource: Closeable, block: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { runCatching { resource.close() } }
            if (continuation.isActive) continuation.resumeWith(runCatching(block))
        }

    suspend fun exchange(
        context: Context,
        request: JSONObject,
        execute: suspend (String, JSONObject) -> JSONObject,
    ): JSONObject = withContext(Dispatchers.IO) {
        var connected = false
        try {
            if (!supportsCommands(context) || !permitted(context)) fail(GostexAgentError.PI_SETUP)
            val names = allowedTools(request)
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") {
                (it.toInt() and 255).toString(16).padStart(2, '0')
            }
            ServerSocket().use { listener ->
                var accepted: Socket? = null
                try {
                    val input = withTimeoutOrNull(START_MS) {
                        listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
                        listener.soTimeout = START_MS.toInt()
                        currentCoroutineContext().ensureActive()
                        start(context, listener.localPort, nonce)
                        // Retain the accepted socket even if cancellation wins the continuation race.
                        blocking(listener) { accepted = listener.accept() }
                        listener.close()
                        val socket = accepted ?: fail(GostexAgentError.PI_SETUP)
                        socket.soTimeout = START_MS.toInt()
                        val reader = socket.getInputStream().buffered()
                        val hello = blocking(socket) { readFrame(reader, 1024) }
                        val supplied = hello.opt("nonce") as? String ?: fail()
                        if (hello.opt("type") != "hello" || hello.length() != 2 ||
                            !MessageDigest.isEqual(nonce.toByteArray(), supplied.toByteArray())) fail()
                        reader
                    } ?: fail(GostexAgentError.PI_SETUP)
                    val socket = accepted ?: fail(GostexAgentError.PI_SETUP)
                    connected = true
                    socket.soTimeout = FRAME_MS.toInt()
                    converse(socket, input, request, names, execute)
                } finally {
                    runCatching { accepted?.close() }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (known: GostexAgentException) {
            throw known
        } catch (_: IOException) {
            fail(if (connected) GostexAgentError.NETWORK else GostexAgentError.PI_SETUP)
        } catch (_: Exception) {
            fail(if (connected) GostexAgentError.RESPONSE else GostexAgentError.PI_SETUP)
        }
    }

    private fun allowedTools(request: JSONObject): Set<String> {
        if (request.opt("op") != "chat") return emptySet()
        val tools = request.optJSONArray("tools") ?: return emptySet()
        return buildSet {
            for (i in 0 until tools.length()) {
                val name = tools.optJSONObject(i)?.opt("name") as? String ?: fail(GostexAgentError.INPUT)
                if (name.isBlank() || !add(name)) fail(GostexAgentError.INPUT)
            }
        }
    }

    private suspend fun converse(
        socket: Socket,
        input: BufferedInputStream,
        request: JSONObject,
        names: Set<String>,
        execute: suspend (String, JSONObject) -> JSONObject,
    ): JSONObject {
        var outgoing = request
        var calls = 0
        while (true) {
            // Per-frame deadline bounds even a slow trickle, without timing out the user's TV confirmation.
            val frame = withTimeoutOrNull(FRAME_MS) {
                blocking(socket) {
                    val bytes = outgoing.toString().toByteArray(Charsets.UTF_8)
                    if (bytes.size >= MAX_BYTES) fail(GostexAgentError.LIMIT)
                    socket.getOutputStream().apply {
                        write(bytes)
                        write(10)
                        flush()
                    }
                    readFrame(input, MAX_BYTES)
                }
            } ?: fail(GostexAgentError.NETWORK)
            when (frame.opt("type") as? String) {
                "result" -> return frame
                "error" -> fail(when (frame.opt("code") as? String) {
                    "AUTH" -> GostexAgentError.AUTH
                    "RATE_LIMIT" -> GostexAgentError.RATE_LIMIT
                    "INPUT" -> GostexAgentError.INPUT
                    "MODEL" -> GostexAgentError.MODEL
                    "LIMIT" -> GostexAgentError.LIMIT
                    "NETWORK" -> GostexAgentError.NETWORK
                    "STORAGE" -> GostexAgentError.STORAGE
                    else -> GostexAgentError.RESPONSE
                })
                "tool" -> {
                    if (++calls > 4) fail(GostexAgentError.LIMIT)
                    val name = frame.opt("name") as? String ?: fail()
                    if (name !in names) fail()
                    val arguments = frame.optJSONObject("arguments") ?: fail()
                    currentCoroutineContext().ensureActive()
                    val result = execute(name, arguments)
                    finishAgentNavigation(name, result)
                    outgoing = JSONObject().put("type", "output").put("output", result)
                }
                else -> fail()
            }
        }
    }

    private fun readFrame(input: BufferedInputStream, limit: Int): JSONObject {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte == -1) throw IOException()
            if (byte == 10) break
            if (bytes.size() >= limit) fail(GostexAgentError.LIMIT)
            bytes.write(byte)
        }
        return try {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
            if ('\u0000' in text) fail()
            val parser = JSONTokener(text)
            val frame = parser.nextValue() as? JSONObject ?: fail()
            if (parser.nextClean() != '\u0000') fail()
            frame
        } catch (_: CharacterCodingException) {
            fail()
        } catch (_: org.json.JSONException) {
            fail()
        } catch (_: StackOverflowError) {
            fail()
        }
    }
}
