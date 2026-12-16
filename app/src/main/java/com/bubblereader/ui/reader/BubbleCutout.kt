package com.bubblereader.ui.reader

import android.graphics.Bitmap

data class BubbleCutout(
    val cutoutBitmap: Bitmap,
    val shadowBitmap: Bitmap?,
    val isMasked: Boolean,
    val shadowPadXRatio: Float = 0f,
    val shadowPadYRatio: Float = 0f,
)
