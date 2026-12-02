package org.simplereader.app

import kotlin.math.ceil

internal data class ReaderScale(val width: Int, val height: Int, val dpiOverride: Int = 0) {
    fun s(units: Int): Int {
        val scale = minOf(width, height) / 600.0
        val dpi = if (dpiOverride > 0) dpiOverride / 160.0 else scale
        return ceil(units * (scale + dpi) / 2).toInt().coerceAtLeast(1)
    }
}

internal const val BOOKS_PER_PAGE = 2

internal fun catalogPages(books: List<LocalBook>): List<List<LocalBook>> =
    if (books.isEmpty()) listOf(emptyList()) else books.chunked(BOOKS_PER_PAGE)

