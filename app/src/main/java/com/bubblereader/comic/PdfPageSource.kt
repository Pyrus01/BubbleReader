package com.bubblereader.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

class PdfPageSource(file: File) : ComicPageSource {
    private val lock = Any()
    private val fileDescriptor: ParcelFileDescriptor
    private val renderer: PdfRenderer
    private val dimensionsCache = ConcurrentHashMap<Int, PageDimensions>()
    @Volatile
    private var closed = false

    init {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            renderer = PdfRenderer(pfd)
            fileDescriptor = pfd
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            throw t
        }
    }

    override val pageCount: Int
        get() = synchronized(lock) {
            if (closed) 0 else renderer.pageCount
        }

    override fun getPageDimensions(pageIndex: Int): PageDimensions? {
        if (closed) return null
        dimensionsCache[pageIndex]?.let { return it }
        return synchronized(lock) {
            if (closed || pageIndex < 0 || pageIndex >= renderer.pageCount) {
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
            if (closed || pageIndex < 0 || pageIndex >= renderer.pageCount) {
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
                try {
                    Canvas(bitmap).drawColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                } catch (t: Throwable) {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                    throw t
                }
            }
        }
    }

    override fun decodePageRegion(
        pageIndex: Int,
        srcTop: Int,
        srcBottom: Int,
        maxWidth: Int,
    ): Bitmap? {
        return synchronized(lock) {
            if (closed || pageIndex < 0 || pageIndex >= renderer.pageCount) {
                return null
            }
            renderer.openPage(pageIndex).use { page ->
                val baseW = page.width.coerceAtLeast(1)
                val baseH = page.height.coerceAtLeast(1)
                dimensionsCache.putIfAbsent(pageIndex, PageDimensions(baseW, baseH))

                val clampedTop = srcTop.coerceIn(0, (baseH - 1).coerceAtLeast(0))
                val clampedBottom = srcBottom.coerceIn(clampedTop + 1, baseH)
                val regionHeight = (clampedBottom - clampedTop).coerceAtLeast(1)

                val targetW = if (maxWidth > 0) maxWidth else baseW
                var scale = targetW.toFloat() / baseW.toFloat()
                val rawOutW = (baseW * scale).roundToInt().coerceAtLeast(1)
                val rawOutH = (regionHeight * scale).roundToInt().coerceAtLeast(1)
                val maxOut = max(rawOutW, rawOutH)
                if (maxOut > MAX_REGION_DIMENSION) {
                    scale *= MAX_REGION_DIMENSION.toFloat() / maxOut.toFloat()
                }
                val outW = (baseW * scale).roundToInt().coerceAtLeast(1)
                val outH = (regionHeight * scale).roundToInt().coerceAtLeast(1)

                val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(bitmap).drawColor(Color.WHITE)
                    val matrix = Matrix().apply {
                        setScale(scale, scale)
                        postTranslate(0f, -clampedTop * scale)
                    }
                    page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                } catch (t: Throwable) {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                    throw t
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            dimensionsCache.clear()
            runCatching { renderer.close() }
            runCatching { fileDescriptor.close() }
        }
    }

    companion object {
        private const val MAX_REGION_DIMENSION = 4096
    }
}
