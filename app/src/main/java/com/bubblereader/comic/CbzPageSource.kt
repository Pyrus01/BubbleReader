package com.bubblereader.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.roundToInt

class CbzPageSource(file: File) : ComicPageSource {
    private val zipFile: ZipFile
    private val imageEntries: List<ZipEntry>
    private val comicInfoEntry: ZipEntry?
    private val dimensionsCache = ConcurrentHashMap<Int, PageDimensions>()
    @Volatile
    private var closed = false

    init {
        val openedZip = ZipFile(file)
        try {
            val allEntries = openedZip.entries().asSequence().filter { !it.isDirectory }.toList()
            imageEntries = allEntries
                .filter { entry -> isSupportedImageEntry(entry.name) }
                .sortedWith(compareBy(NaturalSortComparator) { it.name })
            comicInfoEntry = allEntries.firstOrNull { entry -> isComicInfoEntry(entry.name) }
            zipFile = openedZip
        } catch (t: Throwable) {
            runCatching { openedZip.close() }
            throw t
        }
    }

    override val pageCount: Int
        get() = if (closed) 0 else imageEntries.size

    override fun getPageEntryNames(): List<String> {
        if (closed) return emptyList()
        return imageEntries.map { it.name.replace('\\', '/') }
    }

    override fun readComicInfoXml(): String? {
        val entry = comicInfoEntry ?: return null
        if (closed) return null
        return runCatching {
            zipFile.getInputStream(entry).use { stream ->
                val bytes = stream.readBytes()
                if (bytes.size > MAX_COMIC_INFO_BYTES) null else bytes.toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }

    override fun getPageDimensions(pageIndex: Int): PageDimensions? {
        if (closed || pageIndex !in imageEntries.indices) return null
        dimensionsCache[pageIndex]?.let { return it }

        val entry = imageEntries[pageIndex]
        val opts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        runCatching {
            if (closed) return null
            zipFile.getInputStream(entry).use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }
        if (closed || opts.outWidth <= 0 || opts.outHeight <= 0) return null
        return PageDimensions(opts.outWidth, opts.outHeight).also {
            dimensionsCache[pageIndex] = it
        }
    }

    override fun decodePage(pageIndex: Int, maxDimension: Int): Bitmap? {
        if (closed || pageIndex !in imageEntries.indices) return null
        val entry = imageEntries[pageIndex]
        val dims = getPageDimensions(pageIndex) ?: return null
        val sampleSize = computeInSampleSize(dims.width, dims.height, maxDimension)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            if (closed) return null
            zipFile.getInputStream(entry).use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        }.getOrNull() ?: return null

        val maxSide = max(decoded.width, decoded.height)
        if (maxDimension <= 0 || maxSide <= maxDimension) {
            return decoded
        }
        val scale = maxDimension.toFloat() / maxSide.toFloat()
        val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        if (scaled !== decoded) {
            decoded.recycle()
        }
        return scaled
    }

    override fun decodePageRegion(
        pageIndex: Int,
        srcTop: Int,
        srcBottom: Int,
        maxWidth: Int,
    ): Bitmap? {
        if (closed || pageIndex !in imageEntries.indices) return null
        val dims = getPageDimensions(pageIndex) ?: return null
        val clampedTop = srcTop.coerceIn(0, (dims.height - 1).coerceAtLeast(0))
        val clampedBottom = srcBottom.coerceIn(clampedTop + 1, dims.height)
        val regionRect = Rect(0, clampedTop, dims.width, clampedBottom)
        val regionSample = computeWidthSampleSize(dims.width, maxWidth)

        val regionBitmap = runCatching {
            if (closed) return null
            zipFile.getInputStream(imageEntries[pageIndex]).use { stream ->
                val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(stream)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(stream, false)
                }
                if (decoder == null) {
                    null
                } else {
                    try {
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = regionSample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        decoder.decodeRegion(regionRect, opts)
                    } finally {
                        decoder.recycle()
                    }
                }
            }
        }.getOrNull() ?: return if (closed) null else super.decodePageRegion(pageIndex, srcTop, srcBottom, maxWidth)

        if (maxWidth <= 0 || regionBitmap.width <= maxWidth) {
            return regionBitmap
        }
        val scale = maxWidth.toFloat() / regionBitmap.width.toFloat()
        val targetH = (regionBitmap.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(regionBitmap, maxWidth, targetH, true)
        if (scaled !== regionBitmap) {
            regionBitmap.recycle()
        }
        return scaled
    }

    override fun close() {
        if (closed) return
        closed = true
        dimensionsCache.clear()
        runCatching { zipFile.close() }
    }

    companion object {
        private val SUPPORTED_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
        const val MAX_COMIC_INFO_BYTES = 1024 * 1024

        fun isComicInfoEntry(entryName: String): Boolean {
            val normalized = entryName.replace('\\', '/')
            if (normalized.startsWith("__MACOSX/") || normalized.contains("/__MACOSX/")) {
                return false
            }
            val fileName = normalized.substringAfterLast('/')
            return fileName.equals("ComicInfo.xml", ignoreCase = true)
        }

        fun isSupportedImageEntry(entryName: String): Boolean {
            val normalized = entryName.replace('\\', '/')
            if (normalized.startsWith("__MACOSX/") || normalized.contains("/__MACOSX/")) {
                return false
            }
            val fileName = normalized.substringAfterLast('/')
            if (fileName.isBlank() || fileName.startsWith(".")) {
                return false
            }
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in SUPPORTED_EXTENSIONS
        }

        fun computeInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
            if (maxDimension <= 0) return 1
            var sampleSize = 1
            val maxSide = max(width, height)
            while (maxSide / (sampleSize * 2) >= maxDimension) {
                sampleSize *= 2
            }
            return sampleSize.coerceAtLeast(1)
        }

        fun computeWidthSampleSize(width: Int, maxWidth: Int): Int {
            if (maxWidth <= 0) return 1
            var sampleSize = 1
            while (width / (sampleSize * 2) >= maxWidth) {
                sampleSize *= 2
            }
            return sampleSize.coerceAtLeast(1)
        }
    }
}
