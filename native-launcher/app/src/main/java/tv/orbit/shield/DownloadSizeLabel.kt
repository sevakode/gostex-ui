package tv.orbit.shield

import android.content.Context
import android.text.format.Formatter

/** Some TV builds pad formatted sizes with hundreds of direction marks that Compose spaces out. */
internal fun downloadSizeLabel(context: Context, bytes: Long, short: Boolean = true): String {
    val label = if (short) Formatter.formatShortFileSize(context, bytes) else Formatter.formatFileSize(context, bytes)
    return label.replace("\u200E", "").replace("\u200F", "")
}
