package tv.orbit.shield

import android.content.res.AssetManager
import androidx.annotation.Keep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

// One decoder at a time, even if the drawer is reopened while native work stops.
// Only the installed, signed APK supplies the model and JNI library.
@Keep
internal object AgentWhisper {
    private val lock = Mutex()
    private var nextId = 0L
    private external fun decode(assets: AssetManager, samples: FloatArray, language: String, id: Long): ByteArray?
    private external fun cancel(id: Long)

    suspend fun transcribe(assets: AssetManager, samples: FloatArray, language: String): String? =
        withContext(Dispatchers.Default) {
            lock.withLock {
                System.loadLibrary("gostex_whisper")
                val id = ++nextId
                suspendCancellableCoroutine { waiter ->
                    waiter.invokeOnCancellation { cancel(id) }
                    val bytes = decode(assets, samples, language, id)
                    try {
                        waiter.resume(bytes?.decodeToString(throwOnInvalidSequence = true)?.trim())
                    } finally {
                        bytes?.fill(0)
                    }
                }
            }
        }
}
