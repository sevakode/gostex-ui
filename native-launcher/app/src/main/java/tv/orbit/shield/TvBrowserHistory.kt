package tv.orbit.shield

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.ui.focus.focusRequester

internal data class BrowserVisit(val url: String, val title: String, val visitedAt: Long)

/** Pure list operations, kept free of Android types so host checks can exercise them. */
internal object BrowserHistoryCodec {
    const val MAX_ENTRIES = 300
    private const val MAX_TITLE = 300
    private const val MAX_URL = 8192

    private fun cleanTitle(title: String?): String =
        title.orEmpty().filterNot(Char::isISOControl).trim().take(MAX_TITLE)

    fun decode(json: String?, validUrl: (String) -> String?): List<BrowserVisit> = runCatching {
        val array = JSONArray(json ?: "[]")
        val seen = HashSet<String>()
        (0 until minOf(array.length(), MAX_ENTRIES)).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("url").takeIf { it.length in 1..MAX_URL }?.let(validUrl) ?: return@mapNotNull null
            val time = item.optLong("time", -1).takeIf { it > 0 } ?: return@mapNotNull null
            if (!seen.add(url)) null else BrowserVisit(url, cleanTitle(item.optString("title")), time)
        }
    }.getOrDefault(emptyList())

    fun encode(visits: List<BrowserVisit>): String = JSONArray().apply {
        visits.take(MAX_ENTRIES).forEach { put(JSONObject().put("url", it.url).put("title", it.title).put("time", it.visitedAt)) }
    }.toString()

    /** Most recent first; a repeat visit moves the page up and keeps a known title. */
    fun record(visits: List<BrowserVisit>, url: String, title: String?, now: Long): List<BrowserVisit> {
        val previous = visits.firstOrNull { it.url == url }
        val name = cleanTitle(title).ifEmpty { previous?.title.orEmpty() }
        return (listOf(BrowserVisit(url, name, now)) + visits.filter { it.url != url }).take(MAX_ENTRIES)
    }

    fun retitle(visits: List<BrowserVisit>, url: String, title: String?): List<BrowserVisit> {
        val name = cleanTitle(title)
        if (name.isEmpty()) return visits
        return visits.map { if (it.url == url) it.copy(title = name) else it }
    }

    fun remove(visits: List<BrowserVisit>, url: String): List<BrowserVisit> = visits.filter { it.url != url }

    /** Every word must appear in the title or the address, ignoring case. */
    fun search(visits: List<BrowserVisit>, query: String): List<BrowserVisit> {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return visits
        return visits.filter { visit ->
            val text = (visit.title + " " + visit.url).lowercase()
            words.all { it in text }
        }
    }
}

/** Desktop layout request: the device's own WebView agent without its Android and mobile markers. */
internal object BrowserUserAgent {
    private const val FALLBACK = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val platform = Regex("""\(Linux; Android[^)]*\)""")
    private val legacyVersion = Regex("""\s*\bVersion/\d+(?:\.\d+)*""")
    private val mobile = Regex("""\s+Mobile(?=\s|$)""")

    fun desktop(default: String?): String {
        val agent = default.orEmpty().filterNot(Char::isISOControl)
        if (!platform.containsMatchIn(agent)) return FALLBACK
        val result = agent.replaceFirst(platform, "(X11; Linux x86_64)").replace(legacyVersion, "").replace(mobile, "")
            .replace(Regex("\\s+"), " ").trim()
        return result.takeIf { "Android" !in it && "Mozilla/" in it } ?: FALLBACK
    }
}

/** Visited pages stay on this device; the on/off choice is a regular "orbit" preference. */
internal object TvBrowserHistory {
    const val ENABLED = "browser.historyEnabled"
    private const val FILE = "orbit.browserHistory"
    private const val ENTRIES = "entries"
    private const val LAST_PAGE = "lastPage"
    const val REOPEN_LAST = "browser.reopenLast"

    private fun settings(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
    private fun store(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = runCatching { settings(context).getBoolean(ENABLED, true) }.getOrDefault(true)

    fun setEnabled(context: Context, enabled: Boolean) {
        settings(context).edit().putBoolean(ENABLED, enabled).apply()
        if (!enabled) store(context).edit().remove(LAST_PAGE).apply()
    }

    /** The owner's choice to reopen the page they left; it only takes effect while history is saved. */
    fun reopenLastChosen(context: Context): Boolean = runCatching { settings(context).getBoolean(REOPEN_LAST, false) }.getOrDefault(false)

    private fun reopenLast(context: Context) = enabled(context) && reopenLastChosen(context)

    fun setReopenLast(context: Context, enabled: Boolean) {
        settings(context).edit().putBoolean(REOPEN_LAST, enabled).apply()
        if (!enabled) store(context).edit().remove(LAST_PAGE).apply()
    }

    fun rememberPage(context: Context, url: String) {
        if (!reopenLast(context)) return
        TvBrowserOptions.webUrl(url)?.let { store(context).edit().putString(LAST_PAGE, it).apply() }
    }

    fun lastPage(context: Context): String? {
        // A value left behind while the choice was off (for example by a settings import) is dropped, not revived.
        if (!reopenLast(context)) { forgetLastPage(context); return null }
        return runCatching { store(context).getString(LAST_PAGE, null) }.getOrNull()?.let(TvBrowserOptions::webUrl)
    }

    fun forgetLastPage(context: Context) {
        val store = store(context)
        if (store.contains(LAST_PAGE)) store.edit().remove(LAST_PAGE).apply()
    }

    /** Imports may supply only changed keys. Never revive a page saved before either switch was off. */
    fun onSettingsRestored(context: Context, before: Map<String, *>, after: Map<String, *>) {
        fun changed(key: String, default: Boolean): Boolean {
            val restored = after[key] as? Boolean ?: return false
            return restored != (before[key] as? Boolean ?: default)
        }
        if (changed(ENABLED, true) || changed(REOPEN_LAST, false)) forgetLastPage(context)
    }

    fun list(context: Context): List<BrowserVisit> =
        BrowserHistoryCodec.decode(runCatching { store(context).getString(ENTRIES, null) }.getOrNull(), TvBrowserOptions::webUrl)

    private fun save(context: Context, visits: List<BrowserVisit>) {
        store(context).edit().putString(ENTRIES, BrowserHistoryCodec.encode(visits)).apply()
    }

    fun record(context: Context, url: String, title: String?) {
        if (!enabled(context)) return
        val page = TvBrowserOptions.webUrl(url) ?: return
        save(context, BrowserHistoryCodec.record(list(context), page, title, System.currentTimeMillis()))
    }

    fun retitle(context: Context, url: String, title: String?) {
        if (!enabled(context)) return
        val page = TvBrowserOptions.webUrl(url) ?: return
        val visits = list(context)
        if (visits.firstOrNull()?.url == page) save(context, BrowserHistoryCodec.retitle(visits, page, title))
    }

    /** Removing a page from history also stops it from being reopened. */
    fun remove(context: Context, url: String) {
        val store = store(context)
        val edit = store.edit().putString(ENTRIES, BrowserHistoryCodec.encode(BrowserHistoryCodec.remove(list(context), url)))
        val last = runCatching { store.getString(LAST_PAGE, null) }.getOrNull()
        if (last != null && last == (TvBrowserOptions.webUrl(url) ?: url)) edit.remove(LAST_PAGE)
        edit.apply()
    }

    fun clear(context: Context) {
        store(context).edit().clear().apply()
    }

    fun titleFor(visits: List<BrowserVisit>, url: String): String? =
        visits.firstOrNull { it.url == url }?.title?.takeIf { it.isNotEmpty() }
}

/** Settings rows for the system group of the right-side panel. */
@androidx.compose.runtime.Composable
internal fun BrowserHistorySettingRows(
    activity: android.app.Activity,
    prefs: android.content.SharedPreferences,
    rowFocus: (String) -> androidx.compose.ui.Modifier,
) {
    var enabled by androidx.compose.runtime.remember(activity) { androidx.compose.runtime.mutableStateOf(TvBrowserHistory.enabled(activity)) }
    var count by androidx.compose.runtime.remember(activity) { androidx.compose.runtime.mutableIntStateOf(0) }
    // After "Clear history" its row disappears; focus moves to the history switch instead of being lost.
    val toggleFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
    var refocus by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(refocus) {
        if (refocus > 0) {
            androidx.compose.runtime.withFrameNanos { }
            runCatching { toggleFocus.requestFocus() }
        }
    }
    androidx.compose.runtime.DisposableEffect(activity, prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == TvBrowserHistory.ENABLED || key == null) enabled = TvBrowserHistory.enabled(activity)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = TvBrowserHistory.enabled(activity)
        count = TvBrowserHistory.list(activity).size
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(
        tr(R.string.browser_settings_history),
        tr(R.string.browser_settings_history_hint, BrowserHistoryCodec.MAX_ENTRIES),
        androidx.compose.ui.Modifier.focusRequester(toggleFocus).then(rowFocus("browserHistory")), isSelected = enabled,
        trailing = if (enabled) "✓" else "—",
        onClick = { TvBrowserHistory.setEnabled(activity, !TvBrowserHistory.enabled(activity)) },
    )
    if (count > 0) SettingRow(tr(R.string.browser_history_clear), tr(R.string.browser_settings_history_count, count),
        rowFocus("browserHistoryClear"), onClick = {
            android.app.AlertDialog.Builder(activity).setTitle(R.string.browser_history_clear)
                .setMessage(R.string.browser_history_clear_confirm)
                .setPositiveButton(R.string.browser_history_clear) { _, _ ->
                    TvBrowserHistory.clear(activity)
                    count = 0
                    refocus++
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
                .getButton(android.app.AlertDialog.BUTTON_NEGATIVE).requestFocus()
        })
}

/** Page text size for reading from the sofa; applied when the browser resumes. */
@androidx.compose.runtime.Composable
internal fun BrowserTextZoomSettingRow(
    activity: android.app.Activity,
    prefs: android.content.SharedPreferences,
    modifier: androidx.compose.ui.Modifier,
) {
    var zoom by androidx.compose.runtime.remember(activity) { androidx.compose.runtime.mutableIntStateOf(TvBrowserOptions.textZoom(activity)) }
    androidx.compose.runtime.DisposableEffect(activity, prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == TvBrowserOptions.TEXT_ZOOM || key == null) zoom = TvBrowserOptions.textZoom(activity)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        zoom = TvBrowserOptions.textZoom(activity)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(tr(R.string.browser_settings_text_zoom), "$zoom%", modifier, onClick = {
        val choices = TvBrowserOptions.textZooms
        android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.browser_settings_text_zoom)
            .setSingleChoiceItems(choices.map { "$it%" }.toTypedArray(), choices.indexOf(zoom)) { dialog, index ->
                TvBrowserOptions.setTextZoom(activity, choices[index])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    })
}

/** Desktop layouts and reopening the last page: owner choices for the TV browser. */
@androidx.compose.runtime.Composable
internal fun BrowserPageSettingRows(
    activity: android.app.Activity,
    prefs: android.content.SharedPreferences,
    rowFocus: (String) -> androidx.compose.ui.Modifier,
) {
    var desktop by androidx.compose.runtime.remember(activity) { androidx.compose.runtime.mutableStateOf(TvBrowserOptions.desktopSites(activity)) }
    var reopen by androidx.compose.runtime.remember(activity) { androidx.compose.runtime.mutableStateOf(TvBrowserHistory.reopenLastChosen(activity)) }
    var history by androidx.compose.runtime.remember(activity) { androidx.compose.runtime.mutableStateOf(TvBrowserHistory.enabled(activity)) }
    androidx.compose.runtime.DisposableEffect(activity, prefs) {
        fun read() {
            desktop = TvBrowserOptions.desktopSites(activity)
            reopen = TvBrowserHistory.reopenLastChosen(activity)
            history = TvBrowserHistory.enabled(activity)
        }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == TvBrowserOptions.DESKTOP_SITES || key == TvBrowserHistory.REOPEN_LAST || key == TvBrowserHistory.ENABLED) read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SettingRow(tr(R.string.browser_settings_desktop), tr(R.string.browser_settings_desktop_hint), rowFocus("browserDesktop"),
        isSelected = desktop, trailing = if (desktop) "✓" else "—",
        onClick = { TvBrowserOptions.setDesktopSites(activity, !TvBrowserOptions.desktopSites(activity)) })
    SettingRow(tr(R.string.browser_settings_reopen),
        tr(if (history) R.string.browser_settings_reopen_hint else R.string.browser_settings_reopen_needs_history),
        rowFocus("browserReopen"), isSelected = reopen, trailing = if (reopen) "✓" else "—",
        onClick = { TvBrowserHistory.setReopenLast(activity, !TvBrowserHistory.reopenLastChosen(activity)) })
}
