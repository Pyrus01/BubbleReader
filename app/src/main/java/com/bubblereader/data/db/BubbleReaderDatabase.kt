package com.bubblereader.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ComicEntity::class, BubbleEntity::class, ChapterEntity::class],
    version = 5,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class BubbleReaderDatabase : RoomDatabase() {

    abstract fun comicDao(): ComicDao

    abstract fun bubbleDao(): BubbleDao

    abstract fun chapterDao(): ChapterDao

    companion object {
        @Volatile
        private var instance: BubbleReaderDatabase? = null

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE comics ADD COLUMN readingMode TEXT NOT NULL DEFAULT 'PAGED'")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE comics ADD COLUMN isCompleted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE comics SET isCompleted = 1 WHERE pageCount > 1 AND lastReadPage >= pageCount - 1")
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE comics ADD COLUMN bubbleSortVersion INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE comics ADD COLUMN chaptersScanned INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chapters` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`comicId` INTEGER NOT NULL, " +
                        "`chapterIndex` INTEGER NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`startPage` INTEGER NOT NULL, " +
                        "`endPage` INTEGER NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "FOREIGN KEY(`comicId`) REFERENCES `comics`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE" +
                        ")"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_chapters_comicId_startPage` ON `chapters` (`comicId`, `startPage`)"
                )
            }
        }

        fun getInstance(context: Context): BubbleReaderDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    BubbleReaderDatabase::class.java,
                    "bubble_reader.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
