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
import tv.orbit.shield.GostexPiTermux.BIN
import tv.orbit.shield.GostexPiTermux.CLI
import tv.orbit.shield.GostexPiTermux.HOME
import tv.orbit.shield.GostexPiTermux.ROOT
import tv.orbit.shield.GostexPiTermux.SDK
import tv.orbit.shield.GostexPiTermux.VERSION

// Only the setup probe gets a callback. Interactive logins must never return transcripts.
private val probes = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

internal enum class PiInstallStatus { CHECK_ACCESS, CHECK_NODE, CHECK_PI, READY }

internal object GostexPiAccess {
    // Only fixed local checks. No login, catalog, package installation or model call.
    private enum class Probe(val binary: String, val args: Array<String>? = null,
                             val input: String? = null, val directory: String = HOME) {
        ACCESS("true"),
        NODE_EXISTS("test", arrayOf("-x", "$BIN/node")),
        NODE("node", arrayOf("--input-type=module", "-"), """
            import { accessSync, constants } from 'node:fs'
            const [major, minor] = process.versions.node.split('.').map(Number)
            if (major < 22 || (major === 22 && minor < 19)) process.exit(1)
            accessSync('$BIN/npm', constants.X_OK)
        """.trimIndent()),
        CLI_EXISTS("test", arrayOf("-r", CLI)),
        PI("node", arrayOf("--input-type=module", "-"), """
            const timeout = setTimeout(() => process.exit(1), 12000)
            process.env.PI_OFFLINE = '1'
            process.env.HOME = process.cwd()
            process.env.PI_CODING_AGENT_DIR = process.cwd() + '/agent'
            try {
                const sdk = await import('$SDK')
                const ai = await import('@earendil-works/pi-ai')
                // Mirror the worker's pinned imports without opening credentials or a model cache.
                const entry = import.meta.resolve('$SDK')
                const { AuthStorage } = await import(new URL('./core/auth-storage.js', entry))
                const { FileModelsStore } = await import(new URL('./core/models-store.js', entry))
                const supports = (type, ...methods) => typeof type === 'function' &&
                    methods.every(name => typeof type.prototype?.[name] === 'function')
                process.exit(sdk.VERSION === '$VERSION' && ai.PI_AI_VERSION === sdk.VERSION &&
                    typeof sdk.readStoredCredential === 'function' &&
                    typeof AuthStorage?.create === 'function' && supports(AuthStorage, 'list', 'modify') &&
                    supports(FileModelsStore, 'read', 'write', 'delete') &&
                    typeof sdk.ModelRuntime?.create === 'function' && supports(sdk.ModelRuntime, 'dispose') &&
                    supports(sdk.ModelRegistry, 'getAvailable', 'streamSimple') &&
                    typeof ai.validateToolCall === 'function' ? 0 : 1)
            } catch { process.exit(1) }
        """.trimIndent(), ROOT),
    }

    suspend fun check(context: Context): Boolean = run(context, Probe.ACCESS)

    suspend fun inspect(context: Context): PiInstallStatus = when {
        !check(context) -> PiInstallStatus.CHECK_ACCESS
        !run(context, Probe.NODE_EXISTS) || !run(context, Probe.NODE) -> PiInstallStatus.CHECK_NODE
        !run(context, Probe.CLI_EXISTS) || !run(context, Probe.PI) -> PiInstallStatus.CHECK_PI
        else -> PiInstallStatus.READY
    }

    private suspend fun run(context: Context, probe: Probe): Boolean {
        currentCoroutineContext().ensureActive()
        val app = context.applicationContext
        if (!GostexPiTransport.supportsCommands(app) || !GostexPiTransport.permitted(app)) return false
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
                putExtra("com.termux.RUN_COMMAND_PATH", "$BIN/${probe.binary}")
                putExtra("com.termux.RUN_COMMAND_WORKDIR", probe.directory)
                probe.args?.let { putExtra("com.termux.RUN_COMMAND_ARGUMENTS", it) }
                probe.input?.let { putExtra("com.termux.RUN_COMMAND_STDIN", it) }
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            }
            probes[action] = result
            currentCoroutineContext().ensureActive()
            if (app.startForegroundService(request) != service) return false
            return withTimeoutOrNull(if (probe == Probe.PI) 16_000L else 6_000L) { result.await() } ?: false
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
