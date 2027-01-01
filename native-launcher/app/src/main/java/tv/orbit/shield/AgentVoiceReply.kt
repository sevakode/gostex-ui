package tv.orbit.shield

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.Locale

private const val VOICE_REPLY = "agent.voiceReply"

@Composable
internal fun rememberAgentVoiceReply(activity: MainActivity): AgentVoiceReply {
    val reply = remember(activity) { AgentVoiceReply(activity) }
    DisposableEffect(reply) {
        reply.attach()
        onDispose { reply.detach() }
    }
    return reply
}

@Composable
internal fun AgentReplySetting(reply: AgentVoiceReply) {
    val state = when {
        !reply.enabled -> R.string.disabled
        reply.unavailable -> R.string.agent_reply_unavailable
        else -> R.string.enabled
    }
    SettingRow(tr(R.string.agent_reply_title), tr(state), leadingIcon = CompactIcon.Music,
        isSelected = reply.enabled, trailing = if (reply.enabled) "✓" else "", onClick = reply::toggle)
}

internal class AgentVoiceReply(private val activity: MainActivity) {
    private val prefs = activity.getSharedPreferences("orbit", 0)
    private val main = Handler(Looper.getMainLooper())
    private val locale get() = activity.resources.configuration.locales[0]
    var enabled by mutableStateOf(prefs.readBooleanOrDefault(VOICE_REPLY, false))
        private set
    var unavailable by mutableStateOf(false)
        private set
    private var engine: TextToSpeech? = null
    private var voice: Voice? = null
    private var pending: String? = null
    private var generation = 0
    private var resumed = false
    private val deadline = Runnable { fail() }
    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                resumed = true
                refresh()
            }
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_DESTROY -> {
                resumed = false
                release()
            }
            else -> Unit
        }
    }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == VOICE_REPLY || key == null) refresh()
    }

    internal fun attach() {
        prefs.registerOnSharedPreferenceChangeListener(listener)
        activity.lifecycle.addObserver(observer)
        refresh()
    }

    internal fun detach() {
        activity.lifecycle.removeObserver(observer)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        resumed = false
        release()
    }

    internal fun toggle() {
        prefs.edit().putBoolean(VOICE_REPLY, !enabled).apply()
    }

    private fun refresh() {
        enabled = prefs.readBooleanOrDefault(VOICE_REPLY, false)
        if (!enabled || !resumed) return release()
        if (engine != null) return
        unavailable = false
        val attempt = ++generation
        main.postDelayed(deadline, 6_000L)
        try {
            engine = TextToSpeech(activity.applicationContext) { status ->
                // Even a synchronous initialization failure must run after construction.
                main.post { if (attempt == generation) initialized(status) }
            }
        } catch (_: RuntimeException) {
            fail()
        }
    }

    private fun initialized(status: Int) {
        main.removeCallbacks(deadline)
        val tts = engine ?: return fail()
        if (status != TextToSpeech.SUCCESS) return fail()
        voice = runCatching {
            val local = localReplyVoice(tts.voices.orEmpty(), locale) ?: return@runCatching null
            local.takeIf { tts.setVoice(it) == TextToSpeech.SUCCESS && tts.voice == it }
        }.getOrNull() ?: return fail()
        val text = pending
        pending = null
        if (text != null) speak(text)
    }

    // Called only for an explicit, completed reply. No history or live progress is observed.
    fun speak(text: String) {
        if (!enabled || !resumed || unavailable) return
        val line = spokenReply(text) ?: return
        val tts = engine ?: return
        val local = voice
        if (local == null) {
            pending = line
            return
        }
        val accepted = runCatching {
            tts.voice == local && local.locale.language == locale.language &&
                tts.speak(line, TextToSpeech.QUEUE_FLUSH, null, "agent-reply") == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!accepted) fail()
    }

    fun stop() {
        pending = null
        runCatching { engine?.stop() }
    }

    private fun fail() {
        unavailable = true
        release()
    }

    private fun release() {
        generation++
        main.removeCallbacks(deadline)
        stop()
        runCatching { engine?.shutdown() }
        engine = null
        voice = null
    }
}

private fun localReplyVoice(voices: Set<Voice>, locale: Locale): Voice? = voices.asSequence()
    .filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired &&
        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
    .maxWithOrNull(compareBy<Voice> { it.locale == locale }.thenBy { it.quality })

// Skip the whole answer if it may contain a link, a credential or an account code.
private val privateReply = Regex(
    """://|www\.|@|\bmagnet:|[\p{L}\d-]{1,63}\.[\p{L}]{2,}|\b(?:\d{1,3}\.){3}\d{1,3}\b|""" +
        """(?<![\p{L}\d])(?:sk-|gh[pousr]_|AIza|Bearer\b|api[ _-]?key|password|token|secret|парол|ключ|токен|contraseña|clave)|""" +
        """[A-Za-z0-9_+/=-]{24,}|\b\d{6,}\b|•••""",
    RegexOption.IGNORE_CASE,
)

private fun spokenReply(text: String): String? {
    val line = text.trim()
    if (line.isEmpty() || line.length > 8_192 || privateReply.containsMatchIn(line)) return null
    if (line.length <= 240) return line
    val cut = line.take(240).indexOfLast { it.isWhitespace() }
    return if (cut > 0) line.take(cut).trimEnd() else null
}
