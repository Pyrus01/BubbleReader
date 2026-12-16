package com.bubblereader.comic

import android.graphics.Bitmap

interface ComicPageSource : AutoCloseable {
    val pageCount: Int

    fun decodePage(pageIndex: Int, maxDimension: Int = 2048): Bitmap?

    fun getPageDimensions(pageIndex: Int): PageDimensions? = null

    fun decodePageRegion(
        pageIndex: Int,
        srcTop: Int,
        srcBottom: Int,
        maxWidth: Int = 1800,
    ): Bitmap? {
        val full = decodePage(pageIndex, maxDimension = maxWidth.coerceAtLeast(1800)) ?: return null
        val dims = getPageDimensions(pageIndex)
        if (dims == null || dims.height <= 0 || (srcTop <= 0 && srcBottom >= dims.height)) {
            return full
        }
        val scaleY = full.height.toFloat() / dims.height.toFloat()
        val y0 = (srcTop * scaleY).toInt().coerceIn(0, (full.height - 1).coerceAtLeast(0))
        val y1 = (srcBottom * scaleY).toInt().coerceIn(y0 + 1, full.height)
        val cropped = runCatching {
            Bitmap.createBitmap(full, 0, y0, full.width, (y1 - y0).coerceAtLeast(1))
        }.getOrNull()
        if (cropped != null && cropped !== full && !full.isRecycled) {
            full.recycle()
        }
        return cropped ?: full
    }
}
