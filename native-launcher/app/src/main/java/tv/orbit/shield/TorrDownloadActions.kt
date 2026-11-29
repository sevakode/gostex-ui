package tv.orbit.shield

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

internal object TorrDownloadActions {
    /** Called from visible UI only: Android restricts starting data transfers in background. */
    fun start(context: Context, id: String) = startMany(context, listOf(id))
    fun startMany(context: Context, ids: List<String>, restartId: String? = null) {
        TorrDownloadStore.queue(context, ids, restartId)
        try { requestWorker(context) }
        catch (error: Exception) {
            ids.forEach { id -> TorrDownloadStore.update(context, id) { if (it.state == "queued") it.asPaused() else it } }
            throw error
        }
    }

    /** One cold-queue handoff from the focused launcher. The worker reads the current rows. */
    suspend fun startRecovered(context: Context, canStart: () -> Boolean): Boolean {
        if (!canStart()) return false
        if (TorrDownloadResumeOptions.unmeteredOnly(context)) TorrDownloadStore.holdRecoveryForNetwork()
        if (TorrDownloadStore.networkHeldRecovery.value.isNotEmpty()) {
            val connectivity = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
            fun conditionsMet() = !TorrDownloadResumeOptions.read(context) ||
                !TorrDownloadResumeOptions.unmeteredOnly(context) || isUnmetered(connectivity)
            while (TorrDownloadStore.networkHeldRecovery.value.isNotEmpty() && !conditionsMet()) {
                resumeConditionsChanges(context, connectivity).combine(TorrDownloadStore.networkHeldRecovery) { _, held ->
                    held.isEmpty() || conditionsMet()
                }.first { it }
                if (!canStart()) return false
            }
        }
        if (!canStart()) return false
        if (!TorrDownloadResumeOptions.read(context)) {
            TorrDownloadStore.pausePendingRecovery(context)
            return true
        }
        val ids = TorrDownloadStore.takeRecoveredQueue()
        if (ids.isEmpty()) return true
        try { requestWorker(context) }
        catch (error: Exception) {
            TorrDownloadStore.pauseRecovered(context, ids)
            throw error
        }
        return true
    }

    private fun isUnmetered(connectivity: ConnectivityManager?): Boolean = runCatching {
        val network = connectivity?.activeNetwork ?: return@runCatching false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@runCatching false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    private fun resumeConditionsChanges(context: Context, connectivity: ConnectivityManager?) = callbackFlow {
        val prefs = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TorrDownloadResumeOptions.KEY || key == TorrDownloadResumeOptions.UNMETERED_ONLY_KEY) {
                trySend(Unit)
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(Unit) }
            override fun onLost(network: Network) { trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { trySend(Unit) }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        val registered = connectivity != null && runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isSuccess
        trySend(Unit) // Close the race between the initial check and registration.
        awaitClose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
    }

    private fun requestWorker(context: Context) {
        context.startForegroundService(Intent(context, TorrDownloadService::class.java).setAction(TorrDownloadService.ACTION_START))
    }
    fun pause(context: Context, id: String) {
        val job = TorrDownloadStore.jobs.value.firstOrNull { it.id == id } ?: return
        val action = when (job.state) {
            "queued" -> {
                var wasWaiting = false
                val updated = TorrDownloadStore.update(context, id) {
                    if (it.state != "queued") it else {
                        wasWaiting = it.error == TORR_WAITING_SERVER && it.id !in TorrDownloadStore.networkHeldRecovery.value
                        it.asPaused()
                    }
                }
                when {
                    wasWaiting -> TorrDownloadService.ACTION_QUEUE_CHANGED
                    updated.state == "running" -> TorrDownloadService.ACTION_PAUSE
                    else -> null
                }
            }
            "running" -> TorrDownloadService.ACTION_PAUSE
            else -> null
        } ?: return
        context.startService(Intent(context, TorrDownloadService::class.java).setAction(action).putExtra("id", id))
    }
}
