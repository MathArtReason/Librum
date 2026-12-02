package ru.bookbrowser

import java.net.URLDecoder
import java.util.Locale

/** Pure format detection: no network or Android dependencies. */
object BookFormat {
    val formats = mapOf("pdf" to "application/pdf", "epub" to "application/epub+zip", "fb2" to "application/x-fictionbook+xml", "mobi" to "application/x-mobipocket-ebook", "azw3" to "application/vnd.amazon.ebook", "djvu" to "image/vnd.djvu", "txt" to "text/plain", "rtf" to "application/rtf", "fb2.zip" to "application/zip")
    fun mimeType(v: String?) = v.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
    fun dispositionName(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        val encoded = Regex("(?:^|;)\\s*filename\\*\\s*=\\s*UTF-8'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)?.trim()
        if (encoded != null) runCatching { URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8") }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        return Regex("(?:^|;)\\s*filename\\s*=\\s*(?:\"([^\"]*)\"|([^;]*))", RegexOption.IGNORE_CASE).find(cd)?.let { it.groupValues[1].ifBlank { it.groupValues[2].trim() } }?.takeIf { it.isNotBlank() }
    }
    private fun starts(b: ByteArray, s: String): Boolean = b.size >= s.length && b.copyOfRange(0,s.length).contentEquals(s.toByteArray(Charsets.US_ASCII))
    private fun prefix(b: ByteArray): String {
        val charset = when {
            b.size >= 2 && b[0] == 0xff.toByte() && b[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            b.size >= 2 && b[0] == 0xfe.toByte() && b[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        return b.toString(charset).trimStart('\uFEFF', ' ', '\r', '\n', '\t').lowercase(Locale.ROOT)
    }
    fun signature(ext: String, b: ByteArray): Boolean {
        val p = prefix(b)
        if (p.startsWith("<!doctype html") || p.startsWith("<html") || p.startsWith("<head") || p.startsWith("<body") || (p.startsWith("{") && ext != "rtf") || p.startsWith("[")) return false
        return when(ext) {
            "pdf" -> starts(b,"%PDF-")
            // Standard EPUB has an uncompressed mimetype entry first in its ZIP container.
            "epub" -> starts(b,"PK\u0003\u0004") && b.size >= 58 && b[8] == 0.toByte() && b[9] == 0.toByte() && b[26] == 8.toByte() && b[27] == 0.toByte() && b[28] == 0.toByte() && b[29] == 0.toByte() && b.copyOfRange(30,58).toString(Charsets.US_ASCII) == "mimetypeapplication/epub+zip"
            "fb2.zip" -> starts(b,"PK\u0003\u0004")
            "fb2" -> Regex("^(?:<\\?xml[\\s\\S]*?\\?>\\s*)?(?:<!--[\\s\\S]*?-->\\s*)*<fictionbook(?:\\s|>)").containsMatchIn(p)
            "mobi", "azw3" -> b.size >= 68 && b.copyOfRange(60,68).toString(Charsets.US_ASCII) in setOf("BOOKMOBI", "TEXtREAd")
            "djvu" -> starts(b,"AT&TFORM")
            "rtf" -> p.startsWith("{\\rtf")
            "txt" -> b.isNotEmpty() && !p.startsWith("<") && b.none { it == 0.toByte() }
            else -> false
        }
    }
    fun detect(name: String, mime: String?, b: ByteArray): String? {
        val ext = if (name.endsWith(".fb2.zip", true)) "fb2.zip" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val byMime = formats.entries.firstOrNull { it.value == mimeType(mime) }?.key
        // Prefer strong signatures over generic octet-stream or unreliable filenames.
        for (candidate in (listOfNotNull(ext, byMime) + listOf("fb2", "pdf", "epub", "mobi", "djvu", "rtf")).distinct()) {
            if (candidate == "epub" && (ext == "epub" || byMime == "epub") && starts(b,"PK\u0003\u0004")) return candidate
            if (candidate != "txt" && signature(candidate,b)) return candidate
        }
        return if ((ext == "txt" || byMime == "txt") && signature("txt", b)) "txt" else null
    }
    fun safeName(raw: String, ext: String): String {
        val clean = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimStart('.')
        val stem = if (clean.endsWith(".fb2.zip", true)) clean.dropLast(8) else if (clean.substringAfterLast('.', "").lowercase(Locale.ROOT) in formats) clean.substringBeforeLast('.') else clean
        var bounded = stem.take(160)
        while (bounded.toByteArray(Charsets.UTF_8).size > 220) bounded = bounded.dropLast(1)
        if (bounded.lastOrNull()?.isHighSurrogate() == true) bounded = bounded.dropLast(1)
        return bounded.trimEnd('.', ' ').ifBlank { "Книга" } + "." + ext
    }
}

