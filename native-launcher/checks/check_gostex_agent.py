"""Exercise production assistant permissions, Responses and download_status on a host JVM."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT, jar
from check_pi_agent import PACKAGES, PLATFORM


def classpath(entries):
    return os.pathsep.join(map(str, entries))


def download_check(src):
    """Run the real page builder against a synthetic journal and history preference."""
    actions = (src / 'GostexAgentActions.kt').read_text()

    def section(start, end):
        pos = actions.index(start)
        return actions[pos:actions.index(end, pos)]

    registry = section('private val screens', '// Never expose native IDs')
    methods = (section('private val pageSize', 'private fun choice') +
               section('private val unsafe', 'private suspend fun browse') +
               section('private fun allowed(', 'private fun player('))
    return '''package tv.orbit.shield
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal object RuntimeActionRegistry {
    ''' + registry + '''
}

private object TorrDownloadStore {
    val jobs = kotlinx.coroutines.flow.MutableStateFlow(emptyList<TorrDownloadJob>())
    fun init(activity: Unit) = Unit
}
private object TorrDownloadHistory {
    var hidden = emptySet<String>()
    fun read(activity: Unit) = hidden
}
internal data class Http(val sessionBound: Boolean, val expectedEtag: String)
private fun isStrongHttpEtag(value: String) = value.isNotEmpty()
internal data class TorrDownloadJob(
    val id: String, val state: String = "done", val name: String = id,
    val prefetchMovieId: String = "", val offset: Long = 0, val total: Long = 100,
    val requiresHttpSession: Boolean = false, val requiresHttpRestart: Boolean = false,
    val http: Http? = null, val etag: String = "",
)
private val activity = Unit
private data class Target(val action: String, val key: String, val label: String)
private fun remember(target: Target) = "target-" + target.key

''' + methods + '''
fun main() = runBlocking {
    val hidden = listOf("first", "middle", "last").map { TorrDownloadJob(it, prefetchMovieId = "card") }
    val visible = List(pageSize) { TorrDownloadJob("visible-$it") }
    val rows = listOf(hidden.first()) + visible.dropLast(1) + hidden[1] + visible.last() + hidden.last()
    val jobs = TorrDownloadStore.jobs
    TorrDownloadHistory.hidden = hidden.map { it.id }.toSet()
    suspend fun expect(offset: Int, expected: List<TorrDownloadJob>, next: Int? = null): JSONArray {
        val result = downloads(offset)
        check(result.opt("next_offset") == next)
        val items = result.getJSONArray("items")
        check(items.length() == expected.size)
        expected.forEachIndexed { i, job ->
            val item = items.getJSONObject(i)
            check(item.getString("title") == job.name && item.getString("state") == job.state)
        }
        return items
    }
    jobs.value = hidden
    expect(0, emptyList())
    jobs.value = rows
    expect(0, visible)
    expect(pageSize, emptyList())
    check(jobs.value == rows)
    val extra = TorrDownloadJob("extra", state = "queued")
    jobs.value = rows + extra
    expect(0, visible, pageSize)
    check(expect(pageSize, listOf(extra)).getJSONObject(0).getString("action") == "pause_download")
    expect(pageSize - 1, listOf(visible.last(), extra))
    expect(maxOffset, emptyList())
    val active = hidden.first().copy(state = "running")
    jobs.value = listOf(active, hidden[1])
    check(!expect(0, listOf(active)).getJSONObject(0).has("action"))
    TorrDownloadHistory.hidden = emptySet()
    expect(0, jobs.value)
    println("PASS: hidden completed downloads, page boundaries, state changes and visible actions")

    val running = TorrDownloadJob("live", state = "running")
    suspend fun expectBytes(job: TorrDownloadJob, bytes: Long) {
        jobs.value = listOf(job)
        val row = expect(0, jobs.value).getJSONObject(0)
        check(row.getLong("bytes") == bytes) { "Expected $bytes bytes, got $row" }
        check(row.getLong("total_bytes") == job.total)
        check(jobs.value.single() == job)
    }
    TorrDownloadLiveProgress.report(running.id, 65)
    expectBytes(running, 65)
    expectBytes(running.copy(id = "other", offset = 10), 10)
    expectBytes(running.copy(state = "paused", offset = 20), 20)
    expectBytes(running.copy(offset = 80), 80)
    TorrDownloadLiveProgress.report(running.id, 110)
    expectBytes(running, 100)
    TorrDownloadLiveProgress.clear(running.id)
    expectBytes(running, 0)
    println("PASS: live bytes, unrelated transfer, paused state, newer checkpoint, total bound and cleared progress")
}
'''


def main():
    sdk = Path(os.getenv('ANDROID_SDK_ROOT') or os.getenv('ANDROID_HOME') or ROOT / '.tools/native/sdk')
    android = next(iter(sorted((sdk / 'platforms').glob('android-*/android.jar'), reverse=True)), None)
    if not android:
        raise SystemExit('Set ANDROID_SDK_ROOT to an SDK with an installed Android platform')
    local_json = ROOT / '.tools/native/test-json/json-20240303.jar'
    test_json = (Path(os.environ['PORTABLE_TEST_JSON_JAR']) if os.getenv('PORTABLE_TEST_JSON_JAR')
                 else local_json if local_json.is_file() else jar('org.json', 'json', '20180813'))
    if hashlib.sha256(test_json.read_bytes()).hexdigest() not in {
        '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed',
        '518080049ba83181914419d11a25d9bc9833a2d729b6a6e7469fa52851356da8',
    }:
        raise SystemExit('Use the verified org.json 20180813 or 20240303 test jar')
    project = ROOT / 'native-launcher'
    src = project / 'app/src/main/java/tv/orbit/shield'
    # The JDK needs real org.json classes ahead of the Android SDK stubs.
    dependencies = [COMPILER[1], COMPILER[-2], COMPILER[-1], test_json, android]
    with tempfile.TemporaryDirectory(prefix='gostex-agent-') as classes:
        paging = Path(classes) / 'DownloadStatusCheck.kt'
        paging.write_text(download_check(src))
        # Reuse the Pi harness's in-memory orbit store, including failed disk commits.
        context = Path(classes) / 'Context.kt'
        packages = Path(classes) / 'PackageManager.kt'
        context.write_text(PLATFORM)
        packages.write_text(PACKAGES)
        subprocess.run([JAVA, '-cp', classpath(COMPILER), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-classpath', classpath(dependencies), '-d', classes,
                        src / 'GostexAgentConnection.kt', src / 'GostexAgentRuntime.kt',
                        src / 'GostexAgentAccess.kt', context, packages,
                        src / 'TorrDownloadLiveProgress.kt', paging,
                        project / 'hostchecks/GostexAgentRuntimeCheck.kt'], check=True)
        subprocess.run([JAVA, '-cp', classpath([classes, *dependencies]),
                        'tv.orbit.shield.DownloadStatusCheckKt'], check=True, timeout=30)
        subprocess.run([JAVA, '-cp', classpath([classes, *dependencies]),
                        'tv.orbit.shield.GostexAgentRuntimeCheckKt'], check=True, timeout=30)


if __name__ == '__main__':
    main()
