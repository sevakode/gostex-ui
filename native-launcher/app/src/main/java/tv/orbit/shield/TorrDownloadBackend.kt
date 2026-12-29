package tv.orbit.shield

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.net.HttpURLConnection

internal object TorrDownloadBackendOptions {
    private const val KEY = "downloads.torrServerBackend"

    private fun prefs(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)

    fun read(context: Context): TorrBackend = read(prefs(context))

    private fun read(prefs: SharedPreferences): TorrBackend {
        val value = try { prefs.getString(KEY, null) } catch (_: ClassCastException) { null }
        return TorrBackend.entries.firstOrNull { it.wireName == value } ?: TorrBackend.EXTERNAL
    }

    @Composable
    fun observe(context: Context): TorrBackend {
        val preferences = remember(context) { prefs(context) }
        var backend by remember(preferences) { mutableStateOf(read(preferences)) }
        DisposableEffect(preferences) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == KEY) backend = read(preferences)
            }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            backend = read(preferences)
            onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        return backend
    }

    fun write(context: Context, backend: TorrBackend) {
        prefs(context).edit().putString(KEY, backend.wireName).apply()
    }
}

internal suspend fun <T> withDownloadTorrServer(
    context: Context,
    backend: TorrBackend,
    request: (port: Int, authorize: ((HttpURLConnection) -> Unit)?) -> T,
): T = runInterruptible(Dispatchers.IO) {
    when (backend) {
        TorrBackend.EXTERNAL -> request(8090, null)
        TorrBackend.BUNDLED -> ManagedTorrServer.acquire(context.applicationContext).use { server ->
            request(server.port, server::authorize)
        }
    }
}

@Composable
internal fun TorrDownloadBackendSetting(
    activity: MainActivity,
    modifier: Modifier = Modifier,
    backend: TorrBackend = TorrDownloadBackendOptions.observe(activity),
    available: Boolean = remember(activity) { ManagedTorrServer.isAvailable(activity) },
) {
    if (!available && backend == TorrBackend.EXTERNAL) return
    val label = tr(when {
        backend == TorrBackend.EXTERNAL -> R.string.torr_backend_external
        available -> R.string.torr_backend_bundled
        else -> R.string.torr_backend_unavailable
    })
    SettingRow(tr(R.string.torr_backend_title), label, modifier, onClick = {
        val choices = if (available) listOf(TorrBackend.EXTERNAL, TorrBackend.BUNDLED) else listOf(TorrBackend.EXTERNAL)
        val labels = choices.map { choice ->
            activity.getString(if (choice == TorrBackend.EXTERNAL) R.string.torr_backend_external else R.string.torr_backend_bundled)
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.torr_backend_title)
            .setSingleChoiceItems(labels, choices.indexOf(backend)) { dialog, index ->
                TorrDownloadBackendOptions.write(activity, choices[index])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    })
}
