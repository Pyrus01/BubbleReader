package com.bubblereader.worker

data class BatchImportProgress(
    val currentIndex: Int,
    val totalCount: Int,
    val currentTitle: String,
) {
    val fraction: Float
        get() = if (totalCount > 0) {
            (currentIndex.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}
