package com.bubblereader.detection

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ClassicalBubbleDetector : BubbleDetector {
    override val engineName: String = "On-Device CV"

    override fun detect(bitmap: Bitmap): List<DetectedBubble> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptyList()
        }
        val maxDim = max(bitmap.width, bitmap.height)
        val scaledBitmap = if (maxDim > MAX_PROCESS_DIMENSION) {
            val scale = MAX_PROCESS_DIMENSION.toFloat() / maxDim
            val targetW = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }

        return try {
            val w = scaledBitmap.width
            val h = scaledBitmap.height
            val pixels = IntArray(w * h)
            scaledBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            detectFromArgbPixels(pixels, w, h)
        } finally {
            if (scaledBitmap !== bitmap && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
        }
    }

    override fun close() {
    }

    companion object {
        const val MAX_PROCESS_DIMENSION = 800
        const val BRIGHT_LUMA_THRESHOLD = 215
        const val DARK_INK_LUMA_THRESHOLD = 140
        const val MIN_AREA_RATIO = 0.005f
        const val MAX_AREA_RATIO = 0.35f
        const val MIN_ASPECT_RATIO = 0.25f
        const val MAX_ASPECT_RATIO = 4.0f
        const val MIN_SOLIDITY = 0.42f
        const val MIN_DARK_INK_RATIO = 0.04f
        const val MAX_DARK_INK_RATIO = 0.45f

        fun detectFromArgbPixels(
            pixels: IntArray,
            width: Int,
            height: Int,
            paddingFraction: Float = LetterboxTransform.DEFAULT_PADDING_MARGIN,
        ): List<DetectedBubble> {
            if (width <= 0 || height <= 0 || pixels.size.toLong() < width.toLong() * height.toLong()) {
                return emptyList()
            }

            val totalPixels = width * height
            val luma = IntArray(totalPixels)
            for (i in 0 until totalPixels) {
                val c = pixels[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                luma[i] = (r * 299 + g * 587 + b * 114) / 1000
            }

            val visited = BooleanArray(totalPixels)
            val queue = IntArray(totalPixels)
            val rawCandidates = ArrayList<DetectedBubble>()

            for (startIdx in 0 until totalPixels) {
                if (visited[startIdx] || luma[startIdx] < BRIGHT_LUMA_THRESHOLD) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = startIdx % width
                var maxX = minX
                var minY = startIdx / width
                var maxY = minY
                var brightCount = 0

                while (head < tail) {
                    val idx = queue[head++]
                    val x = idx % width
                    val y = idx / width
                    brightCount++

                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y

                    if (x > 0) {
                        val left = idx - 1
                        if (!visited[left] && luma[left] >= BRIGHT_LUMA_THRESHOLD) {
                            visited[left] = true
                            queue[tail++] = left
                        }
                    }
                    if (x + 1 < width) {
                        val right = idx + 1
                        if (!visited[right] && luma[right] >= BRIGHT_LUMA_THRESHOLD) {
                            visited[right] = true
                            queue[tail++] = right
                        }
                    }
                    if (y > 0) {
                        val up = idx - width
                        if (!visited[up] && luma[up] >= BRIGHT_LUMA_THRESHOLD) {
                            visited[up] = true
                            queue[tail++] = up
                        }
                    }
                    if (y + 1 < height) {
                        val down = idx + width
                        if (!visited[down] && luma[down] >= BRIGHT_LUMA_THRESHOLD) {
                            visited[down] = true
                            queue[tail++] = down
                        }
                    }
                }

                val bboxW = maxX - minX + 1
                val bboxH = maxY - minY + 1
                if (bboxW < 10 || bboxH < 10) continue

                val bboxArea = bboxW * bboxH
                val areaRatio = bboxArea.toFloat() / totalPixels
                if (areaRatio < MIN_AREA_RATIO || areaRatio > MAX_AREA_RATIO) continue

                val aspectRatio = bboxW.toFloat() / bboxH
                if (aspectRatio < MIN_ASPECT_RATIO || aspectRatio > MAX_ASPECT_RATIO) continue

                val solidity = brightCount.toFloat() / bboxArea
                if (solidity < MIN_SOLIDITY) continue

                var darkCount = 0
                for (yy in minY..maxY) {
                    val rowOff = yy * width
                    for (xx in minX..maxX) {
                        if (luma[rowOff + xx] < DARK_INK_LUMA_THRESHOLD) {
                            darkCount++
                        }
                    }
                }

                val darkRatio = darkCount.toFloat() / bboxArea
                if (darkRatio < MIN_DARK_INK_RATIO || darkRatio > MAX_DARK_INK_RATIO) continue

                val solidityScore = min(1f, solidity / 0.85f)
                val inkScore = 1f - (abs(darkRatio - 0.16f) / 0.30f).coerceIn(0f, 1f)
                val confidence = (0.55f + 0.25f * solidityScore + 0.15f * inkScore).coerceIn(0.50f, 0.92f)

                val normLeft = minX.toFloat() / width
                val normTop = minY.toFloat() / height
                val normRight = (maxX + 1).toFloat() / width
                val normBottom = (maxY + 1).toFloat() / height
                rawCandidates.add(DetectedBubble(normLeft, normTop, normRight, normBottom, confidence))
            }

            return YoloOutputParser.nonMaxSuppression(rawCandidates, 0.5f).mapNotNull { box ->
                LetterboxTransform.expandAndClamp(
                    normLeft = box.normLeft,
                    normTop = box.normTop,
                    normRight = box.normRight,
                    normBottom = box.normBottom,
                    confidence = box.confidence,
                    paddingFraction = paddingFraction,
                )
            }
        }
    }
}
