package com.bubblereader.comic

import android.graphics.Bitmap

interface ComicPageSource : AutoCloseable {
    val pageCount: Int

    fun decodePage(pageIndex: Int, maxDimension: Int = 2048): Bitmap?

    fun getPageDimensions(pageIndex: Int): PageDimensions? = null

    fun getPageEntryNames(): List<String> = emptyList()

    fun readComicInfoXml(): String? = null

    fun decodePageRegion(
        pageIndex: Int,
        srcTop: Int,
        srcBottom: Int,
        maxWidth: Int = 1800,
    ): Bitmap? {
        val dims = getPageDimensions(pageIndex)
        val effectiveMaxWidth = if (maxWidth > 0) maxWidth else 1800
        val requestedMaxDim = if (dims != null && dims.width > 0 && dims.height > 0) {
            val scaledHeight = ((dims.height.toLong() * effectiveMaxWidth.toLong()) / dims.width.toLong())
                .coerceIn(1L, MAX_FALLBACK_REGION_DIMENSION.toLong())
                .toInt()
            maxOf(effectiveMaxWidth, scaledHeight).coerceAtMost(MAX_FALLBACK_REGION_DIMENSION)
        } else {
            effectiveMaxWidth.coerceAtMost(MAX_FALLBACK_REGION_DIMENSION)
        }
        val full = decodePage(pageIndex, maxDimension = requestedMaxDim) ?: return null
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

    companion object {
        private const val MAX_FALLBACK_REGION_DIMENSION = 4096
    }
}
