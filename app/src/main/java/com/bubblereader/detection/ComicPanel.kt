package com.bubblereader.detection

data class ComicPanel(
    val normLeft: Float,
    val normTop: Float,
    val normRight: Float,
    val normBottom: Float,
) {
    val width: Float
        get() = (normRight - normLeft).coerceAtLeast(0f)

    val height: Float
        get() = (normBottom - normTop).coerceAtLeast(0f)

    val area: Float
        get() = width * height

    val centerX: Float
        get() = (normLeft + normRight) * 0.5f

    val centerY: Float
        get() = (normTop + normBottom) * 0.5f
}
