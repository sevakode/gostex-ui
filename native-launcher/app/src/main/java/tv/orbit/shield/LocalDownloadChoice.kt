package tv.orbit.shield

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.format.Formatter
import android.widget.Toast

/** A TV without DocumentsUI may opt into app storage. Never redirect an existing job. */
internal fun Activity.chooseLocalDownloads(
    oneTime: Boolean = false,
    allowReset: Boolean = false,
    bytes: Long? = null,
    current: () -> Boolean,
    selected: (String) -> Unit,
) {
    val prefs = getSharedPreferences("orbit", Context.MODE_PRIVATE)
    val previous = prefs.getString("downloads.folder", "").orEmpty()
    val reset = allowReset && previous == LOCAL_DOWNLOAD_TREE
    val message = when {
        reset -> R.string.local_downloads_reset_note
        oneTime -> R.string.local_downloads_once_note
        else -> R.string.local_downloads_note
    }
    val body = buildString {
        if (!reset && bytes != null && bytes > 0) {
            append(getString(R.string.local_downloads_size, Formatter.formatShortFileSize(this@chooseLocalDownloads, bytes)))
            append("\n\n")
        }
        append(getString(message))
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.local_downloads_title)
        .setMessage(body)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(if (reset) R.string.local_downloads_reset else R.string.local_downloads_confirm) { _, _ ->
            if (isFinishing || isDestroyed || PortableMaintenance.running || !current()) return@setPositiveButton
            val next = if (reset) "" else LOCAL_DOWNLOAD_TREE
            if (!oneTime && (prefs.getString("downloads.folder", "").orEmpty() != previous ||
                    !prefs.edit().putString("downloads.folder", next).commit())) {
                Toast.makeText(this, R.string.torr_download_failed, Toast.LENGTH_LONG).show()
                return@setPositiveButton
            }
            selected(next)
        }.show()
    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
}
