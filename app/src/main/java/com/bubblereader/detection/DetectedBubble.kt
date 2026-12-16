package com.bubblereader.detection

data class DetectedBubble(
    val normLeft: Float,
    val normTop: Float,
    val normRight: Float,
    val normBottom: Float,
    val confidence: Float,
) {
    val width: Float
        get() = (normRight - normLeft).coerceAtLeast(0f)

    val height: Float
        get() = (normBottom - normTop).coerceAtLeast(0f)
}
