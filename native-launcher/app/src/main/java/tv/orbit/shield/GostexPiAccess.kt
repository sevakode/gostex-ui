package tv.orbit.shield

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

// Only the setup probe gets a callback. Interactive logins must never return transcripts.
private val probes = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

internal object GostexPiAccess {
    suspend fun check(context: Context): Boolean {
        currentCoroutineContext().ensureActive()
        val app = context.applicationContext
        if (!GostexPiTransport.installed(app) || !GostexPiTransport.permitted(app)) return false
        val service = GostexPiTermux.service
        // Unique actions distinguish concurrent requests even when extras are ignored for identity.
        val action = "tv.orbit.shield.PI_PROBE." + UUID.randomUUID()
        val result = CompletableDeferred<Boolean>()
        var callback: PendingIntent? = null
        try {
            // Termux fills in the result bundle, so this explicit one-shot intent must be mutable.
            val flags = PendingIntent.FLAG_ONE_SHOT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            callback = PendingIntent.getBroadcast(app, 0,
                Intent(app, GostexPiAccessReceiver::class.java).setAction(action), flags)
            val request = Intent("com.termux.RUN_COMMAND").apply {
                component = service
                putExtra("com.termux.RUN_COMMAND_PATH", "${GostexPiTermux.BIN}/true")
                putExtra("com.termux.RUN_COMMAND_WORKDIR", GostexPiTermux.HOME)
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            }
            probes[action] = result
            currentCoroutineContext().ensureActive()
            if (app.startForegroundService(request) != service) return false
            return withTimeoutOrNull(6_000L) { result.await() } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return false
        } finally {
            probes.remove(action)
            callback?.cancel()
        }
    }
}

class GostexPiAccessReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val probe = probes.remove(action) ?: return
        // Termux sends RESULT_OK even on delivery of a failure. Check both nested integer fields.
        val passed = try {
            val result = intent.getBundleExtra("result")
            result != null && result.getInt("err", Int.MIN_VALUE) == Activity.RESULT_OK &&
                result.getInt("exitCode", Int.MIN_VALUE) == 0
        } catch (_: RuntimeException) {
            false
        }
        probe.complete(passed)
    }
}
