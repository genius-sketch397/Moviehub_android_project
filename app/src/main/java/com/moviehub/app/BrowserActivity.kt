package com.moviehub.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.View
import android.webkit.CookieManager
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
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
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
    private lateinit var btnVideos: TextView
    private lateinit var startUrl: String

    private class Detected(val key: String, val url: String, val referer: String?, val stream: Boolean)
    private val detected = ArrayList<Detected>()
    @Volatile private var pageUrl: String = ""

    @Volatile
    private var pageSite = ""
    private val blocked = AtomicInteger(0)
    private var promptOpen = false
    private var allowedOnce: String? = null
    private val declined = HashSet<String>()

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
        fullscreen = findViewById(R.id.fullscreen)
        content = findViewById(R.id.content)
        shield = ShieldStore(this)
        bridge = DownloadBridge(applicationContext)
        btnVideos = findViewById(R.id.btnVideos)
        btnVideos.setOnClickListener { showVideoList() }

        val host = Uri.parse(startUrl).host
        pageSite = siteKey(host)
        urlText.text = host ?: startUrl
        updateShieldIcon()

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finish() }
        btnShield.setOnClickListener { toggleShield() }
        findViewById<ImageButton>(R.id.btnMore).setOnClickListener { showMenu(it) }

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
    }

    private fun setupWebView() {
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            userAgentString = userAgentString.replace("; wv", "")
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(bridge, "MhBridge")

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
                ) noteVideo(r.url, r.requestHeaders["Referer"] ?: pageUrl)
                if (r.isForMainFrame) return null
                if (!shield.isOn(pageSite)) return null
                val host = r.url.host ?: return null
                if (siteKey(host) != pageSite && AdBlocker.isBlocked(host)) {
                    blocked.incrementAndGet()
                    return AdBlocker.emptyResponse()
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageUrl = url ?: ""
                synchronized(detected) { detected.clear() }
                updateVideoButton()
                val host = Uri.parse(url ?: "").host
                if (host != null) {
                    pageSite = siteKey(host)
                    urlText.text = host
                }
                blocked.set(0)
                updateShieldIcon()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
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
                var handled = false
                fun handle(url: String?) {
                    if (handled || url.isNullOrBlank() || url == "about:blank") return
                    handled = true
                    temp.stopLoading()
                    onPopupRequested(url)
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
        }
        web.webChromeClient = chrome
    }

    /** Decides whether a navigation is allowed, blocked, or needs the person's OK. */
    private fun handleNavigation(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        val scheme = uri.scheme?.lowercase() ?: return false

        if (scheme == "http" || scheme == "https") {
            if (!request.isForMainFrame) return false
            val url = uri.toString()
            if (allowedOnce == url) {
                allowedOnce = null
                return false
            }
            if (!shield.isOn(pageSite)) return false

            val current = view.url
            if (current.isNullOrBlank() || current.startsWith("about:")) return false
            val currentSite = siteKey(Uri.parse(current).host)
            val targetSite = siteKey(uri.host)
            if (currentSite == targetSite) return false

            // A real tap on a link is fine. Redirects and scripted jumps are not.
            if (request.hasGesture() && !request.isRedirect) return false

            if (url in declined) return true
            askToOpen(url, uri.host ?: url, R.string.redirect_title, R.string.redirect_msg)
            return true
        }

        if (scheme == "about" || scheme == "blob" || scheme == "data" || scheme == "javascript") {
            return false
        }
        if (scheme == "file" || scheme == "content") return true

        // intent:, market:, tel:, mailto: and other app links
        val direct = !shield.isOn(pageSite) ||
            (request.hasGesture() && (scheme == "tel" || scheme == "mailto" || scheme == "sms"))
        if (direct) {
            openOtherApp(uri.toString())
        } else {
            askToOpenApp(uri.toString())
        }
        return true
    }

    private fun onPopupRequested(url: String) {
        val host = Uri.parse(url).host
        if (!shield.isOn(pageSite) || siteKey(host) == pageSite) {
            allowedOnce = url
            web.loadUrl(url)
        } else if (url !in declined) {
            askToOpen(url, host ?: url, R.string.popup_title, R.string.popup_msg)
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
        return path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".m4v") ||
            path.endsWith(".mov") || path.endsWith(".mkv") || path.endsWith(".m3u8")
    }

    private fun noteVideo(uri: Uri, referer: String?) {
        val key = (uri.host ?: "") + (uri.path ?: "")
        synchronized(detected) {
            if (detected.size >= 30 || detected.any { it.key == key }) return
            detected.add(Detected(key, uri.toString(), referer,
                (uri.path ?: "").lowercase().endsWith(".m3u8")))
        }
        runOnUiThread { updateVideoButton() }
    }

    private fun updateVideoButton() {
        val count = synchronized(detected) { detected.size }
        btnVideos.visibility = if (count > 0) View.VISIBLE else View.GONE
        btnVideos.text = getString(R.string.videos_found, count)
    }

    private fun showVideoList() {
        val list = synchronized(detected) { ArrayList(detected) }
        if (list.isEmpty()) return
        val labels = list.map {
            (if (it.stream) getString(R.string.stream_label) + ": " else "") +
                URLUtil.guessFileName(it.url, null, null) + "\\n" + (Uri.parse(it.url).host ?: "")
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.videos_title)
            .setItems(labels) { _, i ->
                val d = list[i]
                if (d.stream) {
                    val title = (web.title ?: "").trim().ifEmpty { "video" }
                    HlsService.start(this, d.url, d.referer ?: web.url,
                        web.settings.userAgentString, Downloads.sanitize(title).take(80))
                } else {
                    Downloads.enqueue(this, d.url, web.settings.userAgentString, null, null, d.referer ?: web.url)
                }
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
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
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
                else -> false
            }
        }
        menu.show()
    }

    private fun openExternal() {
        val url = web.url ?: startUrl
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
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onDestroy() {
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URL = "url"

        fun start(ctx: Context, url: String) {
            ctx.startActivity(Intent(ctx, BrowserActivity::class.java).putExtra(EXTRA_URL, url))
        }
    }
}
