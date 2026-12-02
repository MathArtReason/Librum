package ru.bookbrowser

import java.net.URI
import java.util.Locale

/** Rules based on HAR. Never encode captured credentials, tokens or download links. */
object SitePolicy {
    const val HOME = "https://z-library.biz/"
    const val HOST = "z-library.biz"
    // Exact HTTPS host observed in the device redirect after the site download button.
    const val DOWNLOAD_HOST = "cdl.ncdn.ec"
    const val COVER_HOST = "s3proxy-alp2-covers.cdn-zlib.sk"
    private fun parse(s: String): URI? = runCatching { URI(s) }.getOrNull()
    private fun valid(u: URI?): Boolean = u != null && u.scheme.equals("https", true) &&
        u.userInfo == null && (u.port == -1 || u.port == 443)
    fun isSite(s: String): Boolean { val u = parse(s); return valid(u) && u?.host.equals(HOST, true) }
    fun isDownloadHost(s: String): Boolean { val u = parse(s); return valid(u) && u?.host.equals(DOWNLOAD_HOST, true) }
    fun isDownloadUrl(s: String): Boolean = isSite(s) || isDownloadHost(s)
    // Only the site and the observed file host may participate in a download. No suffix wildcards.
    fun allowDownloadRedirect(from: String, to: String): Boolean = isDownloadUrl(from) && isDownloadUrl(to)
    // Do not leak full book URLs, query strings or tokens to a different origin.
    fun downloadReferer(from: String?, to: String): String? {
        if (from == null || !isSite(from) || !isDownloadUrl(to)) return null
        return if (isSite(to)) from else HOME
    }
    fun isHome(s: String): Boolean = isSite(s) && parse(s)?.path.orEmpty().let { it == "/" || it.isEmpty() }
    fun isSearch(s: String): Boolean = isSite(s) && parse(s)?.path.orEmpty().startsWith("/s/")
    fun isBook(s: String): Boolean = isSite(s) && parse(s)?.path.orEmpty().startsWith("/book/")
    /** Compatibility mode: leave HTTPS site-selected subresources to WebView.
     * Cleartext remains forbidden, and the known analytics counter stays blocked.
     * Economy mode uses the original conservative HAR allowlist and decorative filtering. */
    fun blockForMode(s: String, economy: Boolean, home: Boolean): Boolean {
        if (economy) return blockResource(s, true, home)
        val u = parse(s) ?: return false
        if (u.scheme.equals("http", true)) return true
        if (!u.scheme.equals("https", true)) return false
        return !valid(u) || u.host.equals("counter.yadro.ru", true)
    }
    fun blockResource(s: String, compact: Boolean, home: Boolean): Boolean {
        val u = parse(s) ?: return false
        val host = u.host?.lowercase(Locale.ROOT) ?: return false
        if (u.scheme.equals("http", true)) return true
        if (!u.scheme.equals("https", true)) return false
        if (!valid(u) || (host != HOST && host != COVER_HOST)) return true
        if (!compact) return false
        if (host == COVER_HOST) return home
        val p = u.path.orEmpty()
        return p.startsWith("/img/banners/") || p.startsWith("/img/footer/") ||
            p.startsWith("/img/book-stores/") || p.startsWith("/img/upgrade/") ||
            p.startsWith("/img/mascots/") ||
            (p.startsWith("/resources/fonts/Stolzl-") && p.endsWith(".woff2"))
    }
}
