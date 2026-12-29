package tv.orbit.shield

import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Open the Termux save dialog. Only the owner can choose to save and run the file. */
internal suspend fun MainActivity.sharePiAccess(file: PiAccessFile): Boolean = try {
    val uri = withContext(Dispatchers.IO) {
        val directory = File(cacheDir, "pi-access")
        directory.mkdirs()
        // Keep one fixed private path. Only the display name varies between attempts.
        val target = File(directory, "access.txt")
        val pending = File.createTempFile("access", ".tmp", directory)
        try {
            pending.writeText(TERMUX_ACCESS_LINE, Charsets.UTF_8)
            if (!pending.renameTo(target)) throw IOException()
        } finally {
            pending.delete()
        }
        FileProvider.getUriForFile(this@sharePiAccess, "${packageName}.torrserve-installer", target, file.name)
    }
    val send = Intent(Intent.ACTION_SEND).apply {
        component = ComponentName("com.termux", "com.termux.filepicker.TermuxFileReceiverActivity")
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    currentCoroutineContext().ensureActive()
    if (lifecycle.currentState == Lifecycle.State.RESUMED && !isFinishing && !isDestroyed &&
        GostexPiTransport.permitted(this)) {
        startActivity(send)
        true
    } else false
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IOException) {
    false
} catch (_: RuntimeException) {
    false
}
