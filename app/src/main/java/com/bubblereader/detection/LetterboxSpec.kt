package com.bubblereader.detection

data class LetterboxSpec(
    val srcWidth: Int,
    val srcHeight: Int,
    val targetSize: Int,
    val scale: Float,
    val scaledWidth: Int,
    val scaledHeight: Int,
    val padX: Float,
    val padY: Float,
)
