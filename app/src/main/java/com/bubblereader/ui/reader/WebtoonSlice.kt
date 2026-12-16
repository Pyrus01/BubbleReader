package com.bubblereader.ui.reader

data class WebtoonSlice(
    val pageIndex: Int,
    val sliceIndex: Int,
    val sliceCount: Int,
    val srcTop: Int,
    val srcBottom: Int,
    val srcWidth: Int,
    val srcHeight: Int,
) {
    val key: Long
        get() = (pageIndex.toLong() shl 16) or (sliceIndex.toLong() and 0xFFFFL)

    val isFullPage: Boolean
        get() = sliceCount == 1

    val sliceHeight: Int
        get() = (srcBottom - srcTop).coerceAtLeast(1)

    val aspectRatio: Float
        get() = (srcWidth.toFloat() / sliceHeight.toFloat()).coerceIn(0.15f, 4.0f)

    val normTop: Float
        get() = if (srcHeight > 0) srcTop.toFloat() / srcHeight.toFloat() else 0f

    val normBottom: Float
        get() = if (srcHeight > 0) srcBottom.toFloat() / srcHeight.toFloat() else 1f
}
