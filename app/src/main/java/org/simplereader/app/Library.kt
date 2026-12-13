package org.simplereader.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlin.math.ceil

internal val formats = setOf("fb2", "fb2.zip", "epub", "txt", "pdf", "rtf", "mobi", "azw3", "djvu")
internal fun format(name: String): String? {
    if (name.startsWith('.')) return null
    val lower = name.lowercase(java.util.Locale.ROOT)
    return (if (lower.endsWith(".fb2.zip")) "fb2.zip" else lower.substringAfterLast('.', ""))
        .takeIf { it in formats }
}
internal fun downloadRoot(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
internal fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
internal fun active() {
    if (Thread.currentThread().isInterrupted) throw CancellationException()
}

internal data class Anchor(val block: Int = 0, val character: Int = 0) : Comparable<Anchor> {
    override fun compareTo(other: Anchor): Int = compareValuesBy(this, other, Anchor::block, Anchor::character)
}

internal data class ReadingState(
    var anchor: Anchor = Anchor(),
    var last: Long = 0,
    var finished: Boolean = false,
    var fraction: Double = 0.0,
    var legacyPending: Boolean = false,
    var layout: String = "",
    var ranges: String = ""
) {
    val category: Int get() = if (finished) 2 else if (last > 0) 0 else 1

    fun turn(before: Int, after: Int, total: Int, dwell: Long, token: String): Boolean {
        if (layout != token) { layout = token; ranges = "" }
        if (finished || dwell < 4000 || before <= 0 || total < before) return false
        if (after != before + 1 && (before != total || after != total || dwell < 8000)) return false
        val merged = ArrayList<IntRange>()
        var candidate = before..before
        var added = false
        for (old in decodeRanges(ranges)) {
            when {
                old.last + 1 < candidate.first -> merged.add(old)
                candidate.last + 1 < old.first -> {
                    if (!added) { merged.add(candidate); added = true }
                    merged.add(old)
                }
                else -> candidate = minOf(old.first, candidate.first)..maxOf(old.last, candidate.last)
            }
        }
        if (!added) merged.add(candidate)
        ranges = merged.joinToString(",") { "${it.first}-${it.last}" }
        val tail = merged.last()
        finished = before == total && after == total && tail.last == total &&
            tail.first <= (total - 2).coerceAtLeast(1) &&
            merged.sumOf { it.last - it.first + 1 } >= ceil(total * .8).toInt()
        return finished
    }

    private fun decodeRanges(value: String) = value.split(',').mapNotNull { item ->
        val low = item.substringBefore('-').toIntOrNull()
        val high = item.substringAfter('-').toIntOrNull()
        if (low != null && high != null && low in 1..high && high <= 10_000_000) low..high else null
    }
}

internal data class LocalBook(val file: File, val kind: String, val size: Long, val modified: Long, val state: ReadingState) {
    val identity = "${file.absolutePath}\n$size\n$modified"
    val key by lazy { digest(identity) }
    val name: String get() = file.name
    val title: String get() = name.dropLast(kind.length + 1)
    fun unchanged() = file.isFile && file.length() == size && file.lastModified() == modified
}

internal class Library(private val context: Context) : SQLiteOpenHelper(context, "simple-reader.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE progress (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, block INTEGER, char INTEGER, last INTEGER, finished INTEGER, fraction REAL, pending INTEGER, layout TEXT, ranges TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun scan(root: File): List<LocalBook> {
        val saved = HashMap<String, Pair<Pair<Long, Long>, ReadingState>>()
        readableDatabase.rawQuery("SELECT * FROM progress", null).use { rows ->
            while (rows.moveToNext()) {
                saved[rows.getString(0)] = (rows.getLong(1) to rows.getLong(2)) to ReadingState(
                    Anchor(rows.getInt(3), rows.getInt(4)), rows.getLong(5), rows.getInt(6) == 1,
                    rows.getDouble(7), rows.getInt(8) == 1, rows.getString(9), rows.getString(10)
                )
            }
        }
        val items = root.listFiles() ?: throw BookError("Нет доступа к папке Download. Разрешите приложению доступ к файлам.")
        return items.mapNotNull { file ->
            active()
            val kind = format(file.name) ?: return@mapNotNull null
            val size = file.length()
            val modified = file.lastModified()
            if (size <= 0 || !file.isFile || file.canonicalFile != file.absoluteFile) return@mapNotNull null
            val previous = saved[file.absolutePath]?.takeIf { it.first == (size to modified) }?.second
            LocalBook(file, kind, size, modified, previous ?: legacy(file, kind, size, modified) ?: ReadingState())
        }.sortedWith(compareBy<LocalBook> { it.state.category }.thenByDescending { it.state.last }.thenBy { it.file.absolutePath })
    }

    fun delete(book: LocalBook): Boolean {
        val file = book.file.absoluteFile
        return file.parentFile == downloadRoot().absoluteFile && file.canonicalFile == file &&
            book.unchanged() && file.delete()
    }

    fun save(book: LocalBook, state: ReadingState) {
        val row = ContentValues().apply {
            put("path", book.file.absolutePath); put("size", book.size); put("mtime", book.modified)
            put("block", state.anchor.block); put("char", state.anchor.character); put("last", state.last)
            put("finished", if (state.finished) 1 else 0); put("fraction", state.fraction)
            put("pending", if (state.legacyPending) 1 else 0); put("layout", state.layout); put("ranges", state.ranges)
        }
        writableDatabase.insertWithOnConflict("progress", null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun legacySettings(): String {
        val storage = Environment.getExternalStorageDirectory()
        return listOf(
            File(storage, "koreader/settings.reader.lua"),
            File(context.filesDir, "settings.reader.lua"),
            File(context.filesDir, "koreader/settings.reader.lua"),
            File(context.getExternalFilesDir(null), "settings.reader.lua"),
            File(context.getExternalFilesDir(null), "koreader/settings.reader.lua")
        ).firstNotNullOfOrNull(::readLegacy) ?: ""
    }

    private fun legacy(file: File, kind: String, size: Long, modified: Long): ReadingState? {
        val sidecar = File(file.parentFile, file.name.substringBeforeLast('.') + ".sdr")
        val alternate = File(file.parentFile, file.name + ".sdr")
        val metadata = "metadata.${if (kind == "fb2.zip") "zip" else kind}.lua"
        val relative = file.absolutePath.trimStart('/')
        val legacyRoot = File(Environment.getExternalStorageDirectory(), "koreader")
        val central = File(legacyRoot, "docsettings/" + relative.substringBeforeLast('.') + ".sdr")
        val raw = listOf(File(sidecar, metadata), File(alternate, metadata),
            File(sidecar, "metadata.fb2.lua").takeIf { kind == "fb2.zip" }, File(central, metadata))
            .filterNotNull().firstNotNullOfOrNull(::readLegacy) ?: return null
        return migrateState(raw, kind, size, modified)
    }

    private fun readLegacy(file: File): String? = runCatching {
        if (file.isFile && file.length() in 1..1_048_576) file.readText() else null
    }.getOrNull()
}

internal fun legacyField(raw: String, name: String): String? =
    Regex("""\["${Regex.escape(name)}"\]\s*=\s*(?:"([^"\r\n]*)"|([-+0-9.eE]+|true|false))""")
        .find(raw)?.let { it.groups[1]?.value ?: it.groups[2]?.value }

internal fun migrateState(raw: String, kind: String, size: Long, modified: Long): ReadingState? {
    val legacySize = "$size:${modified / 1000}"
    if (legacyField(raw, "fingerprint") != legacySize) return null
    val last = legacyField(raw, "last")?.toLongOrNull() ?: return null
    val finished = legacyField(raw, "finished") == "true"
    val fraction = legacyField(raw, "percent_finished")?.toDoubleOrNull()?.takeIf(Double::isFinite)
        ?.coerceIn(0.0, 1.0) ?: 0.0
    val fixed = kind in setOf("pdf", "djvu")
    val page = (legacyField(raw, "last_page")?.toIntOrNull() ?: 1).coerceIn(1, 10_000_000)
    val xpointer = legacyField(raw, "last_xpointer").orEmpty().take(1000)
    return ReadingState(Anchor(if (fixed) page - 1 else 0), last, finished, fraction,
        !fixed && (fraction > 0.0 || xpointer.isNotEmpty()), if (xpointer.isBlank()) "" else "legacy:$xpointer")
}

class LocalBookProvider : ContentProvider() {
    override fun onCreate() = true
    private fun file(uri: Uri): File {
        val name = uri.pathSegments.singleOrNull()?.takeIf { format(it) == "djvu" && '/' !in it && '\\' !in it }
            ?: throw FileNotFoundException()
        val root = downloadRoot().canonicalFile
        return File(root, name).canonicalFile.takeIf { it.parentFile == root && it.isFile } ?: throw FileNotFoundException()
    }

    override fun getType(uri: Uri) = "image/vnd.djvu"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
        val file = file(uri)
        val columns = projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { when (it) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            } })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = throw UnsupportedOperationException()
}

