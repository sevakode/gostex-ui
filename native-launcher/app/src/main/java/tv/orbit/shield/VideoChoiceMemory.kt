package tv.orbit.shield

import android.app.Application
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel

/** Immutable descriptions only. The replacement window supplies all callbacks. */
internal sealed interface VideoChoiceSource {
    fun reopen(owner: ComponentActivity)
}

internal class VideoChoiceState(val source: VideoChoiceSource) {
    var rememberDefault = false
    var waitingForInstall = false
}

/** No saved-state handle. The document reservation belongs to this process and keeps
 * its original expiry, including when the writer finishes or renames the file. */
internal class VideoChoiceMemory(private val app: Application) : ViewModel() {
    private var choice: VideoChoiceState? = null
    private var document: Uri? = null

    fun hold(state: VideoChoiceState, uri: Uri?) {
        discard()
        choice = state
        document = uri?.takeIf { it.scheme == "content" }
    }

    fun take(): VideoChoiceState? = choice.also { choice = null }

    fun handedOff() { document = null }

    fun discard() {
        choice = null
        document?.let { TorrGrowingVideo.close(app, it) }
        document = null
    }

    override fun onCleared() = discard()
}
