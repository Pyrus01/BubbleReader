package com.bubblereader.detection

import com.bubblereader.data.model.ReadingDirection
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object BubbleSorter {
    const val CURRENT_SORT_VERSION = 3
    const val VERTICAL_OVERLAP_THRESHOLD = 0.45f
    private const val SIDE_BY_SIDE_MAX_HORIZ_OVERLAP = 0.15f
    private const val SIDE_BY_SIDE_MAX_CENTER_Y_RATIO = 0.42f
    private const val CLUSTER_MIN_HORIZ_OVERLAP = 0.10f
    private const val CLUSTER_MAX_VERT_GAP = 0.035f

    private data class RectBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(1e-5f)
        val height: Float get() = (bottom - top).coerceAtLeast(1e-5f)
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
        val verticalReadingScore: Float get() = top * 0.55f + centerY * 0.45f
    }

    private fun DetectedBubble.toRectBox(): RectBox =
        RectBox(normLeft, normTop, normRight, normBottom)

    fun sort(
        bubbles: List<DetectedBubble>,
        readingDirection: ReadingDirection,
        panels: List<ComicPanel> = emptyList(),
    ): List<SortedBubble> {
        if (bubbles.isEmpty()) return emptyList()
        if (bubbles.size == 1) return listOf(SortedBubble(0, bubbles.first()))

        val ordered = if (panels.size >= 2) {
            sortByPanels(bubbles, readingDirection, panels)
        } else {
            sortWithinScene(bubbles, readingDirection)
        }
        return ordered.mapIndexed { index, bubble -> SortedBubble(index, bubble) }
    }

    private fun sortByPanels(
        bubbles: List<DetectedBubble>,
        readingDirection: ReadingDirection,
        panels: List<ComicPanel>,
    ): List<DetectedBubble> {
        val buckets = Array(panels.size) { ArrayList<DetectedBubble>() }
        for (bubble in bubbles) {
            val panelIdx = assignBubbleToPanel(bubble, panels)
            buckets[panelIdx].add(bubble)
        }
        val result = ArrayList<DetectedBubble>(bubbles.size)
        for (bucket in buckets) {
            if (bucket.isNotEmpty()) {
                result.addAll(sortWithinScene(bucket, readingDirection))
            }
        }
        return result
    }

    private fun assignBubbleToPanel(
        bubble: DetectedBubble,
        panels: List<ComicPanel>,
    ): Int {
        val bArea = (bubble.normRight - bubble.normLeft).coerceAtLeast(1e-5f) *
            (bubble.normBottom - bubble.normTop).coerceAtLeast(1e-5f)
        val overlaps = FloatArray(panels.size)
        var bestIdx = -1
        var bestRatio = 0f
        var secondBestRatio = 0f

        for (i in panels.indices) {
            val p = panels[i]
            val iw = (min(bubble.normRight, p.normRight) - max(bubble.normLeft, p.normLeft)).coerceAtLeast(0f)
            val ih = (min(bubble.normBottom, p.normBottom) - max(bubble.normTop, p.normTop)).coerceAtLeast(0f)
            val ratio = (iw * ih) / bArea
            overlaps[i] = ratio
            if (ratio > bestRatio) {
                secondBestRatio = bestRatio
                bestRatio = ratio
                bestIdx = i
            } else if (ratio > secondBestRatio) {
                secondBestRatio = ratio
            }
        }

        if (bestRatio >= 0.25f) {
            if (secondBestRatio >= 0.25f && bestRatio < 1.6f * secondBestRatio) {
                val earliest = overlaps.indexOfFirst { it >= 0.25f }
                if (earliest >= 0) {
                    return earliest
                }
            }
            return bestIdx
        }

        val cx = (bubble.normLeft + bubble.normRight) * 0.5f
        val cy = (bubble.normTop + bubble.normBottom) * 0.5f
        panels.indexOfFirst { p ->
            cx in p.normLeft..p.normRight && cy in p.normTop..p.normBottom
        }.takeIf { it >= 0 }?.let { return it }

        var nearestIdx = 0
        var nearestDistSq = Float.MAX_VALUE
        for (i in panels.indices) {
            val p = panels[i]
            val clampedX = cx.coerceIn(p.normLeft, p.normRight)
            val clampedY = cy.coerceIn(p.normTop, p.normBottom)
            val dx = cx - clampedX
            val dy = cy - clampedY
            val distSq = dx * dx + dy * dy
            if (distSq < nearestDistSq) {
                nearestDistSq = distSq
                nearestIdx = i
            }
        }
        return nearestIdx
    }

    internal fun sortWithinScene(
        bubbles: List<DetectedBubble>,
        readingDirection: ReadingDirection,
    ): List<DetectedBubble> {
        if (bubbles.size <= 1) return bubbles

        val n = bubbles.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) {
                parent[rb] = ra
            }
        }

        val boxes = Array(n) { bubbles[it].toRectBox() }
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (shouldJoinDialogueCluster(boxes[i], boxes[j])) {
                    union(i, j)
                }
            }
        }

        val groups = LinkedHashMap<Int, MutableList<DetectedBubble>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { ArrayList() }.add(bubbles[i])
        }

        val clusterItems = groups.values.map { members ->
            val orderedMembers = sortRectItemsByTiers(
                items = members.map { it.toRectBox() to it },
                readingDirection = readingDirection,
                requireSideBySide = true,
            )
            val bounds = RectBox(
                left = orderedMembers.minOf { it.normLeft },
                top = orderedMembers.minOf { it.normTop },
                right = orderedMembers.maxOf { it.normRight },
                bottom = orderedMembers.maxOf { it.normBottom },
            )
            bounds to orderedMembers
        }

        return sortRectItemsByTiers(
            items = clusterItems,
            readingDirection = readingDirection,
            requireSideBySide = true,
        ).flatten()
    }

    private fun shouldJoinDialogueCluster(a: RectBox, b: RectBox): Boolean {
        val hOverlap = min(a.right, b.right) - max(a.left, b.left)
        val minW = min(a.width, b.width)
        if (hOverlap < CLUSTER_MIN_HORIZ_OVERLAP * minW) {
            return false
        }
        val vGap = max(0f, max(a.top, b.top) - min(a.bottom, b.bottom))
        return vGap <= CLUSTER_MAX_VERT_GAP && !areSideBySide(a, b)
    }

    private fun areSideBySide(a: RectBox, b: RectBox): Boolean {
        val hOverlap = min(a.right, b.right) - max(a.left, b.left)
        if (hOverlap > min(a.width, b.width) * SIDE_BY_SIDE_MAX_HORIZ_OVERLAP) {
            return false
        }
        val vOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        val minH = min(a.height, b.height)
        val maxH = max(a.height, b.height)
        if (vOverlap < VERTICAL_OVERLAP_THRESHOLD * minH) {
            return false
        }
        val centerYDiff = abs(a.centerY - b.centerY)
        return centerYDiff <= SIDE_BY_SIDE_MAX_CENTER_Y_RATIO * maxH
    }

    private fun <T> sortRectItemsByTiers(
        items: List<Pair<RectBox, T>>,
        readingDirection: ReadingDirection,
        requireSideBySide: Boolean,
    ): List<T> {
        if (items.size <= 1) return items.map { it.second }

        val topSorted = items.sortedWith(
            compareBy<Pair<RectBox, T>> { it.first.verticalReadingScore }
                .thenBy { it.first.top }
                .thenBy { it.first.left },
        )

        val tiers = ArrayList<MutableList<Pair<RectBox, T>>>()
        for (entry in topSorted) {
            val box = entry.first
            val matchingTier = tiers.lastOrNull { tier ->
                tier.all { existing ->
                    if (requireSideBySide) {
                        areSideBySide(existing.first, box)
                    } else {
                        val vOverlap = min(existing.first.bottom, box.bottom) - max(existing.first.top, box.top)
                        vOverlap >= min(existing.first.height, box.height) * VERTICAL_OVERLAP_THRESHOLD
                    }
                }
            }
            if (matchingTier != null) {
                matchingTier.add(entry)
            } else {
                tiers.add(mutableListOf(entry))
            }
        }

        tiers.sortBy { tier -> tier.minOf { it.first.verticalReadingScore } }

        val ordered = ArrayList<T>(items.size)
        for (tier in tiers) {
            val sortedTier = when (readingDirection) {
                ReadingDirection.LTR -> tier.sortedWith(
                    compareBy<Pair<RectBox, T>> { it.first.left }
                        .thenBy { it.first.verticalReadingScore },
                )
                ReadingDirection.RTL -> tier.sortedWith(
                    compareByDescending<Pair<RectBox, T>> { it.first.right }
                        .thenBy { it.first.verticalReadingScore },
                )
            }
            for (item in sortedTier) {
                ordered.add(item.second)
            }
        }
        return ordered
    }
}
