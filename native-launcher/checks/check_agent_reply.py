"""Exercise the actual reply controller with a fake lifecycle, settings store and TTS engine."""
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import JAVA, COMPILER, ROOT

main = ROOT / "native-launcher/app/src/main"
source = (main / "java/tv/orbit/shield/AgentVoiceReply.kt").read_text()
android = "{http://schemas.android.com/apk/res/android}"
queries = ET.parse(main / "AndroidManifest.xml").findall("queries/intent/action")
assert any(q.get(android + "name") == "android.intent.action.TTS_SERVICE" for q in queries)
for lang in ("", "-en", "-es", "-ru"):
    strings = ET.parse(main / f"res/values{lang}/agent_reply.xml").findall("string")
    assert {s.get("name") for s in strings if s.text} == {"agent_reply_title", "agent_reply_unavailable"}
assert "onDispose { reply.detach() }" in source
assert not any(x in source for x in ("Log.", "AndroidDiagnostics", "rememberSaveable", "putString(", "http://", "https://"))

stubs = """
package tv.orbit.shield
import java.util.Locale
import kotlin.properties.Delegates
fun <T: Any> mutableStateOf(value: T) = Delegates.observable(value) { _, _, _ -> }
object Looper { fun getMainLooper() = Unit }
var timeout: Runnable? = null
var init: Runnable? = null
class Handler(looper: Unit) {
    fun postDelayed(r: Runnable, ms: Long) { check(ms in 1..10000); timeout = r }
    fun removeCallbacks(r: Runnable) { if (timeout == r) timeout = null }
    fun post(r: Runnable) { init = r }
}
fun interface LifecycleEventObserver { fun onEvent(owner: Unit, event: Lifecycle.Event) }
class Lifecycle {
    enum class Event { ON_CREATE, ON_RESUME, ON_PAUSE, ON_DESTROY }
    var observer: LifecycleEventObserver? = null
    fun addObserver(o: LifecycleEventObserver) { observer = o }
    fun removeObserver(o: LifecycleEventObserver) { check(observer == o); observer = null }
    fun event(e: Event) { observer!!.onEvent(Unit, e) }
}
class SharedPreferences {
    fun interface OnSharedPreferenceChangeListener { fun onChange(prefs: SharedPreferences, key: String?) }
    var listener: OnSharedPreferenceChangeListener? = null
    var value: Any? = "bad type"
    fun registerOnSharedPreferenceChangeListener(l: OnSharedPreferenceChangeListener) { listener = l }
    fun unregisterOnSharedPreferenceChangeListener(l: OnSharedPreferenceChangeListener) { check(listener == l); listener = null }
    fun readBooleanOrDefault(k: String, fallback: Boolean) = value as? Boolean ?: fallback
    fun edit() = this
    fun putBoolean(k: String, v: Boolean) = apply { value = v }
    fun apply() { listener!!.onChange(this, VOICE_REPLY) }
}
class MainActivity {
    val prefs = SharedPreferences()
    val lifecycle = Lifecycle()
    fun getSharedPreferences(name: String, mode: Int) = prefs.also { check(name == "orbit") }
    val applicationContext get() = this
    val resources get() = this
    val configuration get() = this
    val locales = arrayOf(Locale.forLanguageTag("es-AR"))
}
data class Voice(val locale: Locale, val isNetworkConnectionRequired: Boolean, val quality: Int,
                 val features: Set<String>? = emptySet())
class TextToSpeech(context: MainActivity, callback: (Int) -> Unit) {
    object Engine { const val KEY_FEATURE_NOT_INSTALLED = "missing" }
    companion object {
        const val SUCCESS = 0
        const val QUEUE_FLUSH = 1
        val spoken = mutableListOf<String>()
        var installed = setOf<Voice>()
        var last: TextToSpeech? = null
    }
    var current: Voice? = null
    val voice get() = current
    val voices get() = installed
    var closed = false
    var stopped = false
    init { last = this; callback(SUCCESS) }
    fun setVoice(v: Voice): Int { check(!v.isNetworkConnectionRequired); current = v; return SUCCESS }
    fun speak(line: String, mode: Int, params: Any?, id: String): Int {
        check(!closed && mode == QUEUE_FLUSH); spoken += line; return SUCCESS
    }
    fun stop() { stopped = true }
    fun shutdown() { check(stopped); closed = true }
}
"""

test = """
fun main() {
    val a = MainActivity()
    val local = Voice(a.locales[0], false, 5)
    val network = local.copy(isNetworkConnectionRequired = true, quality = 100)
    val missing = local.copy(features = setOf("missing"))
    val other = local.copy(locale = Locale.ENGLISH)
    TextToSpeech.installed = setOf(network, missing, other)
    val reply = AgentVoiceReply(a)
    val spoken = TextToSpeech.spoken
    fun resume() = a.lifecycle.event(Lifecycle.Event.ON_RESUME)
    fun pause() = a.lifecycle.event(Lifecycle.Event.ON_PAUSE)
    reply.attach(); resume(); reply.speak("ignored")
    check(!reply.enabled && TextToSpeech.last == null)
    reply.toggle(); reply.speak("sin voz"); init!!.run()
    check(reply.enabled && reply.unavailable && spoken.isEmpty() && TextToSpeech.last!!.closed)
    reply.toggle()
    TextToSpeech.installed += setOf(local, local.copy(locale = Locale.forLanguageTag("es"), quality = 20))
    reply.toggle(); reply.speak("  Listo  "); init!!.run()
    check(TextToSpeech.last!!.voice == local && spoken == listOf("Listo") && timeout == null)
    listOf("", "https://example.org/", "example.org", "пример.рф", "192.168.0.1", "a@b.com", "•••",
           "sk-test", "API_KEY abc", "Bearer abc", "КЛЮЧ abc", "clave abc", "123456",
           "a".repeat(32), "a ".repeat(200) + "https://example.org").forEach { reply.speak(it) }
    check(spoken.size == 1) { spoken.toString() }
    reply.speak("Загрузка 17 %, 3,5 МБ/с")
    reply.speak("datos ".repeat(200)); check(spoken.size == 3 && spoken.last().length in 230..240)
    pause(); check(TextToSpeech.last!!.closed)
    reply.speak("background"); resume(); reply.speak("old"); val late = init!!
    pause(); resume(); reply.speak("stop before ready"); reply.stop(); late.run(); init!!.run()
    check(spoken.size == 3)
    TextToSpeech.last!!.current = network; reply.speak("engine changed")
    check(reply.unavailable && spoken.size == 3)
    pause(); resume(); reply.speak("timeout"); timeout!!.run(); init!!.run()
    check(reply.unavailable && spoken.size == 3)
    a.prefs.value = null; a.prefs.listener!!.onChange(a.prefs, null)
    check(!reply.enabled)
    reply.toggle(); reply.speak("leaving"); reply.detach(); init!!.run()
    check(TextToSpeech.last!!.closed && spoken.size == 3 && a.prefs.listener == null && a.lifecycle.observer == null)
    println("PASS reply opt-in, offline language, privacy filter, length, lifecycle, delayed callback and timeout")
}
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder)
    script = path / "Test.kt"
    setting = next(s for s in source.splitlines() if s.startswith("private const val VOICE_REPLY ="))
    script.write_text(stubs + setting + "\n" + source[source.index("internal class AgentVoiceReply("):] + test)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", COMPILER[1], "-d", path / "out", script], check=True)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, [path / "out", COMPILER[1]])), "tv.orbit.shield.TestKt"], check=True)
