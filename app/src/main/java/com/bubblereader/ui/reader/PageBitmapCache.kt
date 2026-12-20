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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PageBitmapCache(
    filePath: String,
    format: String,
    cacheDir: File? = null,
) : AutoCloseable {
    private val scopeJob = SupervisorJob()
    private val scope: CoroutineScope = CoroutineScope(scopeJob + Dispatchers.IO)
    private val pageSource: ComicPageSource = ComicPageSourceFactory.open(File(filePath), format, cacheDir)

    @Volatile
    private var closed: Boolean = false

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
    private val fullEdgeColorPages = ConcurrentHashMap.newKeySet<Int>()

    private val cutoutCache = object : LruCache<Long, BubbleCutout>(MAX_CACHED_CUTOUTS) {}
    private val inFlightCutouts = ConcurrentHashMap<Long, CompletableDeferred<BubbleCutout?>>()

    val pageCount: Int
        get() = if (closed) 0 else pageSource.pageCount

    fun getCachedPage(pageIndex: Int): Bitmap? {
        if (closed) return null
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
        if (closed || pageIndex < 0 || pageIndex >= pageCount) return null
        pageDimensionsCache[pageIndex]?.let { return it }
        val loaded = withContext(Dispatchers.IO) {
            if (closed) return@withContext null
            try {
                pageSource.getPageDimensions(pageIndex)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null && !closed) {
            pageDimensionsCache[pageIndex] = loaded
        }
        return loaded
    }

    suspend fun loadAllPageDimensions(): Map<Int, PageDimensions> = withContext(Dispatchers.IO) {
        if (closed) return@withContext emptyMap()
        val total = pageCount
        val result = LinkedHashMap<Int, PageDimensions>(total)
        for (i in 0 until total) {
            if (closed) break
            val dims = pageDimensionsCache[i] ?: try {
                pageSource.getPageDimensions(i)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (dims != null) {
                pageDimensionsCache[i] = dims
                result[i] = dims
            }
        }
        result
    }

    fun getCachedSlice(slice: WebtoonSlice): Bitmap? {
        if (closed) return null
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
        if (closed) return null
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

        val job = scope.launch(Dispatchers.IO) {
            try {
                if (closed) {
                    deferred.complete(null)
                    return@launch
                }
                val loaded = pageSource.decodePageRegion(slice.pageIndex, slice.srcTop, slice.srcBottom, maxWidthPx)
                if (loaded != null && !closed) {
                    sliceCache.put(slice.key, loaded)
                    if (slice.normTop <= 0.01f && slice.normBottom >= 0.99f) {
                        if (fullEdgeColorPages.add(slice.pageIndex)) {
                            edgeColorsCache[slice.pageIndex] = PageEdgeColorExtractor.extract(loaded)
                        }
                    } else if (slice.sliceIndex == 0 && slice.normTop <= 0.01f) {
                        edgeColorsCache.computeIfAbsent(slice.pageIndex) {
                            val topColor = PageEdgeColorExtractor.extract(loaded).topColorArgb
                            PageEdgeColors(topColorArgb = topColor, bottomColorArgb = topColor)
                        }
                    }
                }
                deferred.complete(if (closed) null else loaded)
            } catch (ce: CancellationException) {
                deferred.complete(null)
                throw ce
            } catch (_: Throwable) {
                deferred.complete(null)
            } finally {
                inFlightSlices.remove(slice.key, deferred)
            }
        }
        job.invokeOnCompletion {
            if (!deferred.isCompleted) {
                deferred.complete(null)
            }
            inFlightSlices.remove(slice.key, deferred)
        }
        return deferred.await()
    }

    fun prefetchWebtoonWindow(
        aroundPageIndex: Int,
        slicesByPage: Map<Int, List<WebtoonSlice>>,
        maxWidthPx: Int = WEBTOON_MAX_WIDTH,
    ) {
        if (closed) return
        val total = pageCount
        val pagesToWarm = listOf(
            aroundPageIndex - 1,
            aroundPageIndex,
            aroundPageIndex + 1,
            aroundPageIndex + 2,
        )
        for (pageIdx in pagesToWarm) {
            if (closed || pageIdx !in 0 until total) continue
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
        if (closed) return null
        val cached = cutoutCache.get(bubbleId) ?: return null
        if (cached.cutoutBitmap.isRecycled) return null
        if (cached.shadowBitmap != null && cached.shadowBitmap.isRecycled) return null
        return cached
    }

    suspend fun getOrExtractBubbleCutout(
        pageBitmap: Bitmap,
        bubble: BubbleEntity,
    ): BubbleCutout? {
        if (closed || pageBitmap.isRecycled) return null
        getCachedBubbleCutout(bubble.id)?.let { return it }
        inFlightCutouts[bubble.id]?.let { return it.await() }

        val deferred = CompletableDeferred<BubbleCutout?>()
        val existing = inFlightCutouts.putIfAbsent(bubble.id, deferred)
        if (existing != null) {
            return existing.await()
        }

        val job = scope.launch(Dispatchers.Default) {
            try {
                if (closed || pageBitmap.isRecycled) {
                    deferred.complete(null)
                    return@launch
                }
                val extracted = BubbleCutoutExtractor.extract(pageBitmap, bubble)
                if (extracted != null && !closed) {
                    cutoutCache.put(bubble.id, extracted)
                }
                deferred.complete(if (closed) null else extracted)
            } catch (ce: CancellationException) {
                deferred.complete(null)
                throw ce
            } catch (_: Throwable) {
                deferred.complete(null)
            } finally {
                inFlightCutouts.remove(bubble.id, deferred)
            }
        }
        job.invokeOnCompletion {
            if (!deferred.isCompleted) {
                deferred.complete(null)
            }
            inFlightCutouts.remove(bubble.id, deferred)
        }
        return deferred.await()
    }

    fun prewarmBubbleCutout(pageBitmap: Bitmap, bubble: BubbleEntity) {
        if (closed ||
            pageBitmap.isRecycled ||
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
        if (fullEdgeColorPages.contains(pageIndex)) {
            edgeColorsCache[pageIndex]?.let { return it }
        }
        val extracted = withContext(Dispatchers.Default) {
            PageEdgeColorExtractor.extract(bitmap)
        }
        if (!closed) {
            edgeColorsCache[pageIndex] = extracted
            fullEdgeColorPages.add(pageIndex)
        }
        return extracted
    }

    suspend fun getOrLoadPage(pageIndex: Int): Bitmap? {
        if (closed || pageIndex < 0 || pageIndex >= pageCount) return null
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

        val job = scope.launch(Dispatchers.IO) {
            try {
                if (closed) {
                    deferred.complete(null)
                    return@launch
                }
                val loaded = pageSource.decodePage(pageIndex, READER_MAX_DIMENSION)
                if (loaded != null && !closed) {
                    lruCache.put(pageIndex, loaded)
                    if (fullEdgeColorPages.add(pageIndex)) {
                        edgeColorsCache[pageIndex] = PageEdgeColorExtractor.extract(loaded)
                    }
                }
                deferred.complete(if (closed) null else loaded)
            } catch (ce: CancellationException) {
                deferred.complete(null)
                throw ce
            } catch (_: Throwable) {
                deferred.complete(null)
            } finally {
                inFlight.remove(pageIndex, deferred)
            }
        }
        job.invokeOnCompletion {
            if (!deferred.isCompleted) {
                deferred.complete(null)
            }
            inFlight.remove(pageIndex, deferred)
        }
        return deferred.await()
    }

    fun prefetchAdjacent(currentPage: Int) {
        if (closed) return
        val total = pageCount
        val prev = currentPage - 1
        val next = currentPage + 1
        if (prev >= 0 && lruCache.get(prev) == null && !inFlight.containsKey(prev)) {
            scope.launch {
                getOrLoadPage(prev)
            }
        }
        if (next < total && lruCache.get(next) == null && !inFlight.containsKey(next)) {
            scope.launch {
                getOrLoadPage(next)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        scopeJob.cancel()
        inFlight.values.forEach { it.complete(null) }
        inFlight.clear()
        inFlightSlices.values.forEach { it.complete(null) }
        inFlightSlices.clear()
        inFlightCutouts.values.forEach { it.complete(null) }
        inFlightCutouts.clear()
        lruCache.evictAll()
        sliceCache.evictAll()
        pageDimensionsCache.clear()
        edgeColorsCache.clear()
        fullEdgeColorPages.clear()
        cutoutCache.evictAll()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { scopeJob.join() }
            runCatching { pageSource.close() }
        }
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
