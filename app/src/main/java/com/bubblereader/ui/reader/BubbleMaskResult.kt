package com.bubblereader.ui.reader

data class BubbleMaskResult(
    val alphaMask: IntArray,
    val decontaminatedRgb: IntArray,
    val width: Int,
    val height: Int,
    val isMasked: Boolean,
    val coverage: Float,
)
