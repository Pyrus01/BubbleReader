package com.bubblereader.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "chapters",
    foreignKeys = [
        ForeignKey(
            entity = ComicEntity::class,
            parentColumns = ["id"],
            childColumns = ["comicId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["comicId", "startPage"])]
)
data class ChapterEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val comicId: Long,
    val chapterIndex: Int,
    val title: String,
    val startPage: Int,
    val endPage: Int,
    val source: String = SOURCE_AUTO,
) {
    val pageCount: Int
        get() = (endPage - startPage + 1).coerceAtLeast(1)

    companion object {
        const val SOURCE_METADATA = "METADATA"
        const val SOURCE_FILENAME = "FILENAME"
        const val SOURCE_ONLINE = "ONLINE"
        const val SOURCE_OCR = "OCR"
        const val SOURCE_OCR_V2 = "OCR_V2"
        const val SOURCE_VISUAL = "VISUAL"
        const val SOURCE_MANUAL = "MANUAL"
        const val SOURCE_AUTO = "AUTO"
    }
}
