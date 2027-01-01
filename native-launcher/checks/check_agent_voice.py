"""Exercise the voice controller with deterministic Android speech and lifecycle doubles."""
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import JAVA, COMPILER, ROOT

main = ROOT / "native-launcher/app/src/main"
source = (main / "java/tv/orbit/shield/AgentVoiceInput.kt").read_text()
manifest = ET.parse(main / "AndroidManifest.xml")
android = "{http://schemas.android.com/apk/res/android}"
assert any(node.get(android + "name") == "android.hardware.microphone" and node.get(android + "required") == "false"
           for node in manifest.findall("uses-feature"))
assert any(node.get(android + "name") == "android.permission.RECORD_AUDIO" for node in manifest.findall("uses-permission"))
queries = {node.get(android + "name") for node in manifest.findall("queries/intent/action")}
assert {"android.speech.action.RECOGNIZE_SPEECH", "android.speech.RecognitionService"} <= queries
entries = []
for language in ("", "-en", "-es", "-ru"):
    xml = ET.parse(main / f"res/values{language}/agent_voice.xml")
    entries.append({s.attrib["name"]: (s.text or "").strip() for s in xml.findall("string")})
assert all(e.keys() == entries[0].keys() and all(e.values()) for e in entries)
assert entries[0] == entries[1] and len({e["agent_voice_unavailable"] for e in entries}) == 3
assert "rememberUpdatedState(onText)" in source and "rememberUpdatedState(onError)" in source
assert source.count("generation == input.generation") == 2 and "onDispose" in source
assert not any(x in source for x in ("Log.", "AndroidDiagnostics", "rememberSaveable", "SharedPreferences", "sendMessage("))

stubs = """
package tv.orbit.shield
import kotlin.properties.Delegates
import kotlinx.coroutines.*
var decoded: String? = "Что качается?"
var hold = false
var buffer = floatArrayOf()
object AgentWhisper {
    suspend fun transcribe(assets: Unit, samples: FloatArray, language: String): String? {
        check(language == "es" && samples[0] == 0.5f)
        if (hold) awaitCancellation()
        return decoded
    }
}
suspend fun captureAgentVoice(onReady: () -> Unit, onSpeech: () -> Unit): FloatArray {
    onReady(); onSpeech()
    buffer = floatArrayOf(0.5f)
    return buffer
}
fun <T: Any> mutableStateOf(value: T) = Delegates.observable(value) { _, _, _ -> }
object Looper { fun getMainLooper() = Unit }
var timer: Runnable? = null
class Handler(looper: Unit) {
    fun postDelayed(r: Runnable, ms: Long) { check(ms in 1000L..60000L); timer = r }
    fun removeCallbacks(r: Runnable) { if (timer == r) timer = null }
}
object Manifest { object permission { const val RECORD_AUDIO = 1 } }
object PackageManager { const val PERMISSION_GRANTED = 0 }
object Activity { const val RESULT_OK = -1; const val RESULT_CANCELED = 0 }
class ActivityResult(val resultCode: Int, val data: Intent? = null)
class Lifecycle {
    enum class State { RESUMED, STARTED }
    enum class Event { ON_CREATE, ON_START, ON_RESUME, ON_PAUSE, ON_STOP, ON_DESTROY }
    var currentState = State.RESUMED
}
class MainActivity {
    val assets = Unit
    val lifecycle = Lifecycle()
    var packageManager: String? = "system"
    var allowed = false
    fun checkSelfPermission(p: Int) = if (allowed) 0 else -1
    fun getString(res: Int) = "prompt"
    val resources get() = this
    val configuration get() = this
    val locales = arrayOf(java.util.Locale.forLanguageTag("es-AR"))
}
object RecognizerIntent {
    const val ACTION_RECOGNIZE_SPEECH = 1; const val EXTRA_LANGUAGE_MODEL = 2
    const val LANGUAGE_MODEL_FREE_FORM = 3; const val EXTRA_LANGUAGE = 4
    const val EXTRA_PROMPT = 5; const val EXTRA_MAX_RESULTS = 6; const val EXTRA_PARTIAL_RESULTS = 7
    const val EXTRA_RESULTS = 8; const val RESULT_NETWORK_ERROR = 9
    const val RESULT_NO_MATCH = 10; const val RESULT_AUDIO_ERROR = 11
}
class Intent(action: Int = 1, val text: String? = null) {
    val extras = mutableMapOf<Int, Any>()
    fun putExtra(key: Int, value: Any) = apply { extras[key] = value }
    fun resolveActivity(manager: String?) = manager
    fun getStringArrayListExtra(key: Int) = listOfNotNull(text)
}
class Bundle(val text: String) { fun getStringArrayList(key: Int) = listOf(text) }
interface RecognitionListener {
    fun onResults(results: Bundle?); fun onError(error: Int); fun onReadyForSpeech(params: Bundle?)
    fun onBeginningOfSpeech(); fun onRmsChanged(rmsdB: Float); fun onBufferReceived(buffer: ByteArray?)
    fun onEndOfSpeech(); fun onPartialResults(partialResults: Bundle?); fun onEvent(eventType: Int, params: Bundle?)
}
class SpeechRecognizer {
    companion object {
        const val RESULTS_RECOGNITION = 1; const val ERROR_INSUFFICIENT_PERMISSIONS = 2
        const val ERROR_NETWORK = 3; const val ERROR_NETWORK_TIMEOUT = 4; const val ERROR_AUDIO = 5
        const val ERROR_LANGUAGE_NOT_SUPPORTED = 6; const val ERROR_LANGUAGE_UNAVAILABLE = 7
        const val ERROR_NO_MATCH = 8; const val ERROR_SPEECH_TIMEOUT = 9
        var available = false
        var last: SpeechRecognizer? = null
        fun isRecognitionAvailable(a: MainActivity) = available
        fun createSpeechRecognizer(a: MainActivity) = SpeechRecognizer().also { last = it }
    }
    lateinit var listener: RecognitionListener
    var destroyed = false
    fun setRecognitionListener(l: RecognitionListener) { listener = l }
    fun startListening(request: Intent) { check(request.extras[RecognizerIntent.EXTRA_LANGUAGE] == "es-AR") }
    fun cancel() { listener.onError(ERROR_AUDIO) }
    fun destroy() { destroyed = true }
}
object R { object string {
""" + "".join(f"const val {name} = {index}\n" for index, name in enumerate(entries[0])) + "} }\n"

test = """
fun main() = runBlocking {
    val a = MainActivity()
    val texts = mutableListOf<String>()
    val errors = mutableListOf<Int>()
    val voice = AgentVoiceInput(a, { texts += it }, { errors += it }, this)
    var prompts = 0
    var grants = 0
    fun start(inPanel: Boolean = false) {
        voice.showDialog = { prompts++ }
        voice.askPermission = { grants++ }
        voice.start(if (inPanel) VoiceRoute.SERVICE else VoiceRoute.DIALOG)
    }
    fun pause() { a.lifecycle.currentState = Lifecycle.State.STARTED; voice.lifecycle(Lifecycle.Event.ON_PAUSE) }
    fun resume() { a.lifecycle.currentState = Lifecycle.State.RESUMED; voice.lifecycle(Lifecycle.Event.ON_RESUME) }
    fun result(line: String) = voice.dialogResult(ActivityResult(Activity.RESULT_OK, Intent(text = line)))
    start(); start()
    check(voice.listening && prompts == 1 && grants == 0)
    pause(); check(timer == null); voice.lifecycle(Lifecycle.Event.ON_STOP); result("  abrir  ")
    check(timer == null && texts.isEmpty()); resume(); resume()
    check(texts == listOf("abrir") && timer == null && !voice.listening)
    start(); voice.dialogResult(ActivityResult(Activity.RESULT_CANCELED)); result("late")
    check(errors.isEmpty() && texts.size == 1)
    start(); result(" "); start(); result("a".repeat(1201))
    check(errors == List(2) { R.string.agent_voice_retry } && texts.size == 1)
    start(); pause(); result("stale"); voice.cancel(); resume()
    check(texts.size == 1)
    start(); pause(); check(timer == null); resume(); timer!!.run(); result("late")
    check(texts.size == 1 && !voice.listening && errors.size == 3)
    a.packageManager = null
    start(); check(errors.last() == R.string.agent_voice_unavailable && grants == 0)
    SpeechRecognizer.available = true
    start(); check(grants == 1); voice.permissionResult(false)
    check(errors.last() == R.string.agent_voice_permission)
    start(); pause(); voice.permissionResult(true); voice.cancel(); resume()
    check(SpeechRecognizer.last == null)
    a.packageManager = "system"
    val dialogs = prompts
    start(inPanel = true); pause(); a.allowed = true; voice.permissionResult(true)
    check(prompts == dialogs && timer == null)
    check(SpeechRecognizer.last == null); resume()
    val old = SpeechRecognizer.last!!
    old.listener.onPartialResults(Bundle("partial")); check(texts.size == 1)
    pause(); check(old.destroyed && !voice.listening && timer == null); resume()
    start(inPanel = true); old.listener.onResults(Bundle("late"))
    val active = SpeechRecognizer.last!!
    old.listener.onBeginningOfSpeech(); check(voice.phase == R.string.agent_voice_starting)
    active.listener.onReadyForSpeech(null); check(voice.phase == R.string.agent_voice_prompt)
    active.listener.onBeginningOfSpeech(); check(voice.phase == R.string.agent_voice_hearing)
    active.listener.onEndOfSpeech(); check(voice.phase == R.string.agent_voice_processing)
    active.listener.onResults(Bundle("hecho"))
    check(active.destroyed && texts == listOf("abrir", "hecho") && errors.size == 5)
    start(); check(prompts == dialogs + 1)
    voice.dialogResult(ActivityResult(RecognizerIntent.RESULT_NO_MATCH))
    check(errors.last() == R.string.agent_voice_no_match)
    a.packageManager = null
    start(); timer!!.run()
    check(SpeechRecognizer.last!!.destroyed && !voice.listening && errors.last() == R.string.agent_voice_retry)
    start(); SpeechRecognizer.last!!.listener.onError(SpeechRecognizer.ERROR_NETWORK)
    check(errors.last() == R.string.agent_voice_network)
    start(); SpeechRecognizer.last!!.listener.onError(SpeechRecognizer.ERROR_AUDIO)
    check(errors.last() == R.string.agent_voice_audio)
    start(); SpeechRecognizer.last!!.listener.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
    check(errors.last() == R.string.agent_voice_no_match)
    start(); voice.lifecycle(Lifecycle.Event.ON_DESTROY)
    check(SpeechRecognizer.last!!.destroyed && !voice.listening && grants == 3 && timer == null)
    check(voiceRoute(true, true, null) == VoiceRoute.WHISPER)
    check(voiceRoute(false, true, null) == VoiceRoute.DIALOG)
    check(voiceRoute(true, false, null) == VoiceRoute.DIALOG)
    check(voiceRoute(true, true, false) == VoiceRoute.DIALOG)
    check(voiceRoute(true, true, true) == VoiceRoute.SERVICE)
    SpeechRecognizer.available = false
    a.allowed = false
    voice.askPermission = { grants++ }
    voice.start(VoiceRoute.WHISPER); pause(); check(grants == 4)
    a.allowed = true; voice.permissionResult(true); resume(); yield()
    check(texts.last() == decoded && !voice.listening && buffer.single() == 0f)
    hold = true
    voice.start(VoiceRoute.WHISPER); yield()
    check(voice.phase == R.string.agent_voice_processing)
    pause(); resume(); yield()
    check(!voice.listening && texts.size == 3 && buffer.single() == 0f && timer == null)
    hold = false; decoded = null
    voice.start(VoiceRoute.WHISPER); yield()
    check(errors.last() == R.string.agent_voice_unavailable && texts.size == 3 && buffer.single() == 0f)
    println("PASS automatic routing, overrides, Whisper permission, decode, cancellation and buffer cleanup")
    println("PASS voice dialog, explicit permission, foreground capture, cancel, timeout, stale results and translations")
}
"""

with tempfile.TemporaryDirectory() as folder:
    path = Path(folder)
    script = path / "Test.kt"
    script.write_text(stubs + source[source.index("internal enum class VoiceRoute"):] + test)
    runtime = os.pathsep.join(map(str, [COMPILER[1], COMPILER[4]]))
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", runtime, "-d", path / "out", script], check=True)
    subprocess.run([JAVA, "-cp", os.pathsep.join([str(path / "out"), runtime]), "tv.orbit.shield.TestKt"],
                   check=True, timeout=15)
