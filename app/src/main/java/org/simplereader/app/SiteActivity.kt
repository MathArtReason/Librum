package org.simplereader.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.View
import android.view.ViewGroup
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
import org.json.JSONObject
import ru.bookbrowser.SitePolicy
import java.io.ByteArrayInputStream

/** Only this process may initialize WebView or access its cookie database. */
class SiteActivity : Activity() {
    private lateinit var chrome: SearchChrome
    private var web: WebView? = null
    private val ui = Handler(Looper.getMainLooper())
    private var query: String? = null
    private var stay = false
    private var homeForward = false
    private var attempted = false
    private var expected = SitePolicy.HOME
    private var current = SitePolicy.HOME
    private var pageEpoch = 0
    private var closing = false
    private var vpnBound = false
    private var vpnCallback: ConnectivityManager.NetworkCallback? = null
    private var homeReset = false
    private var resetOnHome = false
    private lateinit var compact: String

    companion object {
        private var instances = 0
        private val MODAL = """Array.from(document.querySelectorAll('.modal')).some(x=>getComputedStyle(x).display!=='none'&&x.getBoundingClientRect().height>0)"""
        private val FORM = """const f=document.querySelector('form#searchForm');const i=document.querySelector('#searchFieldx');const b=f&&f.querySelector('button[type=submit]');const ready=f&&i&&b&&f.getAttribute('action')==='/s/'&&i.name==='q';"""
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instances++
        val network = intent.networkExtra(VPN_NETWORK)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        if (network == null || !connectivity.isVpn(network) ||
            !runCatching { connectivity.bindProcessToNetwork(network) }.getOrDefault(false)) {
            leaveOnVpnLoss()
            return
        }
        vpnBound = true
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) {
                if (lost == network) leaveOnVpnLoss()
            }
        }
        try {
            connectivity.watchInternetNetworks(callback, ui)
            vpnCallback = callback
        } catch (_: RuntimeException) {
            leaveOnVpnLoss()
            return
        }
        if (!connectivity.isVpn(network)) {
            leaveOnVpnLoss()
            return
        }
        expected = (savedInstanceState?.getString("url") ?: intent.getStringExtra("url"))?.takeIf(SitePolicy::isSite) ?: SitePolicy.HOME
        query = savedInstanceState?.getString("query") ?: intent.getStringExtra("query")
        stay = intent.getBooleanExtra("stay", false)
        homeForward = intent.getBooleanExtra("homeForward", false)
        homeReset = savedInstanceState?.getBoolean("homeReset") == true
        compact = assets.open("simplereader_bookbrowser_compact.js").bufferedReader().use { it.readText() }
        chrome = SearchChrome(this, ::back, ::home, ::forward, { leave() }, { leave(exitApp = true) },
            ::search, ::retry, editVpn = { leave(changeVpn = true) })
        chrome.profileControl(SitePolicy.isHome(expected))
        val input = savedInstanceState?.getString("input") ?: intent.getStringExtra("input")
        if (input != null) chrome.search.setText(input)
        setContentView(chrome.root)
        immersive()
        attach()
    }

    private fun leaveOnVpnLoss() {
        if (closing) return
        closing = true
        web?.stopLoading()
        setResult(RESULT_OK, Intent().putExtra("vpnLost", true))
        finish()
    }

    private fun attach() {
        val widget = try { WebView(this) } catch (_: Exception) {
            chrome.controls(false)
            chrome.status("Системный Android WebView недоступен. Проверьте настройки устройства.", true)
            return
        }
        web = widget
        widget.setBackgroundColor(Color.WHITE)
        widget.isVerticalScrollBarEnabled = false
        widget.overScrollMode = View.OVER_SCROLL_NEVER
        widget.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            safeBrowsingEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = (resources.configuration.fontScale * 100).toInt().coerceIn(100, 160)
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(widget, false) }
        widget.webViewClient = client
        widget.webChromeClient = WebChromeClient()
        widget.setDownloadListener { url, agent, disposition, mime, _ ->
            if (!closing && SitePolicy.isDownloadUrl(url)) {
                returnNative(current, agent, url, disposition, mime)
            }
        }
        chrome.body.addView(widget)
        chrome.status("Подключение к сайту…")
        widget.loadUrl(expected)
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !SitePolicy.isDownloadUrl(request.url.toString())

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            val decorative = !request.isForMainFrame && SitePolicy.isSite(url) && SitePolicy.blockResource(url, true, false)
            if (decorative || request.isForMainFrame && !SitePolicy.isDownloadUrl(url) || SitePolicy.blockForMode(url, false, false))
                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(byteArrayOf()))
            return null
        }

        override fun onPageStarted(view: WebView, url: String, icon: android.graphics.Bitmap?) {
            pageEpoch++
            if (SitePolicy.isSite(url)) current = url
            updateControls(view)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (closing || web !== view || view.url != url || !SitePolicy.isDownloadUrl(url)) return
            if (resetOnHome && SitePolicy.isHome(url)) { view.clearHistory(); resetOnHome = false }
            updateControls(view)
            CookieManager.getInstance().flush()
            if (!SitePolicy.isSite(url)) {
                chrome.status("Страница загрузки. Следуйте указаниям сайта.")
                view.visibility = View.VISIBLE
                return
            }
            val token = pageEpoch
            if (SitePolicy.isHome(url)) {
                view.evaluateJavascript("(function(){if($MODAL)return false;$FORM return !!ready;})()") { result ->
                    if (closing || token != pageEpoch) return@evaluateJavascript
                    if (result != "true") {
                        chrome.status("Следуйте указаниям сайта.", retry = true)
                        view.visibility = View.VISIBLE
                    } else if (query != null) {
                        submit(view)
                    } else {
                        chrome.status()
                        view.visibility = View.VISIBLE
                    }
                }
            } else {
                query = null
                if (SitePolicy.isSearch(url) || SitePolicy.isBook(url)) {
                    view.evaluateJavascript(compact) { result ->
                        if (closing || token != pageEpoch) return@evaluateJavascript
                        if (result == "\"compact\"" && !stay && !attempted) {
                            attempted = true
                            returnNative(url, view.settings.userAgentString)
                        } else {
                            chrome.status(if (result == "\"compact\"") "" else "Следуйте указаниям сайта.")
                            view.visibility = View.VISIBLE
                        }
                    }
                } else {
                    chrome.status()
                    view.visibility = View.VISIBLE
                }
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) chrome.status("Ответ сайта: HTTP ${response.statusCode}.", retry = true)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) chrome.status("Не удалось открыть страницу. Проверьте подключение.", retry = true)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (error.url == current || error.url == view.url) chrome.status("Ошибка TLS. Соединение остановлено.", retry = true)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (web === view) {
                destroyBrowser(view, rendererGone = true)
                chrome.controls(false)
                chrome.status("Системный браузер остановился.", retry = true)
            }
            return true
        }
    }

    private fun retry() {
        val widget = web
        if (widget == null) attach()
        else if (widget.url == current) widget.reload() else widget.loadUrl(current)
    }

    private fun home() {
        query = null
        chrome.search.text.clear()
        chrome.hideKeyboard()
        homeReset = true
        resetOnHome = true
        web?.loadUrl(SitePolicy.HOME)
    }

    private fun search() {
        val value = chrome.search.text.toString().trim()
        if (value.isBlank()) { chrome.search.requestFocus(); return }
        chrome.hideKeyboard()
        query = value
        chrome.status("Поиск…")
        val widget = web ?: return
        if (SitePolicy.isHome(widget.url.orEmpty())) submit(widget)
        else widget.loadUrl(SitePolicy.HOME)
    }

    private fun submit(widget: WebView) {
        val value = query ?: return
        val token = pageEpoch
        val js = "(function(){if($MODAL)return false;$FORM if(!ready)return false;i.value=${JSONObject.quote(value)};" +
            "i.dispatchEvent(new Event('input',{bubbles:true}));i.dispatchEvent(new Event('change',{bubbles:true}));b.click();return true;})()"
        widget.evaluateJavascript(js) { result ->
            if (closing || token != pageEpoch) return@evaluateJavascript
            if (result != "true") {
                chrome.status("Следуйте указаниям сайта.", retry = true)
            } else {
                query = null
                ui.postDelayed({
                    if (!closing && token == pageEpoch) chrome.status("Поиск не открыл новую страницу. Проверьте указания сайта.", true)
                }, 12_000)
            }
        }
    }

    private fun forward() {
        val view = web ?: return
        if (view.canGoForward()) view.goForward()
        else if (canForwardFromHome()) returnNative(current, view.settings.userAgentString, forwardFromHome = true)
    }

    private fun canForwardFromHome() = homeForward && !homeReset && SitePolicy.isHome(current)

    private fun updateControls(view: WebView) {
        chrome.controls(true, view.canGoBack(), view.canGoForward() || canForwardFromHome())
        chrome.profileControl(SitePolicy.isHome(current))
    }

    private fun back() {
        val view = web ?: return
        if (view.canGoBack()) view.goBack()
        else if (!SitePolicy.isHome(current)) home()
        else leave()
    }

    private fun returnNative(url: String, agent: String?, download: String? = null, disposition: String? = null,
        mime: String? = null, forwardFromHome: Boolean = false) {
        if (closing) return
        val manager = CookieManager.getInstance()
        manager.flush()
        // Export only first-party root cookies between our private activities. Cookie values are never logged.
        val header = manager.getCookie(SitePolicy.HOME)?.take(24_576)
        closing = true
        setResult(RESULT_OK, Intent().apply {
            putExtra("url", url); putExtra("input", chrome.search.text.toString()); putExtra("cookies", header)
            putExtra("homeReset", homeReset)
            putExtra("homeForward", forwardFromHome)
            putExtra("agent", agent); putExtra("download", download); putExtra("cd", disposition); putExtra("mime", mime)
        })
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun leave(exitApp: Boolean = false, changeVpn: Boolean = false) {
        if (closing) return
        closing = true
        setResult(RESULT_OK, Intent().putExtra("exit", true).putExtra("exitApp", exitApp).putExtra("homeReset", homeReset)
            .putExtra("changeVpn", changeVpn)
            .putExtra("url", current).putExtra("input", chrome.search.text.toString()))
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    @Deprecated("API 29 compatibility")
    override fun onBackPressed() = back()

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("url", current)
        outState.putString("query", query)
        outState.putBoolean("homeReset", homeReset)
        if (::chrome.isInitialized) outState.putString("input", chrome.search.text.toString())
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onPause() {
        web?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
        immersive()
    }

    private fun destroyBrowser(view: WebView, rendererGone: Boolean = false) {
        web = null
        if (!rendererGone) view.stopLoading()
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        web?.let(::destroyBrowser)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        vpnCallback?.let { connectivity.unregisterNetworkCallback(it) }
        if (vpnBound) connectivity.bindProcessToNetwork(null)
        instances--
        super.onDestroy()
        if (isFinishing && !isChangingConfigurations) ui.postDelayed({
            if (instances == 0) Process.killProcess(Process.myPid())
        }, 600)
    }
}

