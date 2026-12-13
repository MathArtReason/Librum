package org.simplereader.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.*
import java.net.URI
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Properties
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

internal class BookError(message: String) : IOException(message)
internal const val BLOCK_TEXT = 0
internal const val BLOCK_TITLE = 1
internal const val BLOCK_POEM = 2
internal const val BLOCK_IMAGE = 3
internal const val BLOCK_BREAK = 4
internal const val BLOCK_CENTER = 5
internal const val BOLD = 1
internal const val ITALIC = 2
internal const val UNDERLINE = 4
internal const val STRIKE = 8
internal const val SUPER = 16
internal const val SUB = 32
internal const val BLOCK_CONTINUATION = 64
internal const val NO_INDENT = 128
internal const val FULL_COVER = 1

internal data class StyleRun(val from: Int, val to: Int, val style: Int)
internal data class BookBlock(val type: Int, val text: String, val styles: List<StyleRun>, val flags: Int = 0)
internal data class Preview(val title: String, val author: String, val cover: Bitmap?, val error: Boolean = false)
internal data class ReadyBook(val book: LocalBook, val directory: File, val title: String, val author: String, val cover: String) {
    fun legacyAnchor(pointer: String): Anchor? {
        if (book.kind !in setOf("fb2", "fb2.zip") || !pointer.startsWith("/FictionBook/")) return null
        val pointerFile = File(directory, "fb2-positions")
        if (!pointerFile.isFile) return null
        val source = pointer.substringBefore("/text()").substringBeforeLast('.', pointer.substringBefore("/text()"))
            .replace("[1]", "")
        // In the old renderer the top of the first text page may refer to title-info.
        val paragraph = pointerFile.useLines { lines ->
            if (source.startsWith("/FictionBook/description")) lines.firstOrNull()
            else lines.firstOrNull { it.substringAfter('\t') == source }
        }?.substringBefore('\t')?.toIntOrNull() ?: return null
        var offset = pointer.substringAfterLast('.', "0").toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (!pointer.contains("/text()") || pointer.contains("/text()[2]")) offset = 0
        return BlockFile(directory).use { blocks ->
            if (paragraph !in 0 until blocks.count) return null
            var block = paragraph
            var text = blocks.read(block)
            while (offset > text.text.length && block + 1 < blocks.count) {
                val next = blocks.read(block + 1)
                if (next.flags and BLOCK_CONTINUATION == 0) break
                offset -= text.text.length
                text = next
                block++
            }
            Anchor(block, offset.coerceAtMost(text.text.length))
        }
    }

    fun image(key: String): InputStream? {
        if (key.isEmpty()) return null
        if (key.startsWith("zip:")) {
            val zip = ZipFile(book.file)
            val item = zip.getEntry(key.removePrefix("zip:"))
            if (item == null || item.size > 64L * 1024 * 1024) { zip.close(); return null }
            val stream = zip.getInputStream(item)
            return object : FilterInputStream(stream) {
                override fun close() { try { super.close() } finally { zip.close() } }
            }
        }
        return File(directory, "image-" + digest(key)).takeIf(File::isFile)?.inputStream()
    }
}

internal fun decodeBitmap(open: () -> InputStream?, maxW: Int, maxH: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    val probe = open() ?: return null
    probe.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth < 1 || bounds.outHeight < 1) return null
    val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
    while ((bounds.outWidth / opts.inSampleSize > maxW * 2 || bounds.outHeight / opts.inSampleSize > maxH * 2) ||
        (bounds.outWidth / opts.inSampleSize).toLong() * (bounds.outHeight / opts.inSampleSize) > 3_000_000L) {
        opts.inSampleSize *= 2
    }
    opts.inPreferredConfig = Bitmap.Config.RGB_565
    return open()?.use { BitmapFactory.decodeStream(it, null, opts) }
}

internal class BlockFile(directory: File) : Closeable {
    private val data = RandomAccessFile(File(directory, "blocks"), "r")
    private val index = RandomAccessFile(File(directory, "index"), "r")
    val count = (index.length() / 16).toInt()
    private fun startOf(block: Int): Long {
        index.seek(block * 16L + 8)
        return index.readLong()
    }

    fun approximate(fraction: Double): Anchor {
        if (count < 2 || fraction <= 0.0) return Anchor()
        val target = (startOf(count - 1) * fraction).toLong()
        var low = 0
        var high = count - 1
        while (low < high) {
            val center = (low + high + 1) / 2
            if (startOf(center) > target) high = center - 1 else low = center
        }
        val value = read(low)
        val char = if (value.type in setOf(BLOCK_IMAGE, BLOCK_BREAK)) 0 else
            (target - startOf(low)).toInt().coerceIn(0, value.text.length)
        return Anchor(low, char)
    }
    fun read(block: Int): BookBlock {
        require(block in 0 until count)
        index.seek(block * 16L)
        data.seek(index.readLong())
        val type = data.readUnsignedByte()
        val flags = data.readUnsignedByte()
        val bytes = ByteArray(data.readInt().also { require(it in 0..50_000) })
        data.readFully(bytes)
        val text = bytes.toString(Charsets.UTF_8)
        return BookBlock(type, text, List(data.readUnsignedShort()) {
            StyleRun(data.readUnsignedShort(), data.readUnsignedShort(), data.readUnsignedByte())
        }, flags)
    }

    override fun close() { try { data.close() } finally { index.close() } }
}

internal class BlockWriter(directory: File) : Closeable {
    private val rawData = File(directory, "blocks").outputStream()
    private val rawIndex = File(directory, "index").outputStream()
    private val data = DataOutputStream(rawData.buffered())
    private val index = DataOutputStream(rawIndex.buffered())
    private var discardedBytes = 0L
    private var characters = 0L
    private var lastType = -1
    var count = 0
        private set

    fun write(type: Int, text: String = "", runs: List<StyleRun> = emptyList(), flags: Int = 0) {
        active()
        if (type == BLOCK_BREAK && lastType == BLOCK_BREAK) return
        if (type != BLOCK_BREAK && type != BLOCK_IMAGE && text.isEmpty()) return
        if (count >= 2_000_000 || data.size() - discardedBytes > 300L * 1024 * 1024) throw BookError("Книга слишком велика для обработки.")
        val bytes = text.toByteArray()
        require(bytes.size <= 50_000 && runs.size < 65_536)
        index.writeLong(data.size() - discardedBytes)
        index.writeLong(characters)
        characters += if (type == BLOCK_IMAGE || type == BLOCK_BREAK) 1 else text.length + 1
        data.writeByte(type); data.writeByte(flags); data.writeInt(bytes.size); data.write(bytes)
        data.writeShort(runs.size)
        for (span in runs) { data.writeShort(span.from); data.writeShort(span.to); data.writeByte(span.style) }
        count++
        lastType = type
    }

    data class Mark(val count: Int, val bytes: Long, val characters: Long, val type: Int)
    fun mark() = Mark(count, data.size() - discardedBytes, characters, lastType)

    fun reset(mark: Mark) {
        data.flush(); index.flush()
        rawData.channel.truncate(mark.bytes)
        rawIndex.channel.truncate(mark.count * 16L)
        discardedBytes = data.size() - mark.bytes
        count = mark.count
        characters = mark.characters
        lastType = mark.type
    }

    override fun close() { try { data.close() } finally { index.close() } }
}

internal class Paragraphs(private val output: BlockWriter) {
    private val text = StringBuilder()
    private val runs = ArrayList<StyleRun>()
    private var space = false
    private var continued = false
    private var style = 0
    private var start = 0
    var type = BLOCK_TEXT
    var flags = 0

    fun append(value: CharSequence, newStyle: Int = 0, literal: Boolean = false) {
        if (style != newStyle) { closeRun(); style = newStyle; start = text.length }
        for (ch in value) {
            if (!literal && (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n')) {
                space = text.isNotEmpty()
                if (space && text.length >= 4096) emit(false)
            } else {
                if (space && text.isNotEmpty() && ch != '\n') text.append(' ')
                space = false
                text.append(ch)
                if (text.length >= 8192 && !ch.isHighSurrogate()) emit(false)
            }
        }
    }

    fun lineBreak() { space = false; if (text.isNotEmpty()) text.append('\n') }

    private fun closeRun() {
        if (style != 0 && start < text.length) runs.add(StyleRun(start, text.length, style))
    }

    private fun emit(end: Boolean) {
        closeRun()
        output.write(type, text.toString(), runs, flags or if (continued) BLOCK_CONTINUATION else 0)
        if (text.isNotEmpty()) continued = !end
        if (end) continued = false
        text.setLength(0); runs.clear(); space = false; start = 0
    }

    fun flush() = emit(true)
    fun image(ref: String) { if (ref.isNotEmpty()) { flush(); output.write(BLOCK_IMAGE, ref.take(2048)) } }
    fun chapter() { flush(); if (output.count > 0) output.write(BLOCK_BREAK) }
}

internal data class Metadata(var title: String = "", var author: String = "", var cover: String = "")

internal class BookCache(private val root: File) {
    private val metadataName = "metadata.properties"
    private fun directory(book: LocalBook) = File(root, "v5-" + book.key)

    fun remove(book: LocalBook) {
        directory(book).deleteRecursively()
    }

    fun prepare(book: LocalBook): ReadyBook {
        if (!book.unchanged()) throw BookError("Файл изменился. Дождитесь окончания загрузки.")
        root.mkdirs()
        val directory = directory(book)
        val props = File(directory, metadataName)
        if (props.isFile) {
            directory.setLastModified(System.currentTimeMillis())
            return readReady(book, directory, props)
        }
        val tmp = File.createTempFile("prepare-", ".scratch", root)
        if (!tmp.delete() || !tmp.mkdir()) throw IOException("Кеш недоступен.")
        try {
            val meta = Metadata()
            if (book.kind !in setOf("pdf", "djvu")) {
                BlockWriter(tmp).use { writer ->
                    when (book.kind) {
                        "txt" -> parseTxt(book.file, writer)
                        "fb2" -> book.file.inputStream().buffered().use { parseFb2(it, tmp, writer, meta) }
                        "fb2.zip" -> ZipFile(book.file).use { zip ->
                            val entry = zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.endsWith(".fb2", true) }
                                ?: throw BookError("В архиве отсутствует файл FB2.")
                            zip.getInputStream(entry).use { parseFb2(it, tmp, writer, meta) }
                        }
                        "epub" -> parseEpub(book.file, writer, meta)
                        "rtf" -> parseRtf(book.file, tmp, writer, meta)
                        "mobi", "azw3" -> parseMobi(book.file, tmp, writer, meta)
                    }
                    if (writer.count == 0) throw BookError("В книге отсутствует текст.")
                }
            }
            active()
            if (!book.unchanged()) throw BookError("Файл изменился во время чтения.")
            File(tmp, metadataName).outputStream().use { out ->
                Properties().apply {
                    setProperty("title", meta.title); setProperty("author", meta.author); setProperty("cover", meta.cover)
                }.store(out, null)
            }
            if (!tmp.renameTo(directory) && !props.isFile) throw IOException("Не удалось сохранить кеш книги.")
            return readReady(book, directory, props)
        } finally { if (tmp.exists()) tmp.deleteRecursively() }
    }

    private fun readReady(book: LocalBook, directory: File, props: File): ReadyBook {
        val meta = Properties().apply { props.inputStream().use(::load) }
        fun display(key: String, fallback: String) = meta.getProperty(key).orEmpty().replace(Regex("""[\p{Cntrl}\s]+"""), " ")
            .trim().take(400).ifBlank { fallback }
        return ReadyBook(book, directory, display("title", book.title), display("author", "Автор неизвестен"),
            meta.getProperty("cover").orEmpty())
    }

    fun preview(book: LocalBook, width: Int, height: Int): Preview {
        val ready = prepare(book)
        val target = File(ready.directory, "thumb-${width}x$height.png")
        val missing = File(ready.directory, "no-thumb")
        val cover = when {
            target.isFile -> BitmapFactory.decodeFile(target.path)
            missing.isFile -> null
            book.kind == "pdf" -> renderCover(book.file, width, height)
            else -> decodeBitmap({ ready.image(ready.cover) }, width, height)
        }
        if (cover != null && !target.isFile) {
            val ratio = minOf(width.toFloat() / cover.width, height.toFloat() / cover.height)
            val scaled = Bitmap.createScaledBitmap(cover, (cover.width * ratio).toInt().coerceAtLeast(1),
                (cover.height * ratio).toInt().coerceAtLeast(1), true)
            if (cover !== scaled) cover.recycle()
            val temp = File(ready.directory, "thumb.pending")
            try {
                temp.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
                temp.renameTo(target)
            } finally { temp.delete() }
            return Preview(ready.title, ready.author, scaled)
        }
        if (cover == null) missing.createNewFile()
        return Preview(ready.title, ready.author, cover)
    }

    fun prune() {
        var kept = 0L
        for (entry in root.listFiles().orEmpty().sortedByDescending(File::lastModified)) {
            active()
            if (entry.name.startsWith("prepare-")) {
                if (System.currentTimeMillis() - entry.lastModified() > 86_400_000) entry.deleteRecursively()
                continue
            }
            val bytes = entry.walkTopDown().filter(File::isFile).sumOf(File::length)
            if (kept > 0 && kept + bytes > 220L * 1024 * 1024) entry.deleteRecursively()
            else kept += bytes
        }
    }

    private fun renderCover(file: File, width: Int, height: Int): Bitmap? {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val pdf = try { PdfRenderer(descriptor) } catch (e: Exception) { descriptor.close(); throw e }
        return pdf.use {
            if (it.pageCount == 0) return null
            it.openPage(0).use { page ->
                val ratio = minOf(width.toFloat() / page.width, height.toFloat() / page.height)
                val image = Bitmap.createBitmap((page.width * ratio).toInt().coerceAtLeast(1),
                    (page.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                image.eraseColor(android.graphics.Color.WHITE)
                page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                image
            }
        }
    }
}

private fun parseTxt(file: File, writer: BlockWriter) {
    val offset: Long
    val charset: Charset
    val first = file.inputStream().buffered().use { input -> ByteArray(3).let { bytes -> bytes.copyOf(input.read(bytes).coerceAtLeast(0)) } }
    when {
        first.contentEquals(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())) -> { offset = 3; charset = Charsets.UTF_8 }
        first.size >= 2 && first[0] == 0xff.toByte() && first[1] == 0xfe.toByte() -> { offset = 2; charset = Charsets.UTF_16LE }
        first.size >= 2 && first[0] == 0xfe.toByte() && first[1] == 0xff.toByte() -> { offset = 2; charset = Charsets.UTF_16BE }
        else -> {
            offset = 0
            val utf8 = runCatching {
                val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                InputStreamReader(file.inputStream(), decoder).use { reader ->
                    val buffer = CharArray(8192)
                    while (reader.read(buffer) >= 0) active()
                }
            }
            val failure = utf8.exceptionOrNull()
            if (failure != null && failure !is CharacterCodingException) throw failure
            charset = if (failure == null) Charsets.UTF_8 else Charset.forName("windows-1251")
        }
    }
    val lines = Paragraphs(writer)
    file.inputStream().buffered().use { stream ->
        if (offset > 0) stream.skip(offset)
        stream.reader(charset).use { reader ->
            val chunk = CharArray(8192)
            var previousCr = false
            while (true) {
                active()
                val count = reader.read(chunk)
                if (count < 0) break
                var start = 0
                for (i in 0 until count) {
                    if (chunk[i] == '\r' || chunk[i] == '\n') {
                        if (i > start) lines.append(String(chunk, start, i - start))
                        if (chunk[i] == '\r' || !previousCr) lines.flush()
                        start = i + 1
                    }
                    previousCr = chunk[i] == '\r'
                }
                if (start < count) lines.append(String(chunk, start, count - start))
            }
        }
    }
    lines.flush()
}

private class BoundedStream(input: InputStream, private val max: Long) : FilterInputStream(input) {
    private var seen = 0L
    private fun account(n: Int): Int {
        active()
        if (n > 0 && (seen + n).also { seen = it } > max) throw BookError("Превышен допустимый размер данных книги.")
        return n
    }
    override fun read(): Int = super.read().also { if (it >= 0) account(1) }
    override fun read(buffer: ByteArray, off: Int, len: Int): Int = account(super.read(buffer, off, len))
}

private fun xml(input: InputStream, handler: DefaultHandler, limit: Long, allowDoctype: Boolean = false) {
    val factory = SAXParserFactory.newInstance()
    factory.isNamespaceAware = true
    val reader = factory.newSAXParser().xmlReader
    reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
    reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    // Android Expat does not expose Xerces' disallow-doctype-decl feature.
    val lexical = object : org.xml.sax.ext.DefaultHandler2() {
        override fun startEntity(name: String?) {
            if (name != null && name !in setOf("amp", "lt", "gt", "quot", "apos")) throw SAXException("Custom entity not allowed")
        }
        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            if (!allowDoctype) throw SAXException("DTD not allowed")
        }
    }
    runCatching { reader.setProperty("http://xml.org/sax/properties/lexical-handler", lexical) }
        .getOrElse { if (!allowDoctype) throw SAXException("DTD guard unavailable") }
    reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> InputSource(StringReader("")) }
    val declarations = object : org.xml.sax.ext.DefaultHandler2() {
        override fun internalEntityDecl(name: String?, value: String?) { throw SAXException("Custom entity not allowed") }
        override fun externalEntityDecl(name: String?, publicId: String?, systemId: String?) { throw SAXException("Custom entity not allowed") }
    }
    runCatching { reader.setProperty("http://xml.org/sax/properties/declaration-handler", declarations) }
    reader.contentHandler = handler
    reader.errorHandler = handler
    reader.parse(InputSource(BoundedStream(input, limit)))
}

private fun Attributes.get(name: String): String =
    getValue(name) ?: (0 until length).firstOrNull { getLocalName(it) == name }?.let(::getValue).orEmpty()

private fun parseFb2(input: InputStream, dir: File, writer: BlockWriter, meta: Metadata) {
    val p = Paragraphs(writer)
    val stack = ArrayList<String>()
    val modes = ArrayList<Int>()
    val indexes = ArrayList<MutableMap<String, Int>>()
    val path = ArrayList<String>()
    val positions = File(dir, "fb2-positions").bufferedWriter()
    val names = ArrayList<String>()
    val authors = ArrayList<String>()
    val field = StringBuilder()
    var inBody = false
    var firstBody = true
    var binary: BufferedOutputStream? = null
    var base64Text = StringBuilder()
    var binaryBytes = 0
    var imageBytes = 0L
    fun drain(all: Boolean) {
        val n = if (all) base64Text.length else base64Text.length / 4 * 4
        if (n == 0) return
        val decoded = Base64.getDecoder().decode(base64Text.substring(0, n))
        binaryBytes += decoded.size
        imageBytes += decoded.size
        if (binaryBytes > 48 * 1024 * 1024 || imageBytes > 160L * 1024 * 1024) throw BookError("Изображения FB2 слишком велики.")
        binary?.write(decoded)
        base64Text.delete(0, n)
    }
    try {
        xml(input, object : DefaultHandler() {
            override fun startElement(uri: String, tag: String, q: String, at: Attributes) {
                if (stack.size >= 96) throw SAXException("XML is too deeply nested")
                if (stack.isEmpty() && tag != "FictionBook") throw SAXException("Not FB2")
                val parent = indexes.lastOrNull()
                val sequence = (parent?.get(tag) ?: 0) + 1
                parent?.put(tag, sequence)
                path.add(if (sequence == 1) tag else "$tag[$sequence]")
                indexes.add(HashMap())
                stack.add(tag)
                modes.add((modes.lastOrNull() ?: 0) or when (tag) {
                    "strong" -> BOLD; "emphasis" -> ITALIC; "strikethrough" -> STRIKE
                    "sup" -> SUPER; "sub" -> SUB; else -> 0
                })
                if (tag == "binary") {
                    val id = at.get("id").take(2048)
                    if (id.isNotBlank()) {
                        binary = File(dir, "image-" + digest(id)).outputStream().buffered()
                        binaryBytes = 0
                    }
                }
                if (tag == "body") {
                    if (inBody) return
                    if (firstBody && meta.cover.isNotBlank()) writer.write(BLOCK_IMAGE, meta.cover, flags = FULL_COVER)
                    p.chapter()
                    firstBody = false
                    inBody = true
                }
                if (tag == "title" && inBody && "section" in stack) p.chapter()
                if (inBody && tag in setOf("p", "v", "subtitle", "text-author", "empty-line", "title")) {
                    p.flush()
                    if (tag != "title" && tag != "empty-line") {
                        positions.write(writer.count.toString())
                        positions.write("\t/")
                        positions.write(path.joinToString("/"))
                        positions.newLine()
                    }
                    p.type = when {
                        tag == "v" || "poem" in stack || "epigraph" in stack -> BLOCK_POEM
                        tag == "title" || tag == "subtitle" || "title" in stack -> BLOCK_TITLE
                        else -> BLOCK_TEXT
                    }
                    if (tag == "empty-line") p.append("\u00a0", literal = true)
                }
                if (tag == "image") {
                    val id = at.get("href").removePrefix("#")
                    if ("coverpage" in stack) meta.cover = id.take(2048)
                    if (inBody) p.image(id)
                }
                if (tag == "author" && "title-info" in stack) names.clear()
                if (tag in setOf("first-name", "middle-name", "last-name", "nickname", "book-title")) field.setLength(0)
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                active()
                if (binary != null) {
                    for (i in start until start + length) {
                        if (!ch[i].isWhitespace()) base64Text.append(ch[i])
                        if (base64Text.length >= 8192) drain(false)
                    }
                    return
                }
                if (inBody && "binary" !in stack) p.append(String(ch, start, length), modes.lastOrNull() ?: 0)
                if ("title-info" in stack && stack.lastOrNull() in setOf("first-name", "middle-name", "last-name", "nickname", "book-title") &&
                    field.length < 2048) field.append(ch, start, minOf(length, 2048 - field.length))
            }

            override fun endElement(uri: String, tag: String, q: String) {
                if (tag == "binary" && binary != null) {
                    drain(true); binary?.close(); binary = null; base64Text = StringBuilder()
                }
                if ("title-info" in stack) when (tag) {
                    "book-title" -> meta.title = field.toString()
                    "first-name", "middle-name", "last-name", "nickname" -> if (field.isNotBlank()) names.add(field.toString().trim())
                    "author" -> if (names.isNotEmpty() && authors.size < 30) authors.add(names.joinToString(" "))
                }
                if (inBody && tag in setOf("p", "v", "subtitle", "text-author", "empty-line", "title", "body", "section")) p.flush()
                if (tag == "body") inBody = false
                stack.removeAt(stack.lastIndex); modes.removeAt(modes.lastIndex)
                path.removeAt(path.lastIndex); indexes.removeAt(indexes.lastIndex)
            }
        }, 256L * 1024 * 1024)
        p.flush()
        meta.author = authors.joinToString(", ")
    } finally { try { binary?.close() } finally { positions.close() } }
}

internal fun archivePath(base: String, ref: String): String? = runCatching {
    val raw = URI(ref.replace(" ", "%20"))
    if (raw.isAbsolute || raw.rawAuthority != null || raw.rawPath.isNullOrEmpty()) return null
    val prefix = URI(null, null, "/" + base, null)
    val path = prefix.resolve(raw).normalize().path.trimStart('/')
    path.takeIf { it.isNotBlank() && '\\' !in it && it.split('/').none { part -> part == ".." || part == "." } }
}.getOrNull()

private data class Resource(val path: String, val type: String, val properties: String)

private fun parseEpub(file: File, writer: BlockWriter, meta: Metadata) {
    ZipFile(file).use { zip ->
        fun input(path: String) = zip.getEntry(path)?.let(zip::getInputStream) ?: throw BookError("В EPUB отсутствует $path.")
        var root = ""
        input("META-INF/container.xml").use { stream ->
            xml(stream, object : DefaultHandler() {
                override fun startElement(uri: String, tag: String, q: String, at: Attributes) {
                    if (tag == "rootfile" && root.isEmpty()) root = archivePath("", at.get("full-path")).orEmpty()
                }
            }, 1_048_576)
        }
        if (root.isEmpty()) throw BookError("Не найден манифест EPUB.")
        val resources = LinkedHashMap<String, Resource>()
        val spine = ArrayList<String>()
        val creators = ArrayList<String>()
        var coverId = ""
        val capture = StringBuilder()
        var field = ""
        input(root).use { stream ->
            xml(stream, object : DefaultHandler() {
                override fun startElement(uri: String, tag: String, q: String, at: Attributes) {
                    when (tag) {
                        "item" -> archivePath(root, at.get("href"))?.let { resources[at.get("id")] = Resource(it, at.get("media-type"), at.get("properties")) }
                        "itemref" -> spine.add(at.get("idref"))
                        "meta" -> if (at.get("name") == "cover") coverId = at.get("content")
                        "title", "creator" -> { capture.setLength(0); field = tag }
                        "reference" -> if (at.get("type") == "cover" && meta.cover.isEmpty()) {
                            archivePath(root, at.get("href"))?.let { if (it.matches(Regex("""(?i).*\.(png|jpe?g|gif|webp)$"""))) meta.cover = "zip:$it" }
                        }
                    }
                }
                override fun characters(ch: CharArray, start: Int, count: Int) {
                    if (field.isNotEmpty() && capture.length < 2048) capture.append(ch, start, minOf(count, 2048 - capture.length))
                }
                override fun endElement(uri: String, tag: String, q: String) {
                    if (tag != field) return
                    when (tag) {
                        "title" -> if (meta.title.isBlank()) meta.title = capture.toString()
                        "creator" -> creators.add(capture.toString().trim())
                    }
                    field = ""
                }
            }, 8L * 1024 * 1024)
        }
        meta.author = creators.joinToString(", ")
        val cover = resources[coverId] ?: resources.values.firstOrNull { "cover-image" in it.properties.split(' ') }
        if (cover != null && cover.type.startsWith("image/")) meta.cover = "zip:" + cover.path
        if (spine.isEmpty()) throw BookError("В EPUB отсутствует порядок глав.")
        for (id in spine) {
            active()
            val paragraphs = Paragraphs(writer)
            val item = resources[id] ?: throw BookError("Не найдена глава EPUB.")
            if (item.type.startsWith("image/") && item.type != "image/svg+xml") { paragraphs.chapter(); paragraphs.image("zip:" + item.path); continue }
            if (item.type !in setOf("application/xhtml+xml", "text/html", "image/svg+xml")) {
                throw BookError("EPUB содержит неподдерживаемый тип главы.")
            }
            if (item.type == "image/svg+xml") {
                val src = input(item.path).use { svgImage(it, item.path) }
                    ?: throw BookError("В EPUB найдено векторное изображение без растрового оригинала.")
                paragraphs.chapter(); paragraphs.image("zip:$src"); continue
            }
            val mark = writer.mark()
            val resolve: (String) -> String? = { ref -> archivePath(item.path, ref)?.let { path -> "zip:$path" } }
            var first: String?
            try {
                paragraphs.chapter()
                first = input(item.path).use { stream -> streamHtml(stream, paragraphs, resolve) }
                paragraphs.flush()
            } catch (e: SAXException) {
                val entry = zip.getEntry(item.path)
                if (entry == null || entry.size > 3L * 1024 * 1024) throw BookError("Повреждённая XHTML-глава EPUB превышает 3 МиБ.")
                writer.reset(mark)
                val loose = Paragraphs(writer)
                loose.chapter()
                val doc = input(item.path).use { Jsoup.parse(BoundedStream(it, 3L * 1024 * 1024), null, "") }
                first = renderHtml(doc.body(), loose, resolve)
                loose.flush()
            }
            if (meta.cover.isEmpty() && first != null && item.path.contains("cover", true)) meta.cover = first
        }
    }
}

private fun svgImage(input: InputStream, base: String): String? {
    var path: String? = null
    xml(input, object : DefaultHandler() {
        override fun startElement(uri: String, tag: String, q: String, at: Attributes) {
            if (tag == "image" && path == null) path = archivePath(base, at.get("href"))
        }
    }, 2L * 1024 * 1024, true)
    return path
}

private class Markup(private val p: Paragraphs, private val image: (String) -> String?) {
    private data class Frame(val tag: String, val skipped: Boolean, val block: Boolean, val type: Int,
        val flags: Int, val style: Int, val literal: Boolean)
    private val frames = ArrayList<Frame>()
    var firstImage: String? = null
        private set
    private val ignored = setOf("script", "style", "head", "noscript", "nav", "svg:title")
    private val blocks = setOf("p", "li", "tr", "div", "aside", "figure", "figcaption", "blockquote", "pre", "section", "hr", "center", "dt", "dd")
    private val bold = setOf("b", "strong")
    private val italic = setOf("i", "em", "cite")
    private val strike = setOf("s", "strike", "del")

    fun begin(tag: String, attr: (String) -> String, hidden: Boolean) {
        active()
        if (frames.size > 96) throw BookError("Слишком глубокая разметка книги.")
        val parent = frames.lastOrNull()
        val css = attr("style").replace(" ", "").lowercase()
        val skip = parent?.skipped == true || tag in ignored || hidden || "display:none" in css || "visibility:hidden" in css
        val style = parent?.style ?: 0
        val type = p.type
        val flags = p.flags
        val literal = parent?.literal == true || tag == "pre"
        if (skip) { frames.add(Frame(tag, true, false, type, flags, style, literal)); return }
        if (tag in setOf("img", "image")) {
            val ref = attr("src").ifBlank { attr("href") }.ifBlank { attr("xlink:href") }
            val key = image(ref)
            if (key != null) {
                if (firstImage == null) firstImage = key
                p.image(key)
            } else p.append(attr("alt"), style)
        }
        if (tag == "br") p.lineBreak()
        if (tag.contains("pagebreak")) p.chapter()
        val title = tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6'
        val block = title || tag in blocks
        if (block) {
            p.flush()
            p.type = when {
                title -> BLOCK_TITLE
                tag == "center" || "text-align:center" in css -> BLOCK_CENTER
                tag == "pre" || tag == "blockquote" || "text-align:left" in css -> BLOCK_POEM
                else -> type
            }
            p.flags = if ("text-indent:0" in css || p.type != BLOCK_TEXT) NO_INDENT else flags
            if (tag == "li") p.append("•\u00a0")
        }
        val mask = style or when {
            tag in bold || "font-weight:bold" in css || "font-weight:700" in css -> BOLD
            tag in italic || "font-style:italic" in css -> ITALIC
            tag == "u" -> UNDERLINE
            tag in strike -> STRIKE
            tag == "sup" -> SUPER
            tag == "sub" -> SUB
            else -> 0
        }
        frames.add(Frame(tag, false, block, type, flags, mask, literal))
    }

    fun chars(text: CharSequence) {
        val frame = frames.lastOrNull() ?: return
        if (!frame.skipped) p.append(text, frame.style, frame.literal)
    }

    fun end() {
        val frame = frames.removeAt(frames.lastIndex)
        if (frame.skipped) return
        if (frame.tag == "td" || frame.tag == "th") p.append("\u00a0\u00a0")
        if (frame.block) { p.flush(); p.type = frame.type; p.flags = frame.flags }
    }
}

private fun streamHtml(input: InputStream, paragraphs: Paragraphs, image: (String) -> String?): String? {
    val markup = Markup(paragraphs, image)
    var bodyDepth = 0
    var started = false
    xml(input, object : DefaultHandler() {
        override fun startElement(uri: String, tag: String, q: String, at: Attributes) {
            if (bodyDepth != 0 || tag.equals("body", true)) {
                if (bodyDepth == 0) started = true
                bodyDepth++
                markup.begin(tag.lowercase(), at::get, at.getIndex("hidden") >= 0)
            }
        }
        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (bodyDepth > 0) markup.chars(java.nio.CharBuffer.wrap(ch, start, length))
        }
        override fun endElement(uri: String, tag: String, q: String) {
            if (bodyDepth > 0) { markup.end(); bodyDepth-- }
        }
    }, 64L * 1024 * 1024, true)
    if (!started) throw SAXException("No XHTML body")
    return markup.firstImage
}

internal fun renderHtml(root: Element, paragraphs: Paragraphs, image: (String) -> String?): String? {
    val markup = Markup(paragraphs, image)
    fun visit(node: Node) {
        active()
        if (node is TextNode) { markup.chars(node.wholeText); return }
        if (node !is Element) return
        markup.begin(node.normalName(), node::attr, node.hasAttr("hidden"))
        for (child in node.childNodes()) visit(child)
        markup.end()
    }
    visit(root)
    return markup.firstImage
}

