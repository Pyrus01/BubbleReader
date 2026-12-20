package com.bubblereader.detection

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object YoloOutputParser {
    const val DEFAULT_CONF_THRESHOLD = 0.35f
    const val DEFAULT_IOU_THRESHOLD = 0.45f

    fun parse(
        flatOutput: FloatArray,
        dim1: Int,
        dim2: Int,
        spec: LetterboxSpec,
        confThreshold: Float = DEFAULT_CONF_THRESHOLD,
        iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
        paddingFraction: Float = LetterboxTransform.DEFAULT_PADDING_MARGIN,
        channelsFirstOverride: Boolean? = null,
    ): List<DetectedBubble> {
        if (dim1 <= 0 || dim2 <= 0 || flatOutput.size.toLong() < dim1.toLong() * dim2.toLong()) {
            return emptyList()
        }

        val channelsFirst = channelsFirstOverride ?: when {
            dim1 < 5 && dim2 >= 5 -> false
            dim2 < 5 && dim1 >= 5 -> true
            else -> dim1 < dim2
        }

        val numChannels = if (channelsFirst) dim1 else dim2
        val numProposals = if (channelsFirst) dim2 else dim1
        if (numChannels < 5) {
            return emptyList()
        }

        fun read(channel: Int, proposal: Int): Float {
            return if (channelsFirst) {
                flatOutput[channel * numProposals + proposal]
            } else {
                flatOutput[proposal * numChannels + channel]
            }
        }

        val passingIndices = ArrayList<Int>()
        val passingConfs = ArrayList<Float>()
        for (i in 0 until numProposals) {
            var bestConf = Float.NEGATIVE_INFINITY
            for (c in 4 until numChannels) {
                val score = read(c, i)
                if (score.isFinite() && score > bestConf) {
                    bestConf = score
                }
            }
            if (bestConf.isFinite() && bestConf >= confThreshold) {
                passingIndices.add(i)
                passingConfs.add(bestConf)
            }
        }
        if (passingIndices.isEmpty()) {
            return emptyList()
        }

        var maxCoord = 0f
        for (idx in passingIndices.indices) {
            val proposal = passingIndices[idx]
            for (c in 0 until 4) {
                val raw = read(c, proposal)
                if (raw.isFinite()) {
                    val v = abs(raw)
                    if (v > maxCoord) {
                        maxCoord = v
                    }
                }
            }
        }
        val coordScale = if (maxCoord <= 2.0f) spec.targetSize.toFloat() else 1.0f

        val candidates = ArrayList<DetectedBubble>(passingIndices.size)
        for (idx in passingIndices.indices) {
            val i = passingIndices[idx]
            val bestConf = passingConfs[idx]

            val rawCx = read(0, i)
            val rawCy = read(1, i)
            val rawBw = read(2, i)
            val rawBh = read(3, i)
            if (!rawCx.isFinite() || !rawCy.isFinite() || !rawBw.isFinite() || !rawBh.isFinite()) {
                continue
            }

            val cx = rawCx * coordScale
            val cy = rawCy * coordScale
            val bw = rawBw * coordScale
            val bh = rawBh * coordScale
            if (bw <= 1f || bh <= 1f) continue

            val leftPx = cx - bw / 2f
            val topPx = cy - bh / 2f
            val rightPx = cx + bw / 2f
            val bottomPx = cy + bh / 2f

            val unprojected = LetterboxTransform.unprojectBox(
                leftPx = leftPx,
                topPx = topPx,
                rightPx = rightPx,
                bottomPx = bottomPx,
                confidence = bestConf,
                spec = spec,
                paddingFraction = 0f,
            )
            if (unprojected != null && unprojected.width >= 0.01f && unprojected.height >= 0.01f) {
                candidates.add(unprojected)
            }
        }

        return nonMaxSuppression(candidates, iouThreshold).mapNotNull { box ->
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

    fun nonMaxSuppression(
        boxes: List<DetectedBubble>,
        iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
    ): List<DetectedBubble> {
        if (boxes.isEmpty()) return emptyList()
        val sorted = boxes.sortedByDescending { it.confidence }
        val selected = ArrayList<DetectedBubble>(sorted.size)
        val suppressed = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (suppressed[i]) continue
            val current = sorted[i]
            selected.add(current)
            for (j in i + 1 until sorted.size) {
                if (!suppressed[j] && computeIoU(current, sorted[j]) > iouThreshold) {
                    suppressed[j] = true
                }
            }
        }
        return selected
    }

    fun computeIoU(a: DetectedBubble, b: DetectedBubble): Float {
        val interLeft = max(a.normLeft, b.normLeft)
        val interTop = max(a.normTop, b.normTop)
        val interRight = min(a.normRight, b.normRight)
        val interBottom = min(a.normBottom, b.normBottom)
        if (interRight <= interLeft || interBottom <= interTop) {
            return 0f
        }
        val interArea = (interRight - interLeft) * (interBottom - interTop)
        val areaA = a.width * a.height
        val areaB = b.width * b.height
        val union = areaA + areaB - interArea
        return if (union > 0f) interArea / union else 0f
    }
}
