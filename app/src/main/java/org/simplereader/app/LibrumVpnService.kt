package org.simplereader.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ResultReceiver
import android.os.SystemClock
import libXray.DialerController
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import ru.bookbrowser.SitePolicy
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.UnknownHostException
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal const val VPN_RESULT_READY = 1
internal const val VPN_RESULT_ERROR = 2
internal const val VPN_RESULT_PROBING = 3
internal const val VPN_RESULT_STOPPING = 4
internal const val VPN_RESULT_RESOLVING = 5
internal const val VPN_RESULT_VERIFYING = 6
internal const val VPN_NETWORK = "librum-vpn-network"
internal const val OTHER_VPN_MESSAGE = "Сначала отключите другой VPN в настройках Android."
internal const val STOPPING_VPN_MESSAGE = "Предыдущий сеанс VPN Librum ещё завершает работу."
internal const val VPN_NETWORK_LOST_MESSAGE = "Сеть для VPN отключилась. После восстановления сети нажмите «Повторить»."
private const val START = "org.simplereader.app.vpn.START"
private const val STOP = "org.simplereader.app.vpn.STOP"
private const val CHANNEL = "librum-vpn"
private const val PROBE_BATCH_SIZE = 5
private const val PROBE_TIMEOUT_SECONDS = 6
private const val SAVED_PROBE_TIMEOUT_SECONDS = 2
private const val PROBE_CACHE_TTL_MILLIS = 15 * 60 * 1000L
private const val MAX_TUNNEL_CHECKS = 3

internal fun Intent.networkExtra(name: String): Network? {
    return if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, Network::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra<Network>(name)
}

internal fun ConnectivityManager.isVpn(network: Network): Boolean =
    getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

internal fun ConnectivityManager.watchInternetNetworks(callback: ConnectivityManager.NetworkCallback, handler: Handler) {
    val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    registerNetworkCallback(request, callback, handler)
}

@Suppress("DEPRECATION")
internal fun ConnectivityManager.vpnConnections(): List<NetworkCapabilities> =
    (listOfNotNull(activeNetwork) + allNetworks).distinct().mapNotNull { network ->
        getNetworkCapabilities(network)?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
    }

internal fun NetworkCapabilities.isLibrumVpn(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ownerUid == Process.myUid()

internal fun ConnectivityManager.vpnConnectionProblem(): String? {
    val vpns = vpnConnections()
    if (vpns.isEmpty()) return null
    return if (vpns.all { it.isLibrumVpn() }) STOPPING_VPN_MESSAGE else OTHER_VPN_MESSAGE
}

internal fun ConnectivityManager.isPhysical(network: Network): Boolean =
    getNetworkCapabilities(network)?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    } == true

internal fun vpnStartIntent(context: Context, underlying: Network, nodes: List<String>, result: ResultReceiver) =
    Intent(context, LibrumVpnService::class.java).setAction(START)
        .putExtra("physical", underlying)
        .putStringArrayListExtra("profiles", ArrayList(nodes))
        .putExtra("result", result)

internal fun vpnStopIntent(context: Context) =
    Intent(context, LibrumVpnService::class.java).setAction(STOP)

class LibrumVpnService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val stopping = AtomicBoolean(false)
    private var receiver: ResultReceiver? = null
    private var launched = false
    private var tunnel: ParcelFileDescriptor? = null
    private var coreRunning = false
    private var coreLoaded = false
    @Volatile private var establishedNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val savedSelection by lazy { getSharedPreferences("vpn-node-selection", MODE_PRIVATE) }

    companion object {
        // Xray's instance, resolver and dialer registration are process-wide.
        private val worker = Executors.newSingleThreadExecutor()
        @Volatile private var activeService: LibrumVpnService? = null
        private val protector = DialerController { fd ->
            fd in 0..Int.MAX_VALUE.toLong() && activeService?.protect(fd.toInt()) == true
        }
        private var protectorRegistered = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            finishSession("Встроенный VPN отключён.")
            return START_NOT_STICKY
        }
        if (intent == null || intent.action != START) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val callback = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("result", ResultReceiver::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra<ResultReceiver>("result")
        if (stopping.get() || launched) {
            val result = if (stopping.get()) VPN_RESULT_STOPPING else VPN_RESULT_ERROR
            callback?.send(result, Bundle().apply { putString("message", STOPPING_VPN_MESSAGE) })
            return START_NOT_STICKY
        }
        launched = true
        receiver = callback
        val underlying = intent.networkExtra("physical")
        val nodes = intent.getStringArrayListExtra("profiles").orEmpty()
        if (underlying == null || nodes.isEmpty() || !connectivity.isPhysical(underlying)) {
            finishSession("Сеть для запуска VPN недоступна.")
            return START_NOT_STICKY
        }
        try {
            val item = notification()
            if (Build.VERSION.SDK_INT >= 34) startForeground(23, item, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            else startForeground(23, item)
            watchNetworks(underlying)
        } catch (_: RuntimeException) {
            finishSession("Android не разрешил запуск службы VPN.")
            return START_NOT_STICKY
        }
        worker.submit { connect(underlying, nodes, callback) }
        return START_NOT_STICKY
    }

    private fun watchNetworks(underlying: Network) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                when (network) {
                    underlying -> finishSession(VPN_NETWORK_LOST_MESSAGE)
                    establishedNetwork -> finishSession("Соединение VPN Librum прервано.")
                }
            }
        }
        connectivity.watchInternetNetworks(callback, main)
        networkCallback = callback
    }

    private fun stopWatchingNetworks() {
        networkCallback?.let { connectivity.unregisterNetworkCallback(it) }
        networkCallback = null
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "VPN Librum", NotificationManager.IMPORTANCE_LOW))
        val close = PendingIntent.getService(this, 21, vpnStopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("VPN Librum")
            .setContentText("Соединение для поиска и скачивания книг")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Отключить", close).build())
            .build()
    }

    private fun connect(underlying: Network, nodes: List<String>, callback: ResultReceiver?) {
        try {
            connectivity.vpnConnectionProblem()?.let { throw VpnProblem(it) }
            if (!connectivity.isPhysical(underlying)) throw VpnProblem("Сеть для запуска VPN недоступна.")
            if (stopping.get()) return
            val candidates = loadOutbounds(nodes)
            if (stopping.get()) return

            val dns = connectivity.getLinkProperties(underlying)?.dnsServers?.firstOrNull()
            val dnsEndpoint = when (dns) {
                null -> "1.1.1.1:53"
                is Inet6Address -> "[${dns.hostAddress}]:53"
                else -> "${dns.hostAddress}:53"
            }
            activeService = this
            if (!protectorRegistered) {
                LibXray.registerDialerController(protector)
                protectorRegistered = true
            }
            LibXray.setDNS(protector, dnsEndpoint)
            // DNS changes for unrelated nodes should not invalidate the saved winner.
            val signature = MessageDigest.getInstance("SHA-256")
                .digest("${underlying.networkHandle}|${JSONArray(candidates)}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val resolved = resolveOutbounds(candidates, underlying, callback) ?: return
            val cached = cachedOutbound(resolved, signature)
            fun alternatives(exclude: Int?) = rankOutbounds(resolved, exclude, callback).ifEmpty {
                if (!stopping.get() && resolved != candidates) rankOutbounds(candidates, exclude, callback) else emptyList()
            }
            val initial = if (cached != null) listOf(cached) else alternatives(null)
            if (initial.isEmpty()) {
                if (stopping.get()) return
                throw VpnProblem("Ни один VPN-узел не прошёл проверку доступа к каталогу.")
            }
            if (stopping.get()) return
            val session = UUID.randomUUID().hashCode() and 0xffff
            val local = "10.63.${session ushr 8}.${(session and 0x7f) * 2 + 1}"
            val local6 = "fd63:7d41:${session.toString(16)}::1"

            if (stopping.get()) return
            val fd = Builder().setSession("Librum")
                .setMtu(1500)
                .addAllowedApplication(packageName)
                .addAddress(local, 32).addAddress(local6, 128)
                .addRoute("0.0.0.0", 0).addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .setUnderlyingNetworks(arrayOf(underlying))
                .establish() ?: throw VpnProblem("Android не открыл VPN-интерфейс.")
            tunnel = fd

            var accessibleFallback: RankedOutbound? = null
            fun test(outbound: RankedOutbound): Network? {
                if (stopping.get()) return null
                callback?.send(VPN_RESULT_VERIFYING, null)
                val network = startTunnel(outbound.config, fd.fd, local) ?: return null
                val status = catalogStatus(network)
                if (status != null && accessibleFallback == null) accessibleFallback = outbound
                if (status != null && status in 200..299) {
                    if (outbound !== cached) {
                        savedSelection.edit()
                            .putString("signature", signature)
                            .putInt("winner", outbound.index)
                            .putLong("measured_at", System.currentTimeMillis())
                            .apply()
                    }
                    return network
                }
                stopCore()
                if (outbound === cached) savedSelection.edit().clear().apply()
                return null
            }

            var network = initial.take(MAX_TUNNEL_CHECKS).firstNotNullOfOrNull(::test)
            if (network == null && cached != null && !stopping.get()) {
                network = alternatives(cached.index).take(MAX_TUNNEL_CHECKS - 1).firstNotNullOfOrNull(::test)
            }
            if (stopping.get()) return
            // A reachable site can require a browser challenge or a signed-in session.
            if (network == null) network = accessibleFallback?.let { startTunnel(it.config, fd.fd, local) }
            if (network == null && !stopping.get()) {
                throw VpnProblem("Узлы VPN ответили на проверку, но каталог через них недоступен.")
            }
            if (network != null && !stopping.get()) {
                callback?.send(VPN_RESULT_READY, Bundle().apply { putParcelable(VPN_NETWORK, network) })
            }
        } catch (e: VpnProblem) {
            main.post { finishSession(e.message.orEmpty()) }
        } catch (_: Exception) {
            main.post { finishSession("Не удалось подготовить встроенный VPN. Проверьте конфигурацию.") }
        } catch (_: LinkageError) {
            main.post { finishSession("Библиотека VPN недоступна для этого устройства.") }
        }
    }

    private fun startTunnel(outbound: JSONObject, fd: Int, local: String): Network? {
        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "none"))
            .put("env", JSONObject().put("xray.tun.fd", fd.toString()))
            .put("inbounds", JSONArray().put(JSONObject().put("protocol", "tun").put("tag", "librum")
                .put("settings", JSONObject().put("name", "librum").put("mtu", 1500))))
            .put("outbounds", JSONArray().put(outbound))
        if (stopping.get()) return null
        invokeCore("runXray", JSONObject().put("xrayJson", config.toString()), "Не удалось запустить встроенный Xray.")
        coreRunning = true
        val limit = SystemClock.elapsedRealtime() + 5000
        while (!stopping.get() && SystemClock.elapsedRealtime() < limit) {
            val network = connectivity.activeNetwork
            if (network != null && connectivity.isVpn(network) &&
                connectivity.getLinkProperties(network)?.linkAddresses?.any { it.address.hostAddress == local } == true) {
                establishedNetwork = network
                if (!connectivity.isVpn(network)) throw VpnProblem("Соединение VPN Librum прервано.")
                return network
            }
            Thread.sleep(80)
        }
        if (!stopping.get()) throw VpnProblem("Android не активировал сеть Librum.")
        return null
    }

    private fun catalogStatus(network: Network): Int? {
        var url = URL(SitePolicy.HOME)
        repeat(3) {
            if (stopping.get() || !SitePolicy.isSite(url.toString())) return null
            try {
                val request = network.openConnection(url) as HttpURLConnection
                try {
                    request.instanceFollowRedirects = false
                    request.connectTimeout = 4_000
                    request.readTimeout = 4_000
                    request.setRequestProperty("User-Agent", DEFAULT_SITE_AGENT)
                    request.setRequestProperty("Accept", "text/html,application/xhtml+xml")
                    request.setRequestProperty("Connection", "close")
                    val status = request.responseCode
                    if (status !in setOf(301, 302, 303, 307, 308)) return status.takeIf { it in 100..599 }
                    url = URL(url, request.getHeaderField("Location") ?: return null)
                } finally {
                    request.disconnect()
                }
            } catch (_: IOException) {
                return null
            }
        }
        return null
    }

    private fun loadOutbounds(nodes: List<String>): List<JSONObject> {
        val text = subscriptionNodes(nodes.joinToString("\n")).joinToString("\n")
        coreLoaded = true
        val response = invokeCore("convertShareLinksToXrayJson", JSONObject().put("text", text),
            "Ни один профиль VLESS не поддерживается встроенным движком.")
        val payload = response.optJSONObject("data") ?: throw VpnProblem("Не удалось прочитать профиль VPN.")
        val data = payload.optString("xrayJson").takeIf { it.isNotBlank() }?.let(::JSONObject) ?: payload
        val outbounds = data.optJSONArray("outbounds") ?: throw VpnProblem("В подписке нет рабочего узла VLESS.")
        val candidates = mutableListOf<JSONObject>()
        for (i in 0 until outbounds.length()) {
            val item = outbounds.optJSONObject(i) ?: continue
            if (item.optString("protocol") != "vless") continue
            item.put("tag", "upstream")
            item.remove("sendThrough")
            item.optJSONObject("streamSettings")?.let { stream ->
                stream.remove("sockopt")
                stream.optJSONObject("tlsSettings")?.put("allowInsecure", false)
            }
            candidates += item
        }
        if (candidates.isEmpty()) throw VpnProblem("В подписке нет рабочего узла VLESS.")
        return candidates
    }

    private fun resolveOutbounds(candidates: List<JSONObject>, network: Network, callback: ResultReceiver?): List<JSONObject>? {
        val addresses = mutableMapOf<String, String>()
        return candidates.map { candidate ->
            if (stopping.get()) return null
            val copy = JSONObject(candidate.toString())
            val settings = copy.optJSONObject("settings") ?: return@map candidate
            val server = settings.optJSONArray("vnext")?.optJSONObject(0) ?: settings
            val hostname = server.optString("address")
            if (hostname.isEmpty()) return@map candidate

            // Resolve on the physical Android network before Xray starts routing traffic.
            // Keep REALITY and TLS server names from the original profile.
            val address = addresses.getOrPut(hostname) {
                callback?.send(VPN_RESULT_RESOLVING, null)
                try {
                    val ips = network.getAllByName(hostname)
                    (ips.firstOrNull { it is Inet4Address } ?: ips.firstOrNull())?.hostAddress.orEmpty()
                } catch (_: UnknownHostException) {
                    ""
                }
            }
            if (address.isEmpty() || address == hostname) return@map candidate
            server.put("address", address)
            copy
        }
    }

    private data class RankedOutbound(val index: Int, val config: JSONObject, val delay: Long)

    private fun cachedOutbound(candidates: List<JSONObject>, signature: String): RankedOutbound? {
        val index = savedSelection.getInt("winner", -1)
        val age = System.currentTimeMillis() - savedSelection.getLong("measured_at", 0)
        if (savedSelection.getString("signature", null) != signature || age !in 0 until PROBE_CACHE_TTL_MILLIS) return null
        val config = candidates.getOrNull(index) ?: return null
        val delay = probeDelays(listOf(config), SAVED_PROBE_TIMEOUT_SECONDS).single() ?: return null
        return RankedOutbound(index, config, delay)
    }

    private fun rankOutbounds(
        candidates: List<JSONObject>,
        excluded: Int?,
        callback: ResultReceiver?
    ): List<RankedOutbound> {
        val ranked = mutableListOf<RankedOutbound>()
        val remaining = candidates.indices.filter { it != excluded }
        var checked = candidates.size - remaining.size
        for (indexes in remaining.chunked(PROBE_BATCH_SIZE)) {
            if (stopping.get()) return emptyList()
            val slowestBackup = ranked.getOrNull(MAX_TUNNEL_CHECKS - 1)?.delay
            val timeout = slowestBackup?.let { (it / 1000 + 1).coerceAtMost(PROBE_TIMEOUT_SECONDS.toLong()).toInt() }
                ?: PROBE_TIMEOUT_SECONDS
            val delays = probeDelays(indexes.map { candidates[it] }, timeout)
            for ((offset, index) in indexes.withIndex()) {
                val delay = delays[offset] ?: continue
                ranked += RankedOutbound(index, candidates[index], delay)
            }
            ranked.sortBy { it.delay }
            checked += indexes.size
            if (stopping.get()) return emptyList()
            callback?.send(VPN_RESULT_PROBING, Bundle().apply {
                putInt("checked", checked)
                putInt("total", candidates.size)
            })
        }
        return ranked
    }

    private fun probeDelays(batch: List<JSONObject>, timeoutSeconds: Int): List<Long?> {
        val configs = JSONArray()
        for (candidate in batch) {
            val config = JSONObject().put("outbounds", JSONArray().put(candidate))
            configs.put(JSONObject().put("xrayJson", config.toString()))
        }
        val payload = JSONObject()
            .put("configs", configs)
            .put("timeout", timeoutSeconds)
            .put("url", SitePolicy.HOME)
        val response = invokeCore("pingBatch", payload, "Не удалось проверить узлы VPN.")
        val results = response.optJSONObject("data")?.optJSONArray("results")
        if (results == null || results.length() != batch.size) {
            throw VpnProblem("Не удалось проверить узлы VPN.")
        }
        return batch.indices.map { index ->
            val result = results.optJSONObject(index)
            result?.optLong("delay", -1)?.takeIf { it >= 0 && result.optBoolean("success") }
        }
    }

    private fun invokeCore(method: String, payload: JSONObject = JSONObject(), error: String = ""): JSONObject {
        val request = JSONObject().put("apiVersion", 3).put("method", method).put("payload", payload)
        val response = JSONObject(LibXray.invoke(request.toString()))
        if (!response.optBoolean("success")) throw VpnProblem(error.ifBlank { "Ошибка встроенного Xray." })
        return response
    }

    private fun finishSession(message: String) {
        if (!stopping.compareAndSet(false, true)) return
        stopWatchingNetworks()
        receiver?.send(VPN_RESULT_ERROR, Bundle().apply { putString("message", message) })
        receiver = null
        worker.execute {
            // Android keeps the service bound while its VPN interface is open.
            releaseTunnel()
            main.post { stopSelf() }
        }
    }

    private fun releaseTunnel() {
        runCatching { stopCore() }
        if (coreLoaded) runCatching { LibXray.resetDNS() }
        coreLoaded = false
        if (activeService === this) activeService = null
        runCatching { tunnel?.close() }
        tunnel = null
    }

    private fun stopCore() {
        if (!coreRunning) return
        try {
            invokeCore("stopXray", error = "Не удалось переключить узел VPN.")
        } finally {
            coreRunning = false
        }
    }

    override fun onRevoke() {
        main.post { finishSession("Разрешение на встроенный VPN отозвано.") }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        finishSession("Встроенный VPN отключён.")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopWatchingNetworks()
        if (stopping.compareAndSet(false, true)) receiver?.send(VPN_RESULT_ERROR, Bundle().apply {
            putString("message", "Встроенный VPN остановлен.")
        })
        receiver = null
        worker.execute { releaseTunnel() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

