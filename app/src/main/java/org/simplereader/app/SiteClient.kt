package org.simplereader.app

import android.net.Network
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import ru.bookbrowser.SitePolicy
import java.io.IOException
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CancellationException

internal data class SearchForm(val action: String, val values: List<Pair<String, String>>) {
    fun request(query: String): String {
        fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
        val params = (values.filterNot { it.first == "q" } + ("q" to query.take(200)))
            .joinToString("&") { encode(it.first) + "=" + encode(it.second) }
        return action.substringBefore('?') + "?" + params
    }
}
internal data class SiteCard(val title: String, val author: String, val location: String,
    val isDownload: Boolean = false, val label: String = "Скачать", val format: String? = null)
internal sealed interface SitePage {
    data class Home(val form: SearchForm, val login: String?) : SitePage
    data class Results(val cards: List<SiteCard>, val next: String?) : SitePage
    data class Detail(val card: SiteCard) : SitePage
    data class Browser(val reason: String) : SitePage
}

internal object SiteHtml {
    private fun title(el: Element?) = el?.text()?.trim()?.take(500).orEmpty()
    private fun abs(element: Element, attribute: String) = element.absUrl(attribute).takeIf { it.length in 1..8192 }
    private fun modal(doc: Document) = doc.select(".modal").any { node ->
        node.hasClass("show") || node.hasClass("in") || "display:block" in node.attr("style").replace(" ", "")
    }

    fun parse(doc: Document, url: String): SitePage {
        if (modal(doc)) return SitePage.Browser("Следуйте указаниям сайта.")
        if (SitePolicy.isHome(url)) {
            val form = doc.selectFirst("form#searchForm") ?: return SitePage.Browser("Требуется страница сайта.")
            val action = abs(form, "action")?.takeIf { SitePolicy.isSearch(it) && URI(it).path == "/s/" }
                ?: return SitePage.Browser("Форма поиска изменилась.")
            if (!form.attr("method").ifBlank { "get" }.equals("get", true) || form.selectFirst("#searchFieldx[name=q]") == null)
                return SitePage.Browser("Форма поиска изменилась.")
            val fields = form.select("input[type=hidden][name]:not([disabled]),input[type=checkbox][checked][name]:not([disabled])")
                .map { it.attr("name") to it.attr("value").ifBlank { if (it.attr("type") == "checkbox") "on" else "" } }
            val login = doc.select("a[href]").firstNotNullOfOrNull { link ->
                val label = "${link.text()} ${link.attr("aria-label")}".trim().lowercase(java.util.Locale.ROOT)
                if (label in setOf("sign in", "log in", "login", "войти", "вход")) abs(link, "href")?.takeIf(SitePolicy::isSite) else null
            }
            return SitePage.Home(SearchForm(action, fields), login)
        }
        if (SitePolicy.isSearch(url)) {
            val results = doc.selectFirst("#searchResultBox") ?: return SitePage.Browser("Выдача открывается на сайте.")
            val raw = results.select("z-bookcard")
            if (raw.size > 200) return SitePage.Browser("Выдача открывается на сайте.")
            val cards = raw.mapNotNull { node ->
                val link = abs(node, "href")?.takeIf(SitePolicy::isBook) ?: return@mapNotNull null
                val name = title(node.selectFirst("[slot=title]")).ifBlank { return@mapNotNull null }
                SiteCard(name, title(node.selectFirst("[slot=author]")), link,
                    label = if (node.attr("deleted") == "0") "Скачать" else "Открыть",
                    format = node.attr("extension").trim().takeIf { it.matches(Regex("[a-zA-Z0-9.]{1,12}")) }?.uppercase(java.util.Locale.ROOT))
            }
            if (cards.size != raw.size || cards.isEmpty()) return SitePage.Browser("Выдача открывается на сайте.")
            val next = doc.select("a[href]").firstNotNullOfOrNull { link ->
                val candidate = abs(link, "href")?.takeIf(SitePolicy::isSearch) ?: return@firstNotNullOfOrNull null
                val uri = URI(candidate)
                if (uri.path == URI(url).path && uri.rawQuery.orEmpty().split('&').any { it.startsWith("page=") } &&
                    (link.attr("rel") == "next" || link.text().trim().equals("next page", true))) candidate else null
            }
            return SitePage.Results(cards, next)
        }
        if (SitePolicy.isBook(url)) {
            val info = doc.selectFirst(".details-book-info-container") ?: return SitePage.Browser("Карточка открывается на сайте.")
            val name = title(info.selectFirst(".book-title")).ifBlank { return SitePage.Browser("Карточка открывается на сайте.") }
            val link = info.selectFirst("a.addDownloadedBook[href]:not(.disabled):not([aria-disabled=true])")
                ?: return SitePage.Browser("Скачивание требует страницы сайта.")
            val download = abs(link, "href")?.takeIf { SitePolicy.isSite(it) && URI(it).path.startsWith("/dl/") }
                ?: return SitePage.Browser("Скачивание требует страницы сайта.")
            return SitePage.Detail(SiteCard(name, title(info.selectFirst(".authors")), download, true))
        }
        return SitePage.Browser("Следуйте указаниям сайта.")
    }
}

internal val DEFAULT_SITE_AGENT = "Mozilla/5.0 (Android) Librum/${BuildConfig.VERSION_NAME}"

internal class SiteClient {
    private val jar = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    @Volatile private var imported = ""
    @Volatile var agent = DEFAULT_SITE_AGENT
    @Volatile private var current: HttpURLConnection? = null

    fun interrupt() { current?.disconnect() }
    fun importSiteCookies(value: String?) { imported = value?.take(24_576).orEmpty() }
    fun cookie(url: String): String? {
        if (!SitePolicy.isSite(url)) return null
        val fromJar = jar.get(URI(url), emptyMap()).entries.firstOrNull { it.key.equals("Cookie", true) }?.value.orEmpty()
        val combined = (fromJar + imported).flatMap { it.split(';') }.map { it.trim() }
            .filter { it.isNotBlank() && '=' in it && !it.startsWith('$') }
            .distinctBy { it.substringBefore('=') }.joinToString("; ")
        return combined.takeIf { it.isNotBlank() }
    }
    fun responseCookies(url: String, headers: Map<String?, List<String>>) {
        if (!SitePolicy.isSite(url)) return
        val actual = headers.filterKeys { it != null }.mapKeys { it.key.orEmpty() }
        runCatching { jar.put(URI(url), actual) }
        val changed = headers.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }
            .map { it.substringBefore('=').trim() }.toSet()
        if (changed.isNotEmpty()) imported = imported.split(';').map { it.trim() }
            .filterNot { it.substringBefore('=') in changed }.joinToString("; ")
    }

    fun load(initial: String, network: Network): Pair<String, SitePage> {
        var next = initial
        repeat(6) {
            active()
            if (!SitePolicy.isSite(next)) throw IOException("Адрес сайта не разрешён.")
            val c = connection(next, network)
            current = c
            try {
                c.setRequestProperty("Accept", "text/html,application/xhtml+xml")
                cookie(next)?.let { c.setRequestProperty("Cookie", it) }
                val status = c.responseCode
                responseCookies(next, c.headerFields)
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val location = c.getHeaderField("Location") ?: throw IOException("Перенаправление без адреса.")
                    next = URL(URL(next), location).toString()
                    return@repeat
                }
                if (status in setOf(401, 403, 429, 503)) return next to SitePage.Browser("Ответ сайта: HTTP $status.")
                if (status !in 200..299) throw IOException("Ответ сайта: HTTP $status.")
                val doc = c.inputStream.use { input -> Jsoup.parse(readLimit(input, 2_000_000).inputStream(), null, next) }
                return next to SiteHtml.parse(doc, next)
            } finally { c.disconnect(); if (current === c) current = null }
        }
        throw IOException("Слишком много перенаправлений.")
    }

    private fun connection(url: String, network: Network) = (network.openConnection(URL(url)) as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 12_000; readTimeout = 15_000
        setRequestProperty("User-Agent", agent)
    }

    private fun readLimit(input: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(16 * 1024)
        val buffer = ByteArray(16 * 1024)
        while (true) {
            active()
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > max) throw IOException("Ответ сайта слишком велик.")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}

