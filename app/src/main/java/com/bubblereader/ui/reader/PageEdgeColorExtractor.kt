package com.bubblereader.ui.reader

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.roundToInt

object PageEdgeColorExtractor {
    private const val FALLBACK_COLOR_ARGB: Int = 0xFF101218.toInt()
    private const val MAX_SAMPLE_ROWS: Int = 6
    private const val MAX_SAMPLE_COLS: Int = 36

    fun extract(bitmap: Bitmap): PageEdgeColors {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return PageEdgeColors(FALLBACK_COLOR_ARGB, FALLBACK_COLOR_ARGB)
        }
        val width = bitmap.width
        val height = bitmap.height
        val (topStartY, topEndY) = topBandRange(height)
        val (bottomStartY, bottomEndY) = bottomBandRange(height)
        val topStripHeight = (topEndY - topStartY + 1).coerceAtLeast(1)
        val bottomStripHeight = (bottomEndY - bottomStartY + 1).coerceAtLeast(1)
        val topPixels = IntArray(width * topStripHeight)
        bitmap.getPixels(topPixels, 0, width, 0, topStartY, width, topStripHeight)
        val bottomPixels = IntArray(width * bottomStripHeight)
        bitmap.getPixels(bottomPixels, 0, width, 0, bottomStartY, width, bottomStripHeight)
        return PageEdgeColors(
            topColorArgb = dominantBandColor(topPixels, width, topStripHeight),
            bottomColorArgb = dominantBandColor(bottomPixels, width, bottomStripHeight),
        )
    }

    fun extractFromPixels(pixels: IntArray, width: Int, height: Int): PageEdgeColors {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return PageEdgeColors(FALLBACK_COLOR_ARGB, FALLBACK_COLOR_ARGB)
        }
        val (topStartY, topEndY) = topBandRange(height)
        val (bottomStartY, bottomEndY) = bottomBandRange(height)
        val topStripHeight = (topEndY - topStartY + 1).coerceAtLeast(1)
        val bottomStripHeight = (bottomEndY - bottomStartY + 1).coerceAtLeast(1)
        val topSlice = pixels.copyOfRange(topStartY * width, (topStartY + topStripHeight) * width)
        val bottomSlice = pixels.copyOfRange(bottomStartY * width, (bottomStartY + bottomStripHeight) * width)
        return PageEdgeColors(
            topColorArgb = dominantBandColor(topSlice, width, topStripHeight),
            bottomColorArgb = dominantBandColor(bottomSlice, width, bottomStripHeight),
        )
    }

    private fun topBandRange(height: Int): Pair<Int, Int> {
        val inset = if (height >= 16) {
            (height * 0.004f).roundToInt().coerceIn(1, 4)
        } else {
            0
        }
        val bandH = (height * 0.025f).roundToInt().coerceIn(1, 48)
        val startY = inset.coerceIn(0, height - 1)
        val endY = (startY + bandH - 1).coerceIn(startY, height - 1)
        return startY to endY
    }

    private fun bottomBandRange(height: Int): Pair<Int, Int> {
        val inset = if (height >= 16) {
            (height * 0.004f).roundToInt().coerceIn(1, 4)
        } else {
            0
        }
        val bandH = (height * 0.025f).roundToInt().coerceIn(1, 48)
        val endY = (height - 1 - inset).coerceIn(0, height - 1)
        val startY = (endY - bandH + 1).coerceIn(0, endY)
        return startY to endY
    }

    private fun dominantBandColor(stripPixels: IntArray, width: Int, stripHeight: Int): Int {
        val xStart = if (width >= 20) (width * 0.04f).roundToInt().coerceIn(0, width - 1) else 0
        val xEnd = if (width >= 20) (width * 0.96f).roundToInt().coerceIn(xStart, width - 1) else width - 1
        val spanX = (xEnd - xStart + 1).coerceAtLeast(1)
        val rowStep = (stripHeight / MAX_SAMPLE_ROWS).coerceAtLeast(1)
        val colStep = (spanX / MAX_SAMPLE_COLS).coerceAtLeast(1)
        val binCounts = IntArray(4096)
        val sampledColors = IntArray(((stripHeight + rowStep - 1) / rowStep) * ((spanX + colStep - 1) / colStep))
        var sampleCount = 0
        var y = 0
        while (y < stripHeight) {
            val rowOffset = y * width
            var x = xStart
            while (x <= xEnd) {
                val argb = stripPixels[rowOffset + x]
                val alpha = (argb ushr 24) and 0xFF
                if (alpha >= 128) {
                    val rBin = ((argb ushr 16) and 0xFF) ushr 4
                    val gBin = ((argb ushr 8) and 0xFF) ushr 4
                    val bBin = (argb and 0xFF) ushr 4
                    val binKey = (rBin shl 8) or (gBin shl 4) or bBin
                    binCounts[binKey] = binCounts[binKey] + 1
                    if (sampleCount < sampledColors.size) {
                        sampledColors[sampleCount] = argb
                        sampleCount++
                    }
                }
                x += colStep
            }
            y += rowStep
        }
        if (sampleCount == 0) {
            return FALLBACK_COLOR_ARGB
        }
        var bestBin = 0
        var bestCount = -1
        for (i in binCounts.indices) {
            if (binCounts[i] > bestCount) {
                bestCount = binCounts[i]
                bestBin = i
            }
        }
        val peakR = (bestBin ushr 8) and 0xF
        val peakG = (bestBin ushr 4) and 0xF
        val peakB = bestBin and 0xF
        var clusterCount = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (i in 0 until sampleCount) {
            val argb = sampledColors[i]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            if (abs((r ushr 4) - peakR) <= 1 &&
                abs((g ushr 4) - peakG) <= 1 &&
                abs((b ushr 4) - peakB) <= 1
            ) {
                sumR += r.toLong()
                sumG += g.toLong()
                sumB += b.toLong()
                clusterCount++
            }
        }
        if (clusterCount == 0) {
            return FALLBACK_COLOR_ARGB
        }
        val finalR = (sumR.toFloat() / clusterCount).roundToInt().coerceIn(0, 255)
        val finalG = (sumG.toFloat() / clusterCount).roundToInt().coerceIn(0, 255)
        val finalB = (sumB.toFloat() / clusterCount).roundToInt().coerceIn(0, 255)
        return 0xFF000000.toInt() or (finalR shl 16) or (finalG shl 8) or finalB
    }
}
