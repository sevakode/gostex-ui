"""Exercise production poster reads and the retry policy in a JVM without Android or network."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

src = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
checks = '''
package tv.orbit.shield

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*

private const val LIMIT = 4 * 1024 * 1024
private enum class Stall { NONE, OPEN, READ }

private class Poster(
    private val body: ByteArray = byteArrayOf(0, 1, -1),
    private val declared: Long = body.size.toLong(),
    private val status: Int = 200,
    private val stall: Stall = Stall.NONE,
    private val readError: Boolean = false,
) : HttpsURLConnection(URI.create("https://example.invalid/poster").toURL()) {
    val blocked = CompletableDeferred<Unit>()
    val disconnected = CountDownLatch(1)
    val disconnectCalls = AtomicInteger()
    val exited = CountDownLatch(1)
    var opened = false
    var closed = false

    override fun getResponseCode(): Int {
        check(!instanceFollowRedirects) { "Redirects still enabled when request starts" }
        return status
    }
    override fun getContentLengthLong() = declared
    override fun connect() = Unit
    override fun usingProxy() = false
    override fun getCipherSuite() = "test"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate> = emptyArray()
    override fun disconnect() { disconnectCalls.incrementAndGet(); disconnected.countDown() }

    // The stalled call can finish only after disconnect, even when it stalls before returning a stream.
    private fun waitForDisconnect(): Nothing {
        blocked.complete(Unit)
        check(disconnected.await(6, TimeUnit.SECONDS)) { "Stalled connection was never disconnected" }
        exited.countDown()
        throw IOException("Synthetic disconnect")
    }

    override fun getInputStream(): InputStream {
        opened = true
        if (stall == Stall.OPEN) waitForDisconnect()
        return object : ByteArrayInputStream(body) {
            override fun read(): Int = if (stall == Stall.READ) waitForDisconnect() else super.read()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (stall == Stall.READ) waitForDisconnect()
                if (readError) throw IOException("Synthetic read error")
                return super.read(buffer, offset, length)
            }
            override fun close() { closed = true; super.close() }
        }
    }
}

private fun retryPolicy() {
    val gate = MediaCoverRetry(60_000)
    check(gate.begin("movie", "poster-a", 100))
    check(!gate.begin("movie", "poster-a", 101))
    gate.finish("movie", "poster-a", 200, true)
    check(!gate.begin("movie", "poster-a", 60_199))
    check(gate.begin("movie", "poster-b", 201))
    gate.finish("movie", "poster-b", 202, false)
    check(gate.begin("movie", "poster-a", 60_200))
    gate.finish("movie", "poster-a", 60_201, false)
    check(gate.begin("movie", "poster-a", 60_202))
    gate.finish("movie", "poster-a", 60_203, false)
    repeat(300) { check(gate.begin("item$it", "poster", 0)); gate.finish("item$it", "poster", 0, true) }
    check(gate.begin("item0", "poster", 1)) // old failures are bounded
}

private suspend fun read(connection: Poster): ByteArray? {
    try {
        return readMediaPoster(connection)
    } finally {
        check(connection.disconnected.await(2, TimeUnit.SECONDS)) { "Missing disconnect" }
        check(connection.disconnectCalls.get() == 1)
        check(!connection.opened || connection.closed) { "Response stream leaked" }
    }
}

private suspend fun responses() {
    val exact = ByteArray(LIMIT) { (it % 251).toByte() }
    check(read(Poster(exact))!!.contentEquals(exact))
    check(read(Poster(exact, declared = -1))!!.contentEquals(exact))
    for (connection in listOf(Poster(status = 302), Poster(status = 503), Poster(declared = LIMIT + 1L))) {
        check(read(connection) == null)
        check(!connection.opened) { "Rejected headers still opened a body" }
    }
    check(runCatching { read(Poster(readError = true)) }.exceptionOrNull() is IOException)
    for (declared in listOf(-1L, 3L)) {
        val oversized = Poster(ByteArray(LIMIT + 1), declared)
        check(runCatching { read(oversized) }.exceptionOrNull() is IllegalArgumentException)
        check(oversized.opened)
    }
}

private suspend fun cancellation(stall: Stall) = coroutineScope {
    val connection = Poster(stall = stall)
    val gate = MediaCoverRetry()
    check(gate.begin("movie", "poster", 0))
    var observedCancel = false
    val job = launch(Dispatchers.IO) {
        var failed = false
        try {
            failed = readMediaPoster(connection) == null
        } catch (cancelled: CancellationException) {
            observedCancel = true
            throw cancelled
        } catch (error: Exception) {
            failed = true
            throw error
        } finally {
            gate.finish("movie", "poster", 1, failed)
        }
    }
    withTimeout(3000) { connection.blocked.await() }
    check(!gate.begin("movie", "poster", 1))
    withTimeout(2000) { job.cancelAndJoin() }
    check(observedCancel) { "Lost cancellation at $stall" }
    check(connection.exited.await(2, TimeUnit.SECONDS)) { "Blocked $stall survived cancellation" }
    check(connection.disconnectCalls.get() == 1)
    check(stall != Stall.READ || connection.closed)
    check(gate.begin("movie", "poster", 2)) { "Cancellation incorrectly started retry delay" }
}

fun main() = runBlocking {
    retryPolicy()
    responses()
    cancellation(Stall.OPEN)
    cancellation(Stall.READ)
    println("PASS poster bytes, 4 MiB limit, status, redirects, disconnect, cancellation and retry policy")
}
'''
with tempfile.TemporaryDirectory(prefix='gostex-media-cover-') as td:
    d = Path(td)
    (d / 'Checks.kt').write_text(checks)
    classes = d / 'classes'
    runtime = [COMPILER[1], COMPILER[-2], COMPILER[-1]]
    subprocess.run([JAVA, '-cp', os.pathsep.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', os.pathsep.join(map(str, runtime)), '-d', classes,
                    src / 'MediaCoverRetry.kt', src / 'MediaPosterRequest.kt', d / 'Checks.kt'], check=True)
    subprocess.run([JAVA, '-cp', os.pathsep.join(map(str, [classes, *runtime])),
                    'tv.orbit.shield.ChecksKt'], check=True, timeout=30)
