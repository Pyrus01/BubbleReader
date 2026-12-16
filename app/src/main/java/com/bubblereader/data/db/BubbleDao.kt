package com.bubblereader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface BubbleDao {

    @Query("SELECT * FROM bubbles WHERE comicId = :comicId ORDER BY pageIndex ASC, orderIndex ASC")
    fun observeBubblesForComic(comicId: Long): Flow<List<BubbleEntity>>

    @Query("SELECT * FROM bubbles WHERE comicId = :comicId AND pageIndex = :pageIndex ORDER BY orderIndex ASC")
    fun observeBubblesForPage(comicId: Long, pageIndex: Int): Flow<List<BubbleEntity>>

    @Query("SELECT * FROM bubbles WHERE comicId = :comicId ORDER BY pageIndex ASC, orderIndex ASC")
    suspend fun getBubblesForComic(comicId: Long): List<BubbleEntity>

    @Query("SELECT * FROM bubbles WHERE comicId = :comicId AND pageIndex = :pageIndex ORDER BY orderIndex ASC")
    suspend fun getBubblesForPage(comicId: Long, pageIndex: Int): List<BubbleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBubbles(bubbles: List<BubbleEntity>)

    @Query("DELETE FROM bubbles WHERE comicId = :comicId AND pageIndex = :pageIndex")
    suspend fun deleteBubblesForPage(comicId: Long, pageIndex: Int)

    @Query("DELETE FROM bubbles WHERE comicId = :comicId")
    suspend fun deleteBubblesForComic(comicId: Long)

    @Transaction
    suspend fun replaceBubblesForPage(comicId: Long, pageIndex: Int, bubbles: List<BubbleEntity>) {
        deleteBubblesForPage(comicId, pageIndex)
        if (bubbles.isNotEmpty()) {
            insertBubbles(bubbles)
        }
    }

    @Transaction
    suspend fun replaceAllBubblesForComic(comicId: Long, bubbles: List<BubbleEntity>) {
        deleteBubblesForComic(comicId)
        if (bubbles.isNotEmpty()) {
            insertBubbles(bubbles)
        }
    }
}
