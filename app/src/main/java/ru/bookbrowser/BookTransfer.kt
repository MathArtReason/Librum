package ru.bookbrowser

import android.content.ContentValues
import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import org.simplereader.app.SiteClient
import java.net.URI
import java.io.BufferedInputStream
import java.io.IOException
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException

/** Foreground, bounded-memory transfer; uses only the URL supplied by WebView's DownloadListener. */
internal class BookTransfer(private val context: Context, private val client: SiteClient) {
    data class Result(val name: String)
    @Volatile private var cancelled = false
    @Volatile private var connection: HttpURLConnection? = null
    fun cancel() { cancelled = true; connection?.disconnect() }
    private fun checkActive() { if (cancelled || Thread.currentThread().isInterrupted) throw CancellationException() }
    @Volatile var details = "Начало скачивания"
        private set
    class TransferError(val reason: String) : IOException(reason)
    private fun fail(reason: String): Nothing = throw TransferError(reason)
    private fun validateZip(uri: Uri, ext: String, resolver: android.content.ContentResolver) {
        try {
            val fd = resolver.openFileDescriptor(uri, "r") ?: fail("Архив не прочитан.")
            fd.use {
                java.util.zip.ZipFile("/proc/self/fd/" + it.fd).use { zip ->
                    val valid = if (ext == "epub") zip.getEntry("META-INF/container.xml") != null
                        else zip.entries().asSequence().any { entry -> !entry.isDirectory && entry.name.endsWith(".fb2", true) }
                    if (!valid) fail("В архиве отсутствует книга.")
                }
            }
        } catch (_: IOException) { fail("Получен повреждённый архив.") }
    }
    fun download(initial: String, userAgent: String?, originalDisposition: String?, originalMime: String?, referer: String?, network: Network): Result {
        var current = initial

        var destination: Uri? = null
        val resolver = context.contentResolver
        try {
            repeat(6) { attempt ->
                checkActive(); if (!SitePolicy.isDownloadUrl(current)) fail("Неизвестный адрес скачивания.")
                val c = (network.openConnection(URL(current)) as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = 15000; readTimeout = 30000; requestMethod = "GET"
                    setRequestProperty("Accept-Encoding", "identity")
                    if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                    client.cookie(current)?.let { setRequestProperty("Cookie", it) }
                    SitePolicy.downloadReferer(referer, current)?.let { setRequestProperty("Referer", it) }
                }
                connection = c
                val code = c.responseCode
                val host = URL(current).host
                val actualMime = BookFormat.mimeType(c.contentType ?: originalMime)
                val declaredLength = c.contentLengthLong
                // Log only host, status, normalized MIME and byte count; never URLs or headers with tokens.
                val safeMime = actualMime.takeIf { it.matches(Regex("[a-z0-9.+_-]+/[a-z0-9.+_-]+")) && it.length <= 80 } ?: "не указан"
                details += "\n${attempt + 1}. $host: HTTP $code; MIME $safeMime; размер ${if (declaredLength >= 0) declaredLength.toString() else "не указан"}"
                client.responseCookies(current, c.headerFields)
                if (code in listOf(301,302,303,307,308)) {
                    val location = c.getHeaderField("Location") ?: fail("Перенаправление без адреса.")
                    val next = URL(URL(current), location).toString(); c.disconnect()
                    if (!SitePolicy.allowDownloadRedirect(current, next) || attempt == 5) fail("Недопустимое перенаправление или превышен лимит.")
                    current = next; return@repeat
                }
                if (code != 200) fail("HTTP $code")
                if (actualMime in setOf("text/html","application/xhtml+xml","application/json")) fail("Сервер вернул страницу или JSON, а не книгу.")
                val cd = c.getHeaderField("Content-Disposition") ?: originalDisposition
                val suggestedName = BookFormat.dispositionName(cd) ?: URI(current).path.orEmpty().substringAfterLast('/').ifBlank { "Книга" }
                details += "\nИмя из Content-Disposition: ${if (BookFormat.dispositionName(cd) != null) "есть" else "нет"}"
                BufferedInputStream(c.inputStream, 32768).use { input ->
                    input.mark(8192); val preview = ByteArray(8192); var used = 0
                    while (used < preview.size) { val n = input.read(preview,used,preview.size-used); if (n <= 0) break; used += n; checkActive() }
                    input.reset()
                    details += "\nПолучено для проверки: $used байт"
                    val ext = BookFormat.detect(suggestedName, actualMime, preview.copyOf(used)) ?: fail("Формат файла не распознан.")
                    val name = BookFormat.safeName(suggestedName, ext)
                    val mime = BookFormat.formats.getValue(ext)
                    details += "\nФормат: $ext"
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME,name); put(MediaStore.Downloads.MIME_TYPE,mime)
                        put(MediaStore.Downloads.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS); put(MediaStore.Downloads.IS_PENDING,1)
                    }
                    val outUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values) ?: fail("Хранилище недоступно.")
                    destination = outUri
                    val buffer = ByteArray(32768); var total = 0L
                    (resolver.openOutputStream(outUri,"w") ?: fail("Хранилище недоступно.")).use { out ->
                        while (true) { checkActive(); val n = input.read(buffer); if (n < 0) break; out.write(buffer,0,n); total += n; if (total > 350L * 1024 * 1024) fail("Файл превышает 350 МиБ.") }
                    }
                    details += "\nПолучено всего: $total байт"
                    val expected = c.contentLengthLong
                    if (total <= 0L || (expected >= 0L && expected != total)) fail("Файл получен не полностью.")
                    if (ext in setOf("epub", "fb2.zip")) validateZip(outUri, ext, resolver)
                    checkActive()
                    if (resolver.update(outUri,ContentValues().apply { put(MediaStore.Downloads.IS_PENDING,0) },null,null) != 1) fail("Не удалось сохранить файл.")
                    // MediaStore can rename collisions; read the actual published name.
                    destination = null
                    val publishedName = resolver.query(outUri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: fail("Книга сохранена, но её имя недоступно.")
                    val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).canonicalFile
                    val published = File(root, publishedName).canonicalFile
                    if (published.parentFile != root || !published.isFile || published.length() != total)
                        fail("Книга сохранена, но доступ к файлу недоступен.")
                    return Result(publishedName)
                }
            }
            fail("Слишком много перенаправлений.")
        } finally {
            connection?.disconnect(); connection = null; destination?.let { runCatching { resolver.delete(it,null,null) } }
        }
    }
}

