package com.bubblereader.detection

import android.graphics.Bitmap
import com.bubblereader.data.model.ReadingDirection
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ComicPanelDetector {
    private const val ANALYSIS_MAX_DIMENSION = 1024
    private const val MAX_RECURSION_DEPTH = 6
    private const val BORDER_GUTTER_COLOR_TOLERANCE = 38
    private const val GUTTER_SPAN_RATIO = 0.86f
    private const val SINGLE_PIXEL_GUTTER_SPAN_RATIO = 0.90f
    private const val MIN_OUTSIDE_BUBBLE_SPAN_RATIO = 0.25f
    private const val TRIM_SPAN_RATIO = 0.94f
    private const val MIN_PANEL_WIDTH_FRAC = 0.11f
    private const val MIN_PANEL_HEIGHT_FRAC = 0.08f
    private const val MIN_PANEL_WITH_BUBBLE_WIDTH_FRAC = 0.06f
    private const val MIN_PANEL_WITH_BUBBLE_HEIGHT_FRAC = 0.035f
    private const val BUBBLE_CUT_PROTECT_INSET = 0.15f

    private data class GutterStyle(
        val hasOuterGutter: Boolean,
        val bgR: Int,
        val bgG: Int,
        val bgB: Int,
    )

    private data class IntRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    fun detectPanels(
        bitmap: Bitmap,
        readingDirection: ReadingDirection,
        bubbles: List<DetectedBubble> = emptyList(),
    ): List<ComicPanel> {
        return detectPanelTree(bitmap, bubbles)?.toReadingOrder(readingDirection) ?: emptyList()
    }

    fun detectPanelTree(
        bitmap: Bitmap,
        bubbles: List<DetectedBubble> = emptyList(),
    ): PanelNode? {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return null
        }

        val maxSide = max(bitmap.width, bitmap.height)
        val scaled: Bitmap
        val ownsScaled: Boolean
        if (maxSide > ANALYSIS_MAX_DIMENSION) {
            val scale = ANALYSIS_MAX_DIMENSION.toFloat() / maxSide
            val dstW = (bitmap.width * scale).roundToInt().coerceAtLeast(16)
            val dstH = (bitmap.height * scale).roundToInt().coerceAtLeast(16)
            scaled = Bitmap.createScaledBitmap(bitmap, dstW, dstH, false)
            ownsScaled = scaled !== bitmap
        } else {
            scaled = bitmap
            ownsScaled = false
        }

        return try {
            val w = scaled.width
            val h = scaled.height
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            detectPanelTree(pixels, w, h, bubbles)
        } finally {
            if (ownsScaled && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    fun detectPanels(
        pixels: IntArray,
        width: Int,
        height: Int,
        readingDirection: ReadingDirection,
        bubbles: List<DetectedBubble> = emptyList(),
    ): List<ComicPanel> {
        val tree = detectPanelTree(pixels, width, height, bubbles) ?: return emptyList()
        return tree.toReadingOrder(readingDirection)
    }

    fun detectPanelTree(
        pixels: IntArray,
        width: Int,
        height: Int,
        bubbles: List<DetectedBubble> = emptyList(),
    ): PanelNode? {
        if (width < 16 || height < 16 || pixels.size.toLong() < width.toLong() * height.toLong()) {
            return null
        }

        val style = estimateGutterStyle(pixels, width, height)
        val rawGutterMask = buildRawGutterMask(pixels, width, height, style)
        val bubbleMask = buildBubbleMask(width, height, bubbles)
        val trimGutterMask = BooleanArray(width * height) { i ->
            rawGutterMask[i] && !bubbleMask[i]
        }
        val luma = computeLumaArray(pixels, width, height)

        val fullRect = IntRect(0, 0, width, height)
        val trimmedRoot = trimRegion(fullRect, trimGutterMask, width, height, bubbles)
        if (trimmedRoot.width < 8 || trimmedRoot.height < 8) {
            return PanelNode.Leaf(ComicPanel(0f, 0f, 1f, 1f))
        }

        return splitRegion(
            rect = trimmedRoot,
            rawGutterMask = rawGutterMask,
            trimGutterMask = trimGutterMask,
            bubbleMask = bubbleMask,
            luma = luma,
            pageW = width,
            pageH = height,
            style = style,
            bubbles = bubbles,
            depth = 0,
        )
    }

    private fun splitRegion(
        rect: IntRect,
        rawGutterMask: BooleanArray,
        trimGutterMask: BooleanArray,
        bubbleMask: BooleanArray,
        luma: IntArray,
        pageW: Int,
        pageH: Int,
        style: GutterStyle,
        bubbles: List<DetectedBubble>,
        depth: Int,
    ): PanelNode {
        val trimmed = trimRegion(rect, trimGutterMask, pageW, pageH, bubbles)
        val leaf = PanelNode.Leaf(trimmed.toNormalizedPanel(pageW, pageH))

        if (depth >= MAX_RECURSION_DEPTH ||
            (trimmed.width < pageW * 0.22f && trimmed.height < pageH * 0.16f)
        ) {
            return leaf
        }

        val hSlices = findHorizontalSplitRegions(
            trimmed, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH,
            useDarkDividerFallback = false, bubbles = bubbles,
        )
        if (hSlices.size >= 2) {
            return PanelNode.HorizontalSplit(
                hSlices.map { sub ->
                    splitRegion(sub, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH, style, bubbles, depth + 1)
                },
            )
        }

        val vSlices = findVerticalSplitRegions(
            trimmed, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH,
            useDarkDividerFallback = false, bubbles = bubbles,
        )
        if (vSlices.size >= 2) {
            return PanelNode.VerticalSplit(
                vSlices.map { sub ->
                    splitRegion(sub, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH, style, bubbles, depth + 1)
                },
            )
        }

        val darkHSlices = findHorizontalSplitRegions(
            trimmed, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH,
            useDarkDividerFallback = true, bubbles = bubbles,
        )
        if (darkHSlices.size >= 2) {
            return PanelNode.HorizontalSplit(
                darkHSlices.map { sub ->
                    splitRegion(sub, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH, style, bubbles, depth + 1)
                },
            )
        }

        val darkVSlices = findVerticalSplitRegions(
            trimmed, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH,
            useDarkDividerFallback = true, bubbles = bubbles,
        )
        if (darkVSlices.size >= 2) {
            return PanelNode.VerticalSplit(
                darkVSlices.map { sub ->
                    splitRegion(sub, rawGutterMask, trimGutterMask, bubbleMask, luma, pageW, pageH, style, bubbles, depth + 1)
                },
            )
        }

        if (style.hasOuterGutter && trimmed.width >= pageW * 0.45f && trimmed.height >= pageH * 0.45f) {
            val islands = findConnectedPanelIslands(trimmed, trimGutterMask, pageW, pageH, bubbles)
            if (islands.size in 2..12) {
                return PanelNode.UnstructuredGroup(
                    islands.map { PanelNode.Leaf(it.toNormalizedPanel(pageW, pageH)) },
                )
            }
        }

        return leaf
    }

    private fun findHorizontalSplitRegions(
        rect: IntRect,
        rawGutterMask: BooleanArray,
        trimGutterMask: BooleanArray,
        bubbleMask: BooleanArray,
        luma: IntArray,
        pageW: Int,
        pageH: Int,
        useDarkDividerFallback: Boolean,
        bubbles: List<DetectedBubble>,
    ): List<IntRect> {
        val minDarkBandThickness = max(2, (pageH * 0.004f).roundToInt())
        val maxDarkBandThickness = max(6, (pageH * 0.025f).roundToInt())
        val isCutRow = BooleanArray(rect.height)
        val rowSpanRatio = FloatArray(rect.height)
        val normX0 = rect.left.toFloat() / pageW
        val normX1 = rect.right.toFloat() / pageW
        val minOutsidePixels = max(4, (rect.width * MIN_OUTSIDE_BUBBLE_SPAN_RATIO).roundToInt())

        for (localY in 0 until rect.height) {
            val y = rect.top + localY
            val normY = (y + 0.5f) / pageH
            if (horizontalCutSlicesBubble(normY, normX0, normX1, bubbles)) continue

            val rowOffset = y * pageW
            if (!useDarkDividerFallback) {
                var outsideCount = 0
                var outsideGutter = 0
                for (x in rect.left until rect.right) {
                    val idx = rowOffset + x
                    if (!bubbleMask[idx]) {
                        outsideCount++
                        if (rawGutterMask[idx]) {
                            outsideGutter++
                        }
                    }
                }
                if (outsideCount >= minOutsidePixels) {
                    val ratio = outsideGutter.toFloat() / outsideCount
                    rowSpanRatio[localY] = ratio
                    if (ratio >= GUTTER_SPAN_RATIO) {
                        isCutRow[localY] = true
                    }
                }
            } else {
                var matchCount = 0
                for (x in rect.left until rect.right) {
                    if (luma[rowOffset + x] <= 42) {
                        matchCount++
                    }
                }
                val ratio = matchCount.toFloat() / rect.width
                rowSpanRatio[localY] = ratio
                if (ratio >= 0.93f) {
                    isCutRow[localY] = true
                }
            }
        }

        val minLen = if (useDarkDividerFallback) minDarkBandThickness else 1
        val bands = extractContiguousBands(isCutRow, minLen).filter { (start, end) ->
            val bandLen = end - start
            when {
                start == 0 || end >= rect.height -> false
                useDarkDividerFallback -> {
                    if (bandLen > maxDarkBandThickness) {
                        false
                    } else {
                        val aboveY = (rect.top + start - 3).coerceAtLeast(rect.top)
                        val belowY = (rect.top + end + 2).coerceAtMost(rect.bottom - 1)
                        hasBrightArtworkOnRow(luma, pageW, rect.left, rect.right, aboveY) &&
                            hasBrightArtworkOnRow(luma, pageW, rect.left, rect.right, belowY)
                    }
                }
                else -> bandLen >= 2 || rowSpanRatio[start] >= SINGLE_PIXEL_GUTTER_SPAN_RATIO
            }
        }
        if (bands.isEmpty()) return emptyList()

        val rawSlices = ArrayList<IntRect>(bands.size + 1)
        var cursorY = rect.top
        for ((bandStart, bandEnd) in bands) {
            val cutTop = rect.top + bandStart
            val cutBottom = rect.top + bandEnd
            if (cutTop > cursorY) {
                rawSlices.add(IntRect(rect.left, cursorY, rect.right, cutTop))
            }
            cursorY = cutBottom
        }
        if (cursorY < rect.bottom) {
            rawSlices.add(IntRect(rect.left, cursorY, rect.right, rect.bottom))
        }

        val validSlices = rawSlices
            .map { trimRegion(it, trimGutterMask, pageW, pageH, bubbles) }
            .filter { isValidSubPanel(it, trimGutterMask, pageW, pageH, bubbles) }
        return if (validSlices.size >= 2) validSlices else emptyList()
    }

    private fun findVerticalSplitRegions(
        rect: IntRect,
        rawGutterMask: BooleanArray,
        trimGutterMask: BooleanArray,
        bubbleMask: BooleanArray,
        luma: IntArray,
        pageW: Int,
        pageH: Int,
        useDarkDividerFallback: Boolean,
        bubbles: List<DetectedBubble>,
    ): List<IntRect> {
        val minDarkBandThickness = max(2, (pageW * 0.004f).roundToInt())
        val maxDarkBandThickness = max(6, (pageW * 0.025f).roundToInt())
        val isCutCol = BooleanArray(rect.width)
        val colSpanRatio = FloatArray(rect.width)
        val normY0 = rect.top.toFloat() / pageH
        val normY1 = rect.bottom.toFloat() / pageH
        val minOutsidePixels = max(4, (rect.height * MIN_OUTSIDE_BUBBLE_SPAN_RATIO).roundToInt())

        for (localX in 0 until rect.width) {
            val x = rect.left + localX
            val normX = (x + 0.5f) / pageW
            if (verticalCutSlicesBubble(normX, normY0, normY1, bubbles)) continue

            if (!useDarkDividerFallback) {
                var outsideCount = 0
                var outsideGutter = 0
                for (y in rect.top until rect.bottom) {
                    val idx = y * pageW + x
                    if (!bubbleMask[idx]) {
                        outsideCount++
                        if (rawGutterMask[idx]) {
                            outsideGutter++
                        }
                    }
                }
                if (outsideCount >= minOutsidePixels) {
                    val ratio = outsideGutter.toFloat() / outsideCount
                    colSpanRatio[localX] = ratio
                    if (ratio >= GUTTER_SPAN_RATIO) {
                        isCutCol[localX] = true
                    }
                }
            } else {
                var matchCount = 0
                for (y in rect.top until rect.bottom) {
                    if (luma[y * pageW + x] <= 42) {
                        matchCount++
                    }
                }
                val ratio = matchCount.toFloat() / rect.height
                colSpanRatio[localX] = ratio
                if (ratio >= 0.93f) {
                    isCutCol[localX] = true
                }
            }
        }

        val minLen = if (useDarkDividerFallback) minDarkBandThickness else 1
        val bands = extractContiguousBands(isCutCol, minLen).filter { (start, end) ->
            val bandLen = end - start
            when {
                start == 0 || end >= rect.width -> false
                useDarkDividerFallback -> {
                    if (bandLen > maxDarkBandThickness) {
                        false
                    } else {
                        val leftX = (rect.left + start - 3).coerceAtLeast(rect.left)
                        val rightX = (rect.left + end + 2).coerceAtMost(rect.right - 1)
                        hasBrightArtworkOnCol(luma, pageW, rect.top, rect.bottom, leftX) &&
                            hasBrightArtworkOnCol(luma, pageW, rect.top, rect.bottom, rightX)
                    }
                }
                else -> bandLen >= 2 || colSpanRatio[start] >= SINGLE_PIXEL_GUTTER_SPAN_RATIO
            }
        }
        if (bands.isEmpty()) return emptyList()

        val rawSlices = ArrayList<IntRect>(bands.size + 1)
        var cursorX = rect.left
        for ((bandStart, bandEnd) in bands) {
            val cutLeft = rect.left + bandStart
            val cutRight = rect.left + bandEnd
            if (cutLeft > cursorX) {
                rawSlices.add(IntRect(cursorX, rect.top, cutLeft, rect.bottom))
            }
            cursorX = cutRight
        }
        if (cursorX < rect.right) {
            rawSlices.add(IntRect(cursorX, rect.top, rect.right, rect.bottom))
        }

        val validSlices = rawSlices
            .map { trimRegion(it, trimGutterMask, pageW, pageH, bubbles) }
            .filter { isValidSubPanel(it, trimGutterMask, pageW, pageH, bubbles) }
        return if (validSlices.size >= 2) validSlices else emptyList()
    }

    private fun findConnectedPanelIslands(
        rect: IntRect,
        gutterMask: BooleanArray,
        pageW: Int,
        pageH: Int,
        bubbles: List<DetectedBubble>,
    ): List<IntRect> {
        val rw = rect.width
        val rh = rect.height
        val visited = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        val rawBoxes = ArrayList<Pair<IntRect, Int>>()

        for (ly in 0 until rh) {
            val py = rect.top + ly
            for (lx in 0 until rw) {
                val idx = ly * rw + lx
                if (visited[idx]) continue
                if (gutterMask[py * pageW + rect.left + lx]) {
                    visited[idx] = true
                    continue
                }

                visited[idx] = true
                var head = 0
                var tail = 0
                queue[tail++] = idx

                var minX = lx
                var maxX = lx
                var minY = ly
                var maxY = ly
                var count = 0

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % rw
                    val cy = cur / rw
                    count++

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cx > 0) {
                        val n = cur - 1
                        if (!visited[n] && !gutterMask[(rect.top + cy) * pageW + (rect.left + cx - 1)]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cx + 1 < rw) {
                        val n = cur + 1
                        if (!visited[n] && !gutterMask[(rect.top + cy) * pageW + (rect.left + cx + 1)]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = cur - rw
                        if (!visited[n] && !gutterMask[(rect.top + cy - 1) * pageW + (rect.left + cx)]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy + 1 < rh) {
                        val n = cur + rw
                        if (!visited[n] && !gutterMask[(rect.top + cy + 1) * pageW + (rect.left + cx)]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                }

                val box = IntRect(
                    left = rect.left + minX,
                    top = rect.top + minY,
                    right = rect.left + maxX + 1,
                    bottom = rect.top + maxY + 1,
                )
                val minPixels = (pageW * pageH * 0.015f).roundToInt().coerceAtLeast(32)
                if (count >= minPixels && isValidSubPanel(box, gutterMask, pageW, pageH, bubbles)) {
                    rawBoxes.add(box to count)
                }
            }
        }

        if (rawBoxes.size < 2) return emptyList()

        val sortedByArea = rawBoxes.sortedByDescending { it.first.width * it.first.height }
        val kept = ArrayList<IntRect>()
        for ((candidate, _) in sortedByArea) {
            val candArea = (candidate.width * candidate.height).coerceAtLeast(1)
            val subsumed = kept.any { existing ->
                val ix0 = max(existing.left, candidate.left)
                val iy0 = max(existing.top, candidate.top)
                val ix1 = min(existing.right, candidate.right)
                val iy1 = min(existing.bottom, candidate.bottom)
                val inter = max(0, ix1 - ix0) * max(0, iy1 - iy0)
                inter.toFloat() / candArea.toFloat() >= 0.65f
            }
            if (!subsumed) {
                kept.add(candidate)
            }
        }

        return if (kept.size >= 2) kept else emptyList()
    }

    private fun trimRegion(
        rect: IntRect,
        gutterMask: BooleanArray,
        pageW: Int,
        pageH: Int,
        bubbles: List<DetectedBubble>,
    ): IntRect {
        var top = rect.top
        var bottom = rect.bottom
        var left = rect.left
        var right = rect.right

        val normX0 = left.toFloat() / pageW
        val normX1 = right.toFloat() / pageW

        while (bottom - top > 6) {
            val normY = (top + 0.5f) / pageH
            if (horizontalCutSlicesBubble(normY, normX0, normX1, bubbles)) break
            if (rowGutterFraction(gutterMask, pageW, top, left, right) < TRIM_SPAN_RATIO) break
            top++
        }

        while (bottom - top > 6) {
            val normY = (bottom - 0.5f) / pageH
            if (horizontalCutSlicesBubble(normY, normX0, normX1, bubbles)) break
            if (rowGutterFraction(gutterMask, pageW, bottom - 1, left, right) < TRIM_SPAN_RATIO) break
            bottom--
        }

        val normY0 = top.toFloat() / pageH
        val normY1 = bottom.toFloat() / pageH

        while (right - left > 6) {
            val normX = (left + 0.5f) / pageW
            if (verticalCutSlicesBubble(normX, normY0, normY1, bubbles)) break
            if (colGutterFraction(gutterMask, pageW, left, top, bottom) < TRIM_SPAN_RATIO) break
            left++
        }

        while (right - left > 6) {
            val normX = (right - 0.5f) / pageW
            if (verticalCutSlicesBubble(normX, normY0, normY1, bubbles)) break
            if (colGutterFraction(gutterMask, pageW, right - 1, top, bottom) < TRIM_SPAN_RATIO) break
            right--
        }

        return IntRect(left, top, right, bottom)
    }

    private fun isValidSubPanel(
        rect: IntRect,
        gutterMask: BooleanArray,
        pageW: Int,
        pageH: Int,
        bubbles: List<DetectedBubble>,
    ): Boolean {
        val wFrac = rect.width.toFloat() / pageW
        val hFrac = rect.height.toFloat() / pageH
        val panel = rect.toNormalizedPanel(pageW, pageH)
        val hasBubble = bubbles.any { bubble ->
            val cx = (bubble.normLeft + bubble.normRight) * 0.5f
            val cy = (bubble.normTop + bubble.normBottom) * 0.5f
            cx in panel.normLeft..panel.normRight && cy in panel.normTop..panel.normBottom
        }
        val minW = if (hasBubble) MIN_PANEL_WITH_BUBBLE_WIDTH_FRAC else MIN_PANEL_WIDTH_FRAC
        val minH = if (hasBubble) MIN_PANEL_WITH_BUBBLE_HEIGHT_FRAC else MIN_PANEL_HEIGHT_FRAC
        if (wFrac < minW || hFrac < minH) {
            return false
        }

        val stepX = max(1, rect.width / 24)
        val stepY = max(1, rect.height / 24)
        var total = 0
        var nonGutter = 0
        var y = rect.top
        while (y < rect.bottom) {
            val rowOff = y * pageW
            var x = rect.left
            while (x < rect.right) {
                total++
                if (!gutterMask[rowOff + x]) {
                    nonGutter++
                }
                x += stepX
            }
            y += stepY
        }
        return total != 0 && nonGutter.toFloat() / total.toFloat() >= 0.08f
    }

    private fun estimateGutterStyle(
        pixels: IntArray,
        width: Int,
        height: Int,
    ): GutterStyle {
        val strip = max(2, min(width, height) / 40)
        val bucketCounts = IntArray(4096)
        val maxSamples = min(
            width.toLong() * height.toLong(),
            2L * width.toLong() * strip.toLong() + 2L * height.toLong() * strip.toLong(),
        ).toInt()
        val sampledIndices = IntArray(maxSamples)
        var sampledCount = 0

        fun record(idx: Int) {
            sampledIndices[sampledCount++] = idx
            val c = pixels[idx]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val bucket = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            bucketCounts[bucket]++
        }

        for (y in 0 until strip) {
            val off = y * width
            for (x in 0 until width) {
                record(off + x)
            }
        }
        for (y in (height - strip).coerceAtLeast(strip) until height) {
            val off = y * width
            for (x in 0 until width) {
                record(off + x)
            }
        }
        for (y in strip until (height - strip).coerceAtLeast(strip)) {
            val off = y * width
            for (x in 0 until strip) {
                record(off + x)
            }
            for (x in (width - strip).coerceAtLeast(strip) until width) {
                record(off + x)
            }
        }

        if (sampledCount == 0) {
            return GutterStyle(false, 255, 255, 255)
        }

        var bestBucket = 0
        var bestCount = -1
        for (b in bucketCounts.indices) {
            if (bucketCounts[b] > bestCount) {
                bestCount = bucketCounts[b]
                bestBucket = b
            }
        }

        val modeR = ((bestBucket shr 8) and 15) * 16 + 8
        val modeG = ((bestBucket shr 4) and 15) * 16 + 8
        val modeB = (bestBucket and 15) * 16 + 8

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var matchCount = 0
        for (i in 0 until sampledCount) {
            val idx = sampledIndices[i]
            val c = pixels[idx]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val diff = max(abs(r - modeR), max(abs(g - modeG), abs(b - modeB)))
            if (diff <= 34) {
                sumR += r
                sumG += g
                sumB += b
                matchCount++
            }
        }

        val dominance = matchCount.toFloat() / sampledCount
        if (matchCount <= 0 || dominance < 0.35f) {
            return GutterStyle(false, 255, 255, 255)
        }

        val bgR = (sumR / matchCount).toInt()
        val bgG = (sumG / matchCount).toInt()
        val bgB = (sumB / matchCount).toInt()
        val maxC = max(bgR, max(bgG, bgB))
        val minC = min(bgR, min(bgG, bgB))
        val saturation = maxC - minC
        val bgLuma = (bgR * 77 + bgG * 150 + bgB * 29) shr 8
        val isRealisticGutterColor = (bgLuma >= 185 && saturation <= 42) || (bgLuma <= 55 && saturation <= 32)
        if (!isRealisticGutterColor) {
            return GutterStyle(false, 255, 255, 255)
        }

        val stepX = max(1, width / 32)
        val stepY = max(1, height / 32)
        var interiorTotal = 0
        var interiorBg = 0
        var y = strip
        while (y < height - strip) {
            val off = y * width
            var x = strip
            while (x < width - strip) {
                interiorTotal++
                val c = pixels[off + x]
                val diff = max(
                    abs(((c shr 16) and 0xFF) - bgR),
                    max(abs(((c shr 8) and 0xFF) - bgG), abs((c and 0xFF) - bgB)),
                )
                if (diff <= BORDER_GUTTER_COLOR_TOLERANCE) {
                    interiorBg++
                }
                x += stepX
            }
            y += stepY
        }

        if (interiorTotal > 0 && interiorBg.toFloat() / interiorTotal > 0.78f) {
            return GutterStyle(false, 255, 255, 255)
        }
        return GutterStyle(true, bgR, bgG, bgB)
    }

    private fun buildRawGutterMask(
        pixels: IntArray,
        width: Int,
        height: Int,
        style: GutterStyle,
    ): BooleanArray {
        val total = width * height
        val mask = BooleanArray(total)
        if (style.hasOuterGutter) {
            val bgR = style.bgR
            val bgG = style.bgG
            val bgB = style.bgB
            for (i in 0 until total) {
                val c = pixels[i]
                val diff = max(
                    abs(((c shr 16) and 0xFF) - bgR),
                    max(abs(((c shr 8) and 0xFF) - bgG), abs((c and 0xFF) - bgB)),
                )
                mask[i] = diff <= BORDER_GUTTER_COLOR_TOLERANCE
            }
        } else {
            for (i in 0 until total) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val minC = min(r, min(g, b))
                val maxC = max(r, max(g, b))
                mask[i] = minC >= 228 && maxC - minC <= 24
            }
        }
        return mask
    }

    private fun buildBubbleMask(
        width: Int,
        height: Int,
        bubbles: List<DetectedBubble>,
    ): BooleanArray {
        val mask = BooleanArray(width * height)
        for (bubble in bubbles) {
            val x0 = (bubble.normLeft * width).toInt().coerceIn(0, width)
            val x1 = (bubble.normRight * width).roundToInt().coerceIn(0, width)
            val y0 = (bubble.normTop * height).toInt().coerceIn(0, height)
            val y1 = (bubble.normBottom * height).roundToInt().coerceIn(0, height)
            for (y in y0 until y1) {
                val rowOff = y * width
                for (x in x0 until x1) {
                    mask[rowOff + x] = true
                }
            }
        }
        return mask
    }

    private fun computeLumaArray(pixels: IntArray, width: Int, height: Int): IntArray {
        val total = width * height
        val out = IntArray(total)
        for (i in 0 until total) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            out[i] = (r * 77 + g * 150 + b * 29) shr 8
        }
        return out
    }

    private fun rowGutterFraction(
        mask: BooleanArray,
        pageW: Int,
        y: Int,
        left: Int,
        right: Int,
    ): Float {
        val len = (right - left).coerceAtLeast(1)
        val off = y * pageW
        var count = 0
        for (x in left until right) {
            if (mask[off + x]) {
                count++
            }
        }
        return count.toFloat() / len
    }

    private fun colGutterFraction(
        mask: BooleanArray,
        pageW: Int,
        x: Int,
        top: Int,
        bottom: Int,
    ): Float {
        val len = (bottom - top).coerceAtLeast(1)
        var count = 0
        for (y in top until bottom) {
            if (mask[y * pageW + x]) {
                count++
            }
        }
        return count.toFloat() / len
    }

    private fun hasBrightArtworkOnRow(
        luma: IntArray,
        pageW: Int,
        left: Int,
        right: Int,
        y: Int,
    ): Boolean {
        val len = (right - left).coerceAtLeast(1)
        val off = y * pageW
        var bright = 0
        for (x in left until right) {
            if (luma[off + x] >= 75) {
                bright++
            }
        }
        return bright.toFloat() / len.toFloat() >= 0.3f
    }

    private fun hasBrightArtworkOnCol(
        luma: IntArray,
        pageW: Int,
        top: Int,
        bottom: Int,
        x: Int,
    ): Boolean {
        val len = (bottom - top).coerceAtLeast(1)
        var bright = 0
        for (y in top until bottom) {
            if (luma[y * pageW + x] >= 75) {
                bright++
            }
        }
        return bright.toFloat() / len.toFloat() >= 0.3f
    }

    private fun extractContiguousBands(
        flags: BooleanArray,
        minLength: Int,
    ): List<Pair<Int, Int>> {
        val bands = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i < flags.size) {
            if (!flags[i]) {
                i++
            } else {
                val start = i
                while (i < flags.size && flags[i]) {
                    i++
                }
                if (i - start >= minLength) {
                    bands.add(start to i)
                }
            }
        }
        return bands
    }

    private fun horizontalCutSlicesBubble(
        normY: Float,
        normX0: Float,
        normX1: Float,
        bubbles: List<DetectedBubble>,
    ): Boolean {
        for (b in bubbles) {
            if (b.normRight > normX0 && b.normLeft < normX1) {
                val h = (b.normBottom - b.normTop).coerceAtLeast(1e-4f)
                val safeTop = b.normTop + h * BUBBLE_CUT_PROTECT_INSET
                val safeBottom = b.normBottom - h * BUBBLE_CUT_PROTECT_INSET
                if (normY in safeTop..safeBottom) {
                    return true
                }
            }
        }
        return false
    }

    private fun verticalCutSlicesBubble(
        normX: Float,
        normY0: Float,
        normY1: Float,
        bubbles: List<DetectedBubble>,
    ): Boolean {
        for (b in bubbles) {
            if (b.normBottom > normY0 && b.normTop < normY1) {
                val w = (b.normRight - b.normLeft).coerceAtLeast(1e-4f)
                val safeLeft = b.normLeft + w * BUBBLE_CUT_PROTECT_INSET
                val safeRight = b.normRight - w * BUBBLE_CUT_PROTECT_INSET
                if (normX in safeLeft..safeRight) {
                    return true
                }
            }
        }
        return false
    }

    private fun IntRect.toNormalizedPanel(pageW: Int, pageH: Int): ComicPanel {
        return ComicPanel(
            normLeft = (left.toFloat() / pageW).coerceIn(0f, 1f),
            normTop = (top.toFloat() / pageH).coerceIn(0f, 1f),
            normRight = (right.toFloat() / pageW).coerceIn(0f, 1f),
            normBottom = (bottom.toFloat() / pageH).coerceIn(0f, 1f),
        )
    }
}
