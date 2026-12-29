package tv.orbit.shield

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.*

object GostexPiTransport {
    var allowed = true
    fun installed(context: Context) = true
    fun permitted(context: Context) = allowed
}

fun main() = runBlocking {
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
}
