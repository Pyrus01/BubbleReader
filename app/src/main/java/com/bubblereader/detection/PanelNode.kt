package com.bubblereader.detection

import com.bubblereader.data.model.ReadingDirection
import kotlin.math.max
import kotlin.math.min

sealed class PanelNode {
    data class Leaf(val panel: ComicPanel) : PanelNode()
    data class HorizontalSplit(val rows: List<PanelNode>) : PanelNode()
    data class VerticalSplit(val columns: List<PanelNode>) : PanelNode()
    data class UnstructuredGroup(val children: List<PanelNode>) : PanelNode()

    fun collectLeaves(): List<ComicPanel> = when (this) {
        is Leaf -> listOf(panel)
        is HorizontalSplit -> rows.flatMap { it.collectLeaves() }
        is VerticalSplit -> columns.flatMap { it.collectLeaves() }
        is UnstructuredGroup -> children.flatMap { it.collectLeaves() }
    }

    fun toReadingOrder(readingDirection: ReadingDirection): List<ComicPanel> =
        orderPanelsNaturally(collectLeaves(), readingDirection)

    companion object {
        fun orderPanelsNaturally(
            panels: List<ComicPanel>,
            readingDirection: ReadingDirection,
        ): List<ComicPanel> {
            if (panels.size <= 1) return panels

            val byTop = panels.sortedWith(compareBy<ComicPanel> { it.normTop }.thenBy { it.normLeft })
            val minH = byTop.minOf { it.height }.coerceAtLeast(1e-4f)
            val hTol = min(0.025f, minH * 0.2f)
            val rowBands = ArrayList<MutableList<ComicPanel>>()
            var runningMaxBottom = Float.NEGATIVE_INFINITY
            for (panel in byTop) {
                if (rowBands.isEmpty() || panel.normTop >= runningMaxBottom - hTol) {
                    rowBands.add(mutableListOf(panel))
                    runningMaxBottom = panel.normBottom
                } else {
                    rowBands.last().add(panel)
                    if (panel.normBottom > runningMaxBottom) {
                        runningMaxBottom = panel.normBottom
                    }
                }
            }
            if (rowBands.size >= 2) {
                return rowBands.flatMap { orderPanelsNaturally(it, readingDirection) }
            }

            val byLeft = panels.sortedWith(compareBy<ComicPanel> { it.normLeft }.thenBy { it.normTop })
            val minW = byLeft.minOf { it.width }.coerceAtLeast(1e-4f)
            val vTol = min(0.025f, minW * 0.2f)
            val colBands = ArrayList<MutableList<ComicPanel>>()
            var runningMaxRight = Float.NEGATIVE_INFINITY
            for (panel in byLeft) {
                if (colBands.isEmpty() || panel.normLeft >= runningMaxRight - vTol) {
                    colBands.add(mutableListOf(panel))
                    runningMaxRight = panel.normRight
                } else {
                    colBands.last().add(panel)
                    if (panel.normRight > runningMaxRight) {
                        runningMaxRight = panel.normRight
                    }
                }
            }
            if (colBands.size >= 2) {
                val orderedCols = if (readingDirection == ReadingDirection.RTL) {
                    colBands.asReversed()
                } else {
                    colBands
                }
                return orderedCols.flatMap { orderPanelsNaturally(it, readingDirection) }
            }

            return sortPanelsByTiers(panels.map { it to it }, readingDirection).map { it.second }
        }

        private fun <T> sortPanelsByTiers(
            items: List<Pair<ComicPanel, T>>,
            readingDirection: ReadingDirection,
        ): List<Pair<ComicPanel, T>> {
            if (items.size <= 1) return items

            val topSorted = items.sortedWith(
                compareBy<Pair<ComicPanel, T>> { it.first.normTop }
                    .thenBy { it.first.normLeft },
            )
            val tiers = ArrayList<MutableList<Pair<ComicPanel, T>>>()
            for (item in topSorted) {
                val matchingTier = tiers.lastOrNull { tier ->
                    val tierTop = tier.map { it.first.normTop }.average().toFloat()
                    val tierBottom = tier.map { it.first.normBottom }.average().toFloat()
                    val tierH = (tierBottom - tierTop).coerceAtLeast(1e-5f)
                    val itemH = item.first.height.coerceAtLeast(1e-5f)
                    val vOverlap = min(tierBottom, item.first.normBottom) - max(tierTop, item.first.normTop)
                    vOverlap >= min(tierH, itemH) * 0.4f
                }
                if (matchingTier != null) {
                    matchingTier.add(item)
                } else {
                    tiers.add(mutableListOf(item))
                }
            }

            tiers.sortBy { tier -> tier.minOf { it.first.normTop } }

            return tiers.flatMap { tier ->
                if (readingDirection == ReadingDirection.RTL) {
                    tier.sortedWith(
                        compareByDescending<Pair<ComicPanel, T>> { it.first.normRight }
                            .thenBy { it.first.normTop },
                    )
                } else {
                    tier.sortedWith(
                        compareBy<Pair<ComicPanel, T>> { it.first.normLeft }
                            .thenBy { it.first.normTop },
                    )
                }
            }
        }
    }
}
