package com.bubblereader.ui.reader

import android.graphics.Bitmap
import android.util.LruCache
import com.bubblereader.comic.ComicPageSource
import com.bubblereader.comic.ComicPageSourceFactory
import com.bubblereader.comic.PageDimensions
import com.bubblereader.data.db.BubbleEntity
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PageBitmapCache(
    filePath: String,
    format: String,
    cacheDir: File? = null,
) : AutoCloseable {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pageSource: ComicPageSource = ComicPageSourceFactory.open(File(filePath), format, cacheDir)

    private val maxCacheKb: Int = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L)
        .toInt()
        .coerceIn(24576, 98304)

    private val lruCache = object : LruCache<Int, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: Int, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val sliceCache = object : LruCache<Long, Bitmap>((maxCacheKb / 2).coerceAtLeast(16384)) {
        override fun sizeOf(key: Long, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val inFlight = ConcurrentHashMap<Int, CompletableDeferred<Bitmap?>>()
    private val inFlightSlices = ConcurrentHashMap<Long, CompletableDeferred<Bitmap?>>()
    private val pageDimensionsCache = ConcurrentHashMap<Int, PageDimensions>()
    private val edgeColorsCache = ConcurrentHashMap<Int, PageEdgeColors>()

    private val cutoutCache = object : LruCache<Long, BubbleCutout>(MAX_CACHED_CUTOUTS) {}
    private val inFlightCutouts = ConcurrentHashMap<Long, CompletableDeferred<BubbleCutout?>>()

    val pageCount: Int
        get() = pageSource.pageCount

    fun getCachedPage(pageIndex: Int): Bitmap? {
        val cached = lruCache.get(pageIndex)
        return if (cached != null && !cached.isRecycled) cached else null
    }

    fun getCachedEdgeColors(pageIndex: Int): PageEdgeColors? {
        return edgeColorsCache[pageIndex]
    }

    fun getCachedPageDimensions(pageIndex: Int): PageDimensions? {
        return pageDimensionsCache[pageIndex]
    }

    suspend fun getOrLoadPageDimensions(pageIndex: Int): PageDimensions? {
        if (pageIndex < 0 || pageIndex >= pageCount) return null
        pageDimensionsCache[pageIndex]?.let { return it }
        val loaded = withContext(Dispatchers.IO) {
            runCatching { pageSource.getPageDimensions(pageIndex) }.getOrNull()
        }
        if (loaded != null) {
            pageDimensionsCache[pageIndex] = loaded
        }
        return loaded
    }

    suspend fun loadAllPageDimensions(): Map<Int, PageDimensions> = withContext(Dispatchers.IO) {
        val total = pageCount
        val result = LinkedHashMap<Int, PageDimensions>(total)
        for (i in 0 until total) {
            val dims = pageDimensionsCache[i]
                ?: runCatching { pageSource.getPageDimensions(i) }.getOrNull()
            if (dims != null) {
                pageDimensionsCache[i] = dims
                result[i] = dims
            }
        }
        result
    }

    fun getCachedSlice(slice: WebtoonSlice): Bitmap? {
        if (slice.isFullPage) {
            return getCachedPage(slice.pageIndex)
        }
        val cached = sliceCache.get(slice.key)
        return if (cached != null && !cached.isRecycled) cached else null
    }

    suspend fun getOrLoadSlice(
        slice: WebtoonSlice,
        maxWidthPx: Int = WEBTOON_MAX_WIDTH,
    ): Bitmap? {
        if (slice.isFullPage) {
            return getOrLoadPage(slice.pageIndex)
        }
        getCachedSlice(slice)?.let { return it }
        inFlightSlices[slice.key]?.let { return it.await() }

        val deferred = CompletableDeferred<Bitmap?>()
        val existing = inFlightSlices.putIfAbsent(slice.key, deferred)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val loaded = withContext(Dispatchers.IO) {
                pageSource.decodePageRegion(slice.pageIndex, slice.srcTop, slice.srcBottom, maxWidthPx)
            }
            if (loaded != null) {
                sliceCache.put(slice.key, loaded)
                if (slice.sliceIndex == 0) {
                    edgeColorsCache.computeIfAbsent(slice.pageIndex) {
                        PageEdgeColorExtractor.extract(loaded)
                    }
                }
            }
            deferred.complete(loaded)
            loaded
        } catch (_: Throwable) {
            deferred.complete(null)
            null
        } finally {
            inFlightSlices.remove(slice.key, deferred)
        }
    }

    fun prefetchWebtoonWindow(
        aroundPageIndex: Int,
        slicesByPage: Map<Int, List<WebtoonSlice>>,
        maxWidthPx: Int = WEBTOON_MAX_WIDTH,
    ) {
        val pagesToWarm = listOf(
            aroundPageIndex - 1,
            aroundPageIndex,
            aroundPageIndex + 1,
            aroundPageIndex + 2,
        )
        for (pageIdx in pagesToWarm) {
            if (pageIdx !in 0 until pageCount) continue
            val slices = slicesByPage[pageIdx]
            if (slices.isNullOrEmpty() || (slices.size == 1 && slices[0].isFullPage)) {
                if (getCachedPage(pageIdx) == null && !inFlight.containsKey(pageIdx)) {
                    scope.launch {
                        getOrLoadPage(pageIdx)
                    }
                }
            } else {
                val warmLimit = if (pageIdx == aroundPageIndex) slices.size else min(2, slices.size)
                for (s in 0 until warmLimit) {
                    val slice = slices[s]
                    if (getCachedSlice(slice) == null && !inFlightSlices.containsKey(slice.key)) {
                        scope.launch {
                            getOrLoadSlice(slice, maxWidthPx)
                        }
                    }
                }
            }
        }
    }

    fun getCachedBubbleCutout(bubbleId: Long): BubbleCutout? {
        val cached = cutoutCache.get(bubbleId) ?: return null
        if (cached.cutoutBitmap.isRecycled) return null
        if (cached.shadowBitmap != null && cached.shadowBitmap.isRecycled) return null
        return cached
    }

    suspend fun getOrExtractBubbleCutout(
        pageBitmap: Bitmap,
        bubble: BubbleEntity,
    ): BubbleCutout? {
        getCachedBubbleCutout(bubble.id)?.let { return it }
        inFlightCutouts[bubble.id]?.let { return it.await() }

        val deferred = CompletableDeferred<BubbleCutout?>()
        val existing = inFlightCutouts.putIfAbsent(bubble.id, deferred)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val extracted = withContext(Dispatchers.Default) {
                BubbleCutoutExtractor.extract(pageBitmap, bubble)
            }
            if (extracted != null) {
                cutoutCache.put(bubble.id, extracted)
            }
            deferred.complete(extracted)
            extracted
        } catch (_: Throwable) {
            deferred.complete(null)
            null
        } finally {
            inFlightCutouts.remove(bubble.id, deferred)
        }
    }

    fun prewarmBubbleCutout(pageBitmap: Bitmap, bubble: BubbleEntity) {
        if (pageBitmap.isRecycled ||
            getCachedBubbleCutout(bubble.id) != null ||
            inFlightCutouts.containsKey(bubble.id)
        ) {
            return
        }
        scope.launch(Dispatchers.Default) {
            getOrExtractBubbleCutout(pageBitmap, bubble)
        }
    }

    suspend fun getOrExtractEdgeColors(pageIndex: Int, bitmap: Bitmap): PageEdgeColors {
        edgeColorsCache[pageIndex]?.let { return it }
        val extracted = withContext(Dispatchers.Default) {
            PageEdgeColorExtractor.extract(bitmap)
        }
        edgeColorsCache[pageIndex] = extracted
        return extracted
    }

    suspend fun getOrLoadPage(pageIndex: Int): Bitmap? {
        if (pageIndex < 0 || pageIndex >= pageCount) return null
        val cached = lruCache.get(pageIndex)
        if (cached != null && !cached.isRecycled) {
            return cached
        }
        inFlight[pageIndex]?.let { return it.await() }

        val deferred = CompletableDeferred<Bitmap?>()
        val existing = inFlight.putIfAbsent(pageIndex, deferred)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val loaded = withContext(Dispatchers.IO) {
                pageSource.decodePage(pageIndex, READER_MAX_DIMENSION)
            }
            if (loaded != null) {
                lruCache.put(pageIndex, loaded)
                edgeColorsCache.computeIfAbsent(pageIndex) {
                    PageEdgeColorExtractor.extract(loaded)
                }
            }
            deferred.complete(loaded)
            loaded
        } catch (_: Throwable) {
            deferred.complete(null)
            null
        } finally {
            inFlight.remove(pageIndex, deferred)
        }
    }

    fun prefetchAdjacent(currentPage: Int) {
        val prev = currentPage - 1
        val next = currentPage + 1
        if (prev >= 0 && lruCache.get(prev) == null && !inFlight.containsKey(prev)) {
            scope.launch {
                getOrLoadPage(prev)
            }
        }
        if (next < pageCount && lruCache.get(next) == null && !inFlight.containsKey(next)) {
            scope.launch {
                getOrLoadPage(next)
            }
        }
    }

    override fun close() {
        scope.cancel()
        inFlight.clear()
        inFlightSlices.clear()
        inFlightCutouts.clear()
        lruCache.evictAll()
        sliceCache.evictAll()
        pageDimensionsCache.clear()
        edgeColorsCache.clear()
        cutoutCache.evictAll()
        runCatching { pageSource.close() }
    }

    companion object {
        private const val READER_MAX_DIMENSION: Int = 2400
        private const val WEBTOON_MAX_WIDTH: Int = 1800
        private const val MAX_CACHED_CUTOUTS: Int = 16

        fun cropBubble(pageBitmap: Bitmap, bubble: BubbleEntity): Bitmap? {
            if (pageBitmap.isRecycled || pageBitmap.width <= 0 || pageBitmap.height <= 0) {
                return null
            }
            val bw = pageBitmap.width
            val bh = pageBitmap.height
            val left = (bubble.normLeft * bw).roundToInt().coerceIn(0, bw - 1)
            val top = (bubble.normTop * bh).roundToInt().coerceIn(0, bh - 1)
            val right = (bubble.normRight * bw).roundToInt().coerceIn(left + 1, bw)
            val bottom = (bubble.normBottom * bh).roundToInt().coerceIn(top + 1, bh)
            val cropW = (right - left).coerceAtLeast(1)
            val cropH = (bottom - top).coerceAtLeast(1)
            return runCatching {
                Bitmap.createBitmap(pageBitmap, left, top, cropW, cropH)
            }.getOrNull()
        }
    }
}
