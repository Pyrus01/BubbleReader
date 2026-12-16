package com.bubblereader.ui.reader

object ReaderNavigator {
    const val OVERVIEW_BUBBLE_INDEX: Int = -1

    fun stepForward(
        currentPage: Int,
        activeBubbleIndex: Int,
        totalPages: Int,
        bubbleZoomEnabled: Boolean,
        currentPageBubbleCount: Int,
    ): ReaderPosition {
        if (totalPages <= 0) {
            return ReaderPosition(currentPage, activeBubbleIndex)
        }
        if (bubbleZoomEnabled) {
            val nextBubbleIndex = activeBubbleIndex + 1
            if (nextBubbleIndex in 0 until currentPageBubbleCount) {
                return ReaderPosition(currentPage, nextBubbleIndex)
            }
        }
        if (currentPage + 1 < totalPages) {
            return ReaderPosition(currentPage + 1, OVERVIEW_BUBBLE_INDEX)
        }
        return ReaderPosition(currentPage, activeBubbleIndex)
    }

    fun stepBackward(
        currentPage: Int,
        activeBubbleIndex: Int,
        bubbleZoomEnabled: Boolean,
    ): ReaderPosition {
        if (bubbleZoomEnabled) {
            if (activeBubbleIndex > 0) {
                return ReaderPosition(currentPage, activeBubbleIndex - 1)
            }
            if (activeBubbleIndex == 0) {
                return ReaderPosition(currentPage, OVERVIEW_BUBBLE_INDEX)
            }
        }
        if (currentPage > 0) {
            return ReaderPosition(currentPage - 1, OVERVIEW_BUBBLE_INDEX)
        }
        return ReaderPosition(currentPage, OVERVIEW_BUBBLE_INDEX)
    }

    fun jumpToPage(
        targetPage: Int,
        totalPages: Int,
    ): ReaderPosition {
        if (totalPages <= 0) {
            return ReaderPosition(0, OVERVIEW_BUBBLE_INDEX)
        }
        return ReaderPosition(targetPage.coerceIn(0, totalPages - 1), OVERVIEW_BUBBLE_INDEX)
    }
}
