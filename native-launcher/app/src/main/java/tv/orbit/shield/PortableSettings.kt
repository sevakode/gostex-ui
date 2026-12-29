package tv.orbit.shield

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.time.ZoneId

/** A deliberately narrow, versioned snapshot; this codec never reads or writes preferences.
 * Add keys only after reviewing their semantics and privacy. A missing key stays missing. */
internal object PortableSettingsCodec {
    private const val MAX_BYTES = 128 * 1024
    private const val MAX_STRING = 8192
    private const val MAX_SET_ITEMS = 512
    private enum class Kind { STRING, BOOLEAN, INT, STRING_SET }
    private val kinds = buildMap {
        listOf("language", "controllerIcons", "appearance.coverStyle", "appearance.tileSize",
            "clock.format", "clock.zones", "art.captionMode", "art.speed", "art.revealStyle",
            "art.priorities", "library.ndsEmulator", "home.order", "home.shelves.order",
            "video.order", "covers.onlineSources", "grafana.mode", "grafana.scrollMode",
            "grafana.rotationMode", "apps.catalogOrder", "browser.searchProvider").forEach { put(it, Kind.STRING) }
        listOf("appearance.favoriteBadgeVisible", "clock.visible", "clock.showDate", "art.interludes",
            "apps.tabVisible", "library.tabVisible", "library.groupVersions", "status.networkVisible", "status.mediaPlayerVisible",
            "status.mediaPlayerShowPaused", "covers.onlineLandscape", "covers.automatic",
            "media.tabVisible", "downloads.tabVisible", "status.batteryVisible", "library.androidGamesVisible",
            "media.autoCover", "downloads.autoCover",
            "movies.torrent.autoPlay", "movies.torrent.autoNext", "movies.video.restartNearEnd",
            "movies.video.softwareWhileDownloading", "movies.video.recoverWhileDownloading",
            "browser.quickDownload", "browser.historyEnabled", "browser.desktopSites", "browser.reopenLast").forEach { put(it, Kind.BOOLEAN) }
        listOf("art.holdSeconds", "grafana.refreshSeconds", "grafana.rotationSeconds", "browser.textZoom").forEach { put(it, Kind.INT) }
        listOf("home.shelves.visible", "video.visible", "apps.catalogHidden").forEach { put(it, Kind.STRING_SET) }
    }

    internal fun supportedKeys(): Set<String> = kinds.keys.toSet()

    // Zones are themselves a JSON string array. JSONArray(String) also accepts bare IDs,
    // single quotes and trailing text. A bad list must not overwrite working clocks.
    private fun checkZones(text: String) {
        val input = JSONTokener(text)
        require(input.nextClean() == '[')
        val seen = mutableSetOf<String>()
        val available = ZoneId.getAvailableZoneIds()
        var token = input.nextClean()
        if (token != ']') {
            while (true) {
                require(token == '"')
                val id = input.nextString('"')
                require((id == "local" || id in available) && seen.add(id))
                val separator = input.nextClean()
                if (separator == ']') break
                require(separator == ',')
                token = input.nextClean()
            }
        }
        require(input.nextClean() == '\u0000')
    }

    private fun validText(value: String): String {
        require(value.length <= MAX_STRING && value.none(Char::isISOControl)) { "Invalid setting text" }
        return value
    }
    private fun checked(key: String, value: Any): Any = when (kinds[key] ?: error("Unsupported setting")) {
        Kind.STRING -> validText(value as? String ?: error("Invalid setting type")).also {
            when (key) {
                "apps.catalogOrder" -> AppCatalogPreferencesCodec.decodeOrder(it)
                "language" -> require(it in setOf("en", "es", "ru"))
                "clock.format" -> require(it in setOf("system", "12h", "24h"))
                "clock.zones" -> checkZones(it)
                "browser.searchProvider" -> require(it in setOf("duckduckgo", "google", "bing"))
            }
        }
        Kind.BOOLEAN -> value as? Boolean ?: error("Invalid setting type")
        Kind.INT -> (value as? Int ?: error("Invalid setting type")).also {
            if (key == "browser.textZoom") require(it in 100..200 step 25)
        }
        Kind.STRING_SET -> {
            val items = value as? Set<*> ?: error("Invalid setting type")
            require(items.size <= MAX_SET_ITEMS)
            items.map { validText(it as? String ?: error("Invalid set item")) }.toSet().also {
                if (key == "apps.catalogHidden") AppCatalogPreferencesCodec.checkedHidden(it)
            }
        }
    }

    /** Pass SharedPreferences.all; unsupported keys are excluded without inspecting their values. */
    fun capture(all: Map<String, *>): Map<String, Any> = kinds.keys.mapNotNull { key ->
        if (!all.containsKey(key)) null else key to checked(key, all[key] ?: error("Null setting"))
    }.toMap()

    fun encode(settings: Map<String, Any>): String {
        val values = JSONObject()
        settings.toSortedMap().forEach { (key, raw) ->
            val value = checked(key, raw)
            values.put(key, if (value is Set<*>) JSONArray(value.map { it as String }.sorted()) else value)
        }
        val result = JSONObject().put("version", 1).put("values", values).toString()
        requirePortableJson(result, MAX_BYTES)
        return result
    }

    fun decode(serialized: String): Map<String, Any> {
        requirePortableJson(serialized, MAX_BYTES)
        val root = JSONObject(serialized)
        require(root.length() == 2 && root.opt("version") == 1 && root.has("values")) { "Unsupported settings document" }
        val values = root.opt("values") as? JSONObject ?: error("Invalid settings document")
        require(values.length() <= kinds.size)
        val result = mutableMapOf<String, Any>()
        val keys = values.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val kind = kinds[key] ?: error("Unsupported setting")
            val raw = values.opt(key) ?: error("Null setting")
            val value = if (kind == Kind.STRING_SET) {
                val array = raw as? JSONArray ?: error("Invalid setting type")
                require(array.length() <= MAX_SET_ITEMS)
                val list = (0 until array.length()).map { array.opt(it) as? String ?: error("Invalid set item") }
                require(list.size == list.distinct().size) { "Duplicate set item" }
                list.toSet()
            } else raw
            result[key] = checked(key, value)
        }
        return result.toMap()
    }
}
