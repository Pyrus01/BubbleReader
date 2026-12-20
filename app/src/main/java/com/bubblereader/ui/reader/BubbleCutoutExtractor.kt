package com.bubblereader.ui.reader

import android.graphics.Bitmap
import com.bubblereader.data.db.BubbleEntity
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object BubbleCutoutExtractor {
    private const val MAX_MASK_WORK_DIM: Int = 480
    private const val MAX_SHADOW_MASK_DIM: Int = 180

    private data class ContourShadow(
        val bitmap: Bitmap,
        val padXRatio: Float,
        val padYRatio: Float,
    )

    fun extract(pageBitmap: Bitmap, bubble: BubbleEntity): BubbleCutout? {
        val rawCrop = PageBitmapCache.cropBubble(pageBitmap, bubble) ?: return null
        var result: BubbleCutout? = null
        return try {
            extractFromCrop(rawCrop).also { result = it }
        } finally {
            if (rawCrop !== pageBitmap && rawCrop !== result?.cutoutBitmap && !rawCrop.isRecycled) {
                rawCrop.recycle()
            }
        }
    }

    fun extractFromCrop(cropBitmap: Bitmap): BubbleCutout {
        if (cropBitmap.isRecycled || cropBitmap.width < 12 || cropBitmap.height < 12) {
            return BubbleCutout(cropBitmap, null, isMasked = false)
        }
        val fullW = cropBitmap.width
        val fullH = cropBitmap.height
        val maxDim = max(fullW, fullH)
        val needsScale = maxDim > MAX_MASK_WORK_DIM
        val workBitmap = if (needsScale) {
            val scale = MAX_MASK_WORK_DIM.toFloat() / maxDim.toFloat()
            Bitmap.createScaledBitmap(
                cropBitmap,
                (fullW * scale).roundToInt().coerceAtLeast(12),
                (fullH * scale).roundToInt().coerceAtLeast(12),
                true,
            )
        } else {
            cropBitmap
        }
        val workW = workBitmap.width
        val workH = workBitmap.height
        val workPixels = IntArray(workW * workH)
        workBitmap.getPixels(workPixels, 0, workW, 0, 0, workW, workH)
        if (workBitmap !== cropBitmap && !workBitmap.isRecycled) {
            workBitmap.recycle()
        }

        val maskResult = computeMaskFromPixels(workPixels, workW, workH)
        if (!maskResult.isMasked) {
            return BubbleCutout(cropBitmap, null, isMasked = false)
        }

        val fullPixels = if (!needsScale) {
            workPixels
        } else {
            IntArray(fullW * fullH).also {
                cropBitmap.getPixels(it, 0, fullW, 0, 0, fullW, fullH)
            }
        }
        val outPixels = IntArray(fullW * fullH)
        if (!needsScale) {
            for (i in outPixels.indices) {
                val a = maskResult.alphaMask[i]
                outPixels[i] = if (a != 0) {
                    (a shl 24) or (maskResult.decontaminatedRgb[i] and 0x00FFFFFF)
                } else {
                    0
                }
            }
        } else {
            val xRatio = (workW - 1).toFloat() / (fullW - 1).coerceAtLeast(1).toFloat()
            val yRatio = (workH - 1).toFloat() / (fullH - 1).coerceAtLeast(1).toFloat()
            for (y in 0 until fullH) {
                val fy = y * yRatio
                val y0 = fy.toInt().coerceIn(0, workH - 1)
                val y1 = (y0 + 1).coerceAtMost(workH - 1)
                val wy = fy - y0
                val row0 = y0 * workW
                val row1 = y1 * workW
                val outRow = y * fullW
                for (x in 0 until fullW) {
                    val fx = x * xRatio
                    val x0 = fx.toInt().coerceIn(0, workW - 1)
                    val x1 = (x0 + 1).coerceAtMost(workW - 1)
                    val wx = fx - x0
                    val a00 = maskResult.alphaMask[row0 + x0]
                    val a10 = maskResult.alphaMask[row0 + x1]
                    val a01 = maskResult.alphaMask[row1 + x0]
                    val a11 = maskResult.alphaMask[row1 + x1]
                    val top = a00 + (a10 - a00) * wx
                    val bot = a01 + (a11 - a01) * wx
                    val a = (top + (bot - top) * wy).roundToInt().coerceIn(0, 255)
                    outPixels[outRow + x] = if (a == 0) {
                        0
                    } else {
                        val rgb = if (a < 250) {
                            val nx = fx.roundToInt().coerceIn(0, workW - 1)
                            val ny = fy.roundToInt().coerceIn(0, workH - 1)
                            maskResult.decontaminatedRgb[ny * workW + nx] and 0x00FFFFFF
                        } else {
                            fullPixels[outRow + x] and 0x00FFFFFF
                        }
                        (a shl 24) or rgb
                    }
                }
            }
        }

        val cutoutBitmap = Bitmap.createBitmap(fullW, fullH, Bitmap.Config.ARGB_8888)
        cutoutBitmap.setPixels(outPixels, 0, fullW, 0, 0, fullW, fullH)
        val shadowResult = buildContourShadow(maskResult.alphaMask, workW, workH)
        return BubbleCutout(
            cutoutBitmap = cutoutBitmap,
            shadowBitmap = shadowResult.bitmap,
            isMasked = true,
            shadowPadXRatio = shadowResult.padXRatio,
            shadowPadYRatio = shadowResult.padYRatio,
        )
    }

    fun computeMaskFromPixels(pixels: IntArray, width: Int, height: Int): BubbleMaskResult {
        val n = width * height
        if (width < 12 || height < 12 || pixels.size < n) {
            return unmaskedResult(pixels, width, height)
        }
        val rArr = IntArray(n)
        val gArr = IntArray(n)
        val bArr = IntArray(n)
        val luma = IntArray(n)
        val sat = IntArray(n)
        for (i in 0 until n) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            rArr[i] = r
            gArr[i] = g
            bArr[i] = b
            luma[i] = (r * 299 + g * 587 + b * 114) / 1000
            sat[i] = max(r, max(g, b)) - min(r, min(g, b))
        }

        val cx0 = (width * 0.2f).toInt().coerceIn(0, width - 1)
        val cx1 = (width * 0.8f).toInt().coerceIn(cx0 + 1, width)
        val cy0 = (height * 0.2f).toInt().coerceIn(0, height - 1)
        val cy1 = (height * 0.8f).toInt().coerceIn(cy0 + 1, height)
        val coreCount = (cx1 - cx0) * (cy1 - cy0)
        val binCounts = IntArray(4096)
        val coreIndices = IntArray(coreCount)
        var cIdx = 0
        for (y in cy0 until cy1) {
            val row = y * width
            for (x in cx0 until cx1) {
                val idx = row + x
                val key = ((rArr[idx] ushr 4) shl 8) or ((gArr[idx] ushr 4) shl 4) or (bArr[idx] ushr 4)
                binCounts[key] = binCounts[key] + 1
                coreIndices[cIdx++] = idx
            }
        }

        var bestBinCount = -1
        var bestBin = 0
        for (k in binCounts.indices) {
            if (binCounts[k] > bestBinCount) {
                bestBinCount = binCounts[k]
                bestBin = k
            }
        }
        val peakR = (bestBin ushr 8) and 0xF
        val peakG = (bestBin ushr 4) and 0xF
        val peakB = bestBin and 0xF

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        val clusterPts = IntArray(coreCount)
        var clusterSize = 0
        for (i in 0 until coreCount) {
            val idx = coreIndices[i]
            if (abs((rArr[idx] ushr 4) - peakR) <= 1 &&
                abs((gArr[idx] ushr 4) - peakG) <= 1 &&
                abs((bArr[idx] ushr 4) - peakB) <= 1
            ) {
                sumR += rArr[idx].toLong()
                sumG += gArr[idx].toLong()
                sumB += bArr[idx].toLong()
                clusterPts[clusterSize++] = idx
            }
        }
        if (clusterSize < (coreCount * 0.22f).toInt()) {
            return unmaskedResult(pixels, width, height)
        }

        val fillR = (sumR / clusterSize.toLong()).toInt()
        val fillG = (sumG / clusterSize.toLong()).toInt()
        val fillB = (sumB / clusterSize.toLong()).toInt()
        val fillLuma = (fillR * 299 + fillG * 587 + fillB * 114) / 1000
        val fillSat = max(fillR, max(fillG, fillB)) - min(fillR, min(fillG, fillB))
        val isDarkBubble = fillLuma < 85
        val isNeutralBubble = fillSat <= 26

        var spreadSum = 0.0
        for (i in 0 until clusterSize) {
            val idx = clusterPts[i]
            val dr = (rArr[idx] - fillR).toDouble()
            val dg = (gArr[idx] - fillG).toDouble()
            val db = (bArr[idx] - fillB).toDouble()
            spreadSum += sqrt(dr * 0.3 * dr + dg * 0.59 * dg + db * 0.11 * db)
        }
        val avgSpread = spreadSum / clusterSize.coerceAtLeast(1).toDouble()
        val colorTol = (2.0 * avgSpread + 20.0).coerceIn(24.0, 44.0)
        val colorTolSq10 = (colorTol * colorTol * 10.0).toInt()
        val maxSatForNeutral = fillSat + 24

        val isFill = BooleanArray(n)
        for (i in 0 until n) {
            if (!isNeutralBubble || sat[i] <= maxSatForNeutral) {
                val dr = rArr[i] - fillR
                val dg = gArr[i] - fillG
                val db = bArr[i] - fillB
                val d2 = dr * 3 * dr + dg * 6 * dg + db * db
                if (d2 <= colorTolSq10) {
                    isFill[i] = true
                }
            }
        }

        val compId = IntArray(n) { -1 }
        val queue = IntArray(n)
        val compCoreHits = ArrayList<Int>(16)
        var nextCid = 0
        for (i in 0 until coreCount) {
            val start = coreIndices[i]
            if (!isFill[start] || compId[start] != -1) continue
            val cid = nextCid++
            var head = 0
            var tail = 0
            queue[tail++] = start
            compId[start] = cid
            var coreHits = 0
            while (head < tail) {
                val u = queue[head++]
                val ux = u % width
                val uy = u / width
                if (ux in cx0 until cx1 && uy in cy0 until cy1) {
                    coreHits++
                }
                if (ux > 0) {
                    val left = u - 1
                    if (isFill[left] && compId[left] == -1) {
                        compId[left] = cid
                        queue[tail++] = left
                    }
                }
                if (ux + 1 < width) {
                    val right = u + 1
                    if (isFill[right] && compId[right] == -1) {
                        compId[right] = cid
                        queue[tail++] = right
                    }
                }
                if (uy > 0) {
                    val up = u - width
                    if (isFill[up] && compId[up] == -1) {
                        compId[up] = cid
                        queue[tail++] = up
                    }
                }
                if (uy + 1 < height) {
                    val down = u + width
                    if (isFill[down] && compId[down] == -1) {
                        compId[down] = cid
                        queue[tail++] = down
                    }
                }
            }
            compCoreHits.add(coreHits)
        }

        if (compCoreHits.isEmpty()) {
            return unmaskedResult(pixels, width, height)
        }
        var primaryCid = 0
        var primaryHits = compCoreHits[0]
        for (c in 1 until compCoreHits.size) {
            if (compCoreHits[c] > primaryHits) {
                primaryHits = compCoreHits[c]
                primaryCid = c
            }
        }
        val secondaryThreshold = max(16, (primaryHits * 0.08f).toInt())
        val keepComp = BooleanArray(compCoreHits.size)
        keepComp[primaryCid] = true
        for (c in compCoreHits.indices) {
            if (compCoreHits[c] >= secondaryThreshold) {
                keepComp[c] = true
            }
        }

        val interior = BooleanArray(n)
        for (i in 0 until n) {
            val cid = compId[i]
            if (cid >= 0 && keepComp[cid]) {
                interior[i] = true
            }
        }

        var cornerHits = 0
        if (interior[0]) cornerHits++
        if (interior[width - 1]) cornerHits++
        if (interior[(height - 1) * width]) cornerHits++
        if (interior[n - 1]) cornerHits++

        var borderHits = 0
        val borderTotal = width * 2 + height * 2
        for (x in 0 until width) {
            if (interior[x]) borderHits++
            if (interior[(height - 1) * width + x]) borderHits++
        }
        for (y in 0 until height) {
            if (interior[y * width]) borderHits++
            if (interior[y * width + (width - 1)]) borderHits++
        }
        if (cornerHits >= 3 && borderHits.toFloat() / borderTotal.toFloat() > 0.72f) {
            return unmaskedResult(pixels, width, height)
        }

        val exterior = BooleanArray(n)
        var tail = 0
        for (x in 0 until width) {
            val topIdx = x
            if (!interior[topIdx] && !exterior[topIdx]) {
                exterior[topIdx] = true
                queue[tail++] = topIdx
            }
            val botIdx = (height - 1) * width + x
            if (!interior[botIdx] && !exterior[botIdx]) {
                exterior[botIdx] = true
                queue[tail++] = botIdx
            }
        }
        for (y in 0 until height) {
            val leftIdx = y * width
            if (!interior[leftIdx] && !exterior[leftIdx]) {
                exterior[leftIdx] = true
                queue[tail++] = leftIdx
            }
            val rightIdx = y * width + (width - 1)
            if (!interior[rightIdx] && !exterior[rightIdx]) {
                exterior[rightIdx] = true
                queue[tail++] = rightIdx
            }
        }
        var head = 0
        while (head < tail) {
            val u = queue[head++]
            val ux = u % width
            val uy = u / width
            if (ux > 0) {
                val left = u - 1
                if (!interior[left] && !exterior[left]) {
                    exterior[left] = true
                    queue[tail++] = left
                }
            }
            if (ux + 1 < width) {
                val right = u + 1
                if (!interior[right] && !exterior[right]) {
                    exterior[right] = true
                    queue[tail++] = right
                }
            }
            if (uy > 0) {
                val up = u - width
                if (!interior[up] && !exterior[up]) {
                    exterior[up] = true
                    queue[tail++] = up
                }
            }
            if (uy + 1 < height) {
                val down = u + width
                if (!interior[down] && !exterior[down]) {
                    exterior[down] = true
                    queue[tail++] = down
                }
            }
        }

        val filled = BooleanArray(n) { !exterior[it] }
        val maxOutlinePx = (min(width, height) * 0.02f).roundToInt().coerceIn(2, 6)
        val maxTipReach = maxOutlinePx + 3
        val outlineMask = filled.copyOf()
        val distMap = IntArray(n) { -1 }
        tail = 0
        for (i in 0 until n) {
            if (filled[i]) {
                distMap[i] = 0
                val ux = i % width
                val uy = i / width
                val isBoundary = (ux > 0 && !filled[i - 1]) ||
                    (ux + 1 < width && !filled[i + 1]) ||
                    (uy > 0 && !filled[i - width]) ||
                    (uy + 1 < height && !filled[i + width])
                if (isBoundary) {
                    queue[tail++] = i
                }
            }
        }

        val darkInkThreshold = min(115, fillLuma - 65)
        val brightInkThreshold = max(165, fillLuma + 75)
        head = 0
        while (head < tail) {
            val u = queue[head++]
            val nextDist = distMap[u] + 1
            if (nextDist > maxTipReach) continue
            val ux = u % width
            val uy = u / width
            for (dir in 0 until 4) {
                val nx = when (dir) {
                    0 -> ux - 1
                    1 -> ux + 1
                    else -> ux
                }
                val ny = when (dir) {
                    2 -> uy - 1
                    3 -> uy + 1
                    else -> uy
                }
                if (nx < 0 || nx >= width || ny < 0 || ny >= height) continue
                val v = ny * width + nx
                if (distMap[v] != -1) continue
                val pxL = luma[v]
                val pxS = sat[v]
                val matchesOutline = if (isDarkBubble) {
                    nextDist <= maxOutlinePx && pxL > brightInkThreshold && pxS < 55
                } else if (nextDist <= maxOutlinePx) {
                    pxL < darkInkThreshold && pxS < 46
                } else {
                    if (pxL < 78 && pxS < 42) {
                        var nonDarkNeighbors = 0
                        if (nx > 0 && luma[v - 1] > 110) nonDarkNeighbors++
                        if (nx + 1 < width && luma[v + 1] > 110) nonDarkNeighbors++
                        if (ny > 0 && luma[v - width] > 110) nonDarkNeighbors++
                        if (ny + 1 < height && luma[v + width] > 110) nonDarkNeighbors++
                        nonDarkNeighbors >= 2
                    } else {
                        false
                    }
                }
                if (matchesOutline) {
                    distMap[v] = nextDist
                    outlineMask[v] = true
                    queue[tail++] = v
                }
            }
        }

        val dilated = BooleanArray(n)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val idx = row + x
                if (outlineMask[idx]) {
                    dilated[idx] = true
                    if (x > 0) dilated[idx - 1] = true
                    if (x + 1 < width) dilated[idx + 1] = true
                    if (y > 0) dilated[idx - width] = true
                    if (y + 1 < height) dilated[idx + width] = true
                }
            }
        }
        val closed = BooleanArray(n)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val idx = row + x
                val c = dilated[idx]
                val l = if (x > 0) dilated[idx - 1] else c
                val r = if (x + 1 < width) dilated[idx + 1] else c
                val t = if (y > 0) dilated[idx - width] else c
                val b = if (y + 1 < height) dilated[idx + width] else c
                closed[idx] = c && l && r && t && b
            }
        }

        val finalBinary = BooleanArray(n)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val idx = row + x
                if (filled[idx] || (outlineMask[idx] && distMap[idx] in 0..2)) {
                    finalBinary[idx] = true
                } else if (closed[idx]) {
                    var cnt = 0
                    for (dy in -1..1) {
                        val yy = y + dy
                        if (yy < 0 || yy >= height) continue
                        val rr = yy * width
                        for (dx in -1..1) {
                            val xx = x + dx
                            if (xx in 0 until width && closed[rr + xx]) {
                                cnt++
                            }
                        }
                    }
                    if (cnt >= 5) {
                        finalBinary[idx] = true
                    }
                }
            }
        }

        var minX = width
        var maxX = -1
        var minY = height
        var maxY = -1
        var maskArea = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (finalBinary[row + x]) {
                    maskArea++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        val coverage = maskArea.toFloat() / n.toFloat()
        if (coverage < 0.16f || coverage > 0.94f) {
            return unmaskedResult(pixels, width, height)
        }
        val bboxWRatio = (maxX - minX + 1).toFloat() / width.toFloat()
        val bboxHRatio = (maxY - minY + 1).toFloat() / height.toFloat()
        if (bboxWRatio < 0.45f || bboxHRatio < 0.38f) {
            return unmaskedResult(pixels, width, height)
        }

        val ix0 = (width * 0.28f).toInt().coerceIn(0, width - 1)
        val ix1 = (width * 0.72f).toInt().coerceIn(ix0 + 1, width)
        val iy0 = (height * 0.28f).toInt().coerceIn(0, height - 1)
        val iy1 = (height * 0.72f).toInt().coerceIn(iy0 + 1, height)
        val innerTotal = (iy1 - iy0) * (ix1 - ix0)
        var innerHits = 0
        for (y in iy0 until iy1) {
            val row = y * width
            for (x in ix0 until ix1) {
                if (finalBinary[row + x]) {
                    innerHits++
                }
            }
        }
        val coreCov = innerHits.toFloat() / innerTotal.coerceAtLeast(1).toFloat()
        if (coreCov < 0.55f) {
            return unmaskedResult(pixels, width, height)
        }

        val visited = BooleanArray(n)
        var largestCompArea = 0
        for (start in 0 until n) {
            if (!finalBinary[start] || visited[start]) continue
            var cHead = 0
            var cTail = 0
            queue[cTail++] = start
            visited[start] = true
            while (cHead < cTail) {
                val u = queue[cHead++]
                val ux = u % width
                val uy = u / width
                if (ux > 0) {
                    val left = u - 1
                    if (finalBinary[left] && !visited[left]) {
                        visited[left] = true
                        queue[cTail++] = left
                    }
                }
                if (ux + 1 < width) {
                    val right = u + 1
                    if (finalBinary[right] && !visited[right]) {
                        visited[right] = true
                        queue[cTail++] = right
                    }
                }
                if (uy > 0) {
                    val up = u - width
                    if (finalBinary[up] && !visited[up]) {
                        visited[up] = true
                        queue[cTail++] = up
                    }
                }
                if (uy + 1 < height) {
                    val down = u + width
                    if (finalBinary[down] && !visited[down]) {
                        visited[down] = true
                        queue[cTail++] = down
                    }
                }
            }
            if (cTail > largestCompArea) {
                largestCompArea = cTail
            }
        }
        val cohesion = largestCompArea.toFloat() / maskArea.coerceAtLeast(1).toFloat()
        if (cohesion < 0.78f) {
            return unmaskedResult(pixels, width, height)
        }

        val alphaMask = IntArray(n)
        val decontaminatedRgb = pixels.copyOf()
        for (y in 0 until height) {
            val ym = max(0, y - 1) * width
            val y0 = y * width
            val yp = min(height - 1, y + 1) * width
            for (x in 0 until width) {
                val xm = max(0, x - 1)
                val xp = min(width - 1, x + 1)
                val sum = (if (finalBinary[ym + xm]) 255 else 0) +
                    (if (finalBinary[ym + x]) 255 else 0) * 2 +
                    (if (finalBinary[ym + xp]) 255 else 0) +
                    (if (finalBinary[y0 + xm]) 255 else 0) * 2 +
                    (if (finalBinary[y0 + x]) 255 else 0) * 4 +
                    (if (finalBinary[y0 + xp]) 255 else 0) * 2 +
                    (if (finalBinary[yp + xm]) 255 else 0) +
                    (if (finalBinary[yp + x]) 255 else 0) * 2 +
                    (if (finalBinary[yp + xp]) 255 else 0)
                val blurred = sum / 16
                val aa = when {
                    blurred < 36 -> 0
                    blurred > 224 -> 255
                    else -> ((blurred - 36) * 255) / 188
                }
                val idx = y0 + x
                alphaMask[idx] = aa
                if (aa > 0 && !finalBinary[idx]) {
                    var nr = 0
                    var ng = 0
                    var nb = 0
                    var count = 0
                    for (dy in -1..1) {
                        val yy = y + dy
                        if (yy < 0 || yy >= height) continue
                        val rr = yy * width
                        for (dx in -1..1) {
                            val xx = x + dx
                            if (xx in 0 until width) {
                                val nIdx = rr + xx
                                if (finalBinary[nIdx]) {
                                    nr += rArr[nIdx]
                                    ng += gArr[nIdx]
                                    nb += bArr[nIdx]
                                    count++
                                }
                            }
                        }
                    }
                    if (count > 0) {
                        decontaminatedRgb[idx] = ((nr / count) shl 16) or ((ng / count) shl 8) or (nb / count)
                    }
                }
            }
        }

        return BubbleMaskResult(
            alphaMask = alphaMask,
            decontaminatedRgb = decontaminatedRgb,
            width = width,
            height = height,
            isMasked = true,
            coverage = coverage,
        )
    }

    private fun buildContourShadow(alphaMask: IntArray, maskW: Int, maskH: Int): ContourShadow {
        val scale = min(1f, MAX_SHADOW_MASK_DIM.toFloat() / max(maskW, maskH).toFloat())
        val scaledW = (maskW * scale).roundToInt().coerceAtLeast(16)
        val scaledH = (maskH * scale).roundToInt().coerceAtLeast(16)
        val baseDim = sqrt((scaledW * scaledH).toDouble()).toFloat().coerceIn(64f, 180f)
        val ambientRadius = (0.088f * baseDim).roundToInt().coerceIn(5, 14)
        val ambientOffsetY = (0.055f * baseDim).roundToInt().coerceIn(3, 9)
        val contactRadius = (0.032f * baseDim).roundToInt().coerceIn(2, 5)
        val contactOffsetY = (0.022f * baseDim).roundToInt().coerceIn(1, 4)
        val padPx = (ambientRadius * 3 + ambientOffsetY + 2).coerceAtLeast(18)
        val sw = scaledW + padPx * 2
        val sh = scaledH + padPx * 2
        val ambientBuf = IntArray(sw * sh)
        val contactBuf = IntArray(sw * sh)
        val xRatio = maskW.toFloat() / scaledW.toFloat()
        val yRatio = maskH.toFloat() / scaledH.toFloat()

        for (y in 0 until scaledH) {
            val srcY = (y * yRatio).toInt().coerceIn(0, maskH - 1)
            val srcRow = srcY * maskW
            val ambRow = (y + padPx + ambientOffsetY).coerceIn(0, sh - 1) * sw
            val conRow = (y + padPx + contactOffsetY).coerceIn(0, sh - 1) * sw
            for (x in 0 until scaledW) {
                val srcX = (x * xRatio).toInt().coerceIn(0, maskW - 1)
                val a = alphaMask[srcRow + srcX]
                if (a > 0) {
                    ambientBuf[ambRow + x + padPx] = a
                    contactBuf[conRow + x + padPx] = a
                }
            }
        }

        val scratch = IntArray(sw * sh)
        repeat(3) {
            boxBlurHorizontal(ambientBuf, scratch, sw, sh, ambientRadius)
            boxBlurVertical(scratch, ambientBuf, sw, sh, ambientRadius)
        }
        repeat(3) {
            boxBlurHorizontal(contactBuf, scratch, sw, sh, contactRadius)
            boxBlurVertical(scratch, contactBuf, sw, sh, contactRadius)
        }

        val shadowPixels = IntArray(sw * sh)
        for (i in shadowPixels.indices) {
            val combined = (ambientBuf[i] * 0.56f + contactBuf[i] * 0.44f).roundToInt().coerceIn(0, 255)
            shadowPixels[i] = if (combined > 0) combined shl 24 else 0
        }
        val bitmap = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(shadowPixels, 0, sw, 0, 0, sw, sh)
        return ContourShadow(
            bitmap = bitmap,
            padXRatio = padPx.toFloat() / scaledW.toFloat(),
            padYRatio = padPx.toFloat() / scaledH.toFloat(),
        )
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
        if (radius <= 0) {
            src.copyInto(dst)
            return
        }
        val window = radius * 2 + 1
        for (y in 0 until height) {
            val row = y * width
            var sum = src[row] * (radius + 1)
            for (x in 1..radius) {
                sum += src[row + min(x, width - 1)]
            }
            for (x in 0 until width) {
                dst[row + x] = sum / window
                val addIdx = min(x + radius + 1, width - 1)
                val remIdx = max(x - radius, 0)
                sum += src[row + addIdx] - src[row + remIdx]
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
        if (radius <= 0) {
            src.copyInto(dst)
            return
        }
        val window = radius * 2 + 1
        for (x in 0 until width) {
            var sum = src[x] * (radius + 1)
            for (y in 1..radius) {
                sum += src[min(y, height - 1) * width + x]
            }
            for (y in 0 until height) {
                dst[y * width + x] = sum / window
                val addRow = min(y + radius + 1, height - 1) * width
                val remRow = max(y - radius, 0) * width
                sum += src[addRow + x] - src[remRow + x]
            }
        }
    }

    private fun unmaskedResult(pixels: IntArray, width: Int, height: Int): BubbleMaskResult {
        val n = max(0, width * height)
        val alphaMask = IntArray(n) { 255 }
        val rgb = if (pixels.size >= n) pixels.copyOf(n) else IntArray(n)
        return BubbleMaskResult(
            alphaMask = alphaMask,
            decontaminatedRgb = rgb,
            width = width,
            height = height,
            isMasked = false,
            coverage = 1f,
        )
    }
}
