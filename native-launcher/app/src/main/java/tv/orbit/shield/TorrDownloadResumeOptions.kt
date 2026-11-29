package tv.orbit.shield

import android.content.Context
import java.io.IOException

internal object TorrDownloadResumeOptions {
    const val KEY = "downloads.resumeInterrupted"
    const val UNMETERED_ONLY_KEY = "downloads.resumeInterruptedUnmeteredOnly"
    const val EXTERNAL_POWER_ONLY_KEY = "downloads.resumeInterruptedExternalPowerOnly"

    fun read(context: Context): Boolean = read(context, KEY)
    fun unmeteredOnly(context: Context): Boolean = read(context, UNMETERED_ONLY_KEY)
    fun externalPowerOnly(context: Context): Boolean = read(context, EXTERNAL_POWER_ONLY_KEY)
    fun affects(key: String?) = key == null || key == KEY || key == UNMETERED_ONLY_KEY || key == EXTERNAL_POWER_ONLY_KEY

    private fun read(context: Context, key: String): Boolean = runCatching {
        context.getSharedPreferences("orbit", Context.MODE_PRIVATE).getBoolean(key, false)
    }.getOrDefault(false)

    fun write(context: Context, enabled: Boolean) = write(context, KEY, enabled)
    fun writeUnmeteredOnly(context: Context, enabled: Boolean) = write(context, UNMETERED_ONLY_KEY, enabled)
    fun writeExternalPowerOnly(context: Context, enabled: Boolean) = write(context, EXTERNAL_POWER_ONLY_KEY, enabled)

    private fun write(context: Context, key: String, enabled: Boolean) {
        if (!context.getSharedPreferences("orbit", Context.MODE_PRIVATE).edit().putBoolean(key, enabled).commit())
            throw IOException("Cannot save download resume setting")
    }
}
