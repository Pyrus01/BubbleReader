package com.bubblereader.worker

data class BatchImportResult(
    val importedComicIds: List<Long>,
    val failedTitles: List<String>,
)
