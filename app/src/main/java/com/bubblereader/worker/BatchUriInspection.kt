package com.bubblereader.worker

data class BatchUriInspection(
    val validItems: List<PendingComicImport>,
    val skippedCount: Int,
)
