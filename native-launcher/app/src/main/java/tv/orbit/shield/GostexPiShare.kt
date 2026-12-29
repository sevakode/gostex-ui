package tv.orbit.shield

import android.content.ComponentName
import android.content.Intent
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only the owner can save and run the reviewed command in Termux. */
internal suspend fun MainActivity.sharePiAccess(file: PiAccessFile): Boolean {
    currentCoroutineContext().ensureActive()
    if (lifecycle.currentState != Lifecycle.State.RESUMED || isFinishing || isDestroyed ||
        !GostexPiTransport.permitted(this)) return false
    // A stream grant lets Termux retain a dependency on our FileProvider. Android can
    // then kill its running installer when GOSTEX stops. Send the short text by value.
    val send = Intent(Intent.ACTION_SEND).apply {
        component = ComponentName("com.termux", "com.termux.filepicker.TermuxFileReceiverActivity")
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, TERMUX_ACCESS_LINE)
        putExtra(Intent.EXTRA_SUBJECT, file.subject)
    }
    return try {
        startActivity(send)
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
