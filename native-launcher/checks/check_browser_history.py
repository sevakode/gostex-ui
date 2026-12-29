"""Exercise browser history and the one-use navigation handoff between layouts.

SharedPreferences persistence, WebView callbacks, dialogs and TV focus are device checks.
"""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
from kotlin_toolchain import ROOT, JAVA, COMPILER as compiler, jar as gradle_jar

SOURCE = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield/TvBrowserHistory.kt'
source = SOURCE.read_text()
codec = source[source.index('internal data class BrowserVisit'):source.index('/** Settings rows for the system group')]

# Both sources of automatic navigation must suppress quick downloads before WebView starts.
activity = SOURCE.with_name('TvBrowserActivity.kt').read_text()
restore = activity[activity.index('currentUrl = restored ?: reopened'):activity.index('if (draft != null)')]
assert 'navigation.take(restored)' in restore and 'openPage(it, automatic = true, stack = stack)' in restore
opening = activity[activity.index('private fun openPage('):activity.index('private fun createPage(')]
assert opening.index('reopenedWithoutGesture = automatic') < opening.index('web.restoreState(stack)') < opening.index('web.loadUrl(url)')
destroy = activity[activity.index('override fun onDestroy()'):activity.index('private fun releasePage(')]
assert destroy.index('isChangingConfigurations && !isFinishing') < destroy.index('navigation.capture(') < destroy.index('releasePage()')
assert 'visited != null && visited != restoredPage' in activity
assert 'allowQuick = !reopenedWithoutGesture' in activity
assert 'if (request.isForMainFrame && request.hasGesture()) reopenedWithoutGesture = false' in activity
navigation = activity[activity.index('private class BrowserNavigation'):activity.index('internal class TvBrowserActivity')]

CHECKS = '''package tv.orbit.shield
class Context {
    companion object { const val MODE_PRIVATE = 0 }
    private val files = mutableMapOf<String, Preferences>()
    fun getSharedPreferences(name: String, mode: Int): Preferences {
        check(mode == MODE_PRIVATE)
        return files.getOrPut(name) { Preferences() }
    }
}

class Preferences {
    val values = mutableMapOf<String, Any>()
    fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
    fun getString(key: String, default: String?) = values[key] as? String ?: default
    fun contains(key: String) = key in values
    fun edit() = this
    fun putBoolean(key: String, value: Boolean) = apply { values[key] = value }
    fun putString(key: String, value: String) = apply { values[key] = value }
    fun remove(key: String) = apply { values.remove(key) }
    fun clear() = apply { values.clear() }
    fun apply() {}
}

object TvBrowserOptions {
    fun webUrl(url: String) = url.takeIf { it.startsWith("https://") }
}

open class ViewModel
class Bundle(var bytes: Int = 0)
class Parcel {
    companion object {
        var active = 0
        fun obtain() = Parcel().also { active++ }
    }
    private var bytes = 0
    fun writeBundle(state: Bundle) { bytes = state.bytes; require(bytes >= 0) }
    fun dataSize() = bytes
    fun recycle() { active-- }
}
class Item(val url: String?)
class History(private val urls: List<String?>, private val index: Int) {
    val size get() = urls.size
    val currentItem get() = getItemAtIndex(index)
    fun getItemAtIndex(i: Int) = urls.getOrNull(i)?.let(::Item)
}
class WebView(private val history: History?, private val bytes: Int = 512) {
    fun saveState(state: Bundle): History? { state.bytes = bytes; return history }
}

private fun checkNavigation() {
    val a = "https://test.example/a"
    val b = "https://test.example/b"
    val c = "https://test.example/c"
    val stack = History(listOf(a, b, c), 1)
    val navigation = BrowserNavigation()
    navigation.capture(WebView(stack), b)
    check(navigation.take(b)?.bytes == 512 && navigation.take(b) == null)
    navigation.capture(WebView(stack), b)
    check(navigation.take(a) == null && navigation.take(b) == null)
    navigation.capture(WebView(stack), c) // Submitted before the page committed.
    check(navigation.take(c) == null)
    for (bad in listOf(WebView(null), WebView(History(listOf(a), 2)),
            WebView(History(listOf(b, "file:///private"), 0)),
            WebView(History(List(BrowserHistoryCodec.MAX_ENTRIES + 1) { b }, 1)),
            WebView(stack, 1024 * 1024 + 1), WebView(stack, -1))) {
        navigation.capture(WebView(stack), b)
        navigation.capture(bad, b)
        check(navigation.take(b) == null && Parcel.active == 0)
    }
}

private fun checkRestore() = with(TvBrowserHistory) {
    val both = mapOf(ENABLED to true, REOPEN_LAST to true)
    val page = "https://restore.example/"
    fun verify(before: Map<String, Boolean?>, after: Map<String, Boolean>, cleared: Boolean) {
        val context = Context()
        val prefs = context.getSharedPreferences("orbit", Context.MODE_PRIVATE).values
        prefs.putAll(both)
        record(context, page, "Saved")
        rememberPage(context, page)
        val visits = list(context)
        check(visits.single().url == page && lastPage(context) == page)
        // Simulate a stale page from an earlier installation and an import bypassing the UI setters.
        prefs.clear()
        before.forEach { (key, value) -> if (value != null) prefs[key] = value }
        prefs.putAll(after)
        val restored = prefs.toMap()
        onSettingsRestored(context, before, after)
        check(prefs == restored && list(context) == visits)
        // Re-enable before reading: lastPage itself also forgets a page when disabled.
        prefs.putAll(both)
        check(lastPage(context) == if (cleared) null else page)
    }
    verify(both, both, false)
    verify(both, mapOf("clock.visible" to false), false)
    verify(emptyMap(), emptyMap(), false)
    for ((key, default) in mapOf(ENABLED to true, REOPEN_LAST to false)) {
        verify(both, both + (key to false), true)
        verify(both + (key to false), both, true)
        verify(mapOf(key to false), mapOf(key to false), false)
        verify(mapOf(key to false), mapOf(key to true), true)
        verify(mapOf(key to true), mapOf(key to false), true)
        verify(mapOf(key to null), mapOf(key to default), false)
        verify(emptyMap(), mapOf(key to !default), true)
    }
    println("PASS: full and partial restores clear only the last page on browser switch changes")
}

fun main() {
    checkNavigation()
    checkRestore()
    val valid: (String) -> String? = { if (it.startsWith("https://") || it.startsWith("http://")) it else null }
    var visits = emptyList<BrowserVisit>()
    visits = BrowserHistoryCodec.record(visits, "https://a.example/", "A", 1)
    visits = BrowserHistoryCodec.record(visits, "https://b.example/", " B\\u0007 ", 2)
    check(visits.map { it.url } == listOf("https://b.example/", "https://a.example/"))
    check(visits.first().title == "B")
    // A repeat visit moves up and keeps the known title when the new one is blank.
    visits = BrowserHistoryCodec.record(visits, "https://a.example/", "", 3)
    check(visits.map { it.url } == listOf("https://a.example/", "https://b.example/") && visits.first().title == "A")
    check(BrowserHistoryCodec.retitle(visits, "https://a.example/", "New").first().title == "New")
    check(BrowserHistoryCodec.retitle(visits, "https://a.example/", "  ").first().title == "A")
    check(BrowserHistoryCodec.remove(visits, "https://a.example/").map { it.url } == listOf("https://b.example/"))
    // Encode/decode round trip and filtering of malformed, duplicate and invalid entries.
    check(BrowserHistoryCodec.decode(BrowserHistoryCodec.encode(visits), valid) == visits)
    val raw = """[{"url":"https://x.example/","title":"X","time":5},{"url":"https://x.example/","title":"dup","time":4},
        {"url":"javascript:alert(1)","title":"bad","time":3},{"url":"https://y.example/","time":0},7,null,
        {"url":"https://z.example/","title":"Z","time":2}]"""
    check(BrowserHistoryCodec.decode(raw, valid).map { it.url } == listOf("https://x.example/", "https://z.example/"))
    check(BrowserHistoryCodec.decode("not json", valid).isEmpty() && BrowserHistoryCodec.decode(null, valid).isEmpty())
    // Desktop agent: Android/mobile markers removed from the device agent; unknown agents use a desktop fallback.
    val tv = "Mozilla/5.0 (Linux; Android 11; SHIELD Android TV Build/RQ1A.210105.003; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/120.0.6099.230 Mobile Safari/537.36"
    check(BrowserUserAgent.desktop(tv) == "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.230 Safari/537.36")
    val noMobile = "Mozilla/5.0 (Linux; Android 9; SHIELD Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/118.0 Safari/537.36"
    check(BrowserUserAgent.desktop(noMobile) == "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/118.0 Safari/537.36")
    for (odd in listOf(null, "", "Dalvik/2.1.0", "Mozilla/5.0 (Linux; Android 11) Android-Extra\u0007")) {
        val agent = BrowserUserAgent.desktop(odd)
        check("Android" !in agent && agent.startsWith("Mozilla/5.0 (X11; Linux x86_64)") && agent.none(Char::isISOControl)) { agent }
    }
    // The cap keeps the newest entries.
    var many = emptyList<BrowserVisit>()
    for (i in 1..(BrowserHistoryCodec.MAX_ENTRIES + 20)) many = BrowserHistoryCodec.record(many, "https://p$i.example/", "P$i", i.toLong())
    check(many.size == BrowserHistoryCodec.MAX_ENTRIES && many.first().url == "https://p${BrowserHistoryCodec.MAX_ENTRIES + 20}.example/")
    check(BrowserHistoryCodec.record(emptyList(), "https://t.example/", "t".repeat(1000), 1).first().title.length == 300)
    // Search: every word in the title or address, case-insensitive; blank query keeps all.
    val search = listOf(BrowserVisit("https://rutracker.org/forum", "Форум Кино", 1), BrowserVisit("https://news.example/", "News", 2))
    check(BrowserHistoryCodec.search(search, "кино RUTRACKER").map { it.title } == listOf("Форум Кино"))
    check(BrowserHistoryCodec.search(search, "news missing").isEmpty())
    check(BrowserHistoryCodec.search(search, "   ") == search)
    println("PASS: one-use window navigation, browser history order, caps, malformed data, search and desktop agent")
}
'''

local_json = ROOT / '.tools/native/test-json/json-20240303.jar'
json_jar = (Path(os.environ['PORTABLE_TEST_JSON_JAR']) if os.environ.get('PORTABLE_TEST_JSON_JAR')
            else local_json if local_json.is_file() else gradle_jar('org.json', 'json', '20180813'))
verified_json = {
    '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed',
    '518080049ba83181914419d11a25d9bc9833a2d729b6a6e7469fa52851356da8',
}
if not json_jar.is_file() or hashlib.sha256(json_jar.read_bytes()).hexdigest() not in verified_json:
    raise SystemExit('Provide a verified org.json 20180813 or 20240303 test jar in PORTABLE_TEST_JSON_JAR')
classpath = ':'.join(map(str, [compiler[1], compiler[-1], json_jar]))
with tempfile.TemporaryDirectory(prefix='gostex-browser-history-') as folder:
    temporary = Path(folder)
    (temporary / 'Codec.kt').write_text('package tv.orbit.shield\nimport org.json.JSONArray\nimport org.json.JSONObject\n' + codec)
    (temporary / 'Checks.kt').write_text(CHECKS + navigation)
    classes = temporary / 'classes'
    subprocess.run([str(JAVA), '-cp', ':'.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', classpath, '-d', str(classes),
                    str(temporary / 'Codec.kt'), str(temporary / 'Checks.kt')], check=True)
    subprocess.run([str(JAVA), '-cp', f'{classes}:{classpath}', 'tv.orbit.shield.ChecksKt'], check=True)
