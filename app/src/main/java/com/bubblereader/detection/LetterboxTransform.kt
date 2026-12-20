package com.bubblereader.detection

import kotlin.math.min
import kotlin.math.roundToInt

object LetterboxTransform {
    const val DEFAULT_MODEL_SIZE = 640
    const val DEFAULT_PADDING_MARGIN = 0.06f

    fun compute(
        srcWidth: Int,
        srcHeight: Int,
        targetSize: Int = DEFAULT_MODEL_SIZE,
    ): LetterboxSpec {
        require(srcWidth > 0 && srcHeight > 0 && targetSize > 0) {
            "Dimensions must be positive: src=${srcWidth}x${srcHeight} target=$targetSize"
        }
        val scale = min(targetSize.toFloat() / srcWidth, targetSize.toFloat() / srcHeight)
        val scaledWidth = (srcWidth * scale).roundToInt().coerceIn(1, targetSize)
        val scaledHeight = (srcHeight * scale).roundToInt().coerceIn(1, targetSize)
        val padX = (targetSize - scaledWidth) / 2f
        val padY = (targetSize - scaledHeight) / 2f
        return LetterboxSpec(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            targetSize = targetSize,
            scale = scale,
            scaledWidth = scaledWidth,
            scaledHeight = scaledHeight,
            padX = padX,
            padY = padY,
        )
    }

    fun unprojectBox(
        leftPx: Float,
        topPx: Float,
        rightPx: Float,
        bottomPx: Float,
        confidence: Float,
        spec: LetterboxSpec,
        paddingFraction: Float = DEFAULT_PADDING_MARGIN,
    ): DetectedBubble? {
        if (!leftPx.isFinite() || !topPx.isFinite() || !rightPx.isFinite() || !bottomPx.isFinite() ||
            !confidence.isFinite() || !paddingFraction.isFinite() ||
            !spec.padX.isFinite() || !spec.padY.isFinite()
        ) {
            return null
        }
        val contentW = spec.scaledWidth.toFloat().coerceAtLeast(1f)
        val contentH = spec.scaledHeight.toFloat().coerceAtLeast(1f)
        val rawLeft = ((leftPx - spec.padX) / contentW).coerceIn(0f, 1f)
        val rawTop = ((topPx - spec.padY) / contentH).coerceIn(0f, 1f)
        val rawRight = ((rightPx - spec.padX) / contentW).coerceIn(0f, 1f)
        val rawBottom = ((bottomPx - spec.padY) / contentH).coerceIn(0f, 1f)
        if (!(rawRight > rawLeft && rawBottom > rawTop)) {
            return null
        }
        return expandAndClamp(rawLeft, rawTop, rawRight, rawBottom, confidence, paddingFraction)
    }

    fun expandAndClamp(
        normLeft: Float,
        normTop: Float,
        normRight: Float,
        normBottom: Float,
        confidence: Float,
        paddingFraction: Float = DEFAULT_PADDING_MARGIN,
    ): DetectedBubble? {
        if (!normLeft.isFinite() || !normTop.isFinite() || !normRight.isFinite() || !normBottom.isFinite() ||
            !confidence.isFinite() || !paddingFraction.isFinite()
        ) {
            return null
        }
        val w = normRight - normLeft
        val h = normBottom - normTop
        if (!(w > 0f && h > 0f)) {
            return null
        }
        val padW = w * paddingFraction
        val padH = h * paddingFraction
        val finalLeft = (normLeft - padW).coerceIn(0f, 1f)
        val finalTop = (normTop - padH).coerceIn(0f, 1f)
        val finalRight = (normRight + padW).coerceIn(0f, 1f)
        val finalBottom = (normBottom + padH).coerceIn(0f, 1f)
        if (!(finalRight > finalLeft && finalBottom > finalTop)) {
            return null
        }
        return DetectedBubble(finalLeft, finalTop, finalRight, finalBottom, confidence)
    }
}
