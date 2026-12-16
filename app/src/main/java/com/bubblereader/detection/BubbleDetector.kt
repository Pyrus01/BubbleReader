package com.bubblereader.detection

import android.graphics.Bitmap

interface BubbleDetector : AutoCloseable {
    val engineName: String

    fun detect(bitmap: Bitmap): List<DetectedBubble>
}
