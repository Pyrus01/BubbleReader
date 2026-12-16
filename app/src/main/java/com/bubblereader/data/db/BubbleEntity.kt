package com.bubblereader.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "bubbles",
    foreignKeys = [
        ForeignKey(
            entity = ComicEntity::class,
            parentColumns = ["id"],
            childColumns = ["comicId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["comicId", "pageIndex", "orderIndex"])
    ]
)
data class BubbleEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val comicId: Long,
    val pageIndex: Int,
    val orderIndex: Int,
    val normLeft: Float,
    val normTop: Float,
    val normRight: Float,
    val normBottom: Float,
    val confidence: Float
)
