package com.bubblereader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import kotlinx.coroutines.flow.Flow

@Dao
interface ComicDao {

    @Query("SELECT * FROM comics ORDER BY createdAt DESC")
    fun observeAllComics(): Flow<List<ComicEntity>>

    @Query("SELECT * FROM comics WHERE id = :comicId")
    fun observeComic(comicId: Long): Flow<ComicEntity?>

    @Query("SELECT * FROM comics WHERE id = :comicId")
    suspend fun getComicById(comicId: Long): ComicEntity?

    @Query(
        "SELECT * FROM comics WHERE processingStatus IN (:processing, :queued) " +
            "ORDER BY CASE WHEN processingStatus = :processing THEN 0 ELSE 1 END, createdAt ASC, id ASC LIMIT 1"
    )
    suspend fun getNextPendingComic(
        processing: ProcessingStatus = ProcessingStatus.PROCESSING,
        queued: ProcessingStatus = ProcessingStatus.QUEUED
    ): ComicEntity?

    @Query("SELECT COUNT(*) FROM comics WHERE processingStatus IN (:processing, :queued)")
    suspend fun countPendingComics(
        processing: ProcessingStatus = ProcessingStatus.PROCESSING,
        queued: ProcessingStatus = ProcessingStatus.QUEUED
    ): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertComic(comic: ComicEntity): Long

    @Update
    suspend fun updateComic(comic: ComicEntity)

    @Query(
        "UPDATE comics SET processingStatus = :status, processedPages = :processedPages, " +
            "estimatedSecondsRemaining = :estimatedSecondsRemaining WHERE id = :comicId"
    )
    suspend fun updateProgress(
        comicId: Long,
        status: ProcessingStatus,
        processedPages: Int,
        estimatedSecondsRemaining: Int
    )

    @Query("UPDATE comics SET readingDirection = :direction WHERE id = :comicId")
    suspend fun updateReadingDirection(comicId: Long, direction: ReadingDirection)

    @Query("UPDATE comics SET readingMode = :mode WHERE id = :comicId")
    suspend fun updateReadingMode(comicId: Long, mode: ReadingMode)

    @Query("UPDATE comics SET lastReadPage = :pageIndex WHERE id = :comicId")
    suspend fun updateLastReadPage(comicId: Long, pageIndex: Int)

    @Query("UPDATE comics SET isCompleted = :isCompleted WHERE id = :comicId")
    suspend fun updateCompleted(comicId: Long, isCompleted: Boolean)

    @Query("UPDATE comics SET isCompleted = :isCompleted, lastReadPage = :pageIndex WHERE id = :comicId")
    suspend fun updateCompletedAndPage(comicId: Long, isCompleted: Boolean, pageIndex: Int)

    @Query("UPDATE comics SET isCompleted = :isCompleted WHERE id IN (:comicIds)")
    suspend fun updateCompletedForComics(comicIds: List<Long>, isCompleted: Boolean)

    @Query(
        "UPDATE comics SET isCompleted = 0, " +
            "lastReadPage = CASE WHEN pageCount > 0 AND lastReadPage >= pageCount - 1 THEN 0 ELSE lastReadPage END " +
            "WHERE id IN (:comicIds)"
    )
    suspend fun markComicsUnreadAndResetFinishedPages(comicIds: List<Long>)

    @Query("UPDATE comics SET bubbleSortVersion = :sortVersion WHERE id = :comicId")
    suspend fun updateBubbleSortVersion(comicId: Long, sortVersion: Int)

    @Query("UPDATE comics SET chaptersScanned = :scanned WHERE id = :comicId")
    suspend fun updateChaptersScanned(comicId: Long, scanned: Boolean)

    @Query("DELETE FROM comics WHERE id = :comicId")
    suspend fun deleteComicById(comicId: Long)
}
