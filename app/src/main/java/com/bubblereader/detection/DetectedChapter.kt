package com.bubblereader.detection

import com.bubblereader.data.db.ChapterEntity

data class DetectedChapter(
    val chapterIndex: Int,
    val title: String,
    val startPage: Int,
    val endPage: Int,
    val source: String,
) {
    fun toEntity(comicId: Long): ChapterEntity = ChapterEntity(
        comicId = comicId,
        chapterIndex = chapterIndex,
        title = title,
        startPage = startPage,
        endPage = endPage,
        source = source,
    )
}
