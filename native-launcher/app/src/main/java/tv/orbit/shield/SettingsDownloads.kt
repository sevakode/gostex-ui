package tv.orbit.shield

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.annotation.RequiresApi
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** The TV may have only a stub for the system document picker. No storage permission needed. */
@RequiresApi(29)
internal object SettingsDownloads {
    private val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val folder = "${Environment.DIRECTORY_DOWNLOADS}/GOSTEX/"
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
    private val pattern = Regex("gostex-settings-[0-9]{8}-[0-9]{6}-[a-f0-9]{8}\\.json")

    fun save(context: Context, writeAndCheck: (Uri) -> Unit): String {
        val name = "gostex-settings-${stamp.format(LocalDateTime.now())}-${UUID.randomUUID().toString().take(8)}.json"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.RELATIVE_PATH, folder)
            put(MediaColumns.MIME_TYPE, "application/json")
            put(MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: error("Cannot create settings backup")
        try {
            writeAndCheck(uri)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val ready = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, ready, null, null) == 1)
            return name
        } catch (error: Exception) {
            // Never touch a prior export or a user-selected document on failure.
            runCatching { resolver.delete(uri, "${MediaColumns.IS_PENDING} = 1", null) }
            throw error
        }
    }

    fun latest(context: Context): Pair<String, Uri>? {
        val filter = "${MediaColumns.RELATIVE_PATH} = ? AND ${MediaColumns.OWNER_PACKAGE_NAME} = ? " +
            "AND ${MediaColumns.IS_PENDING} = 0 AND ${MediaColumns.DISPLAY_NAME} LIKE ?"
        val sort = "${MediaColumns.DATE_ADDED} DESC, ${MediaColumns._ID} DESC"
        val rows = context.contentResolver.query(collection, arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME),
            filter, arrayOf(folder, context.packageName, "gostex-settings-%.json"), sort)
            ?: error("Cannot read settings backups")
        rows.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (pattern.matches(name)) return name to ContentUris.withAppendedId(collection, it.getLong(0))
            }
        }
        return null
    }
}
