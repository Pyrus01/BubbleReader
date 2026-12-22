package com.bubblereader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ChapterDao {

    @Query("SELECT * FROM chapters WHERE comicId = :comicId ORDER BY startPage ASC, chapterIndex ASC")
    fun observeChaptersForComic(comicId: Long): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters WHERE comicId = :comicId ORDER BY startPage ASC, chapterIndex ASC")
    suspend fun getChaptersForComic(comicId: Long): List<ChapterEntity>

    @Query("SELECT COUNT(*) FROM chapters WHERE comicId = :comicId")
    suspend fun countChaptersForComic(comicId: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Query("DELETE FROM chapters WHERE comicId = :comicId")
    suspend fun deleteChaptersForComic(comicId: Long)

    @Transaction
    suspend fun replaceChaptersForComic(comicId: Long, chapters: List<ChapterEntity>) {
        deleteChaptersForComic(comicId)
        if (chapters.isNotEmpty()) {
            insertChapters(chapters)
        }
    }
}
