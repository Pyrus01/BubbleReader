package com.bubblereader.ui.reader

import com.bubblereader.comic.PageDimensions
import com.bubblereader.data.db.BubbleEntity
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

object WebtoonStripPlanner {
    const val DEFAULT_FALLBACK_ASPECT_RATIO: Float = 0.66f
    const val DEFAULT_MAX_SLICE_ASPECT_RATIO: Float = 2.2f
    const val DEFAULT_MAX_SLICE_HEIGHT_PX: Int = 2048
    const val WEBTOON_DETECTION_HEIGHT_RATIO: Float = 2.2f

    fun isLikelyWebtoonAspectRatio(dimensions: PageDimensions): Boolean {
        return dimensions.width > 0 &&
            dimensions.height > 0 &&
            dimensions.height.toFloat() / dimensions.width.toFloat() >= WEBTOON_DETECTION_HEIGHT_RATIO
    }

    fun planPageSlices(
        pageIndex: Int,
        dimensions: PageDimensions?,
        maxSliceAspectRatio: Float = DEFAULT_MAX_SLICE_ASPECT_RATIO,
        maxSliceHeightPx: Int = DEFAULT_MAX_SLICE_HEIGHT_PX,
    ): List<WebtoonSlice> {
        if (dimensions == null || dimensions.width <= 0 || dimensions.height <= 0) {
            return listOf(
                WebtoonSlice(
                    pageIndex = pageIndex,
                    sliceIndex = 0,
                    sliceCount = 1,
                    srcTop = 0,
                    srcBottom = 1500,
                    srcWidth = (1500 * DEFAULT_FALLBACK_ASPECT_RATIO).roundToInt(),
                    srcHeight = 1500,
                ),
            )
        }
        val w = dimensions.width
        val h = dimensions.height
        val heightRatio = h.toFloat() / w.toFloat()
        val maxHeightByAspect = (w * maxSliceAspectRatio).roundToInt().coerceAtLeast(512)
        val effectiveMaxSliceH = min(maxSliceHeightPx.coerceAtLeast(512), maxHeightByAspect)
        if (heightRatio <= maxSliceAspectRatio && h <= maxSliceHeightPx * 2) {
            return listOf(WebtoonSlice(pageIndex, 0, 1, 0, h, w, h))
        }
        val sliceCount = ceil(h.toDouble() / effectiveMaxSliceH.toDouble()).toInt().coerceIn(1, 64)
        val slices = ArrayList<WebtoonSlice>(sliceCount)
        for (i in 0 until sliceCount) {
            val top = (i * h) / sliceCount
            val bottom = ((i + 1) * h) / sliceCount
            if (bottom > top) {
                slices.add(WebtoonSlice(pageIndex, i, sliceCount, top, bottom, w, h))
            }
        }
        return slices.ifEmpty {
            listOf(WebtoonSlice(pageIndex, 0, 1, 0, h, w, h))
        }
    }

    fun findTappedBubble(
        bubbles: List<BubbleEntity>,
        tapNormX: Float,
        tapNormY: Float,
        hitSlopNorm: Float = 0.024f,
    ): Int? {
        if (bubbles.isEmpty()) return null
        var bestIndex: Int? = null
        var bestDistSq = Float.MAX_VALUE
        bubbles.forEachIndexed { index, bubble ->
            val left = (bubble.normLeft - hitSlopNorm).coerceAtLeast(0f)
            val top = (bubble.normTop - hitSlopNorm).coerceAtLeast(0f)
            val right = (bubble.normRight + hitSlopNorm).coerceAtMost(1f)
            val bottom = (bubble.normBottom + hitSlopNorm).coerceAtMost(1f)
            if (tapNormX in left..right && tapNormY in top..bottom) {
                val cx = (bubble.normLeft + bubble.normRight) * 0.5f
                val cy = (bubble.normTop + bubble.normBottom) * 0.5f
                val dx = tapNormX - cx
                val dy = tapNormY - cy
                val distSq = dx * dx + dy * dy
                if (distSq < bestDistSq) {
                    bestDistSq = distSq
                    bestIndex = index
                }
            }
        }
        return bestIndex
    }

    fun computeVisiblePage(
        visibleItems: List<VisibleStripItem>,
        viewportTop: Int,
        viewportBottom: Int,
        fallbackPage: Int = 0,
    ): Int {
        if (visibleItems.isEmpty() || viewportBottom <= viewportTop) {
            return fallbackPage
        }
        val focalY = viewportTop + ((viewportBottom - viewportTop) * 0.38f).roundToInt()
        val focalItem = visibleItems.firstOrNull { focalY >= it.topPx && focalY < it.bottomPx }
        if (focalItem != null) {
            return focalItem.pageIndex
        }
        val overlapByPage = HashMap<Int, Int>()
        for (item in visibleItems) {
            val overlap = (min(item.bottomPx, viewportBottom) - maxOf(item.topPx, viewportTop)).coerceAtLeast(0)
            if (overlap > 0) {
                overlapByPage[item.pageIndex] = (overlapByPage[item.pageIndex] ?: 0) + overlap
            }
        }
        val bestEntry = overlapByPage.entries.maxByOrNull { it.value }
        return bestEntry?.key ?: visibleItems.first().pageIndex
    }

    fun clampWebtoonPanX(panX: Float, viewportWidth: Float, zoomScale: Float): Float {
        if (zoomScale <= 1.001f || viewportWidth <= 0f) {
            return 0f
        }
        val maxPan = (zoomScale - 1f) * viewportWidth * 0.5f
        return panX.coerceIn(-maxPan, maxPan)
    }

    fun computeDoubleTapPanX(tapX: Float, viewportWidth: Float, targetZoom: Float): Float {
        if (targetZoom <= 1.001f || viewportWidth <= 0f) {
            return 0f
        }
        val centerOffset = 0.5f * viewportWidth - tapX
        return clampWebtoonPanX((targetZoom - 1f) * centerOffset, viewportWidth, targetZoom)
    }

    fun computeWebtoonTapAction(tapYFraction: Float): WebtoonTapAction {
        return when {
            tapYFraction < 0.22f -> WebtoonTapAction.SCROLL_UP
            tapYFraction > 0.78f -> WebtoonTapAction.SCROLL_DOWN
            else -> WebtoonTapAction.TOGGLE_HUD
        }
    }
}
