package tv.orbit.shield

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import java.io.File
import kotlinx.coroutines.*

object GostexPiTransport {
    var allowed = true
    fun installed(context: Context) = true
    fun permitted(context: Context) = allowed
}

class MainActivity(val cacheDir: File) : Context({ error("A file handoff cannot run a service") }) {
    val packageName = "tv.orbit.shield"
    val lifecycle = Lifecycle()
    var isFinishing = false
    val isDestroyed = false
    val sent = mutableListOf<Intent>()
    var canOpen = true
    fun startActivity(intent: Intent) {
        if (!canOpen) throw SecurityException()
        sent.add(intent)
    }
}

private suspend fun checkFileHandoff() {
    val cache = kotlin.io.path.createTempDirectory("pi-share").toFile()
    try {
        val activity = MainActivity(cache)
        val file = PiAccessFile()
        GostexPiTransport.allowed = false
        check(!activity.sharePiAccess(file))
        GostexPiTransport.allowed = true
        activity.lifecycle.currentState = Lifecycle.State.STARTED
        check(!activity.sharePiAccess(file))
        activity.lifecycle.currentState = Lifecycle.State.RESUMED
        activity.canOpen = false
        check(!activity.sharePiAccess(file) && activity.sent.isEmpty())
        activity.canOpen = true
        check(activity.sharePiAccess(file))
        val intent = activity.sent.single()
        check(intent.action == Intent.ACTION_SEND && intent.type == "text/plain")
        check(intent.component == ComponentName("com.termux", "com.termux.filepicker.TermuxFileReceiverActivity"))
        check(intent.flags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = checkNotNull(intent.clipData)
        check(clip.label == file.name && clip.uri.endsWith("displayName=" + file.name))
        check(intent.extras == mapOf(Intent.EXTRA_STREAM to clip.uri))
        check(cache.walkTopDown().filter { it.isFile }.single().readText() == TERMUX_ACCESS_LINE)
        println("PASS: private Termux file handoff, exact preview, read-only grant, denial and background")
    } finally {
        cache.deleteRecursively()
    }
}

fun main() = runBlocking {
    checkFileHandoff()
    val requests = mutableListOf<PendingIntent>()
    val app = Context { request ->
        check(request.component == ComponentName("com.termux", "com.termux.app.RunCommandService"))
        check(request.action == "com.termux.RUN_COMMAND")
        val callback = request.extras["com.termux.RUN_COMMAND_PENDING_INTENT"] as PendingIntent
        check(request.extras == mapOf(
            "com.termux.RUN_COMMAND_PATH" to "/data/data/com.termux/files/usr/bin/true",
            "com.termux.RUN_COMMAND_WORKDIR" to "/data/data/com.termux/files/home",
            "com.termux.RUN_COMMAND_BACKGROUND" to true,
            "com.termux.RUN_COMMAND_PENDING_INTENT" to callback,
        ))
        check(callback.intent.target == GostexPiAccessReceiver::class.java)
        check(callback.flags == if (Build.VERSION.SDK_INT >= 31) 3 else 1)
        requests.add(callback)
    }
    fun start() = async(start = CoroutineStart.UNDISPATCHED) { GostexPiAccess.check(app) }
    fun PendingIntent.deliver(vararg values: Pair<String, Any>) {
        GostexPiAccessReceiver().onReceive(app, intent.putExtra("result", Bundle(mapOf(*values))))
    }

    GostexPiTransport.allowed = false
    check(!GostexPiAccess.check(app) && requests.isEmpty())
    check(GostexPiAccess.inspect(app) == PiInstallStatus.CHECK_ACCESS && requests.isEmpty())
    GostexPiTransport.allowed = true
    check(!GostexPiAccess.check(Context { throw SecurityException() }))
    val first = start()
    Build.VERSION.SDK_INT = 36
    val second = start()
    check(requests[0].intent.action != requests[1].intent.action)
    requests[1].deliver("err" to -1, "exitCode" to 0)
    requests[1].deliver("err" to 1)
    check(second.await() && !first.isCompleted)
    requests[0].deliver("err" to -1)
    check(!first.await())
    for (error in listOf(0, 1, "-1")) {
        val denied = start()
        requests.last().deliver("err" to error, "exitCode" to 0)
        check(!denied.await())
    }
    val failed = start()
    requests.last().deliver("err" to -1, "exitCode" to 1)
    check(!failed.await())
    val cancelled = start()
    cancelled.cancelAndJoin()
    check(cancelled.isCancelled && requests.last().cancelled)
    val late = requests.last()
    val timeout = start()
    late.deliver("err" to -1, "exitCode" to 0)
    check(!timeout.isCompleted && !timeout.await())
    check(requests.all { it.cancelled })
    println("PASS: Pi access probe, fixed command, API 28/36 flags, result, denial, cancellation and timeout")
    checkInspection()
}

private const val HOME = "/data/data/com.termux/files/home"
private const val BIN = "/data/data/com.termux/files/usr/bin"
private const val ROOT = "$HOME/.gostex-pi"
private const val SDK = "@earendil-works/pi-coding-agent"
private const val COMMAND = "com.termux.RUN_COMMAND"

private data class Step(
    val failure: PiInstallStatus,
    val binary: String,
    val args: List<String> = emptyList(),
    val workdir: String = HOME,
    val fixture: String? = null,
)

private val steps = listOf(
    Step(PiInstallStatus.CHECK_ACCESS, "true"),
    Step(PiInstallStatus.CHECK_NODE, "test", listOf("-x", "$BIN/node")),
    Step(PiInstallStatus.CHECK_NODE, "node", listOf("--input-type=module", "-"), fixture = "node.mjs"),
    Step(PiInstallStatus.CHECK_PI, "test", listOf("-r", "$ROOT/node_modules/$SDK/dist/bundle/cli.js")),
    Step(PiInstallStatus.CHECK_PI, "node", listOf("--input-type=module", "-"), ROOT, "pi.mjs"),
)

// Validate the recorded intents outside startForegroundService: the production
// implementation treats exceptions from that call as ordinary probe failures.
private class Inspection(scope: CoroutineScope) {
    val requests = mutableListOf<Intent>()
    val scripts = mutableMapOf<String, String>()
    private val app = Context { requests.add(it) }
    // A delivered callback advances to the next suspension on the same thread.
    val result = scope.async(Dispatchers.Unconfined) { GostexPiAccess.inspect(app) }

    fun current(index: Int): PendingIntent {
        check(!result.isCompleted && requests.size == index + 1)
        val step = steps[index]
        val request = requests[index]
        check(request.component == ComponentName("com.termux", "com.termux.app.RunCommandService"))
        check(request.action == COMMAND)
        val extras = request.extras.toMutableMap()
        check(extras.remove("${COMMAND}_BACKGROUND") == true)
        check(extras.remove("${COMMAND}_PATH") == "$BIN/${step.binary}")
        check(extras.remove("${COMMAND}_WORKDIR") == step.workdir)
        if (step.args.isNotEmpty()) check((extras.remove("${COMMAND}_ARGUMENTS") as Array<*>).toList() == step.args)
        if (step.fixture != null) {
            val input = extras.remove("${COMMAND}_STDIN") as String
            val checkedInput = input.replace("import(new URL('./core/auth-storage.js', entry))", "")
            check(!Regex("""\b(login|logout|auth|install|readline|prompt|child_process|stdin)\b""").containsMatchIn(checkedInput))
            if (step.fixture == "node.mjs") {
                check("process.versions.node" in input && "accessSync('$BIN/npm', constants.X_OK)" in input)
            } else {
                check("process.env.PI_OFFLINE = '1'" in input && "import('$SDK')" in input)
                check("import('@earendil-works/pi-ai')" in input && "sdk.VERSION === '${GostexPiTermux.VERSION}'" in input)
            }
            scripts[step.fixture] = input
        }
        val callback = extras.remove("${COMMAND}_PENDING_INTENT") as PendingIntent
        check(extras.isEmpty() && !callback.cancelled)
        check(callback.intent.target == GostexPiAccessReceiver::class.java)
        return callback
    }

    fun reply(callback: PendingIntent, exit: Int = 0, err: Int = -1) {
        val bundle = Bundle(mapOf("err" to err, "exitCode" to exit))
        GostexPiAccessReceiver().onReceive(app, callback.intent.putExtra("result", bundle))
        check(callback.cancelled)
    }
}

private suspend fun checkInspection() = coroutineScope {
    val late = mutableListOf<PendingIntent>()
    for ((index, step) in steps.withIndex()) {
        for ((err, exit) in listOf(-1 to 1, 1 to 0)) {
            val failed = Inspection(this)
            repeat(index) { failed.reply(failed.current(it)) }
            failed.reply(failed.current(index), exit, err)
            check(failed.requests.size == index + 1 && failed.result.await() == step.failure)
        }
        val cancelled = Inspection(this)
        repeat(index) { cancelled.reply(cancelled.current(it)) }
        val pending = cancelled.current(index)
        cancelled.result.cancelAndJoin()
        check(cancelled.result.isCancelled && pending.cancelled && cancelled.requests.size == index + 1)
        late += pending
    }
    val ready = Inspection(this)
    for (index in steps.indices) {
        val current = ready.current(index)
        ready.reply(late[index])
        check(!current.cancelled && !ready.result.isCompleted && ready.requests.size == index + 1)
        ready.reply(current)
    }
    check(ready.result.await() == PiInstallStatus.READY && ready.requests.size == steps.size)
    check(ready.scripts.keys == setOf("node.mjs", "pi.mjs"))
    System.getenv("GOSTEX_PROBE_FIXTURES")?.takeIf { it.isNotBlank() }?.let { path ->
        val dir = File(path)
        check(dir.isDirectory || dir.mkdirs())
        ready.scripts.forEach { (name, input) -> File(dir, name).writeText(input) }
    }
    println("PASS: Pi readiness, fixed local commands, stdin, workdirs, exit and service failures, cancellation and late callbacks at every step")
}
