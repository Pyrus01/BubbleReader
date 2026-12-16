package com.bubblereader.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ComicEntity::class, BubbleEntity::class],
    version = 4,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class BubbleReaderDatabase : RoomDatabase() {

    abstract fun comicDao(): ComicDao

    abstract fun bubbleDao(): BubbleDao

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

        fun getInstance(context: Context): BubbleReaderDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    BubbleReaderDatabase::class.java,
                    "bubble_reader.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
