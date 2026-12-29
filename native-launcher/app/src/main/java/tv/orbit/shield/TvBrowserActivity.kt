package tv.orbit.shield

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Parcel
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

/** One handoff between two layouts of the same window. Never parcel the stack into Activity state. */
private class BrowserNavigation : ViewModel() {
    private data class Snapshot(val url: String, val state: Bundle)
    private var stack: Snapshot? = null

    fun take(url: String?): Bundle? {
        val saved = stack
        stack = null
        return saved?.takeIf { it.url == url }?.state
    }

    fun capture(web: WebView, url: String) {
        stack = runCatching {
            val state = Bundle()
            val history = web.saveState(state) ?: return@runCatching null
            // A new address may have been submitted while the old page is still current.
            if (history.currentItem?.url?.let(TvBrowserOptions::webUrl) != url ||
                history.size !in 1..BrowserHistoryCodec.MAX_ENTRIES ||
                (0 until history.size).any { history.getItemAtIndex(it)?.url?.let(TvBrowserOptions::webUrl) == null }
            ) return@runCatching null
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(state)
                if (parcel.dataSize() <= 1024 * 1024) Snapshot(url, state) else null
            } finally {
                parcel.recycle()
            }
        }.getOrNull()
    }
}

internal class TvBrowserActivity : ComponentActivity() {
    private val navigation by viewModels<BrowserNavigation> { viewModelFactory { initializer { BrowserNavigation() } } }
    private lateinit var address: EditText
    private lateinit var go: Button
    private lateinit var backButton: Button
    private lateinit var forwardButton: Button
    private lateinit var reloadButton: Button
    private lateinit var pointerButton: Button
    private lateinit var pointerHint: TextView
    private lateinit var tools: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var loadingBar: ProgressBar
    private lateinit var status: TextView
    private var page: WebView? = null
    private var pointer: TvBrowserPointer? = null
    private var prompt: AlertDialog? = null
    private var active = false
    private var currentUrl: String? = null
    private var startPanel: View? = null
    private var reopenedWithoutGesture = false
    private var restoredPage: String? = null

    override fun attachBaseContext(base: Context) = super.attachBaseContext(Language.context(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
        }
        ViewCompat.setOnApplyWindowInsetsListener(layout) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val padding = dp(12)
            view.setPadding(insets.left + padding, insets.top + padding, insets.right + padding, insets.bottom + padding)
            windowInsets
        }
        address = EditText(this).apply {
            id = View.generateViewId()
            isSaveEnabled = false // The bounded draft and selection are saved explicitly.
            setSingleLine()
            setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            hint = getString(R.string.browser_address)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setTextSize(16f)
            setSelectAllOnFocus(true)
            setPadding(dp(12), 0, dp(12), 0)
            background = focusBackground(accentFill = false)
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnKeyListener { _, _, event -> handleAddressKey(event) }
            setOnEditorActionListener { _, action, event ->
                when {
                    event != null -> handleAddressKey(event)
                    action == EditorInfo.IME_ACTION_GO -> { submitAddress(); true }
                    else -> false
                }
            }
        }
        go = control(null, R.string.browser_go, ::submitAddress)
        val location = horizontalBar().apply {
            addView(address, LinearLayout.LayoutParams(0, dp(44), 1f))
            addControl(go, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        }
        backButton = control("‹", R.string.browser_back) { page?.goBack() }
        forwardButton = control("›", R.string.browser_forward) { page?.goForward() }
        reloadButton = control("↻", R.string.browser_reload) {
            if (page == null) currentUrl?.let { openPage(it) } else page?.reload()
        }
        pointerButton = control("⌖", R.string.browser_pointer, ::togglePointer)
        tools = horizontalBar().apply {
            addControl(backButton)
            addControl(forwardButton)
            addControl(reloadButton)
            addControl(control("☆", R.string.browser_bookmarks, ::showBookmarks))
            addControl(control("☰", R.string.browser_history) { showHistory() })
            addControl(pointerButton)
            addControl(control("↓", R.string.browser_downloads, ::finish))
        }
        if (resources.configuration.screenWidthDp >= 640) {
            layout.addView(horizontalBar().apply {
                addView(location, LinearLayout.LayoutParams(0, dp(44), 1f))
                addView(tools, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
            })
        } else {
            layout.addView(location)
            layout.addView(tools, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(4) })
        }
        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.INVISIBLE
            progressTintList = ColorStateList.valueOf(ACCENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        layout.addView(loadingBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3)))
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        layout.addView(status)
        pointerHint = TextView(this).apply {
            setText(R.string.browser_pointer_hint)
            setTextColor(Color.LTGRAY)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
        }
        layout.addView(pointerHint)
        content = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (active && pointer?.handleKey(event) == true) return true
                return super.dispatchKeyEvent(event)
            }
        }
        layout.addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(layout)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pointer != null) {
                    stopPointer(restoreFocus = true)
                    return
                }
                val web = page
                if (web?.canGoBack() == true) web.goBack() else finish()
            }
        })
        val restored = savedInstanceState?.getString(STATE_PAGE)?.let(TvBrowserOptions::webUrl)
        val reopened = if (restored == null && savedInstanceState == null && !intent.getBooleanExtra(RESELECT_DOWNLOAD, false))
            TvBrowserHistory.lastPage(this) else null
        currentUrl = restored ?: reopened
        val draft = savedInstanceState?.getString(STATE_ADDRESS)
        val stack = navigation.take(restored)
        restoredPage = restored
        // Neither a restored activity nor a remembered page represents a new user gesture.
        currentUrl?.let { openPage(it, automatic = true, stack = stack) }
        if (draft != null) address.setText(draft)
        if (intent.getBooleanExtra(RESELECT_DOWNLOAD, false)) showStatus(R.string.http_download_session_pick_same)
        if (page == null) {
            showStartPanel()
            address.requestFocus()
        }
        updateControls()
        if (savedInstanceState != null) restoreFocus(savedInstanceState)
    }

    // The two layouts share the same controls, but each instance generates new view IDs.
    private fun toolbar() = listOf(address, go) + List(tools.childCount) { tools.getChildAt(it) }

    private fun restoreFocus(state: Bundle) {
        val target = toolbar().getOrNull(state.getInt(STATE_FOCUS, -1)) ?: return
        if (!target.isEnabled || !target.requestFocus()) return
        if (target !== address) return
        val length = address.length()
        address.setSelection(
            state.getInt(STATE_START, 0).coerceIn(0, length),
            state.getInt(STATE_END, length).coerceIn(0, length),
        )
    }

    /** Shown instead of an empty area while no page is open: bookmarks and recent visits. */
    private fun showStartPanel() {
        if (page != null || isFinishing) return
        hideStartPanel()
        val visits = TvBrowserHistory.list(this)
        val bookmarks = TvBrowserOptions.bookmarks(this).take(START_ITEMS)
        val recent = if (TvBrowserHistory.enabled(this)) visits.filter { it.url !in bookmarks }.take(START_ITEMS) else emptyList()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        val entries = mutableListOf<Button>()
        fun header(text: Int) = column.addView(TextView(this).apply {
            setText(text)
            setTextColor(Color.LTGRAY)
            setPadding(dp(4), dp(12), 0, dp(6))
        })
        fun entry(url: String, title: String?) {
            val host = Uri.parse(url).host.orEmpty().removePrefix("www.").ifEmpty { url }
            val button = Button(this).apply {
                id = View.generateViewId()
                text = if (title.isNullOrEmpty()) host else "$title\n$host"
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextSize(15f)
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = focusBackground(accentFill = false)
                backgroundTintList = null
                setOnClickListener { openPage(url) }
            }
            column.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
            entries += button
        }
        if (bookmarks.isNotEmpty()) {
            header(R.string.browser_bookmarks)
            bookmarks.forEach { entry(it, TvBrowserHistory.titleFor(visits, it)) }
        }
        if (recent.isNotEmpty()) {
            header(R.string.browser_start_recent)
            recent.forEach { entry(it.url, it.title) }
        }
        if (entries.isEmpty()) column.addView(TextView(this).apply {
            setText(R.string.browser_start_empty)
            setTextColor(Color.LTGRAY)
            setPadding(dp(4), dp(16), 0, 0)
        })
        val panel = ScrollView(this).apply { addView(column) }
        content.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        startPanel = panel
        entries.firstOrNull()?.let { first ->
            first.nextFocusUpId = address.id
            address.nextFocusDownId = first.id
            for (index in 0 until tools.childCount) tools.getChildAt(index).nextFocusDownId = first.id
        }
    }

    /** Rebuilds the visible start panel after bookmarks or history changed; focus returns to the address bar. */
    private fun refreshStartPanel() {
        val panel = startPanel ?: return
        if (page != null) return
        // Keep focus on the toolbar button that opened the dialog; only a focus inside the old panel moves.
        val focused = currentFocus
        val inPanel = focused == null || generateSequence(focused as View?) { it.parent as? View }.any { it === panel }
        showStartPanel()
        if (inPanel) address.requestFocus()
    }

    /** "5 min ago" in the GOSTEX language, not the system locale; older visits show their date. */
    private inner class VisitTimes {
        private val locale = resources.configuration.locales[0]
        private val now = System.currentTimeMillis()
        private val relative by lazy {
            android.icu.text.RelativeDateTimeFormatter.getInstance(android.icu.util.ULocale.forLocale(locale), null,
                android.icu.text.RelativeDateTimeFormatter.Style.SHORT, android.icu.text.DisplayContext.CAPITALIZATION_NONE)
        }
        private val date by lazy { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, locale) }
        fun label(then: Long) = relativeTime(then, now, { relative }, { date })
    }

    private fun relativeTime(then: Long, now: Long, relative: () -> android.icu.text.RelativeDateTimeFormatter,
                             date: () -> java.text.DateFormat): String {
        val diff = now - then
        if (diff in 0 until 60_000L) return getString(R.string.browser_history_just_now)
        val minute = 60_000L; val hour = 60 * minute; val day = 24 * hour
        if (diff < 0 || diff >= 7 * day) return date().format(java.util.Date(then))
        val formatter = relative()
        val (amount, unit) = when {
            diff < hour -> diff / minute to android.icu.text.RelativeDateTimeFormatter.RelativeUnit.MINUTES
            diff < day -> diff / hour to android.icu.text.RelativeDateTimeFormatter.RelativeUnit.HOURS
            else -> diff / day to android.icu.text.RelativeDateTimeFormatter.RelativeUnit.DAYS
        }
        return formatter.format(amount.toDouble(), android.icu.text.RelativeDateTimeFormatter.Direction.LAST, unit)
    }

    private fun hideStartPanel() {
        startPanel?.let(content::removeView)
        startPanel = null
    }

    private fun handleAddressKey(event: KeyEvent): Boolean {
        // TextView need not deliver Enter up to an editor listener that rejected down.
        // Consume repeats here and transfer focus to WebView only once the key is released.
        if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return when (event.action) {
                KeyEvent.ACTION_DOWN -> true
                KeyEvent.ACTION_UP -> {
                    if (!event.isCanceled) submitAddress()
                    true
                }
                else -> false
            }
        }
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_DOWN || !event.hasNoModifiers()) return false
        if (!event.isFromSource(InputDevice.SOURCE_DPAD) && !event.isFromSource(InputDevice.SOURCE_GAMEPAD)) {
            return false
        }
        val web = page ?: return false
        // Move on key-up so a held Down stays in the address field until the transfer.
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> {
                if (!event.isCanceled && web.requestFocus()) {
                    getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(address.windowToken, 0)
                }
                true
            }
            else -> false
        }
    }

    private fun submitAddress() {
        val text = address.text.toString()
        val magnet = TvBrowserOptions.magnet(text)
        if (magnet != null) {
            confirmDownload(magnet)
        } else {
            val url = TvBrowserOptions.address(this, text)
            if (url == null) showStatus(R.string.browser_error_address) else openPage(url)
        }
    }

    private fun openPage(url: String, automatic: Boolean = false, stack: Bundle? = null) {
        reopenedWithoutGesture = automatic
        if (!automatic) restoredPage = null
        currentUrl = url
        val web = page ?: createPage() ?: return
        showStatus(null)
        address.setText(url)
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(address.windowToken, 0)
        web.requestFocus()
        if (stack == null || runCatching { web.restoreState(stack) }.getOrNull() == null) web.loadUrl(url)
    }

    private fun createPage(): WebView? {
        val web = try {
            WebView(this)
        } catch (_: RuntimeException) {
            showStatus(R.string.browser_error_webview)
            updateControls()
            return null
        }
        web.apply {
            id = View.generateViewId()
            isSaveEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            nextFocusUpId = address.id
            setOnFocusChangeListener { _, focused -> if (!focused) stopPointer() }
            setBackgroundColor(BACKGROUND)
            configure(settings)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, value: Int) {
                    if (page !== view) return
                    loadingBar.progress = value
                    loadingBar.visibility = if (value < 100) View.VISIBLE else View.INVISIBLE
                }

                override fun onReceivedTitle(view: WebView, title: String?) {
                    if (page === view && restoredPage == null) view.url?.let { TvBrowserHistory.retitle(this@TvBrowserActivity, it, title) }
                }
            }
            webViewClient = pageClient()
            setDownloadListener { url, _, _, mime, size ->
                if (page !== this) return@setDownloadListener
                val link = TvBrowserOptions.webUrl(url.orEmpty())
                if (link == null) {
                    showStatus(R.string.browser_error_download)
                } else {
                    // The page that started a download is never reopened automatically.
                    TvBrowserHistory.forgetLastPage(this@TvBrowserActivity)
                    handOffDownload(link, size, mime.orEmpty(), allowQuick = !reopenedWithoutGesture)
                }
            }
        }
        hideStartPanel()
        page = web
        address.nextFocusDownId = web.id
        for (index in 0 until tools.childCount) tools.getChildAt(index).nextFocusDownId = web.id
        content.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (active) web.onResume()
        updateControls()
        return web
    }

    @Suppress("DEPRECATION", "SetJavaScriptEnabled")
    private fun configure(settings: WebSettings) = with(settings) {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        setGeolocationEnabled(false)
        mediaPlaybackRequiresUserGesture = true
        safeBrowsingEnabled = true
        useWideViewPort = true
        loadWithOverviewMode = true
        textZoom = TvBrowserOptions.textZoom(this@TvBrowserActivity)
        userAgentString = desiredUserAgent()
    }

    /** Null keeps the WebView's own agent; desktop mode asks sites for their computer layout. */
    private fun desiredUserAgent(): String? = if (!TvBrowserOptions.desktopSites(this)) null
        else BrowserUserAgent.desktop(runCatching { WebSettings.getDefaultUserAgent(this) }.getOrNull())

    private fun pageClient() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (page !== view) return true
            val uri = request.url.toString()
            if (request.isForMainFrame && request.hasGesture()) reopenedWithoutGesture = false
            if (TvBrowserOptions.webUrl(uri) != null) return false
            if (request.isForMainFrame && request.hasGesture()) {
                val magnet = TvBrowserOptions.magnet(uri)
                if (magnet != null) confirmDownload(magnet) else showStatus(R.string.browser_error_address)
            }
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            if (page === view) showStatus(null)
        }

        // Pages assume a white canvas; unstyled text, JSON and plain files were black on the dark
        // background. The dark colour stays until the first paint to avoid a white flash.
        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (page === view) view.setBackgroundColor(Color.WHITE)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (page !== view) return
            val visited = url?.let(TvBrowserOptions::webUrl)
            // Recreating a layout must not undo Clear history, re-arm reopening or replace a draft.
            if (visited != null && visited != restoredPage) {
                restoredPage = null
                val editing = address.hasFocus() && address.text.toString() != currentUrl
                currentUrl = visited
                if (!editing) address.setText(visited)
                if (!isReload) TvBrowserHistory.record(this@TvBrowserActivity, visited, view.title)
                TvBrowserHistory.rememberPage(this@TvBrowserActivity, visited)
            }
            updateControls()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (page === view) updateControls()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (page === view && request.isForMainFrame) showStatus(R.string.browser_error_page)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
            if (page === view && request.isForMainFrame) showStatus(R.string.browser_error_page)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (page === view) showStatus(R.string.browser_error_page)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (page === view) {
                val pageHadFocus = view.hasFocus()
                releasePage(rendererGone = true)
                if (pageHadFocus) reloadButton.requestFocusFromTouch()
                showStatus(R.string.browser_error_webview)
            }
            return true
        }
    }

    private fun showBookmarks() {
        val bookmarks = TvBrowserOptions.bookmarks(this)
        val url = currentUrl
        val visits = TvBrowserHistory.list(this)
        // Show the page title remembered in history, when there is one, above the address.
        val labels = bookmarks.map { link -> TvBrowserHistory.titleFor(visits, link)?.let { "$it\n$link" } ?: link }
        AlertDialog.Builder(this).setTitle(R.string.browser_bookmarks).apply {
            if (bookmarks.isEmpty()) setMessage(R.string.browser_no_bookmarks)
            else setItems(labels.toTypedArray()) { _, index -> openPage(bookmarks[index]) }
            if (url != null) {
                val action = if (url in bookmarks) R.string.browser_bookmark_remove else R.string.browser_bookmark_add
                setNeutralButton(action) { _, _ ->
                    try {
                        TvBrowserOptions.toggleBookmark(this@TvBrowserActivity, url)
                    } catch (_: IllegalArgumentException) {
                        showStatus(R.string.browser_bookmark_limit)
                    }
                    refreshStartPanel()
                }
            }
            setNegativeButton(R.string.cancel, null)
        }.show()
    }

    private fun showHistory(query: String? = null) {
        if (isFinishing) return
        val all = TvBrowserHistory.list(this)
        val visits = if (query == null) all else BrowserHistoryCodec.search(all, query)
        val times = VisitTimes()
        val labels = visits.map { visit ->
            val host = Uri.parse(visit.url).host.orEmpty().removePrefix("www.").ifEmpty { visit.url }
            val time = times.label(visit.visitedAt)
            "${visit.title.ifEmpty { host }}\n$host · $time"
        }
        // The first row searches the full history; entries follow it.
        val searchRow = if (all.isNotEmpty()) listOf(
            if (query == null) getString(R.string.browser_history_search) else getString(R.string.browser_history_search_again, query)
        ) else emptyList()
        val builder = AlertDialog.Builder(this)
            .setTitle(when {
                all.isEmpty() -> getString(R.string.browser_history)
                visits.isEmpty() -> getString(R.string.browser_history_not_found)
                else -> getString(R.string.browser_history_hint)
            })
            .setNegativeButton(R.string.cancel, null)
        when {
            all.isEmpty() -> builder.setMessage(if (TvBrowserHistory.enabled(this)) R.string.browser_history_empty else R.string.browser_history_off)
            visits.isEmpty() -> builder.setItems(searchRow.toTypedArray()) { _, _ -> searchHistory(query) }
            else -> builder.setItems((searchRow + labels).toTypedArray()) { _, index ->
                if (index == 0) searchHistory(query) else openPage(visits[index - 1].url)
            }
        }
        if (all.isNotEmpty()) builder.setNeutralButton(R.string.browser_history_clear) { _, _ -> confirmClearHistory() }
        val dialog = builder.create()
        var actionsShown = false
        fun actions(index: Int): Boolean {
            val visit = visits.getOrNull(index - 1) ?: return true
            if (!actionsShown) { actionsShown = true; dialog.dismiss(); showVisitActions(visit, query) }
            return true
        }
        dialog.setOnShowListener {
            dialog.listView?.apply {
                setOnItemLongClickListener { _, _, index, _ -> actions(index) }
                // Holding OK on a remote marks the first key repeat as a long press.
                setOnKeyListener { list, keyCode, event ->
                    val confirm = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
                        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || keyCode == KeyEvent.KEYCODE_BUTTON_A
                    if (confirm && event.action == KeyEvent.ACTION_DOWN && event.isLongPress) actions((list as android.widget.ListView).selectedItemPosition)
                    else false
                }
            }
        }
        dialog.show()
        // Start on the newest entry rather than the search row.
        if (visits.isNotEmpty()) dialog.listView?.apply { setSelection(1); requestFocus() }
    }

    private fun searchHistory(previous: String?) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(previous.orEmpty())
            setSelectAllOnFocus(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.browser_history_search)
            .setView(frame)
            .setPositiveButton(R.string.browser_history_search_go) { _, _ ->
                getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
                showHistory(input.text.toString().trim().take(200).ifEmpty { null })
            }
            .setNegativeButton(R.string.cancel) { _, _ -> showHistory(previous) }
            .setOnCancelListener { showHistory(previous) }
            .create()
        input.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); true
            } else false
        }
        dialog.show()
        input.requestFocus()
    }

    private fun showVisitActions(visit: BrowserVisit, query: String?) {
        val bookmarked = visit.url in TvBrowserOptions.bookmarks(this)
        val actions = listOf(
            getString(R.string.browser_history_open),
            getString(if (bookmarked) R.string.browser_bookmark_remove else R.string.browser_bookmark_add),
            getString(R.string.browser_history_remove),
        )
        AlertDialog.Builder(this).setTitle(visit.title.ifEmpty { visit.url })
            .setItems(actions.toTypedArray()) { _, index ->
                when (index) {
                    0 -> openPage(visit.url)
                    1 -> {
                        try { TvBrowserOptions.toggleBookmark(this, visit.url) }
                        catch (_: IllegalArgumentException) { showStatus(R.string.browser_bookmark_limit) }
                        refreshStartPanel()
                        showHistory(query)
                    }
                    else -> { TvBrowserHistory.remove(this, visit.url); refreshStartPanel(); showHistory(query) }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> showHistory(query) }
            // Back steps out to the history list, like Cancel.
            .setOnCancelListener { showHistory(query) }
            .show()
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this).setTitle(R.string.browser_history_clear)
            .setMessage(R.string.browser_history_clear_confirm)
            .setPositiveButton(R.string.browser_history_clear) { _, _ -> TvBrowserHistory.clear(this); refreshStartPanel() }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
    }

    private fun handOffDownload(link: String, size: Long, mime: String, allowQuick: Boolean = true) {
        if (!active || isFinishing || prompt != null) return
        val attachment = link.substringBefore('#')
        val cookieLookup: (String) -> String? = { CookieManager.getInstance().getCookie(it) }
        // Session creation checks whether a link could use cookies, without looking them up.
        // Check for their presence here so public same-origin attachments can still go directly
        // to the queue form. If WebView cannot report cookies, keep the review prompt.
        if (!intent.getBooleanExtra(RESELECT_DOWNLOAD, false) &&
            allowQuick && link.startsWith("https://", ignoreCase = true) && TvBrowserOptions.quickDownload(this) &&
            runCatching { cookieLookup(attachment).isNullOrBlank() }.getOrDefault(false)) {
            returnDownloadLink(link)
        } else {
            val session = HttpDownloadSession.create(currentUrl.orEmpty(), attachment, size, mime, cookieLookup)
            confirmDownload(link, session)
        }
    }

    private fun returnDownloadLink(link: String) {
        setResult(RESULT_OK, Intent().putExtra(RESULT_LINK, link))
        finish()
    }

    private fun confirmDownload(link: String, session: HttpDownloadSession? = null) {
        if (!active || isFinishing || prompt != null) return
        val reselect = intent.getBooleanExtra(RESELECT_DOWNLOAD, false)
        if (reselect && session == null) {
            showStatus(R.string.http_download_session_pick_same)
            return
        }
        val host = Uri.parse(link).host
        val message = getString(R.string.browser_download_review)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.browser_download_title)
            .setMessage(if (host.isNullOrEmpty()) message else "$message\n\n$host")
            .setNegativeButton(R.string.cancel, null)
            .apply {
                if (!reselect) setPositiveButton(R.string.browser_downloads) { _, _ ->
                    returnDownloadLink(link)
                }
                if (session != null) {
                    val acceptSession = android.content.DialogInterface.OnClickListener { _, _ ->
                        setResult(RESULT_OK, Intent().putExtra(RESULT_SESSION, BrowserDownloadDrafts.offer(session)))
                        finish()
                    }
                    if (reselect) setPositiveButton(R.string.browser_use_site_session, acceptSession)
                    else setNeutralButton(R.string.browser_use_site_session, acceptSession)
                }
            }
            .create()
        prompt = dialog
        dialog.setOnDismissListener { prompt = null }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
    }

    private fun showStatus(message: Int?) {
        status.visibility = if (message == null) View.GONE else View.VISIBLE
        if (message != null) {
            status.setText(message)
            loadingBar.visibility = View.INVISIBLE
        }
    }

    private fun updateControls() {
        val back = page?.canGoBack() == true
        val forward = page?.canGoForward() == true
        // At either end Android would move focus from the disabled arrow to the address field.
        if ((!back && backButton.hasFocus()) || (!forward && forwardButton.hasFocus())) page?.requestFocus()
        backButton.isEnabled = back
        forwardButton.isEnabled = forward
        reloadButton.isEnabled = currentUrl != null
        pointerButton.isEnabled = page != null
    }

    private fun togglePointer() {
        if (pointer != null) {
            stopPointer(restoreFocus = true)
            return
        }
        val web = page ?: return
        if (!web.requestFocus()) return
        pointer = TvBrowserPointer(content, web).also { it.show() }
        pointerHint.visibility = View.VISIBLE
    }

    private fun stopPointer(restoreFocus: Boolean = false) {
        val current = pointer ?: return
        pointer = null
        current.hide()
        pointerHint.visibility = View.GONE
        if (restoreFocus) pointerButton.requestFocusFromTouch()
    }

    override fun onResume() {
        super.onResume()
        active = true
        page?.onResume()
        // The text size may have changed in Settings while the browser was in the background.
        page?.settings?.textZoom = TvBrowserOptions.textZoom(this)
        // Desktop mode may also have changed; the page is asked again with the new agent.
        page?.let { web ->
            val wanted = desiredUserAgent()
            val effective = wanted ?: runCatching { WebSettings.getDefaultUserAgent(this) }.getOrNull()
            if (effective != null && web.settings.userAgentString != effective) {
                web.settings.userAgentString = wanted
                if (currentUrl != null) web.reload()
            }
        }
    }

    override fun onPause() {
        active = false
        stopPointer()
        prompt?.dismiss()
        page?.onPause()
        super.onPause()
    }

    override fun onStop() {
        page?.stopLoading()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PAGE, currentUrl)
        outState.putString(STATE_ADDRESS, address.text.toString().take(MAX_DRAFT_LENGTH))
        outState.putInt(STATE_FOCUS, toolbar().indexOfFirst { it.hasFocus() })
        outState.putInt(STATE_START, address.selectionStart)
        outState.putInt(STATE_END, address.selectionEnd)
        super.onSaveInstanceState(outState)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        prompt?.dismiss()
        val web = page
        if (isChangingConfigurations && !isFinishing && web != null) {
            currentUrl?.let { navigation.capture(web, it) }
        }
        releasePage()
        super.onDestroy()
    }

    private fun releasePage(rendererGone: Boolean = false) {
        val web = page ?: return
        stopPointer()
        page = null
        address.nextFocusDownId = View.NO_ID
        for (index in 0 until tools.childCount) tools.getChildAt(index).nextFocusDownId = View.NO_ID
        if (!rendererGone) web.stopLoading()
        web.setDownloadListener(null)
        content.removeView(web)
        web.destroy()
        updateControls()
        if (rendererGone) showStartPanel()
    }

    private fun horizontalBar() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun LinearLayout.addControl(button: Button, params: LinearLayout.LayoutParams = LinearLayout.LayoutParams(dp(44), dp(44))) {
        params.marginStart = dp(4)
        addView(button, params)
    }

    private fun control(symbol: String?, label: Int, onClick: () -> Unit) = Button(this).apply {
        text = symbol ?: getString(label)
        if (symbol != null) {
            contentDescription = getString(label)
            tooltipText = getString(label)
        }
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), 0, dp(8), 0)
        setTextSize(if (symbol == null) 14f else 20f)
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(Color.GRAY, BACKGROUND, Color.WHITE),
        ))
        background = focusBackground(accentFill = true)
        backgroundTintList = null
        setOnClickListener { onClick() }
    }

    private fun focusBackground(accentFill: Boolean): StateListDrawable {
        fun shape(focused: Boolean) = GradientDrawable().apply {
            setColor(if (focused && accentFill) ACCENT else TOOLBAR)
            cornerRadius = dp(5).toFloat()
            if (focused) setStroke(dp(2), ACCENT)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(true))
            addState(intArrayOf(android.R.attr.state_pressed), shape(true))
            addState(intArrayOf(), shape(false))
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        const val RESULT_LINK = "tv.orbit.shield.browser.LINK"
        const val RESULT_SESSION = "tv.orbit.shield.browser.SESSION"
        const val RESELECT_DOWNLOAD = "tv.orbit.shield.browser.RESELECT_DOWNLOAD"
        private const val STATE_PAGE = "browser.page"
        private const val STATE_ADDRESS = "browser.address"
        private const val STATE_FOCUS = "browser.focus"
        private const val STATE_START = "browser.start"
        private const val STATE_END = "browser.end"
        private const val MAX_DRAFT_LENGTH = 8192
        private const val START_ITEMS = 8
        private const val BACKGROUND = 0xFF0A0A0A.toInt()
        private const val TOOLBAR = 0xFF242426.toInt()
        private const val ACCENT = 0xFFCCFF00.toInt()
    }
}
