package com.bubblereader.data.db

import androidx.room.TypeConverter
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode

class Converters {

    @TypeConverter
    fun fromReadingDirection(value: ReadingDirection): String = value.name

    @TypeConverter
    fun toReadingDirection(value: String): ReadingDirection =
        ReadingDirection.entries.firstOrNull { it.name == value } ?: ReadingDirection.LTR

    @TypeConverter
    fun fromReadingMode(value: ReadingMode): String = value.name

    @TypeConverter
    fun toReadingMode(value: String): ReadingMode =
        ReadingMode.entries.firstOrNull { it.name == value } ?: ReadingMode.PAGED

    @TypeConverter
    fun fromProcessingStatus(value: ProcessingStatus): String = value.name

    @TypeConverter
    fun toProcessingStatus(value: String): ProcessingStatus =
        ProcessingStatus.entries.firstOrNull { it.name == value } ?: ProcessingStatus.QUEUED
}
