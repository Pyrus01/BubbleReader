package com.bubblereader.worker

import com.bubblereader.data.db.ComicEntity

data class QueueSummary(
    val activeComic: ComicEntity,
    val waitingCount: Int,
    val totalPendingCount: Int,
    val totalRemainingSeconds: Int,
)
