package com.bubblereader.ui.library

import com.bubblereader.data.db.ComicEntity

data class RunIssueItem(
    val comic: ComicEntity,
    val parsed: ParsedComicRun
)
