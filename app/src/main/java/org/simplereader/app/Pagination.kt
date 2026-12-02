package org.simplereader.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.graphics.text.LineBreaker
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.SpannableString
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import android.util.AtomicFile
import android.util.LruCache
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale

private const val MAX_TEXT_PAGES = 1_000_000

internal data class ReaderSpec(val width: Int, val height: Int, val size: Int, val weight: Int, val dpi: Int) {
    val g = ReaderScale(width, height, dpi)
    val contentWidth = width.coerceAtLeast(1)
    val contentHeight = height.coerceAtLeast(1)
    val token = "v3:$width:$height:$size:$weight:$dpi"
}

internal sealed interface PagePart {
    data class Text(val layout: StaticLayout, val offset: Int, val crop: Int, val height: Int) : PagePart
    data class Image(val bitmap: Bitmap?, val top: Int, val width: Int, val height: Int) : PagePart
}

internal data class ReaderPage(val number: Int, val total: Int, val anchor: Anchor, val fraction: Double,
    val parts: List<PagePart>, val fixed: Boolean)

internal interface PageSource : Closeable {
    val total: Int
    fun page(number: Int): ReaderPage
    fun locate(anchor: Anchor, fraction: Double? = null): Int
    fun countChunk(): Int = total
    fun clearImages() = Unit
}

internal class TextPages(private val ready: ReadyBook, private val spec: ReaderSpec, private val serif: Typeface,
    private val serifBold: Typeface) : PageSource {
    private val blocks = BlockFile(ready.directory)
    private var starts = LongArray(1024)
    private var pageCount = 1
    private var done = false
    private val pageIndex = AtomicFile(File(ready.directory, "page-starts-v1"))
    private var savedCount = 1
    private var savedComplete = false
    private val layouts = LruCache<Int, StaticLayout>(18)
    private data class BookImage(val bitmap: Bitmap?)
    private val images = object : LruCache<String, BookImage>(5 * 1024 * 1024) {
        override fun sizeOf(key: String, value: BookImage) = value.bitmap?.allocationByteCount ?: 16
    }
    private val breakToken = Anchor(blocks.count)
    override val total get() = if (done) pageCount else 0

    init { loadPageIndex() }

    private fun pack(anchor: Anchor): Long = (anchor.block.toLong() shl 32) or anchor.character.toLong()
    private fun unpack(value: Long) = Anchor((value ushr 32).toInt(), value.toInt())
    private fun push(anchor: Anchor) {
        if (pageCount >= MAX_TEXT_PAGES) throw BookError("Слишком много страниц.")
        if (pageCount == starts.size) starts = starts.copyOf(starts.size * 2)
        starts[pageCount++] = pack(anchor)
    }

    private fun loadPageIndex() {
        try {
            DataInputStream(pageIndex.openRead().buffered()).use { input ->
                if (input.readUTF() != spec.token) return
                val complete = input.readBoolean()
                val count = input.readInt()
                if (count !in 1..MAX_TEXT_PAGES || pageIndex.baseFile.length() < count * Long.SIZE_BYTES.toLong()) return
                val recovered = LongArray(count.coerceAtLeast(1024))
                var previous = -1L
                for (i in 0 until count) {
                    val value = input.readLong()
                    val anchor = unpack(value)
                    if ((i == 0 && value != 0L) || value <= previous ||
                        anchor.block !in 0 until blocks.count || anchor.character !in 0..50_000) return
                    recovered[i] = value
                    previous = value
                }
                if (input.read() != -1) return
                starts = recovered
                pageCount = count
                done = complete
                savedCount = count
                savedComplete = complete
            }
        } catch (_: IOException) {
            // A missing or unreadable cache does not affect the book.
        }
    }

    private fun savePageIndex() {
        if (pageCount == savedCount && done == savedComplete) return
        val stream = try { pageIndex.startWrite() } catch (_: IOException) { return }
        try {
            val output = DataOutputStream(stream.buffered())
            output.writeUTF(spec.token)
            output.writeBoolean(done)
            output.writeInt(pageCount)
            for (i in 0 until pageCount) output.writeLong(starts[i])
            output.flush()
            pageIndex.finishWrite(stream)
            savedCount = pageCount
            savedComplete = done
        } catch (_: IOException) {
            pageIndex.failWrite(stream)
        }
    }

    private fun layout(id: Int, block: BookBlock): StaticLayout {
        layouts.get(id)?.let { return it }
        val display = SpannableString(block.text)
        val heading = block.type == BLOCK_TITLE
        val justify = block.type == BLOCK_TEXT
        val size = spec.g.s(spec.size)
        val face = if (heading || spec.weight == 3) serifBold else serif
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.BLACK; textSize = size.toFloat(); typeface = face
            textLocale = Locale("ru")
            if (!heading && spec.weight in 1..2) {
                style = android.graphics.Paint.Style.FILL_AND_STROKE
                strokeWidth = size * if (spec.weight == 1) .011f else .022f
            }
        }
        if (justify && block.flags and (NO_INDENT or BLOCK_CONTINUATION) == 0) {
            display.setSpan(LeadingMarginSpan.Standard((size * 1.2).toInt(), 0), 0, display.length, 0)
        }
        if (heading) display.setSpan(RelativeSizeSpan(if (ready.book.kind.startsWith("fb2")) 1.10f else 1.16f), 0, display.length, 0)
        for (span in block.styles) {
            val mask = span.style
            val start = span.from.coerceIn(0, display.length)
            val end = span.to.coerceIn(start, display.length)
            if (start == end) continue
            val styled = mask and (BOLD or ITALIC)
            if (styled != 0) display.setSpan(StyleSpan(styled), start, end, 0)
            if (mask and UNDERLINE != 0) display.setSpan(UnderlineSpan(), start, end, 0)
            if (mask and STRIKE != 0) display.setSpan(StrikethroughSpan(), start, end, 0)
            if (mask and SUPER != 0) display.setSpan(SuperscriptSpan(), start, end, 0)
            if (mask and SUB != 0) display.setSpan(SubscriptSpan(), start, end, 0)
        }
        val layout = StaticLayout.Builder.obtain(display, 0, display.length, paint, spec.contentWidth)
            .setAlignment(if (heading || block.type == BLOCK_CENTER) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR).setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
            .setJustificationMode(if (justify) LineBreaker.JUSTIFICATION_MODE_INTER_WORD else LineBreaker.JUSTIFICATION_MODE_NONE)
            .build()
        layouts.put(id, layout)
        return layout
    }

    private fun image(key: String): BookImage {
        images.get(key)?.let { return it }
        val bitmap = runCatching { decodeBitmap({ ready.image(key) }, spec.contentWidth, spec.contentHeight) }.getOrNull()
        val entry = BookImage(bitmap)
        images.put(key, entry)
        return entry
    }

    private fun compose(anchor: Anchor, parts: MutableList<PagePart>?): Anchor {
        var offset = 0
        var block = anchor.block
        var character = anchor.character
        while (block < blocks.count) {
            active()
            val item = blocks.read(block)
            when (item.type) {
                BLOCK_BREAK -> if (offset > 0) return Anchor(block + 1)
                BLOCK_IMAGE -> {
                    val bitmap = image(item.text).bitmap
                    if (item.flags and FULL_COVER != 0 && bitmap != null) {
                        val scale = minOf(spec.width.toDouble() / bitmap.width, spec.height.toDouble() / bitmap.height)
                        val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
                        val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
                        parts?.add(PagePart.Image(bitmap, (spec.height - h) / 2, w, h))
                        val next = block + 1
                        return Anchor(if (next < blocks.count && blocks.read(next).type == BLOCK_BREAK) next + 1 else next)
                    }
                    val ratio = if (bitmap == null) 1.0 else minOf(1.0, spec.contentWidth.toDouble() / bitmap.width,
                        spec.contentHeight.toDouble() / bitmap.height)
                    val w = if (bitmap == null) spec.g.s(92) else (bitmap.width * ratio).toInt().coerceAtLeast(1)
                    val h = if (bitmap == null) spec.g.s(32) else (bitmap.height * ratio).toInt().coerceAtLeast(1)
                    if (offset > 0 && offset + h > spec.contentHeight) return Anchor(block)
                    parts?.add(PagePart.Image(bitmap, offset, w, h))
                    offset += h + spec.g.s(6)
                }
                else -> {
                    val layout = layout(block, item)
                    val from = layout.getLineForOffset(character.coerceIn(0, item.text.length))
                    if (from == 0 && item.type == BLOCK_TITLE) {
                        val pad = (spec.g.s(spec.size) * .68).toInt()
                        if (offset > 0 && offset + pad + layout.getLineBottom(0) > spec.contentHeight) return Anchor(block)
                        offset += pad
                    }
                    val crop = layout.getLineTop(from)
                    var to = from
                    while (to < layout.lineCount && offset + layout.getLineBottom(to) - crop <= spec.contentHeight) to++
                    if (to == from) {
                        if (offset > 0) return Anchor(block, layout.getLineStart(from))
                        to++
                    }
                    val linesHeight = layout.getLineBottom(to - 1) - crop
                    parts?.add(PagePart.Text(layout, offset, crop, linesHeight))
                    if (to < layout.lineCount) return Anchor(block, layout.getLineStart(to))
                    offset += linesHeight
                    if (item.type == BLOCK_TITLE) offset += (spec.g.s(spec.size) * .50).toInt()
                }
            }
            block++
            character = 0
        }
        return breakToken
    }

    private fun appendOne(): Anchor {
        val anchor = unpack(starts[pageCount - 1])
        val next = compose(anchor, null)
        if (next >= breakToken || next <= anchor) done = true else push(next)
        return next
    }

    override fun countChunk(): Int {
        val end = android.os.SystemClock.uptimeMillis() + 60
        while (!done && android.os.SystemClock.uptimeMillis() < end) {
            appendOne()
        }
        if (done) savePageIndex()
        return total
    }

    override fun page(number: Int): ReaderPage {
        while (!done && number > pageCount) appendOne()
        val actual = number.coerceIn(1, pageCount)
        val page = unpack(starts[actual - 1])
        val parts = ArrayList<PagePart>()
        val next = compose(page, parts)
        if (!done && actual == pageCount) {
            if (next >= breakToken || next <= page) done = true else push(next)
        }
        if (done) savePageIndex()
        val fraction = if (done && pageCount > 1) (actual - 1.0) / (pageCount - 1) else page.block.toDouble() / blocks.count.coerceAtLeast(1)
        return ReaderPage(actual, total, page, fraction, parts, false)
    }

    override fun locate(anchor: Anchor, fraction: Double?): Int {
        if (fraction != null) return locate(blocks.approximate(fraction))
        val packed = pack(anchor)
        while (!done && starts[pageCount - 1] < packed) appendOne()
        val result = starts.binarySearch(packed, 0, pageCount)
        return if (result >= 0) result + 1 else (-result - 1).coerceAtLeast(1)
    }

    override fun clearImages() { images.evictAll(); layouts.evictAll() }
    override fun close() {
        try {
            savePageIndex()
        } finally {
            clearImages()
            blocks.close()
        }
    }
}

internal class PdfPages(file: File, private val spec: ReaderSpec) : PageSource {
    private val renderer: PdfRenderer
    init {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        renderer = try { PdfRenderer(fd) } catch (e: Exception) { fd.close(); throw e }
        if (renderer.pageCount == 0) { renderer.close(); throw BookError("В PDF отсутствуют страницы.") }
    }
    override val total get() = renderer.pageCount

    override fun page(number: Int): ReaderPage {
        val actual = number.coerceIn(1, total)
        val part = renderer.openPage(actual - 1).use { page ->
            val area = spec.contentHeight
            val factor = minOf(spec.width.toFloat() / page.width, area.toFloat() / page.height)
            val w = (page.width * factor).toInt().coerceAtLeast(1)
            val h = (page.height * factor).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            val matrix = Matrix().apply { setScale(w.toFloat() / page.width, h.toFloat() / page.height) }
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            PagePart.Image(bitmap, (area - h) / 2, w, h)
        }
        return ReaderPage(actual, total, Anchor(actual - 1), if (total == 1) 0.0 else (actual - 1.0) / (total - 1),
            listOf(part), true)
    }

    override fun locate(anchor: Anchor, fraction: Double?): Int = (anchor.block + 1).coerceIn(1, total)
    override fun close() = renderer.close()
}

