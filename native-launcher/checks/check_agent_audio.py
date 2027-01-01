"""Exercise the actual capture loop with synthetic PCM and a partial-read AudioRecord."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

source = (ROOT / "native-launcher/app/src/main/java/tv/orbit/shield/AgentAudioCapture.kt").read_text()
assert "Dispatchers.IO" in source and source.count("Dispatchers.Main.immediate") == 2
assert not any(item in source for item in ("java.io.", "Log.", "SharedPreferences", "java.net."))
body = source[source.index("private const val RATE"):].replace("Dispatchers.Main.immediate", "mainContext")
stubs = """
package tv.orbit.shield
import kotlinx.coroutines.*
import kotlin.coroutines.CoroutineContext
import kotlin.math.sqrt
lateinit var mainContext: CoroutineContext
annotation class SuppressLint(val reason: String)
object AudioFormat { const val CHANNEL_IN_MONO = 16; const val ENCODING_PCM_16BIT = 2 }
object MediaRecorder { object AudioSource { const val VOICE_RECOGNITION = 6 } }
object SystemClock {
    var now = 0L
    fun elapsedRealtime() = now
}
class AudioRecord(source: Int, rate: Int, channels: Int, format: Int, capacity: Int) {
    companion object {
        const val STATE_INITIALIZED = 1
        const val RECORDSTATE_RECORDING = 3
        const val READ_NON_BLOCKING = 1
        var releases = 0
        var stops = 0
        var mode = ""
        var signal: (Int) -> Int = { 0 }
        fun getMinBufferSize(rate: Int, channels: Int, format: Int) = 12000
    }
    init { check(source == 6 && rate == 16000 && channels == 16 && format == 2 && capacity >= 12000) }
    val state = if (mode == "init") 0 else STATE_INITIALIZED
    var recordingState = 0
    fun startRecording() { if (mode != "start") recordingState = RECORDSTATE_RECORDING }
    var data: ShortArray? = null
    fun read(samples: ShortArray, offset: Int, count: Int, flag: Int): Int {
        check(flag == READ_NON_BLOCKING && recordingState == RECORDSTATE_RECORDING)
        data = samples
        if (mode == "error") return -3
        if (mode == "stall") { SystemClock.now += 1010; return 0 }
        if (mode == "wait") return 0
        val n = minOf(93, count)
        for (i in offset until offset + n) {
            val value = signal(i / 320)
            samples[i] = (if (mode == "dc" || i % 2 == 0) value else -value).toShort()
        }
        return n
    }
    fun stop() { stops++ }
    fun release() { releases++; check(data?.all { it.toInt() == 0 } != false) }
}
"""
test = """
fun main() = runBlocking {
    mainContext = currentCoroutineContext().minusKey(Job)
    val main = Thread.currentThread()
    var ready = 0
    var speech = 0
    suspend fun record(mode: String = "", signal: (Int) -> Int = { 0 }): FloatArray {
        AudioRecord.mode = mode
        AudioRecord.signal = signal
        return captureAgentVoice(
            { check(Thread.currentThread() == main); ready++ },
            { check(Thread.currentThread() == main); speech++ })
    }
    check(record().isEmpty())
    check(record("dc") { 1700 }.isEmpty())
    check(record { if (it == 8) 30000 else 12 }.isEmpty())
    check(ready == 3 && speech == 0)
    val phrase = record {
        when (it) {
            70 -> 52
            in 80..100 -> 16384
            in 134..160 -> 800
            else -> 12
        }
    }
    check(phrase.size == (160 + 16 - 65) * 320)
    check(phrase[5 * 320] == 52 / 32768f)
    check(phrase[15 * 320] == .5f && phrase[15 * 320 + 1] == -.5f)
    check(speech == 1)
    check(record { if (it < 8) 220 else 0 }.isNotEmpty())
    check(record { if (it in 345..420) 1500 else 0 }.isNotEmpty())
    check(record { if (it in 10..550) 1800 else 0 }.isEmpty())
    for (mode in listOf("init", "start", "error", "stall")) {
        check(runCatching { record(mode) }.exceptionOrNull() is IllegalStateException)
    }
    val previous = ready
    val active = launch { record("wait") }
    withTimeout(2000) { while (ready == previous) yield() }
    active.cancelAndJoin()
    check(active.isCancelled && AudioRecord.releases == 12 && AudioRecord.stops == 12)
    println("PASS capture: partial reads, onset, pause, silence, limit, failure, cancellation and release")
}
"""

with tempfile.TemporaryDirectory() as folder:
    path = Path(folder)
    kotlin = path / "Test.kt"
    kotlin.write_text(stubs + body + test)
    runtime = os.pathsep.join(map(str, [COMPILER[1], COMPILER[4]]))
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", runtime, "-d", path / "out", kotlin], check=True)
    subprocess.run([JAVA, "-cp", os.pathsep.join([str(path / "out"), runtime]), "tv.orbit.shield.TestKt"],
                   check=True, timeout=15)
