package org.simplereader.app

import org.jsoup.Jsoup
import java.io.File
import java.io.OutputStream
import java.io.PushbackInputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.ArrayDeque

private data class RtfState(var style: Int = 0, var hidden: Boolean = false, var uc: Int = 1, var type: Int = BLOCK_TEXT,
    var charset: Charset = Charset.forName("windows-1252"), var picture: OutputStream? = null, var pictureKey: String = "")

internal fun parseRtf(file: File, directory: File, output: BlockWriter, meta: Metadata) {
    val p = Paragraphs(output)
    val stack = ArrayDeque<RtfState>()
    var state = RtfState()
    var fallback = 0
    var binaryTotal = 0L
    var hex = -1
    var pictureCount = 0
    var infoField = ""
    var infoDepth = 0
    val info = StringBuilder()
    fun append(text: String) {
        if (infoField.isNotEmpty() && info.length < 2048) info.append(text)
        if (!state.hidden && state.picture == null) p.append(text, state.style, true)
    }
    fun putImage(byte: Int) {
        if (++binaryTotal > 64L * 1024 * 1024) throw BookError("Изображения RTF слишком велики.")
        state.picture?.write(byte)
    }
    val destinations = setOf("fonttbl", "colortbl", "stylesheet", "info", "header", "footer", "listtable",
        "listoverridetable", "themedata", "datastore", "generator", "object", "annotation", "xmlnstbl", "fldinst")
    file.inputStream().buffered().use { source ->
        val input = PushbackInputStream(source)
        if (input.read() != '{'.code || input.read() != '\\'.code || input.read() != 'r'.code ||
            input.read() != 't'.code || input.read() != 'f'.code || input.read() != '1'.code) throw BookError("Повреждён заголовок RTF.")
        stack.push(state)
        state = state.copy()
        try {
            while (true) {
                active()
                val code = input.read()
                if (code < 0) break
                val ch = code.toChar()
                when (ch) {
                    '{' -> {
                        if (stack.size >= 96) throw BookError("Слишком глубокая разметка RTF.")
                        stack.push(state); state = state.copy()
                    }
                    '}' -> {
                        if (stack.isEmpty()) throw BookError("Повреждена разметка RTF.")
                        val parent = stack.pop()
                        if (infoField.isNotEmpty() && stack.size < infoDepth) {
                            if (infoField == "title") meta.title = info.toString() else meta.author = info.toString()
                            infoField = ""; info.setLength(0)
                        }
                        if (state.picture !== parent.picture && state.picture != null) {
                            state.picture?.close()
                            if (hex >= 0) throw BookError("Повреждено изображение RTF.")
                            if (!parent.hidden) p.image(state.pictureKey)
                        }
                        state = parent
                    }
                    '\\' -> {
                        var next = input.read()
                        if (next < 0) break
                        val symbol = next.toChar()
                        if (symbol !in 'a'..'z' && symbol !in 'A'..'Z') {
                            when (symbol) {
                                '*' -> state.hidden = true
                                '\'' -> {
                                    val high = input.read().toChar().digitToIntOrNull(16)
                                    val low = input.read().toChar().digitToIntOrNull(16)
                                    if (high == null || low == null) throw BookError("Повреждена кодировка RTF.")
                                    if (fallback > 0) fallback-- else append(byteArrayOf((high * 16 + low).toByte()).toString(state.charset))
                                }
                                '~', '_', '-', '\\', '{', '}' -> if (fallback > 0) fallback-- else append(when (symbol) {
                                    '~' -> "\u00a0"; '_' -> "\u2011"; '-' -> "\u00ad"; else -> symbol.toString()
                                })
                            }
                            continue
                        }
                        val keyword = StringBuilder()
                        while (next >= 0 && (next.toChar() in 'a'..'z' || next.toChar() in 'A'..'Z')) {
                            if (keyword.length >= 100) throw BookError("Повреждена команда RTF.")
                            keyword.append(next.toChar()); next = input.read()
                        }
                        val argument = StringBuilder()
                        if (next == '-'.code) { argument.append('-'); next = input.read() }
                        while (next in '0'.code..'9'.code) {
                            if (argument.length >= 12) throw BookError("Повреждена команда RTF.")
                            argument.append(next.toChar()); next = input.read()
                        }
                        if (next >= 0 && next != ' '.code) input.unread(next)
                        val word = keyword.toString()
                        val number = argument.toString().toIntOrNull()
                        val mask = when (word) {
                            "b" -> BOLD; "i" -> ITALIC; "ul" -> UNDERLINE; "strike" -> STRIKE
                            "super" -> SUPER; "sub" -> SUB; else -> 0
                        }
                        if (mask != 0) state.style = if (number == 0) state.style and mask.inv() else state.style or mask
                        when (word) {
                            in destinations -> state.hidden = true
                            "title", "author" -> { infoField = word; infoDepth = stack.size; info.setLength(0) }
                            "uc" -> state.uc = (number ?: 1).coerceIn(0, 16)
                            "u" -> { if (number != null) append(number.toChar().toString()); fallback = state.uc }
                            "ansicpg" -> state.charset = runCatching { Charset.forName("windows-$number") }.getOrDefault(state.charset)
                            "plain" -> state.style = 0
                            "ulnone" -> state.style = state.style and UNDERLINE.inv()
                            "nosupersub" -> state.style = state.style and (SUPER or SUB).inv()
                            "pard" -> state.type = BLOCK_TEXT
                            "qc" -> state.type = BLOCK_CENTER
                            "ql", "qr" -> state.type = BLOCK_POEM
                            "qj" -> state.type = BLOCK_TEXT
                            "par" -> if (!state.hidden && state.picture == null) { p.type = state.type; p.flush() }
                            "line" -> if (!state.hidden && state.picture == null) p.lineBreak()
                            "page" -> if (!state.hidden && state.picture == null) p.chapter()
                            "tab" -> append("\t")
                            "emdash" -> append("—")
                            "endash" -> append("–")
                            "bullet" -> append("•")
                            "lquote" -> append("‘")
                            "rquote" -> append("’")
                            "ldblquote" -> append("“")
                            "rdblquote" -> append("”")
                            "pict" -> {
                                if (state.picture != null) throw BookError("Повреждено изображение RTF.")
                                state.pictureKey = "rtf:" + (++pictureCount)
                                state.picture = File(directory, "image-" + digest(state.pictureKey)).outputStream().buffered()
                                hex = -1
                                if (meta.cover.isEmpty() && !state.hidden) meta.cover = state.pictureKey
                            }
                            "bin" -> {
                                val count = number?.takeIf { it in 0..64 * 1024 * 1024 } ?: throw BookError("Повреждён блок RTF.")
                                repeat(count) {
                                    val byte = input.read()
                                    if (byte < 0) throw BookError("Неполный блок RTF.")
                                    if (state.picture != null) putImage(byte)
                                    if (it % 8192 == 0) active()
                                }
                            }
                        }
                    }
                    '\n', '\r' -> Unit
                    else -> if (state.picture != null) {
                        val value = ch.digitToIntOrNull(16)
                        if (value != null) {
                            if (hex < 0) hex = value else { putImage(hex * 16 + value); hex = -1 }
                        }
                    } else if (fallback > 0) fallback-- else append(byteArrayOf(code.toByte()).toString(state.charset))
                }
            }
            if (stack.isNotEmpty()) throw BookError("Незакрытые блоки RTF.")
            p.flush()
        } finally {
            state.picture?.close()
            stack.mapNotNull { it.picture }.distinct().forEach { runCatching { it.close() } }
        }
    }
}

internal fun palmDoc(input: ByteArray, max: Int): ByteArray {
    val result = ByteArray(max)
    var read = 0
    var written = 0
    fun write(value: Byte) {
        if (written >= max) throw BookError("Слишком большой блок PalmDOC.")
        result[written++] = value
    }
    while (read < input.size) {
        val token = input[read++].toInt() and 255
        when (token) {
            0, in 9..127 -> write(token.toByte())
            in 1..8 -> {
                if (read + token > input.size) throw BookError("Повреждён блок PalmDOC.")
                repeat(token) { write(input[read++]) }
            }
            in 128..191 -> {
                if (read == input.size) throw BookError("Повреждён блок PalmDOC.")
                val pair = (token shl 8) or (input[read++].toInt() and 255)
                val distance = (pair shr 3) and 2047
                val count = (pair and 7) + 3
                if (distance == 0 || distance > written) throw BookError("Повреждена ссылка PalmDOC.")
                repeat(count) { write(result[written - distance]) }
            }
            else -> { write(32); write((token xor 128).toByte()) }
        }
    }
    return result.copyOf(written)
}

internal fun parseMobi(file: File, directory: File, output: BlockWriter, meta: Metadata) {
    if (file.length() < 100 || file.length() > 350L * 1024 * 1024) throw BookError("Недопустимый размер MOBI.")
    RandomAccessFile(file, "r").use { source ->
        source.seek(60)
        val type = ByteArray(8).also(source::readFully).toString(Charsets.US_ASCII).uppercase(java.util.Locale.ROOT)
        if (type !in setOf("BOOKMOBI", "TEXTREAD")) throw BookError("Повреждён заголовок MOBI.")
        source.seek(76)
        val records = source.readUnsignedShort()
        if (records < 2 || 78 + records * 8L > source.length()) throw BookError("Повреждена таблица MOBI.")
        val offsets = LongArray(records + 1)
        for (i in 0 until records) { offsets[i] = source.readInt().toLong() and 0xffffffffL; source.skipBytes(4) }
        offsets[records] = source.length()
        if (offsets[0] < 78 + records * 8L || (1..records).any { offsets[it] <= offsets[it - 1] }) {
            throw BookError("Повреждены смещения MOBI.")
        }
        fun record(i: Int, limit: Int): ByteArray {
            if (i !in 0 until records || offsets[i + 1] - offsets[i] > limit) throw BookError("Повреждён блок MOBI.")
            source.seek(offsets[i])
            return ByteArray((offsets[i + 1] - offsets[i]).toInt()).also(source::readFully)
        }
        val header = record(0, 2 * 1024 * 1024)
        fun n32(bytes: ByteArray, at: Int): Int {
            if (at < 0 || at > bytes.size - 4) return -1
            return (0..3).fold(0) { result, index -> (result shl 8) or (bytes[at + index].toInt() and 255) }
        }
        fun n16(at: Int) = if (at + 2 <= header.size) ((header[at].toInt() and 255) shl 8) or (header[at + 1].toInt() and 255) else -1
        val compression = n16(0)
        val textLength = n32(header, 4)
        val count = n16(8)
        val recordSize = n16(10).coerceAtLeast(4096)
        if (n16(12) != 0) throw BookError("Книга защищена DRM.")
        if (compression !in setOf(1, 2)) throw BookError("Этот вариант сжатия MOBI требует внешней читалки.")
        if (count !in 1 until records || textLength !in 1..24 * 1024 * 1024) throw BookError("Недопустимый объём текста MOBI.")
        val headerLength = if (type == "BOOKMOBI") n32(header, 20) else 0
        val version = if (headerLength >= 92) n32(header, 0x68) else 0
        if (version == 8 && headerLength >= 0xf8 && (n32(header, 0xf8) >= 0 || n32(header, 0xfc) >= 0 || n32(header, 0xc4) > 1)) {
            throw BookError("Этот AZW3 использует составную вёрстку KF8.")
        }
        val charset = when (if (headerLength >= 24) n32(header, 28) else 1252) {
            65001 -> Charsets.UTF_8
            1251 -> Charset.forName("windows-1251")
            else -> Charset.forName("windows-1252")
        }
        val name = n32(header, 84)
        val nameSize = n32(header, 88)
        if (name >= 0 && nameSize in 1..4000 && name <= header.size - nameSize) meta.title = String(header, name, nameSize, charset)
        val imageStart = if (headerLength >= 96) n32(header, 108) else -1
        val extra = if (headerLength >= 228 && header.size >= 244) n16(242) else 0
        var coverOffset = -1
        val exth = 16 + headerLength
        if (exth >= 16 && exth + 12 <= header.size && n32(header, exth) == 0x45585448) {
            var pos = exth + 12
            repeat(n32(header, exth + 8).coerceIn(0, 4096)) {
                if (pos + 8 > header.size) return@repeat
                val id = n32(header, pos)
                val len = n32(header, pos + 4)
                if (len < 8 || len > header.size - pos) return@repeat
                if (id == 100 && len <= 2048) meta.author = String(header, pos + 8, len - 8, charset)
                if (id == 201 && len >= 12) coverOffset = n32(header, pos + 8)
                pos += len
            }
        }
        val temp = File(directory, "mobi-text")
        try {
            temp.outputStream().buffered().use { raw ->
                var remaining = textLength
                for (i in 1..count) {
                    active()
                    val data = record(i, 2 * 1024 * 1024)
                    val content = mobiTextRecord(data, extra)
                    val page = if (compression == 2) palmDoc(content, recordSize) else content
                    val length = minOf(page.size, remaining)
                    raw.write(page, 0, length)
                    remaining -= length
                }
                if (remaining > 0) throw BookError("Текст книги получен не полностью.")
            }
            val stored = HashSet<Int>()
            var bytes = 0L
            fun image(index: Int): String? {
                if (imageStart <= count || index !in 0 until records - imageStart) return null
                val key = "mobi:$index"
                if (index in stored) return key
                val absolute = imageStart + index
                val size = offsets[absolute + 1] - offsets[absolute]
                if (size > 32L * 1024 * 1024 || bytes + size > 96L * 1024 * 1024) return null
                source.seek(offsets[absolute])
                val data = ByteArray(32 * 1024)
                File(directory, "image-" + digest(key)).outputStream().buffered().use { dest ->
                    var left = size
                    while (left > 0) {
                        active()
                        val take = minOf(left, data.size.toLong()).toInt()
                        source.readFully(data, 0, take); dest.write(data, 0, take); left -= take
                    }
                }
                bytes += size; stored.add(index)
                return key
            }
            if (coverOffset >= 0) meta.cover = image(coverOffset).orEmpty()
            val p = Paragraphs(output)
            if (type == "TEXTREAD") {
                temp.reader(charset).buffered().use { input ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        for (i in 0 until n) if (buffer[i] == '\r' || buffer[i] == '\n') p.flush() else p.append(buffer[i].toString())
                    }
                }
            } else {
                // Older MOBI stores one HTML stream. Reject oversized files before creating a DOM.
                if (textLength > 4 * 1024 * 1024) throw BookError("HTML в MOBI превышает 4 МиБ.")
                val doc = temp.inputStream().use { Jsoup.parse(it, charset.name(), "") }
                for (element in doc.select("img[recindex]")) element.attr("src", "record:" + element.attr("recindex"))
                val first = renderHtml(doc.body(), p) { value ->
                    value.removePrefix("record:").toIntOrNull()?.let { image(it - 1) }
                }
                if (meta.cover.isEmpty()) meta.cover = first.orEmpty()
            }
            p.flush()
        } finally { temp.delete() }
    }
}

private fun mobiTextRecord(data: ByteArray, flags: Int): ByteArray {
    var end = data.size
    var bits = flags ushr 1
    while (bits != 0) {
        if (bits and 1 != 0) {
            var value = 0
            var shift = 0
            while (shift <= 21 && end > shift / 7) {
                val next = data[end - 1 - shift / 7].toInt() and 255
                value = value or ((next and 127) shl shift)
                shift += 7
                if (next and 128 != 0) break
            }
            if (value !in 1..end) throw BookError("Повреждён хвост блока MOBI.")
            end -= value
        }
        bits = bits ushr 1
    }
    if (flags and 1 != 0 && end > 0) end -= (data[end - 1].toInt() and 3) + 1
    if (end < 0) throw BookError("Повреждён хвост блока MOBI.")
    return if (end == data.size) data else data.copyOf(end)
}

