package tv.orbit.shield

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val MAX_POSTER_BYTES = 4 * 1024 * 1024

/** The caller owns the request. Leaving the tile or the foreground cancels a blocked read. */
internal suspend fun readMediaPoster(connection: HttpsURLConnection): ByteArray? = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        val closed = AtomicBoolean()
        fun close() {
            if (closed.compareAndSet(false, true)) runCatching { connection.disconnect() }
        }
        continuation.invokeOnCancellation {
            // Android can block even in disconnect(). Never do that on the lifecycle thread.
            Dispatchers.IO.dispatch(EmptyCoroutineContext) { close() }
        }
        try {
            continuation.resumeWith(runCatching {
                connection.connectTimeout = 8000
                connection.readTimeout = 10000
                connection.instanceFollowRedirects = false
                continuation.context.ensureActive()
                if (connection.responseCode != 200 || connection.contentLengthLong > MAX_POSTER_BYTES) {
                    return@runCatching null
                }
                continuation.context.ensureActive()
                connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        continuation.context.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(output.size() + n <= MAX_POSTER_BYTES)
                        output.write(buffer, 0, n)
                    }
                    output.toByteArray()
                }
            })
        } finally {
            close()
        }
    }
}
