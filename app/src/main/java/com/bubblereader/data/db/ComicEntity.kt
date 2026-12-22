package com.bubblereader.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode

@Entity(tableName = "comics")
data class ComicEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val title: String,
    val localFilePath: String,
    val coverImagePath: String,
    val format: String,
    val pageCount: Int,
    val readingDirection: ReadingDirection,
    val readingMode: ReadingMode = ReadingMode.PAGED,
    val processingStatus: ProcessingStatus,
    val processedPages: Int = 0,
    val estimatedSecondsRemaining: Int = 0,
    val lastReadPage: Int = 0,
    val isCompleted: Boolean = false,
    val bubbleSortVersion: Int = 0,
    val chaptersScanned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)
