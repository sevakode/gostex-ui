"""Exercise the file rate estimator with deterministic TV update times and localised units."""
from pathlib import Path
import os
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import JAVA, COMPILER, ROOT

main = ROOT / 'native-launcher/app/src/main'
src = main / 'java/tv/orbit/shield'
store = (src / 'TorrDownloadStore.kt').read_text()
model = store[store.index('internal const val TORR_WAITING_SERVER'):store.index('/** Download records')]
speed = (src / 'TorrDownloadSpeed.kt').read_text()
logic = speed[speed.index('private const val SPEED_WINDOW_MS'):speed.index('@Composable')]
for locale, suffix in [('', '/s'), ('-en', '/s'), ('-es', '/s'), ('-ru', '/с')]:
    xml = ET.parse(main / f'res/values{locale}/torrdownloads.xml')
    assert xml.findtext(".//string[@name='torr_status_rate_value']") == '%1$s' + suffix

tests = r'''package tv.orbit.shield
private object SystemClock { fun elapsedRealtime(): Long = error("Supply deterministic time") }
private object R { object string { const val torr_status_rate_value = 1 } }
internal class Context(val unit: String, val suffix: String) {
    fun getString(id: Int, size: String): String {
        check(id == R.string.torr_status_rate_value)
        return size + suffix
    }
}
private fun downloadSizeLabel(context: Context, bytes: Long) = "$bytes ${context.unit}"
fun main() {
    val base = 15_000_000_000L
    val running = TorrDownloadJob("a", "hash", 1, 18_000_000_000L, "name", "tree", "doc", "name",
        offset = base, state = "running")
    val meter = TorrDownloadSpeed()
    fun tick(ms: Long, delta: Long, job: TorrDownloadJob = running, id: String = job.id) =
        meter.sample(job, TorrDownloadProgress(id, base + delta), ms)

    // Already written bytes and unrelated reports do not contribute to the rate.
    check(tick(0, 0) == null)
    check(tick(400, 90_000, id = "other") == null)
    check(tick(800, 800) == null)
    check(tick(1200, 1200) == 1000L)
    check(tick(1600, 1200) == 750L)
    check(tick(2000, 2000) == 1000L)
    for (t in 2400L..4800L step 400L) check(tick(t, 2000)!! > 0L)
    check(tick(5200, 2000) == 0L)
    check(tick(5600, 5200) == 1000L)
    check(tick(6000, 0) == null) // file restarted
    check(tick(7000, 100) == 100L)
    check(tick(7400, 100, running.copy(id = "b")) == null)
    check(tick(7800, 100) == null)
    check(tick(8800, 200) == 100L)
    check(tick(13800, 500_000) == null) // hidden UI, discard the gap
    check(tick(13700, 500_000) == null)
    check(tick(14700, 500_100) == 100L)
    for (state in listOf("queued", "paused", "finalizing", "done", "error")) {
        check(tick(15000, 0, running.copy(state = state)) == null)
        check(tick(16000, 0) == null)
    }
    for (reason in listOf("retrying", "waiting_network")) {
        check(tick(17500, 100, running.copy(error = reason)) == 0L)
        check(tick(18000, 100) == null)
    }
    check(tick(19000, 0, running.copy(total = 0)) == null)
    check(tick(20000, 0) == null)
    check(tick(21000, 999, running.copy(offset = base + 1000)) == 1000L)
    meter.reset()
    check(tick(22000, 0) == null)
    check(tick(23000, 0) == null)
    check(tick(25000, 0) == 0L)
    meter.reset()
    check(tick(26000, 0) == null)
    check(meter.sample(running, TorrDownloadProgress("a", Long.MAX_VALUE), 27000) == running.total - base)
    val ru = Context("Б", "/с")
    check(downloadSpeedLabel(ru, null) == "—")
    check(downloadSpeedLabel(ru, -1) == "—")
    check(downloadSpeedLabel(ru, 0) == "0 Б/с")
    check(downloadSpeedLabel(Context("B", "/s"), 42) == "42 B/s")
    println("PASS: file write rate, irregular sampling, stalled writes, job and lifecycle resets, localized labels")
}
'''
with tempfile.TemporaryDirectory(prefix='gostex-speed-') as temp:
    folder = Path(temp)
    source = folder / 'Speed.kt'
    source.write_text(tests + model + logic)
    runtime = os.pathsep.join(map(str, [COMPILER[1], COMPILER[4]]))
    subprocess.run([JAVA, '-cp', os.pathsep.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', runtime, '-d', folder / 'classes', source,
                    src / 'TorrDownloadLiveProgress.kt', src / 'HttpDownloadAdmission.kt'], check=True)
    subprocess.run([JAVA, '-cp', os.pathsep.join([str(folder / 'classes'), runtime]), 'tv.orbit.shield.SpeedKt'], check=True)
