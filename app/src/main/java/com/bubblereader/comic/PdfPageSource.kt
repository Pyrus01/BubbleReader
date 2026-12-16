package com.bubblereader.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

class PdfPageSource(file: File) : ComicPageSource {
    private val lock = Any()
    private val fileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(fileDescriptor)
    private val dimensionsCache = ConcurrentHashMap<Int, PageDimensions>()

    override val pageCount: Int
        get() = synchronized(lock) { renderer.pageCount }

    override fun getPageDimensions(pageIndex: Int): PageDimensions? {
        dimensionsCache[pageIndex]?.let { return it }
        return synchronized(lock) {
            if (pageIndex < 0 || pageIndex >= renderer.pageCount) {
                return null
            }
            renderer.openPage(pageIndex).use { page ->
                PageDimensions(
                    width = page.width.coerceAtLeast(1),
                    height = page.height.coerceAtLeast(1),
                ).also {
                    dimensionsCache[pageIndex] = it
                }
            }
        }
    }

    override fun decodePage(pageIndex: Int, maxDimension: Int): Bitmap? {
        return synchronized(lock) {
            if (pageIndex < 0 || pageIndex >= renderer.pageCount) {
                return null
            }
            renderer.openPage(pageIndex).use { page ->
                val baseW = page.width.coerceAtLeast(1)
                val baseH = page.height.coerceAtLeast(1)
                dimensionsCache.putIfAbsent(pageIndex, PageDimensions(baseW, baseH))
                val maxBase = max(baseW, baseH)
                val targetMax = if (maxDimension > 0) maxDimension else maxBase
                val scale = targetMax.toFloat() / maxBase.toFloat()
                val outW = (baseW * scale).roundToInt().coerceAtLeast(1)
                val outH = (baseH * scale).roundToInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).drawColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            dimensionsCache.clear()
            runCatching { renderer.close() }
            runCatching { fileDescriptor.close() }
        }
    }
}
