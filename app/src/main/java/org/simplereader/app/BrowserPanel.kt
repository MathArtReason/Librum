package org.simplereader.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import ru.bookbrowser.BookTransfer
import ru.bookbrowser.SitePolicy
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future

private const val VPN_PROGRESS_TIMEOUT_MILLIS = 45_000L

internal class BrowserState {
    var query = ""
    var position = -1
    val history = arrayListOf<String>()
    val scroll = hashMapOf<String, Pair<Int, Int>>()

    fun clear() {
        query = ""
        position = -1
        history.clear()
        scroll.clear()
    }

    fun visit(url: String, move: Int?) {
        if (move != null && move in history.indices) {
            position = move
            if (history[move] != url) scroll.remove(history[move])
            history[move] = url
        } else if (history.getOrNull(position) != url) {
            while (history.size > position + 1) scroll.remove(history.removeAt(history.lastIndex))
            history.add(url)
            if (history.size > 40) scroll.remove(history.removeAt(0))
            position = history.lastIndex
        }
    }
}

internal class BrowserPanel(private val host: Activity, private val state: BrowserState,
    private val http: SiteClient, private val askVpnPermission: (Intent) -> Unit,
    private val library: () -> Unit, private val exitApp: () -> Unit,
    private val fallback: (Intent) -> Unit, private val downloaded: (String) -> Unit) {
    private val diskless = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val connectivity = host.getSystemService(ConnectivityManager::class.java)
    private val profileStore = VpnProfileStore(host)
    private var vpnNetwork: Network? = null
    private var underlying: Network? = null
    private var consentNodes: List<String>? = null
    private var bootstrap: SubscriptionFetch? = null
    private var drainingVpn = false
    private var vpnStarting = false
    private var vpnGeneration = 0
    private var savedProfile = false
    private var vpnLaunched = false
    private var lastInput: String? = null
    private var networkJob: Future<*>? = null
    private var transfer: BookTransfer? = null
    private var closed = false
    private var ready = false
    private var reconnectOnRetry = false
    private var awaitingSite = false
    private var url = state.history.getOrNull(state.position) ?: SitePolicy.HOME
    private var form: SearchForm? = null
    private val history = state.history
    private val at get() = state.position
    private var epoch = 0
    private var activeResults: ListView? = null
    private var renderedUrl: String? = null
    private val chrome = SearchChrome(host, ::back, ::home, ::forward, library, exitApp, ::search, ::retry, ::chooseProfile)
    private val vpnWatchdog = Runnable {
        if (!closed && vpnStarting) showVpnFailure("Служба VPN перестала отвечать. Нажмите «Повторить».")
    }
    val view = chrome.root

    fun start() {
        chrome.search.setText(state.query)
        lastInput = profileStore.read()
        val saved = lastInput
        savedProfile = saved != null
        if (saved == null) showSetup() else connect(saved)
    }

    private fun showSetup(message: String = "") {
        chrome.profileControl(false)
        chrome.showVpn(::saveProfile, ::forgetProfile.takeIf { savedProfile })
        chrome.status(message, retry = lastInput != null)
    }

    private fun saveProfile(value: String): Boolean {
        if (closed || ready || vpnStarting || drainingVpn || bootstrap != null || consentNodes != null) return false
        try {
            profileStore.save(value)
        } catch (_: Exception) {
            chrome.status("Не удалось сохранить VPN-профиль.", retry = lastInput != null)
            return false
        }
        savedProfile = true
        connect(value)
        return true
    }

    private fun chooseProfile() {
        if (closed) return
        stopVpn()
        activeResults = null
        renderedUrl = null
        chrome.body.removeAllViews()
        showSetup()
    }

    private fun forgetProfile() {
        bootstrap?.cancel()
        bootstrap = null
        consentNodes = null
        stopVpn()
        profileStore.erase()
        lastInput = null
        savedProfile = false
        showSetup("Сохранённый профиль удалён.")
    }

    private fun stopVpn() {
        handler.removeCallbacks(vpnWatchdog)
        vpnGeneration++
        val launched = vpnLaunched
        ready = false; vpnLaunched = false; vpnStarting = false; vpnNetwork = null; drainingVpn = false
        epoch++
        transfer?.cancel(); transfer = null
        stopNetwork()
        if (launched) requestVpnStop()
    }

    private fun showVpnFailure(message: String) {
        stopVpn()
        activeResults = null
        renderedUrl = null
        chrome.body.removeAllViews()
        showSetup(message)
    }

    private fun expectVpnProgress() {
        handler.removeCallbacks(vpnWatchdog)
        handler.postDelayed(vpnWatchdog, VPN_PROGRESS_TIMEOUT_MILLIS)
    }

    private fun requestVpnStop() {
        try {
            host.startService(vpnStopIntent(host))
        } catch (_: RuntimeException) {
            host.stopService(Intent(host, LibrumVpnService::class.java))
        }
    }

    private fun waitForVpnStop(value: String) {
        drainingVpn = true
        chrome.status("Завершение предыдущего сеанса VPN Librum…")
        val token = ++vpnGeneration
        val deadline = SystemClock.elapsedRealtime() + 8_000
        requestVpnStop()
        val check = object : Runnable {
            override fun run() {
                if (closed || token != vpnGeneration) return
                val problem = connectivity.vpnConnectionProblem()
                if (problem == null || SystemClock.elapsedRealtime() >= deadline) {
                    drainingVpn = false
                    if (problem == null) connect(value) else showSetup(problem)
                } else {
                    handler.postDelayed(this, 100)
                }
            }
        }
        handler.post(check)
    }

    private fun connect(value: String) {
        if (closed || ready || vpnStarting || drainingVpn || bootstrap != null || consentNodes != null) return
        val input = subscriptionInput(value) ?: return
        lastInput = value
        val vpns = connectivity.vpnConnections()
        if (vpns.isNotEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && vpns.any { !it.isLibrumVpn() }) {
                showSetup(OTHER_VPN_MESSAGE)
            } else {
                waitForVpnStop(value)
            }
            return
        }
        val physical = connectivity.activeNetwork?.takeIf(connectivity::isPhysical)
        if (physical == null) {
            showSetup("Нет доступной сети для подключения к подписке.")
            return
        }
        chrome.controls(false)
        chrome.status("Получение VPN-профиля…")
        val request = SubscriptionFetch(host, physical)
        bootstrap = request
        networkJob = diskless.submit {
            try {
                val nodes = request.load(input)
                active()
                handler.post {
                    if (closed || bootstrap !== request) return@post
                    bootstrap = null
                    underlying = physical
                    consentNodes = nodes
                    requestConsent()
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                val message = (e as? VpnProblem)?.message ?: "Не удалось получить VPN-профиль. Проверьте адрес и соединение."
                handler.post {
                    if (closed || bootstrap !== request) return@post
                    bootstrap = null
                    showSetup(message)
                }
            }
        }
    }

    private fun requestConsent() {
        connectivity.vpnConnectionProblem()?.let { problem ->
            consentNodes = null
            showSetup(problem)
            return
        }
        try {
            val permission = VpnService.prepare(host)
            if (permission == null) vpnPermission(true) else askVpnPermission(permission)
        } catch (_: RuntimeException) {
            consentNodes = null
            showSetup("Не удалось запросить разрешение Android на встроенный VPN.")
        }
    }

    fun vpnPermission(granted: Boolean) {
        if (closed) return
        val nodes = consentNodes ?: return
        consentNodes = null
        if (!granted) {
            showSetup("Для поиска нужно разрешение Android на подключение VPN.")
            return
        }
        val physical = underlying
        val problem = connectivity.vpnConnectionProblem()
        if (physical == null || !connectivity.isPhysical(physical) || problem != null) {
            showSetup(problem ?: "Сеть для запуска VPN недоступна.")
            return
        }
        chrome.showSearch()
        chrome.status("Проверка VPN-узлов…")
        val token = ++vpnGeneration
        val shutdownDeadline = SystemClock.elapsedRealtime() + 8_000
        val callback = object : ResultReceiver(handler) {
            private var resolving = false

            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (closed || token != vpnGeneration) return
                if (resultCode == VPN_RESULT_STOPPING && SystemClock.elapsedRealtime() < shutdownDeadline) {
                    chrome.status("Завершение предыдущего сеанса VPN Librum…")
                    handler.postDelayed({
                        if (!closed && token == vpnGeneration) launchVpn(physical, nodes, this)
                    }, 200)
                    return
                }
                if (resultCode == VPN_RESULT_RESOLVING) {
                    if (!resolving) {
                        resolving = true
                        chrome.status("Определение адресов VPN-узлов…")
                    }
                    expectVpnProgress()
                    return
                }
                if (resultCode == VPN_RESULT_VERIFYING) {
                    chrome.status("Проверка доступа к каталогу через VPN…")
                    expectVpnProgress()
                    return
                }
                if (resultCode == VPN_RESULT_PROBING && resultData != null) {
                    expectVpnProgress()
                    val checked = resultData.getInt("checked")
                    val total = resultData.getInt("total")
                    chrome.status(if (checked < total) "Проверено VPN-узлов: $checked из $total"
                        else "Подключение встроенного VPN…")
                    return
                }
                handler.removeCallbacks(vpnWatchdog)
                vpnStarting = false
                val network = if (Build.VERSION.SDK_INT >= 33) resultData?.getParcelable(VPN_NETWORK, Network::class.java)
                    else @Suppress("DEPRECATION") resultData?.getParcelable<Network>(VPN_NETWORK)
                if (resultCode == VPN_RESULT_READY && network != null && connectivity.isVpn(network)) {
                    vpnNetwork = network
                    ready = true
                    navigate(url, at.takeIf { it >= 0 })
                } else {
                    showVpnFailure(resultData?.getString("message") ?: "Не удалось подключить встроенный VPN.")
                }
            }
        }
        launchVpn(physical, nodes, callback)
    }

    private fun launchVpn(physical: Network, nodes: List<String>, callback: ResultReceiver) {
        try {
            host.startForegroundService(vpnStartIntent(host, physical, nodes, callback))
            vpnStarting = true
            vpnLaunched = true
            expectVpnProgress()
        } catch (_: RuntimeException) {
            showVpnFailure("Android не разрешил запуск встроенного VPN.")
        }
    }

    private fun retry() {
        if (ready && !reconnectOnRetry) {
            navigate(url, at.takeIf { it >= 0 })
        } else {
            if (ready) stopVpn()
            lastInput?.let(::connect)
        }
    }

    private fun search() {
        if (!ready || closed || transfer != null) return
        val value = chrome.search.text.toString().trim()
        if (value.isBlank()) { chrome.search.requestFocus(); return }
        chrome.hideKeyboard()
        state.query = value
        val known = form
        if (known == null) navigate(SitePolicy.HOME, search = value)
        else navigate(known.request(value), search = value)
    }

    private fun home() {
        if (!ready || transfer != null) return
        state.clear()
        activeResults = null
        renderedUrl = null
        form = null
        chrome.search.text.clear()
        chrome.hideKeyboard()
        chrome.body.removeAllViews()
        navigate(SitePolicy.HOME)
    }

    private fun back() { if (at > 0) navigate(history[at - 1], at - 1) }
    private fun forward() { if (at + 1 in history.indices) navigate(history[at + 1], at + 1) }

    private fun stopNetwork() {
        networkJob?.cancel(true)
        http.interrupt()
    }

    private fun navigate(address: String, move: Int? = null, search: String? = null, afterFallback: Boolean = false) {
        if (!ready || closed || transfer != null || !SitePolicy.isSite(address)) return
        val network = vpnNetwork ?: return
        stopNetwork()
        reconnectOnRetry = false
        rememberScroll()
        url = address
        val token = ++epoch
        chrome.controls(true, at > 0, at + 1 in history.indices)
        chrome.status(if (search != null || SitePolicy.isSearch(address)) "Поиск…" else "Подключение к сайту…")
        networkJob = diskless.submit {
            try {
                var response = http.load(address, network)
                val page = response.second
                if (search != null && page is SitePage.Home) response = http.load(page.form.request(search), network)
                active()
                handler.post {
                    if (closed || token != epoch) return@post
                    url = response.first
                    val result = response.second
                    if (result is SitePage.Browser) {
                        showFallback(url, result.reason, search, stay = afterFallback)
                    } else {
                        state.visit(url, move)
                        render(result)
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                handler.post {
                    if (!closed && token == epoch) {
                        val siteError = e is IOException && e.message?.startsWith("Ответ сайта:") == true
                        reconnectOnRetry = e is IOException && e !is javax.net.ssl.SSLException && !siteError
                        val msg = if (e is javax.net.ssl.SSLException) "Ошибка TLS. Соединение остановлено."
                            else if (siteError) e.message.orEmpty()
                            else "Не удалось открыть страницу. Проверьте подключение."
                        chrome.profileControl(true)
                        chrome.status(msg, true)
                    }
                }
            }
        }
    }

    private fun showFallback(address: String, reason: String, search: String? = null, stay: Boolean = false, plain: Boolean = false) {
        if (closed || awaitingSite || !ready) return
        val network = vpnNetwork ?: return
        awaitingSite = true
        chrome.controls(false)
        chrome.status(reason)
        fallback(Intent(host, SiteActivity::class.java).apply {
            putExtra("url", address); putExtra("query", search); putExtra("input", chrome.search.text.toString())
            putExtra("stay", stay); putExtra("plain", plain)
            putExtra(VPN_NETWORK, network)
        })
    }

    fun fallbackResult(resultCode: Int, data: Intent?) {
        awaitingSite = false
        if (closed) return
        if (data?.getBooleanExtra("vpnLost", false) == true) {
            if (ready || vpnStarting) {
                val networkLost = underlying?.let { !connectivity.isPhysical(it) } == true
                showVpnFailure(if (networkLost) VPN_NETWORK_LOST_MESSAGE else "Соединение VPN Librum прервано.")
            }
            return
        }
        if (resultCode != Activity.RESULT_OK || data == null) { library(); return }
        if (data.getBooleanExtra("exitApp", false)) { exitApp(); return }
        if (data.getBooleanExtra("homeReset", false)) {
            state.clear()
            activeResults = null
            renderedUrl = null
            form = null
        }
        data.getStringExtra("input")?.let { chrome.search.setText(it) }
        if (data.getBooleanExtra("exit", false)) {
            data.getStringExtra("url")?.takeIf { SitePolicy.isSearch(it) || SitePolicy.isBook(it) }?.let {
                state.visit(it, null)
            }
            library()
            return
        }
        http.importSiteCookies(data.getStringExtra("cookies"))
        data.getStringExtra("agent")?.take(512)?.let { http.agent = it }
        val page = data.getStringExtra("url")?.takeIf(SitePolicy::isSite) ?: SitePolicy.HOME
        url = page
        val file = data.getStringExtra("download")
        if (file != null && SitePolicy.isDownloadUrl(file)) {
            download(file, page, data.getStringExtra("cd"), data.getStringExtra("mime"), true)
        } else navigate(page, search = data.getStringExtra("query"), afterFallback = true)
    }

    private fun render(page: SitePage) {
        chrome.body.removeAllViews()
        activeResults = null
        renderedUrl = url
        chrome.controls(true, at > 0, at + 1 in history.indices)
        chrome.profileControl(page is SitePage.Home)
        when (page) {
            is SitePage.Home -> {
                form = page.form
                chrome.status()
                page.login?.let { address -> chrome.body.addView(host.action("Войти") {
                    showFallback(address, "", plain = true)
                }, FrameLayout.LayoutParams(-1, host.dp(40), Gravity.TOP).apply {
                    setMargins(host.dp(12), host.dp(4), host.dp(12), 0)
                }) }
            }
            is SitePage.Results -> {
                chrome.status()
                list(page.cards, page.next, showHeading = true)
            }
            is SitePage.Detail -> {
                chrome.status()
                list(listOf(page.card), null, showHeading = false)
            }
            is SitePage.Browser -> Unit
        }
    }

    private fun list(cards: List<SiteCard>, next: String?, showHeading: Boolean) {
        val list = ListView(host).apply {
            divider = null
            setPadding(host.dp(12), 0, host.dp(12), 0)
            isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
            setItemsCanFocus(true); cacheColorHint = Color.WHITE; selector = ColorDrawable(Color.TRANSPARENT)
        }
        if (showHeading) list.addHeaderView(host.label("Результаты поиска", 16f, true).apply {
            setPadding(0, host.dp(10), 0, 0)
            setAccessibilityHeading(true)
        }, null, false)
        if (next != null) list.addFooterView(host.action("Следующая страница") { navigate(next) }, null, false)
        list.adapter = object : BaseAdapter() {
            override fun getCount() = cards.size
            override fun getItem(position: Int) = cards[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun isEnabled(position: Int) = false
            override fun getView(position: Int, old: View?, parent: ViewGroup): View {
                val row = old as? ResultRow ?: ResultRow(host)
                val card = cards[position]
                row.bind(card) {
                    if (card.isDownload) download(card.location, url, null, null, false)
                    else navigate(card.location)
                }
                return row
            }
        }
        chrome.body.addView(list)
        activeResults = list
        state.scroll[url]?.let { (position, offset) ->
            list.setSelectionFromTop(position.coerceAtMost((list.count - 1).coerceAtLeast(0)), offset)
        }
    }

    private fun rememberScroll() {
        val list = activeResults ?: return
        val address = renderedUrl ?: return
        if (address in history) state.scroll[address] = list.firstVisiblePosition to (list.getChildAt(0)?.top ?: 0)
    }

    private fun download(address: String, referer: String, cd: String?, mime: String?, fromWeb: Boolean) {
        if (closed || transfer != null || !ready) return
        val network = vpnNetwork ?: return
        stopNetwork()
        chrome.status("Скачивание…")
        chrome.controls(false)
        val tx = BookTransfer(host.applicationContext, http)
        transfer = tx
        val token = ++epoch
        networkJob = diskless.submit {
            try {
                val result = tx.download(address, http.agent, cd, mime, referer, network)
                handler.post { if (!closed && token == epoch) { transfer = null; downloaded(result.name) } }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                handler.post {
                    if (closed || token != epoch) return@post
                    transfer = null
                    chrome.controls(true, at > 0, at + 1 in history.indices)
                    val error = (e as? BookTransfer.TransferError)?.reason ?: "Не удалось скачать книгу."
                    if (!fromWeb && (error.startsWith("HTTP") || error.contains("страницу") || error.contains("JSON"))) {
                        showFallback(referer, error, stay = true)
                    } else {
                        chrome.profileControl(true)
                        chrome.status(error, true)
                    }
                }
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        rememberScroll()
        state.query = chrome.search.text.toString()
        bootstrap?.cancel()
        chrome.hideKeyboard()
        stopVpn()
        diskless.shutdownNow()
    }
}

private class ResultRow(context: Context) : LinearLayout(context) {
    private val name = context.label("", 16f, true)
    private val details = context.label("", 13f).apply { setTextColor(0xff444444.toInt()) }
    private val action = context.action("") {}

    init {
        orientation = VERTICAL
        setPadding(0, context.dp(12), 0, 0)
        addLine(name)
        addLine(details, gap = 5)
        addLine(action, gap = 8, height = context.dp(40))
        addLine(context.rule(), gap = 12, height = context.dp(1))
    }

    fun bind(card: SiteCard, click: () -> Unit) {
        name.text = card.title
        details.text = listOfNotNull(card.author.takeIf { it.isNotBlank() }, card.format).joinToString(" · ")
        action.text = card.label
        action.setOnClickListener { click() }
    }
}

