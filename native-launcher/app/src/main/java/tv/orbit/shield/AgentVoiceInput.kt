package tv.orbit.shield

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun rememberAgentVoiceInput(
    activity: MainActivity,
    onText: (String) -> Unit,
    onError: (Int) -> Unit,
): AgentVoiceInput {
    val text by rememberUpdatedState(onText)
    val error by rememberUpdatedState(onError)
    val scope = rememberCoroutineScope()
    val input = remember(activity) { AgentVoiceInput(activity, { text(it) }, { error(it) }, scope) }

    // A late result from a dismissed dialog must never become the next command.
    val generation = input.generation
    key(input, generation) {
        val dialog = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (generation == input.generation) input.dialogResult(it)
        }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (generation == input.generation) input.permissionResult(it)
        }
        SideEffect {
            input.showDialog = { dialog.launch(it) }
            input.askPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) }
        }
    }
    DisposableEffect(input) {
        val observer = LifecycleEventObserver { _, event -> input.lifecycle(event) }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            input.cancel()
        }
    }
    return input
}

internal enum class VoiceRoute { WHISPER, DIALOG, SERVICE }

// rc.4 saved a Boolean only when the user changed the Android input setting.
// Missing means automatic. Neither a remembered API key nor an installed
// Termux is a connection if the current provider selection is invalid.
internal fun voiceRoute(connected: Boolean, bundled: Boolean, inPanel: Boolean?): VoiceRoute = when {
    inPanel == true -> VoiceRoute.SERVICE
    inPanel == false -> VoiceRoute.DIALOG
    connected && bundled -> VoiceRoute.WHISPER
    else -> VoiceRoute.DIALOG
}

internal class AgentVoiceInput(
    private val activity: MainActivity,
    private val onText: (String) -> Unit,
    private val onError: (Int) -> Unit,
    private val scope: CoroutineScope,
) {
    var listening by mutableStateOf(false)
        private set
    var phase by mutableStateOf(R.string.agent_voice_starting)
        private set
    internal var generation by mutableStateOf(0)
        private set
    internal var showDialog: ((Intent) -> Unit)? = null
    internal var askPermission: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { fail(R.string.agent_voice_retry) }
    private var microphone: SpeechRecognizer? = null
    private var capture: Job? = null
    private var route = VoiceRoute.DIALOG
    private var pending: (() -> Unit)? = null
    private val foreground get() = activity.lifecycle.currentState == Lifecycle.State.RESUMED

    private fun request() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, activity.resources.configuration.locales[0].toLanguageTag())
        .putExtra(RecognizerIntent.EXTRA_PROMPT, activity.getString(R.string.agent_voice_prompt))
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)

    fun start(selected: VoiceRoute = VoiceRoute.DIALOG) {
        if (listening || !foreground) return
        route = selected
        phase = R.string.agent_voice_starting
        listening = true
        handler.postDelayed(timeout, 45_000L)
        // An external TV dialog can wait for a second button press. Let users
        // start a recognition session directly from the drawer instead.
        if (selected == VoiceRoute.DIALOG) {
            try {
                val launch = showDialog
                val intent = request()
                if (launch != null && intent.resolveActivity(activity.packageManager) != null) {
                    launch(intent)
                    return
                }
            } catch (_: RuntimeException) {
                // A TV may advertise a handler that is disabled for the current user.
            }
        }
        try {
            when {
                route != VoiceRoute.WHISPER && !SpeechRecognizer.isRecognitionAvailable(activity) ->
                    fail(R.string.agent_voice_unavailable)
                hasPermission() -> listen()
                else -> askPermission?.invoke() ?: fail(R.string.agent_voice_permission)
            }
        } catch (_: RuntimeException) {
            fail(R.string.agent_voice_unavailable)
        }
    }

    fun cancel() {
        if (!listening) return
        listening = false
        pending = null
        handler.removeCallbacks(timeout)
        generation++
        showDialog = null
        askPermission = null
        capture?.cancel()
        capture = null
        val active = microphone ?: return
        microphone = null
        runCatching { active.cancel() }
        runCatching { active.destroy() }
    }

    internal fun lifecycle(event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                val action = pending
                pending = null
                if (listening && action != null) action()
                else if (listening && microphone == null && capture == null) {
                    handler.removeCallbacks(timeout)
                    handler.postDelayed(timeout, 45_000L)
                }
            }
            // Don't time out the owner while Android is showing its prompt.
            // A microphone owned by the launcher must stop in the background.
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                if (microphone != null || capture != null) cancel() else handler.removeCallbacks(timeout)
            }
            Lifecycle.Event.ON_DESTROY -> cancel()
            else -> Unit
        }
    }

    private fun whenResumed(action: () -> Unit) {
        if (!listening) return
        if (foreground) action() else pending = action
    }

    internal fun dialogResult(result: ActivityResult) {
        if (result.resultCode == Activity.RESULT_CANCELED) return cancel()
        val phrase = runCatching { result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() }.getOrNull()
        whenResumed {
            when (result.resultCode) {
                Activity.RESULT_OK -> finish(phrase)
                RecognizerIntent.RESULT_NETWORK_ERROR -> fail(R.string.agent_voice_network)
                RecognizerIntent.RESULT_NO_MATCH -> fail(R.string.agent_voice_no_match)
                RecognizerIntent.RESULT_AUDIO_ERROR -> fail(R.string.agent_voice_audio)
                else -> fail(R.string.agent_voice_retry)
            }
        }
    }

    private fun hasPermission() =
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    internal fun permissionResult(granted: Boolean) = whenResumed {
        if (granted) listen() else fail(R.string.agent_voice_permission)
    }

    private fun listen() {
        if (!foreground || !hasPermission()) return fail(R.string.agent_voice_permission)
        handler.removeCallbacks(timeout)
        if (route == VoiceRoute.WHISPER) {
            handler.postDelayed(timeout, 45_000L)
            val attempt = generation
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val samples = captureAgentVoice(
                        onReady = { phase = R.string.agent_voice_prompt },
                        onSpeech = { phase = R.string.agent_voice_hearing },
                    )
                    if (samples.isEmpty()) return@launch fail(R.string.agent_voice_no_match)
                    phase = R.string.agent_voice_processing
                    val result = try {
                        AgentWhisper.transcribe(activity.assets, samples, activity.resources.configuration.locales[0].language)
                    } finally {
                        samples.fill(0f)
                    }
                    if (attempt != generation) return@launch
                    when {
                        result == null -> fail(R.string.agent_voice_unavailable)
                        result.isEmpty() -> fail(R.string.agent_voice_no_match)
                        else -> finish(result)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: LinkageError) {
                    if (attempt == generation) fail(R.string.agent_voice_unavailable)
                } catch (_: Exception) {
                    if (attempt == generation) fail(R.string.agent_voice_audio)
                }
            }
            capture = job
            job.start()
            return
        }
        handler.postDelayed(timeout, 20_000L)
        try {
            val service = SpeechRecognizer.createSpeechRecognizer(activity)
            microphone = service
            service.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    if (microphone !== service) return
                    finish(runCatching { results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() }.getOrNull())
                }

                override fun onError(error: Int) {
                    if (microphone !== service) return
                    fail(when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.agent_voice_permission
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> R.string.agent_voice_network
                        SpeechRecognizer.ERROR_AUDIO -> R.string.agent_voice_audio
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> R.string.agent_voice_no_match
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.agent_voice_unavailable
                        else -> R.string.agent_voice_retry
                    })
                }

                override fun onReadyForSpeech(params: Bundle?) {
                    if (microphone === service) phase = R.string.agent_voice_prompt
                }
                override fun onBeginningOfSpeech() {
                    if (microphone === service) phase = R.string.agent_voice_hearing
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    if (microphone === service) phase = R.string.agent_voice_processing
                }
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            service.startListening(request())
        } catch (_: SecurityException) {
            fail(R.string.agent_voice_permission)
        } catch (_: RuntimeException) {
            fail(R.string.agent_voice_unavailable)
        }
    }

    private fun finish(phrase: String?) {
        val text = phrase?.trim().orEmpty()
        // Match the typed command limit. Never execute a truncated command.
        if (text.length !in 1..1200) return fail(R.string.agent_voice_retry)
        cancel()
        if (foreground) onText(text)
    }

    private fun fail(message: Int) {
        if (!listening) return
        cancel()
        if (foreground) onError(message)
    }
}
