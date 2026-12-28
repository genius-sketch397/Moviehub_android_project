package com.skullcane.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.atomic.AtomicInteger

/**
 * The in-app browser: shows sites inside the app, blocks ads, and asks before
 * the page you are on opens another site or another app.
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var urlText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnShield: ImageButton
    private lateinit var fullscreen: FrameLayout
    private lateinit var content: View
    private lateinit var chrome: FullscreenChromeClient
    private lateinit var shield: ShieldStore
    private lateinit var bridge: DownloadBridge
    private lateinit var startUrl: String

    @Volatile
    private var pageSite = ""
    private val blocked = AtomicInteger(0)
    private var promptOpen = false
    private var allowedOnce: String? = null
    private val declined = HashSet<String>()
    private val blockedLinks = ArrayList<String>()
    private var lastToastAt = 0L
    private var dialogCount = 0

    @Volatile
    private var lastUserNavAt = 0L

    private class Detected(
        val key: String,
        val url: String,
        val referer: String?,
        val stream: Boolean,
        val dash: Boolean = false
    ) {
        @Volatile var info: Hls.StreamInfo? = null
        @Volatile var probed = false
        @Volatile var size = -1L
        @Volatile var durationMs = -1L
        @Volatile var mime: String? = null

        /** Headers the browser sent for this video (custom tokens included): replayed when downloading it. */
        @Volatile var headers: Map<String, String> = emptyMap()
    }

    /** Custom (x-...) headers the page sent on any request, by site: tokens are often shared by a video's files. */
    private val siteHeaders = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    private fun customHeaders(h: Map<String, String>?): Map<String, String> =
        h?.filterKeys { it.startsWith("x-", ignoreCase = true) && !it.equals("X-Requested-With", ignoreCase = true) } ?: emptyMap()

    /** What to send with a download of [d]: the headers of its own request plus the site's custom tokens. */
    private fun headersFor(d: Detected): Map<String, String> {
        val out = HashMap<String, String>(d.headers)
        val host = try { java.net.URL(d.url).host } catch (e: Exception) { null }
        if (host != null) {
            siteHeaders[siteKey(host)]?.forEach { (k, v) ->
                if (out.keys.none { it.equals(k, ignoreCase = true) }) out[k] = v
            }
        }
        return out
    }

    private val probePool = java.util.concurrent.Executors.newFixedThreadPool(2)

    private val detected = ArrayList<Detected>()
    private lateinit var btnVideos: TextView

    @Volatile
    private var pageUrl: String = ""

    private var sniffInjectedAtStart = false

    @Volatile
    private var userAgent: String? = null
    private var mobileUserAgent: String? = null
    private var desktopSite = false

    // Tabs are remembered pages: one is shown at a time and loads again when you come back to it.
    private class Tab(var url: String, var title: String = "")
    private val tabs = mutableListOf<Tab>()
    private var currentTab = 0
    private var clearBack = false
    // Videos collected across pages, to be named as episodes and downloaded together.
    private val batch = mutableListOf<Detected>()
    private lateinit var homePage: View
    private val blockedSinceSave = java.util.concurrent.atomic.AtomicInteger()
    private lateinit var btnTabs: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startUrl = intent.getStringExtra(EXTRA_URL) ?: run {
            finish()
            return
        }
        setContentView(R.layout.activity_browser)

        web = findViewById(R.id.web)
        urlText = findViewById(R.id.urlText)
        progress = findViewById(R.id.progress)
        btnShield = findViewById(R.id.btnShield)
        btnVideos = findViewById(R.id.btnVideos)
        fullscreen = findViewById(R.id.fullscreen)
        content = findViewById(R.id.content)
        shield = ShieldStore(this)
        bridge = DownloadBridge(applicationContext)

        val host = Uri.parse(startUrl).host
        pageSite = siteKey(host)
        urlText.text = host ?: startUrl
        updateShieldIcon()

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finish() }
        btnShield.setOnClickListener { toggleShield() }
        findViewById<ImageButton>(R.id.btnMore).setOnClickListener { showMenu(it) }
        btnVideos.setOnClickListener { showVideoList() }
        tabs.add(Tab(startUrl))
        btnTabs = findViewById(R.id.btnTabs)
        btnTabs.text = "1"
        btnTabs.setOnClickListener { showTabs() }
        homePage = findViewById(R.id.homePage)
        findViewById<View>(R.id.homeSearch).setOnClickListener { showAddressDialog() }
        findViewById<View>(R.id.btnSearch).setOnClickListener { showAddressDialog() }
        findViewById<View>(R.id.btnHome).setOnClickListener { goHome() }
        findViewById<View>(R.id.btnMarks).setOnClickListener {
            showPages(R.string.menu_bookmarks, BrowserStore.bookmarks(this)) { url ->
                BrowserStore.removeBookmark(this, url)
                if (homePage.visibility == View.VISIBLE) showHomeView()
            }
        }
        urlText.setOnClickListener { showAddressDialog() }

        AdBlocker.updateIfStale(applicationContext)
        setupWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    chrome.isFullscreen() -> chrome.exit()
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
            }
        })

        if (savedInstanceState == null) web.loadUrl(startUrl) else web.restoreState(savedInstanceState)
        if (savedInstanceState == null && startUrl == HOME_URL) showHomeView()
    }

    private fun setupWebView() {
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            // Scripts can only open a window right after a real tap.
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            userAgentString = userAgentString.replace("; wv", "")
        }
        userAgent = web.settings.userAgentString
        mobileUserAgent = userAgent
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(bridge, "MhBridge")
        web.addJavascriptInterface(Sniffer(), "MhSniff")
        web.addJavascriptInterface(ShieldBridge(), "MhShield")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Runs in every frame before the page's own scripts, so embedded players are covered too.
            WebViewCompat.addDocumentStartJavaScript(web, SNIFFER_JS, setOf("*"))
            sniffInjectedAtStart = true
        }

        web.setOnLongClickListener {
            val hit = web.hitTestResult
            val link = hit.extra
            if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE && link != null && link.startsWith("http")) {
                AlertDialog.Builder(this)
                    .setTitle(Uri.parse(link).host)
                    .setItems(arrayOf(getString(R.string.tab_open_link))) { _, _ -> newTab(link) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                true
            } else {
                false
            }
        }

        web.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (url.startsWith("blob:")) {
                Downloads.fetchBlob(
                    web, bridge, url, mimetype,
                    URLUtil.guessFileName(url, contentDisposition, mimetype)
                )
            } else {
                Downloads.enqueue(this, url, userAgent, contentDisposition, mimetype, web.url)
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                if (view == null || request == null) return false
                return handleNavigation(view, request)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val r = request ?: return null
                if (r.method == "GET" && looksLikeVideo(r.url) &&
                    !(shield.isOn(pageSite) && AdBlocker.isBlocked(r.url.host))
                ) {
                    val dash = looksLikeDash(r.url)
                    noteVideo(
                        r.url, r.requestHeaders["Referer"] ?: pageUrl, looksLikePlaylist(r.url) || dash, dash,
                        r.requestHeaders ?: emptyMap()
                    )
                }
                // Remember custom tokens the page puts on requests to a site, so a video's other files can use them.
                if (r.method == "GET") {
                    val custom = customHeaders(r.requestHeaders)
                    val h = r.url.host
                    if (custom.isNotEmpty() && h != null) siteHeaders[siteKey(h)] = custom
                }
                if (r.isForMainFrame) return null
                if (!shield.isOn(pageSite)) return null
                val host = r.url.host ?: return null
                if (siteKey(host) != pageSite && (AdBlocker.isBlocked(host) || AdBlocker.isAdUrl(r.url))) {
                    countBlocked()
                    return AdBlocker.emptyResponse()
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageUrl = url ?: ""
                synchronized(detected) { detected.clear() }
                if (!sniffInjectedAtStart) view?.evaluateJavascript(SNIFFER_JS, null)
                updateVideoButton()
                val host = Uri.parse(url ?: "").host
                if (host != null) {
                    pageSite = siteKey(host)
                    urlText.text = host
                }
                blocked.set(0)
                dialogCount = 0
                updateShieldIcon()
                if (shield.isOn(pageSite)) view?.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (url == HOME_URL) showHomeView() else homePage.visibility = View.GONE
                if (!isReload && url != null && url.startsWith("http")) {
                    BrowserStore.addHistory(applicationContext, url, url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (url != null) BrowserStore.retitle(applicationContext, url, view?.title.orEmpty())
                // Back must not step into the tab that was shown before.
                if (clearBack) {
                    clearBack = false
                    view?.clearHistory()
                }
                if (!sniffInjectedAtStart) view?.evaluateJavascript(SNIFFER_JS, null)
                if (shield.isOn(pageSite)) {
                    view?.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
                }
            }
        }

        chrome = object : FullscreenChromeClient(this, fullscreen, content) {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val msg = resultMsg ?: return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val temp = WebView(this@BrowserActivity)
                val gesture = isUserGesture
                var handled = false
                fun handle(url: String?) {
                    if (handled || url.isNullOrBlank() || url == "about:blank") return
                    handled = true
                    temp.stopLoading()
                    onPopupRequested(url, gesture)
                    temp.post { temp.destroy() }
                }
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        handle(request?.url?.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        handle(url)
                    }
                }
                transport.webView = temp
                msg.sendToTarget()
                return true
            }

            // Scam pages fire alert/confirm boxes in a loop: allow two, then drop the rest.
            private fun tooMany(): Boolean = shield.isOn(pageSite) && ++dialogCount > 2

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (tooMany()) {
                    result?.cancel()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (tooMany()) {
                    result?.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (tooMany()) {
                    result?.cancel()
                    return true
                }
                return super.onJsPrompt(view, url, message, defaultValue, result)
            }

            // "Are you sure you want to leave?" traps: always let the person leave.
            override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (shield.isOn(pageSite)) {
                    result?.confirm()
                    return true
                }
                return super.onJsBeforeUnload(view, url, message, result)
            }
        }
        web.webChromeClient = chrome
    }

    /** Decides whether a navigation is allowed or silently blocked (and logged under "Blocked links"). */
    private fun handleNavigation(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        val scheme = uri.scheme?.lowercase() ?: return false
        val now = SystemClock.elapsedRealtime()

        if (scheme == "http" || scheme == "https") {
            if (!request.isForMainFrame) return false
            val url = uri.toString()
            if (allowedOnce == url) {
                allowedOnce = null
                lastUserNavAt = now
                return false
            }
            if (!shield.isOn(pageSite)) return false

            val current = view.url
            if (current.isNullOrBlank() || current.startsWith("about:")) return false
            val sameSite = siteKey(Uri.parse(current).host) == siteKey(uri.host)
            if (sameSite) {
                if (request.hasGesture()) lastUserNavAt = now
                return false
            }
            // Known ad / redirect domains never get through, tap or not.
            if (AdBlocker.isBlocked(uri.host) || AdBlocker.isAdUrl(uri)) {
                noteBlocked(url, false)
                return true
            }
            if (request.method != "GET") return false
            // A tap on a real link is fine. A tap on a blank area that jumps to another site is the
            // classic invisible-overlay redirect, so only anchors count.
            if (request.hasGesture() && !request.isRedirect && tappedLink(view)) {
                lastUserNavAt = now
                return false
            }
            // Server redirects that follow a real tap a moment ago (logins, mirror sites) are fine.
            if (request.isRedirect && now - lastUserNavAt < 8000) return false
            noteBlocked(url, false)
            return true
        }

        if (scheme == "about" || scheme == "blob" || scheme == "data" || scheme == "javascript") {
            return false
        }
        if (scheme == "file" || scheme == "content") return true

        // intent:, market:, tel:, mailto: and other app links
        if (!shield.isOn(pageSite)) {
            openOtherApp(uri.toString())
        } else if (request.hasGesture() && (scheme == "tel" || scheme == "mailto" || scheme == "sms")) {
            openOtherApp(uri.toString())
        } else if (request.hasGesture() && tappedLink(view)) {
            askToOpenApp(uri.toString())
        } else {
            countBlocked() // app-opening pages the person did not ask for
        }
        return true
    }

    private fun tappedLink(view: WebView): Boolean {
        val type = view.hitTestResult.type
        return type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
            type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
    }

    private fun onPopupRequested(url: String, gesture: Boolean) {
        val host = Uri.parse(url).host
        if (!shield.isOn(pageSite) || siteKey(host) == pageSite) {
            allowedOnce = url
            web.loadUrl(url)
        } else {
            // Pop-ups to other sites are blocked whether or not a tap started them: the tap is
            // usually an invisible ad layer. Anything wanted can be opened from "Blocked links".
            noteBlocked(url, true)
        }
    }

    /** Remembers what was blocked and tells the person once in a while, without a dialog. */
    private fun noteBlocked(url: String, popup: Boolean) {
        countBlocked()
        synchronized(blockedLinks) {
            blockedLinks.remove(url)
            blockedLinks.add(0, url)
            while (blockedLinks.size > 15) blockedLinks.removeAt(blockedLinks.size - 1)
        }
        runOnUiThread {
            val now = SystemClock.elapsedRealtime()
            if (now - lastToastAt > 2500) {
                lastToastAt = now
                val host = Uri.parse(url).host ?: url
                Toast.makeText(
                    this,
                    getString(if (popup) R.string.popup_blocked_toast else R.string.redirect_blocked_toast, host),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showBlockedLinks() {
        val list = synchronized(blockedLinks) { ArrayList(blockedLinks) }
        if (list.isEmpty()) {
            Toast.makeText(this, R.string.blocked_none, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { Uri.parse(it).host ?: it }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.blocked_title)
            .setItems(labels) { _, i ->
                allowedOnce = list[i]
                web.loadUrl(list[i])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateBlockList() {
        Toast.makeText(this, R.string.list_updating, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread {
            val n = AdBlocker.update(app)
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (n > 0) getString(R.string.list_updated, n) else getString(R.string.list_update_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    /** Lets the in-page shield script report what it removed. */
    private inner class ShieldBridge {
        @JavascriptInterface
        fun hit() {
            countBlocked()
        }
    }

    private fun askToOpen(url: String, label: String, titleRes: Int, msgRes: Int) {
        if (promptOpen) return
        promptOpen = true
        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(getString(msgRes, label) + "\n\n" + url.take(200))
            .setPositiveButton(R.string.allow) { _, _ ->
                allowedOnce = url
                web.loadUrl(url)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> declined.add(url) }
            .setOnDismissListener { promptOpen = false }
            .show()
    }

    private fun askToOpenApp(url: String) {
        if (promptOpen) return
        promptOpen = true
        AlertDialog.Builder(this)
            .setTitle(R.string.app_title)
            .setMessage(getString(R.string.app_msg) + "\n\n" + url.take(200))
            .setPositiveButton(R.string.allow) { _, _ -> openOtherApp(url) }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { promptOpen = false }
            .show()
    }

    private fun openOtherApp(url: String) {
        try {
            val intent = if (url.startsWith("intent:")) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    component = null
                    selector = null
                }
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun looksLikeVideo(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        return VIDEO_EXTENSIONS.any { path.endsWith(it) } || looksLikePlaylist(uri) || looksLikeDash(uri)
    }

    /** Same video, different tracking tokens: ignore the query, unless the path has no file name to tell videos apart. */
    private fun keyOf(uri: Uri): String {
        val path = uri.path ?: ""
        val base = (uri.host ?: "") + path
        val lower = path.lowercase()
        val hasExt = Regex("\\.[a-z0-9]{2,5}$").containsMatchIn(lower)
        val q = uri.query
        return if (!hasExt && !q.isNullOrEmpty()) "$base?$q" else base
    }

    /** HLS playlists are not always called .m3u8: also catch ".m3u8" inside the query or path. */
    private fun looksLikePlaylist(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".m3u") || path.contains(".m3u8/")) return true
        val q = (uri.query ?: "").lowercase()
        return q.contains(".m3u8") || q.contains("m3u8")
    }

    /** DASH manifests: .mpd in the path, or ".mpd" inside the query. */
    private fun looksLikeDash(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        if (path.endsWith(".mpd") || path.contains(".mpd/")) return true
        return (uri.query ?: "").lowercase().contains(".mpd")
    }

    /** Page scripts call this (on a background thread) when they load something that is an HLS playlist. */
    private inner class Sniffer {
        @JavascriptInterface
        fun found(url: String?, frame: String?, kind: String?) {
            if (url.isNullOrBlank() || url.length > 4000) return
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return
            if (shield.isOn(pageSite) && AdBlocker.isBlocked(uri.host)) return
            noteVideo(uri, frame?.takeIf { it.startsWith("http") } ?: pageUrl, kind != "file", kind == "dash")
        }
    }

    /** Called on a background thread for every video file the page requests. */
    private fun noteVideo(
        uri: Uri,
        referer: String?,
        stream: Boolean,
        dash: Boolean = false,
        headers: Map<String, String> = emptyMap()
    ) {
        val key = keyOf(uri)
        val item: Detected = synchronized(detected) {
            val existing = detected.firstOrNull { it.key == key }
            if (existing != null) {
                // The same video asked for again: keep the richer set of headers (the first request may lack the token).
                if (headers.size > existing.headers.size) existing.headers = HashMap(headers)
                return
            }
            if (detected.size >= 40) return
            Detected(key, uri.toString(), referer, stream, dash).also {
                it.headers = HashMap(headers)
                detected.add(it)
            }
        }
        runOnUiThread { updateVideoButton() }
        if (!stream) {
            val ua = userAgent
            probePool.execute {
                probeFile(item, referer ?: pageUrl, ua)
                item.probed = true
                runOnUiThread { updateVideoButton() }
            }
        }
        if (stream) {
            val ua = userAgent
            probePool.execute {
                try {
                    item.info = if (dash) {
                        Dash.probe(item.url, referer ?: pageUrl, ua, item.headers)
                    } else {
                        Hls.probe(item.url, referer ?: pageUrl, ua, item.headers)
                    }
                } catch (e: Exception) {
                    // leave it unprobed
                }
                item.probed = true
                runOnUiThread { updateVideoButton() }
            }
        }
    }

    /** Finds the size and length of a plain video file so the list can tell videos apart. */
    private fun probeFile(item: Detected, referer: String?, ua: String?) {
        val headers = HashMap<String, String>()
        val skip = setOf("range", "host", "content-length", "connection", "accept-encoding", "cookie")
        for ((k, v) in item.headers) if (k.lowercase() !in skip) headers[k] = v
        if (!referer.isNullOrBlank() && headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = referer
        if (!ua.isNullOrBlank() && headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = ua
        CookieManager.getInstance().getCookie(item.url)?.let { headers["Cookie"] = it }
        try {
            val c = java.net.URL(item.url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 10000
            c.requestMethod = "GET"
            for ((k, v) in headers) c.setRequestProperty(k, v)
            c.setRequestProperty("Range", "bytes=0-0")
            val range = c.getHeaderField("Content-Range")
            val total = range?.substringAfterLast('/')?.toLongOrNull()
            item.size = total ?: c.contentLengthLong
            item.mime = c.contentType?.substringBefore(';')?.trim()?.lowercase()
            c.disconnect()
        } catch (e: Exception) {
            // size stays unknown
        }
        try {
            val r = android.media.MediaMetadataRetriever()
            r.setDataSource(item.url, headers)
            item.durationMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: -1L
            r.release()
        } catch (e: Exception) {
            // duration stays unknown
        }
    }

    /** Playlists listed inside a master playlist are hidden: the master already covers them. */
    private fun visibleDetected(): List<Detected> {
        val all = synchronized(detected) { ArrayList(detected) }
        val hidden = HashSet<String>()
        for (d in all) {
            val info = d.info ?: continue
            if (info.master) {
                for (c in info.children) {
                    hidden.add(keyOf(Uri.parse(c)))
                }
            }
        }
        // Chunk files that sit next to a DASH manifest are its parts, not separate videos.
        // A manifest at the site's root folder says nothing about which files are its parts, so skip those.
        val dashDirs = all.filter { it.dash }
            .map { it.url.substringBefore('?').substringBeforeLast('/') + "/" }
            .filter { (Uri.parse(it).path ?: "").length > 1 }
        return all.filter { d ->
            d.key !in hidden && (d.stream || dashDirs.none { d.url.startsWith(it) })
        }
    }

    private fun updateVideoButton() {
        val count = visibleDetected().size
        btnVideos.visibility = if (count > 0) View.VISIBLE else View.GONE
        btnVideos.text = getString(R.string.videos_found, count)
    }

    private fun describe(d: Detected, number: Int): String {
        val name = URLUtil.guessFileName(d.url, null, null)
        val host = Uri.parse(d.url).host ?: ""
        val tags = ArrayList<String>()
        if (!d.stream) {
            if (d.size > 0) tags.add(android.text.format.Formatter.formatShortFileSize(this, d.size))
            if (d.durationMs > 0) tags.add(formatDuration(d.durationMs / 1000.0))
            if (tags.isEmpty() && !d.probed) tags.add("...")
            val head = if (tags.isEmpty()) "" else tags.joinToString(" \u2022 ") + "\n"
            return "$number. " + head + name + "\n" + host
        }
        val info = d.info
        tags.add(getString(if (d.dash) R.string.dash_label else R.string.stream_label))
        if (info != null) {
            if ((info.master || d.dash) && info.heights.isNotEmpty()) tags.add(info.heights.first().toString() + "p")
            info.codec?.let { tags.add(it) }
            if (info.durationSec >= 1) tags.add(formatDuration(info.durationSec))
            if (info.live) tags.add(getString(R.string.stream_live))
            if (info.unsupported != null) tags.add(getString(R.string.stream_protected))
        } else if (!d.probed) {
            tags.add("...")
        }
        return "$number. " + tags.joinToString(" \u2022 ") + "\n" + name + " \u2022 " + host
    }

    private fun formatDuration(sec: Double): String {
        val t = sec.toLong()
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun showVideoList() {
        val list = visibleDetected()
        if (list.isEmpty()) return
        val labels = list.mapIndexed { i, d -> describe(d, i + 1) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.videos_title)
            .setItems(labels) { _, i -> showVideoActions(list[i], i + 1) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showVideoActions(d: Detected, number: Int) {
        val items = arrayOf(
            getString(R.string.video_download),
            getString(R.string.video_preview),
            getString(R.string.send_to_1dm),
            getString(R.string.batch_add)
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.video_number, number))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> askNameThenDownload(d, number)
                    1 -> PlayerActivity.startUrl(this, d.url, d.referer ?: web.url, userAgent, d.stream && !d.dash, d.dash)
                    2 -> ExternalDownloader.send(this, d.url, d.referer ?: web.url, userAgent)
                    3 -> addToBatch(d)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Lets the person name the file (for example "Episode 1") before it is saved. */
    private fun askNameThenDownload(d: Detected, number: Int) {
        val title = (web.title ?: "").trim().ifEmpty { "video" }
        val multiple = visibleDetected().size > 1
        val suggestion = Downloads.sanitize(if (multiple) "$title ($number)" else title).take(80)
        val input = android.widget.EditText(this).apply {
            setText(suggestion)
            setSelectAllOnFocus(true)
            setSingleLine(true)
            setTextColor(resources.getColor(R.color.text, theme))
        }
        val box = android.widget.FrameLayout(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(R.string.name_title)
            .setView(box)
            .setPositiveButton(R.string.video_download) { _, _ ->
                val name = Downloads.sanitize(input.text.toString().trim().ifEmpty { suggestion })
                startDownload(d, name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startDownload(d: Detected, chosenName: String, quality: Int = Prefs.quality) {
        val ua = web.settings.userAgentString
        if (!d.stream) {
            val m = d.mime?.takeIf { it.startsWith("video/") || it == "application/octet-stream" }
            Downloads.enqueue(this, d.url, ua, null, m, d.referer ?: web.url, chosenName, headersFor(d))
            return
        }
        val info = d.info
        if (info != null && info.live) {
            Toast.makeText(this, R.string.stream_live_cannot, Toast.LENGTH_LONG).show()
            return
        }
        if (info?.unsupported != null) {
            Toast.makeText(this, info.unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val name = chosenName.take(80)
        val referer = d.referer ?: web.url
        val heights = info?.heights ?: emptyList()
        val extra = headersFor(d)
        // A saved default skips the question; the downloader falls back to a lower quality if needed.
        val preferred = quality
        if (preferred > 0) {
            HlsService.start(this, d.url, referer, ua, name, preferred, extra)
            return
        }
        if (heights.size < 2) {
            HlsService.start(this, d.url, referer, ua, name, Int.MAX_VALUE, extra)
            return
        }
        val labels = ArrayList<String>()
        labels.add(getString(R.string.quality_best, heights.first()))
        for (h in heights) labels.add(h.toString() + "p")
        AlertDialog.Builder(this)
            .setTitle(R.string.quality_title)
            .setItems(labels.toTypedArray()) { _, i ->
                val max = if (i == 0) Int.MAX_VALUE else heights[i - 1]
                HlsService.start(this, d.url, referer, ua, name, max, extra)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleShield() {
        if (pageSite.isEmpty()) return
        val nowOn = shield.toggle(pageSite)
        updateShieldIcon()
        val msg = if (nowOn) {
            getString(R.string.shield_on_toast, pageSite, blocked.get())
        } else {
            getString(R.string.shield_off_toast, pageSite)
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        web.reload()
    }

    private fun updateShieldIcon() {
        val on = shield.isOn(pageSite)
        btnShield.setImageResource(if (on) R.drawable.ic_shield_on else R.drawable.ic_shield_off)
        btnShield.contentDescription = getString(if (on) R.string.shield_is_on else R.string.shield_is_off)
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menuInflater.inflate(R.menu.browser_menu, menu.menu)
        menu.menu.findItem(R.id.action_desktop).isChecked = desktopSite
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_batch -> {
                    showBatch()
                    true
                }
                R.id.action_engine -> {
                    showSearchEngines()
                    true
                }
                R.id.action_add_bookmark -> {
                    addBookmark()
                    true
                }
                R.id.action_bookmarks -> {
                    showPages(R.string.menu_bookmarks, BrowserStore.bookmarks(this)) { BrowserStore.removeBookmark(this, it) }
                    true
                }
                R.id.action_history -> {
                    showPages(R.string.menu_history, BrowserStore.history(this)) { BrowserStore.removeHistory(this, it) }
                    true
                }
                R.id.action_clear -> {
                    confirmClearData()
                    true
                }
                R.id.action_quality -> {
                    showDefaultQuality()
                    true
                }
                R.id.action_desktop -> {
                    toggleDesktopSite()
                    true
                }
                R.id.action_find -> {
                    findTitleDialog()
                    true
                }
                R.id.action_reload -> {
                    web.reload()
                    true
                }
                R.id.action_forward -> {
                    if (web.canGoForward()) web.goForward()
                    true
                }
                R.id.action_external -> {
                    openExternal()
                    true
                }
                R.id.action_downloads -> {
                    startActivity(Intent(this, DownloadsActivity::class.java))
                    true
                }
                R.id.action_copy -> {
                    copyLink()
                    true
                }
                R.id.action_blocked -> {
                    showBlockedLinks()
                    true
                }
                R.id.action_update_list -> {
                    updateBlockList()
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun openExternal() {
        openExternalUrl(web.url ?: startUrl)
    }

    private fun showDownloadFailed(msg: String, page: String?, url: String, referer: String?, ua: String?) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dl_failed_title)
            .setMessage(msg + "\n\n" + getString(R.string.dl_failed_hint_1dm))
            .setPositiveButton(R.string.send_to_1dm) { _, _ -> ExternalDownloader.send(this, url, referer, ua) }
            .setNeutralButton(R.string.menu_external) { _, _ ->
                openExternalUrl(page ?: web.url ?: startUrl)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                    getString(R.string.open_with)
                )
            )
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyLink() {
        val url = web.url ?: startUrl
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("link", url))
        Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        Downloads.failureListener = null
        HlsService.failureListener = null
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        Downloads.failureListener = { msg, page, url, ua -> showDownloadFailed(msg, page, url, page, ua) }
        HlsService.failureListener = { msg, url, ref, ua -> showDownloadFailed(msg, ref, url, ref, ua) }
        web.onResume()
    }

    override fun onDestroy() {
        probePool.shutdownNow()
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val EXTRA_URL = "url"
        private const val HOME_URL = "about:blank"

        /** Containers HEVC (H.265) video usually arrives in, plus the other common ones. */
        private val VIDEO_EXTENSIONS = listOf(
            ".mp4", ".webm", ".m4v", ".mov", ".mkv", ".hevc", ".h265", ".265",
            ".avi", ".flv", ".3gp", ".wmv", ".ogv", ".mts", ".m2ts"
        )

        private const val SNIFFER_JS = """
(function(){
  if (window.__mhSniffed) return;
  window.__mhSniffed = true;
  var B = window.MhSniff;
  if (!B) return;
  var seen = {};
  function abs(u){ try { return new URL(u, location.href).href; } catch(e){ return null; } }
  function report(u, kind){
    u = abs(u);
    if (!u || !/^https?:/i.test(u) || seen[u]) return;
    seen[u] = 1;
    try { B.found(u, location.href, kind || 'hls'); } catch(e){}
  }
  function reportMedia(u){
    if (!u || typeof u !== 'string' || /^(blob|data):/i.test(u)) return;
    if (urlLooksHls(u)) report(u, 'hls'); else if (urlLooksDash(u)) report(u, 'dash'); else report(u, 'file');
  }
  function urlLooksHls(u){ return typeof u === 'string' && /\.m3u8?(\?|#|$|\/)|m3u8/i.test(u); }
  function urlLooksDash(u){ return typeof u === 'string' && /\.mpd(\?|#|$|\/)/i.test(u); }
  function typeLooksHls(t){ return /mpegurl/i.test(t || ''); }
  function typeLooksDash(t){ return /dash\+xml/i.test(t || ''); }
  function textLooksDash(t){ return typeof t === 'string' && /<MPD[\s>]/.test(t.substr(0, 1500)); }
  function skipType(t){ return /^(video|audio|image|font)\//i.test(t || '') || /(javascript|css|html)/i.test(t || ''); }

  var of = window.fetch;
  if (of) {
    window.fetch = function(input, init){
      var u = (typeof input === 'string') ? input : (input && input.url);
      if (urlLooksHls(u)) report(u); else if (urlLooksDash(u)) report(u, 'dash');
      var p = of.apply(this, arguments);
      try {
        p.then(function(r){
          try {
            var ct = r.headers.get('content-type') || '';
            if (typeLooksHls(ct)) { report(r.url || u); return; }
            if (typeLooksDash(ct)) { report(r.url || u, 'dash'); return; }
            if (skipType(ct) || !r.body || urlLooksHls(u) || urlLooksDash(u)) return;
            var rd = r.clone().body.getReader();
            rd.read().then(function(x){
              try { rd.cancel(); } catch(e){}
              if (x && x.value && x.value.length > 6) {
                var head = String.fromCharCode.apply(null, x.value.subarray(0, Math.min(x.value.length, 1500)));
                if (head.substr(0, 7) === '#EXTM3U') report(r.url || u);
                else if (textLooksDash(head)) report(r.url || u, 'dash');
              }
            }).catch(function(){});
          } catch(e){}
        }).catch(function(){});
      } catch(e){}
      return p;
    };
  }

  var xo = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function(method, url){
    try {
      var self = this, u = url;
      if (urlLooksHls(String(u))) report(String(u)); else if (urlLooksDash(String(u))) report(String(u), 'dash');
      this.addEventListener('readystatechange', function(){
        try {
          if (self.readyState === 2) {
            var ct = self.getResponseHeader('content-type') || '';
            if (typeLooksHls(ct)) report(self.responseURL || String(u));
            else if (typeLooksDash(ct)) report(self.responseURL || String(u), 'dash');
          } else if (self.readyState === 4 && (self.responseType === '' || self.responseType === 'text')) {
            var t = self.responseText;
            if (t && t.length < 4000000) {
              if (t.substr(0, 7) === '#EXTM3U') report(self.responseURL || String(u));
              else if (textLooksDash(t)) report(self.responseURL || String(u), 'dash');
            }
          }
        } catch(e){}
      });
    } catch(e){}
    return xo.apply(this, arguments);
  };

  function scan(){
    try {
      var els = document.querySelectorAll('video, video source');
      for (var i = 0; i < els.length; i++) {
        var s = els[i].currentSrc || els[i].src || els[i].getAttribute('src');
        reportMedia(s);
      }
    } catch(e){}
  }
  try {
    var d = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
    if (d && d.set) {
      Object.defineProperty(HTMLMediaElement.prototype, 'src', {
        configurable: true, enumerable: d.enumerable, get: d.get,
        set: function(v){ try { if (this.tagName === 'VIDEO') reportMedia(String(v)); } catch(e){} return d.set.call(this, v); }
      });
    }
  } catch(e){}
  document.addEventListener('DOMContentLoaded', scan);
  window.addEventListener('load', scan);
  setInterval(scan, 3000);
})();
"""

        fun start(ctx: Context, url: String) {
            ctx.startActivity(Intent(ctx, BrowserActivity::class.java).putExtra(EXTRA_URL, url))
        }
    }

    private fun countBlocked() {
        blocked.incrementAndGet()
        blockedSinceSave.incrementAndGet()
    }

    private fun goHome() {
        web.stopLoading()
        web.loadUrl(HOME_URL)
        showHomeView()
    }

    /** The start page: search box, blocked count and the bookmarked sites as shortcuts. */
    private fun showHomeView() {
        homePage.visibility = View.VISIBLE
        urlText.text = getString(R.string.home)
        synchronized(detected) { detected.clear() }
        updateVideoButton()
        BrowserStore.addBlocked(this, blockedSinceSave.getAndSet(0))
        findViewById<TextView>(R.id.homeStats).text =
            getString(R.string.home_blocked, BrowserStore.blockedTotal(this))

        val sites = BrowserStore.bookmarks(this).take(12).ifEmpty {
            listOf(
                BrowserStore.Page("Google", "https://www.google.com/"),
                BrowserStore.Page("YouTube", "https://m.youtube.com/")
            )
        }
        val tiles = findViewById<android.widget.LinearLayout>(R.id.homeTiles)
        tiles.removeAllViews()
        val dp = resources.displayMetrics.density
        for (row in sites.chunked(4)) {
            val line = android.widget.LinearLayout(this)
            for (site in row) {
                val tile = TextView(this).apply {
                    val label = site.title.take(10)
                    text = label.take(1).uppercase() + "\n" + label
                    gravity = android.view.Gravity.CENTER
                    maxLines = 2
                    textSize = 14f
                    setTextColor(resources.getColor(R.color.text, theme))
                    setBackgroundResource(R.color.bar)
                    setOnClickListener { web.loadUrl(site.url) }
                    setOnLongClickListener {
                        BrowserStore.removeBookmark(context, site.url)
                        showHomeView()
                        true
                    }
                }
                val size = android.widget.LinearLayout.LayoutParams(0, (76 * dp).toInt(), 1f)
                size.setMargins((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                line.addView(tile, size)
            }
            // Empty places keep a short last row the same tile width.
            repeat(4 - row.size) { line.addView(View(this), android.widget.LinearLayout.LayoutParams(0, 1, 1f)) }
            tiles.addView(line)
        }
    }

    private fun rememberTab() {
        val tab = tabs[currentTab]
        tab.url = web.url ?: tab.url
        tab.title = web.title.orEmpty()
    }

    private fun loadTab(i: Int) {
        currentTab = i
        btnTabs.text = tabs.size.toString()
        clearBack = true
        web.stopLoading()
        web.loadUrl(tabs[i].url)
    }

    private fun newTab(url: String) {
        if (tabs.size >= 8) {
            Toast.makeText(this, R.string.tab_limit, Toast.LENGTH_SHORT).show()
            return
        }
        rememberTab()
        tabs.add(Tab(url))
        loadTab(tabs.size - 1)
    }

    private fun closeTab() {
        if (tabs.size == 1) {
            finish()
            return
        }
        tabs.removeAt(currentTab)
        loadTab(currentTab.coerceAtMost(tabs.size - 1))
    }

    private fun showTabs() {
        rememberTab()
        val labels = tabs.mapIndexed { i, t ->
            val name = if (t.url == HOME_URL) getString(R.string.home) else t.title.ifBlank { Uri.parse(t.url).host ?: t.url }
            if (i == currentTab) "\u25CF $name" else name
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.tabs_title)
            .setItems(labels) { _, i ->
                if (i != currentTab) {
                    rememberTab()
                    loadTab(i)
                }
            }
            .setPositiveButton(R.string.tab_new) { _, _ -> newTab(HOME_URL) }
            .setNeutralButton(R.string.tab_close) { _, _ -> closeTab() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAddressDialog() {
        val input = android.widget.EditText(this).apply {
            setText(web.url.orEmpty())
            hint = getString(R.string.address_hint)
            setSingleLine(true)
            setSelectAllOnFocus(true)
            setTextColor(resources.getColor(R.color.text, theme))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this)
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)
        val dialog = AlertDialog.Builder(this)
            .setTitle(BrowserStore.engine(this).name)
            .setView(box)
            .setPositiveButton(R.string.address_go) { _, _ -> openTyped(input.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        input.setOnEditorActionListener { _, _, _ ->
            openTyped(input.text.toString())
            dialog.dismiss()
            true
        }
        dialog.show()
        input.requestFocus()
    }

    private fun openTyped(typed: String) {
        if (typed.isNotBlank()) web.loadUrl(BrowserStore.addressFor(this, typed))
    }

    private fun showSearchEngines() {
        val names = BrowserStore.engines.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_engine)
            .setSingleChoiceItems(names, BrowserStore.engineIndex(this)) { dialog, i ->
                BrowserStore.setEngine(this, i)
                dialog.dismiss()
                web.loadUrl(BrowserStore.engines[i].home)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun addBookmark() {
        val url = web.url?.takeIf { it.startsWith("http") } ?: return
        BrowserStore.addBookmark(this, web.title?.takeIf { it.isNotBlank() } ?: url, url)
        Toast.makeText(this, R.string.bookmark_added, Toast.LENGTH_SHORT).show()
    }

    /** Bookmarks or history: tap opens the page, long-press removes it. */
    private fun showPages(title: Int, pages: List<BrowserStore.Page>, remove: (String) -> Unit) {
        if (pages.isEmpty()) {
            Toast.makeText(this, R.string.list_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = pages.map { it.title + "\n" + (Uri.parse(it.url).host ?: it.url) }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, i -> web.loadUrl(pages[i].url) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()
        dialog.listView.setOnItemLongClickListener { _, _, i, _ ->
            remove(pages[i].url)
            dialog.dismiss()
            Toast.makeText(this, R.string.page_removed, Toast.LENGTH_SHORT).show()
            true
        }
    }

    /** Leaves bookmarks, downloads and the main screen's saved sources alone. */
    private fun confirmClearData() {
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_clear)
            .setMessage(R.string.clear_message)
            .setPositiveButton(R.string.clear_yes) { _, _ ->
                BrowserStore.clearHistory(this)
                web.clearHistory()
                web.clearCache(true)
                CookieManager.getInstance().removeAllCookies(null)
                Toast.makeText(this, R.string.cleared, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun addToBatch(d: Detected) {
        if (batch.none { it.key == d.key }) batch.add(d)
        Toast.makeText(this, getString(R.string.batch_added, batch.size), Toast.LENGTH_SHORT).show()
    }

    private fun showBatch() {
        if (batch.isEmpty()) {
            Toast.makeText(this, R.string.batch_empty, Toast.LENGTH_LONG).show()
            return
        }
        val labels = batch.mapIndexed { i, d -> describe(d, i + 1) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_batch)
            // Tap a video to take it off the list.
            .setItems(labels) { _, i ->
                batch.removeAt(i)
                showBatch()
            }
            .setPositiveButton(R.string.video_download) { _, _ -> askBatchNames() }
            .setNeutralButton(R.string.batch_clear) { _, _ -> batch.clear() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askBatchNames() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun field(hintId: Int, start: String, number: Boolean) = android.widget.EditText(this).apply {
            hint = getString(hintId)
            setText(start)
            setSingleLine(true)
            setTextColor(resources.getColor(R.color.text, theme))
            if (number) inputType = android.text.InputType.TYPE_CLASS_NUMBER
            box.addView(this)
        }
        val show = field(R.string.batch_show, "", false)
        val season = field(R.string.batch_season, "1", true)
        val first = field(R.string.batch_first, "1", true)
        AlertDialog.Builder(this)
            .setTitle(R.string.batch_names)
            .setView(box)
            .setPositiveButton(R.string.video_download) { _, _ ->
                val name = show.text.toString().trim().ifEmpty { "Show" }
                val s = season.text.toString().toIntOrNull() ?: 1
                val e = first.text.toString().toIntOrNull() ?: 1
                if (Prefs.quality > 0) {
                    downloadBatch(name, s, e, Prefs.quality)
                } else {
                    val values = intArrayOf(Int.MAX_VALUE, 1080, 720, 480, 360, 1)
                    val labels = arrayOf(
                        getString(R.string.quality_highest), "1080p", "720p", "480p", "360p",
                        getString(R.string.quality_lowest)
                    )
                    AlertDialog.Builder(this)
                        .setTitle(R.string.quality_title)
                        .setItems(labels) { _, i -> downloadBatch(name, s, e, values[i]) }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun downloadBatch(show: String, season: Int, first: Int, quality: Int) {
        val saved = Downloads.dir(this).listFiles()?.map { it.nameWithoutExtension }?.toSet() ?: emptySet()
        var skipped = 0
        batch.forEachIndexed { i, d ->
            val name = Downloads.sanitize(String.format("%s S%02dE%02d", show.take(60), season, first + i))
            if (name in saved) skipped++ else startDownload(d, name, quality)
        }
        Toast.makeText(this, getString(R.string.batch_started, batch.size - skipped, skipped), Toast.LENGTH_LONG).show()
        batch.clear()
    }

    private fun showDefaultQuality() {
        // Lowest is a limit of 1: nothing fits under it, so the downloader takes the smallest one.
        val values = intArrayOf(0, Int.MAX_VALUE, 1080, 720, 480, 360, 1)
        val labels = arrayOf(
            getString(R.string.quality_ask), getString(R.string.quality_highest),
            "1080p", "720p", "480p", "360p", getString(R.string.quality_lowest)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_quality)
            .setSingleChoiceItems(labels, values.indexOf(Prefs.quality)) { dialog, i ->
                Prefs.setQuality(this, values[i])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleDesktopSite() {
        desktopSite = !desktopSite
        userAgent = if (desktopSite) DESKTOP_UA else mobileUserAgent
        web.settings.userAgentString = userAgent
        web.settings.useWideViewPort = desktopSite
        web.settings.loadWithOverviewMode = desktopSite
        web.reload()
    }

    /** Sends a selected or entered title to the main title finder. */
    private fun findTitleDialog() {
        web.evaluateJavascript("(function(){try{return String(window.getSelection())}catch(e){return ''}})()") { raw ->
            val selected = try {
                if (raw == null || raw == "null") "" else org.json.JSONArray("[$raw]").getString(0)
            } catch (e: Exception) { "" }
            val input = android.widget.EditText(this).apply {
                setText(selected.trim().take(100))
                setSingleLine()
                hint = getString(R.string.find_title_hint)
                setSelection(text.length)
            }
            val pad = (20 * resources.displayMetrics.density).toInt()
            val box = android.widget.FrameLayout(this).apply {
                setPadding(pad, pad / 2, pad, 0)
                addView(input)
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.menu_find)
                .setView(box)
                .setPositiveButton(R.string.find_title_go) { _, _ ->
                    val q = input.text.toString().trim()
                    if (q.isNotEmpty()) {
                        startActivity(Intent(this, MainActivity::class.java)
                            .putExtra(MainActivity.EXTRA_FIND, q)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }
}
