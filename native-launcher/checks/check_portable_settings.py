"""Synthetic tests for the portable settings codec; never touches device preferences."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from kotlin_toolchain import ROOT, JAVA, COMPILER, jar as gradle_jar

local_json = ROOT / '.tools/native/test-json/json-20240303.jar'
jar = (Path(os.environ['PORTABLE_TEST_JSON_JAR']) if os.environ.get('PORTABLE_TEST_JSON_JAR')
       else local_json if local_json.is_file() else gradle_jar('org.json', 'json', '20180813'))
verified_json = {
    '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed',
    '518080049ba83181914419d11a25d9bc9833a2d729b6a6e7469fa52851356da8',
}
if not jar.is_file() or hashlib.sha256(jar.read_bytes()).hexdigest() not in verified_json:
    raise SystemExit('Provide a verified org.json 20180813 or 20240303 test jar in PORTABLE_TEST_JSON_JAR')
sources = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'

# Keep the wire names explicit and check them against the Android preference owners.
boolean_keys = {
    'MediaScreen.kt': ['media.tabVisible', 'media.autoCover'],
    'TorrentArtwork.kt': ['downloads.autoCover'],
    'DownloadsNavigation.kt': ['downloads.tabVisible'],
    'BatteryStatus.kt': ['status.batteryVisible'],
    'LibraryOptions.kt': ['library.androidGamesVisible'],
    'TorrPlaybackPreferences.kt': [
        'movies.torrent.autoPlay', 'movies.torrent.autoNext',
        'movies.video.restartNearEnd', 'movies.video.softwareWhileDownloading',
        'movies.video.recoverWhileDownloading',
    ],
}
for filename, keys in {**boolean_keys, 'TvBrowserOptions.kt': ['browser.searchProvider']}.items():
    declared = re.findall(r'\bconst\s+val\s+\w+\s*=\s*"([^"]+)"', (sources / filename).read_text())
    for key in keys:
        if key not in declared:
            raise SystemExit(f'{filename} no longer declares {key}')

checks = r'''package tv.orbit.shield
import org.json.JSONObject
fun main() {
    var count = 0
    fun ok(value: Boolean, label: String) { check(value) { label }; count++ }
    val prefs = mapOf<String, Any>("language" to "ru", "clock.zones" to "[\"Asia/Tokyo\",\"Europe/Madrid\"]",
        "clock.visible" to false, "library.groupVersions" to false, "art.holdSeconds" to 30, "art.speed" to "future-choice",
        "video.visible" to setOf("tv.example", "missing.app"),
        "apps.catalogOrder" to "[\"future.app\",\"com.brouken.player\"]", "apps.catalogHidden" to setOf("future.hidden", "me.magnum.melonds"), "home.shelves.visible" to emptySet<String>(),
        "browser.historyEnabled" to false, "browser.textZoom" to 150, "browser.desktopSites" to true, "browser.reopenLast" to true, "orbit.browserHistory.entries" to "[]",
        "covers.steamgriddbKey" to "secret", "grafana.url" to "https://private.example", "library.uri" to "content://private")
    val captured = PortableSettingsCodec.capture(prefs)
    ok(captured.size == 14, "only reviewed fields captured")
    ok(captured["browser.historyEnabled"] == false && captured["browser.textZoom"] == 150, "browser choices carried, history entries not")
    val encoded = PortableSettingsCodec.encode(captured)
    ok(!encoded.contains("secret") && !encoded.contains("private"), "sensitive keys excluded")
    ok(PortableSettingsCodec.decode(encoded) == captured, "round trip choices, empty set and missing apps")
    ok(PortableSettingsCodec.decode(PortableSettingsCodec.encode(emptyMap())).isEmpty(), "absent settings remain absent")
    ok(captured["art.speed"] == "future-choice", "unknown choices are preserved")
    fun reject(change: (JSONObject) -> Unit): Boolean { val root = JSONObject(encoded); change(root); return runCatching { PortableSettingsCodec.decode(root.toString()) }.isFailure }
    val toggles = listOf(@BOOLEAN_KEYS@)
    val old = PortableSettingsCodec.decode("""{"version":1,"values":{"clock.visible":false,"art.speed":"future-choice"}}""")
    ok(old == mapOf("clock.visible" to false, "art.speed" to "future-choice"), "old backups supply no new defaults")
    val recovery = "movies.video.recoverWhileDownloading"
    val software = "movies.video.softwareWhileDownloading"
    val previous = PortableSettingsCodec.decode("""{"version":1,"values":{"movies.video.softwareWhileDownloading":true}}""")
    for (enabled in listOf(false, true)) {
        val choice = mapOf(recovery to enabled, software to !enabled)
        val restored = PortableSettingsCodec.decode(PortableSettingsCodec.encode(PortableSettingsCodec.capture(choice)))
        ok(restored == choice, "recovery and software decoding are independent ($enabled)")
        ok((restored + previous) == mapOf(recovery to enabled, software to true), "legacy decoder backup preserves recovery ($enabled)")
    }
    val coverKeys = setOf("downloads.autoCover", "media.autoCover")
    ok(PortableSettingsCodec.capture(emptyMap<String, Any>()).keys.none { it in coverKeys }, "do not invent explicit cover defaults")
    for (key in coverKeys) {
        val choice = mapOf(key to false)
        val restored = PortableSettingsCodec.decode(PortableSettingsCodec.encode(PortableSettingsCodec.capture(choice)))
        ok(restored == choice && (restored + old)[key] == false, "independent opt-out survives an older import: $key")
    }
    for (enabled in listOf(false, true)) {
        val selected = toggles.associateWith { enabled } + ("browser.searchProvider" to "bing")
        val snapshot = PortableSettingsCodec.capture(selected)
        ok(snapshot == selected, "capture every new preference ($enabled)")
        val restored = PortableSettingsCodec.decode(PortableSettingsCodec.encode(snapshot))
        ok(restored == selected, "new preferences survive JSON ($enabled)")
        ok((restored + old).filterKeys { it in selected } == selected, "old backup leaves target choices alone")
    }
    fun invalid(key: String, value: Any) {
        ok(reject { it.getJSONObject("values").put(key, value) }, "decode must reject $key = $value")
    }
    for (key in toggles) invalid(key, "true")
    fun choices(key: String, vararg values: Any) {
        for (value in values) {
            val expected = mapOf(key to value)
            val snapshot = PortableSettingsCodec.capture(expected)
            ok(PortableSettingsCodec.decode(PortableSettingsCodec.encode(snapshot)) == expected, "$key = $value")
        }
    }
    choices("language", "ru", "en", "es")
    choices("browser.searchProvider", "duckduckgo", "google", "bing")
    choices("browser.textZoom", 100, 125, 150, 175, 200)
    choices("clock.format", "system", "12h", "24h")
    choices("clock.zones", "[]", """["local"]""", """["Pacific/Auckland","local","America/Argentina/Buenos_Aires"]""")
    for (value in listOf("", "EN", "en-US", "fr", "ru ")) invalid("language", value)
    for (value in listOf("", "24", "12H", "system ")) invalid("clock.format", value)
    for (value in listOf("", "Google", "bing ", "https://example.org")) invalid("browser.searchProvider", value)
    for (value in listOf(0, 99, 101, 201, 150.5, "125")) invalid("browser.textZoom", value)
    for (value in listOf(
        "", "local", "{}", "[", "[null]", "[1]", "[true]", "[[]]", "[{}]", """[""]""",
        """["Mars/Olympus"]""", """[" local"]""", """["+03:00"]""", """["local","local"]""",
        """["Asia/Tokyo","local","Asia/Tokyo"]""", """["local","Invalid"]""",
        """["local"]junk""", "[][]", """["local",]""", "[local]", "['local']"
    )) invalid("clock.zones", value)
    invalid("clock.zones", org.json.JSONArray(listOf("local")))
    val privatePrefs = mapOf<String, Any>(
        "covers.folder" to "content://private/covers", "downloads.folder" to "content://private/downloads",
        "browser.bookmarks" to "private", "movies.addons.v1" to "private", "updates.feedUrl" to "https://private.example",
        "agent.model" to "private", "agent.piSelection" to "private", "agent.deviceAccess" to "allow",
        "remoteAutostart" to true, "covers.steamgriddbKey" to "secret", "grafana.url" to "https://private.example"
    )
    ok(PortableSettingsCodec.capture(captured + privatePrefs) == captured, "exclude paths, accounts and permissions")
    for ((key, value) in privatePrefs) invalid(key, value)
    ok(reject { it.put("version", 2) }, "future schema rejected")
    ok(reject { it.put("extra", true) }, "unknown root field rejected")
    ok(reject { it.getJSONObject("values").put("covers.steamgriddbKey", "secret") }, "secret key cannot be restored")
    ok(reject { it.getJSONObject("values").put("clock.visible", "false") }, "no boolean coercion")
    ok(reject { it.getJSONObject("values").put("art.holdSeconds", 30.5) }, "no numeric coercion")
    ok(reject { it.getJSONObject("values").put("video.visible", org.json.JSONArray(listOf("a", "a"))) }, "duplicate set item rejected")
    ok(reject { it.getJSONObject("values").put("video.visible", org.json.JSONArray(listOf(1))) }, "wrong set item rejected")
    ok(runCatching { PortableSettingsCodec.encode(mapOf("grafana.url" to "x")) }.isFailure, "unknown key cannot be exported")
    ok(runCatching { PortableSettingsCodec.capture(mapOf("clock.visible" to "true")) }.isFailure, "wrong source type rejected")
    ok(runCatching { PortableSettingsCodec.encode(mapOf("language" to "x".repeat(8193))) }.isFailure, "oversized value rejected")
    ok(runCatching { PortableSettingsCodec.decode("[".repeat(17) + "]".repeat(17)) }.isFailure, "deep nesting rejected")
    ok(reject { it.getJSONObject("values").put("apps.catalogOrder", "[1]") }, "catalog order requires string IDs")
    ok(reject { it.getJSONObject("values").put("apps.catalogOrder", "[\"bad/id\"]") }, "catalog order rejects paths")
    ok(reject { it.getJSONObject("values").put("apps.catalogHidden", org.json.JSONArray(listOf("bad/id"))) }, "catalog hidden rejects paths")
    ok(reject { it.getJSONObject("values").put("apps.catalogHidden", org.json.JSONArray((0..128).map { "future.p$it" })) }, "catalog bound survives portable decoding")
    ok(prefs.containsKey("covers.steamgriddbKey"), "original source untouched")
    println("PASS: $count portable settings checks")
}'''
checks = checks.replace('@BOOLEAN_KEYS@', ', '.join(json.dumps(k) for keys in boolean_keys.values() for k in keys))
with tempfile.TemporaryDirectory() as tmp:
    folder = Path(tmp)
    (folder / 'Checks.kt').write_text(checks)
    runtime_cp = str(COMPILER[1]) + ':' + str(jar)
    subprocess.run([str(JAVA), '-cp', ':'.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                    '-no-stdlib', '-no-reflect', '-classpath', runtime_cp, '-d', str(folder / 'classes'),
                    str(sources / 'PortableJsonSafety.kt'), str(sources / 'AppCatalogPreferencesCodec.kt'), str(sources / 'PortableSettings.kt'), str(folder / 'Checks.kt')], check=True)
    subprocess.run([str(JAVA), '-cp', str(folder / 'classes') + ':' + runtime_cp, 'tv.orbit.shield.ChecksKt'], check=True)
