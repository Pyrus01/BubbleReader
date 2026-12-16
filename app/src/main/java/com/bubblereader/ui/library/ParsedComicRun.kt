package com.bubblereader.ui.library

data class ParsedComicRun(
    val seriesTitle: String,
    val runKey: String,
    val issueNumber: Double,
    val rawIssueToken: String,
    val issueLabel: String
)
