package tv.orbit.shield

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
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
        if (TorrDownloadResumeOptions.unmeteredOnly(context) || TorrDownloadResumeOptions.externalPowerOnly(context))
            TorrDownloadStore.holdRecoveryForConditions()
        if (TorrDownloadStore.recoveryHold.value.jobIds.isNotEmpty()) {
            val connectivity = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
            fun waitReason(): TorrDownloadRecoveryWait? {
                if (!TorrDownloadResumeOptions.read(context)) return null
                val network = TorrDownloadResumeOptions.unmeteredOnly(context) && !isUnmetered(connectivity)
                val power = TorrDownloadResumeOptions.externalPowerOnly(context) && !hasExternalPower(context)
                return when {
                    network && power -> TorrDownloadRecoveryWait.NETWORK_AND_POWER
                    network -> TorrDownloadRecoveryWait.UNMETERED_NETWORK
                    power -> TorrDownloadRecoveryWait.EXTERNAL_POWER
                    else -> null
                }
            }
            while (TorrDownloadStore.recoveryHold.value.jobIds.isNotEmpty()) {
                val reason = waitReason()
                TorrDownloadStore.reportRecoveryWait(reason)
                if (reason == null) break
                resumeConditionsChanges(context, connectivity).combine(TorrDownloadStore.recoveryHold) { _, hold ->
                    if (hold.jobIds.isEmpty() || !canStart()) true
                    else {
                        val pending = waitReason()
                        TorrDownloadStore.reportRecoveryWait(pending)
                        pending == null
                    }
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

    private fun hasExternalPower(context: Context): Boolean = runCatching {
        val battery = registerBatteryReceiver(context, null) ?: return@runCatching false
        // Powered devices without a battery qualify only when Android explicitly reports absence.
        if (battery.hasExtra(BatteryManager.EXTRA_PRESENT) && !battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true))
            return@runCatching true
        val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val wiredAndWireless = BatteryManager.BATTERY_PLUGGED_AC or BatteryManager.BATTERY_PLUGGED_USB or
            BatteryManager.BATTERY_PLUGGED_WIRELESS
        val known = if (Build.VERSION.SDK_INT >= 33) wiredAndWireless or BatteryManager.BATTERY_PLUGGED_DOCK else wiredAndWireless
        plugged > 0 && (plugged and known) == plugged
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun registerBatteryReceiver(context: Context, receiver: BroadcastReceiver?): Intent? {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        return if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(receiver, filter)
    }

    private fun resumeConditionsChanges(context: Context, connectivity: ConnectivityManager?) = callbackFlow {
        val prefs = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (TorrDownloadResumeOptions.affects(key)) trySend(Unit)
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(Unit) }
            override fun onLost(network: Network) { trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { trySend(Unit) }
        }
        val batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { trySend(Unit) }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        val networkRegistered = connectivity != null && runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isSuccess
        val powerRegistered = runCatching { registerBatteryReceiver(context, batteryReceiver) }.isSuccess
        trySend(Unit) // Close the race between the initial check and registration.
        awaitClose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            if (networkRegistered) runCatching { connectivity.unregisterNetworkCallback(callback) }
            if (powerRegistered) runCatching { context.unregisterReceiver(batteryReceiver) }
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
                        wasWaiting = it.error == TORR_WAITING_SERVER && it.id !in TorrDownloadStore.recoveryHold.value.jobIds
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
