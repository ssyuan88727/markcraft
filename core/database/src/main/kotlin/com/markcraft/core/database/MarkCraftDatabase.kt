package com.markcraft.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.markcraft.core.database.converter.MarkCraftTypeConverters
import com.markcraft.core.database.dao.BatchJobDao
import com.markcraft.core.database.dao.WatermarkHabitRuleDao
import com.markcraft.core.database.dao.WatermarkPresetDao
import com.markcraft.core.database.entity.BatchJobEntity
import com.markcraft.core.database.entity.BatchJobItemEntity
import com.markcraft.core.database.entity.WatermarkHabitRuleEntity
import com.markcraft.core.database.entity.WatermarkPresetEntity

@Database(
    entities = [
        WatermarkHabitRuleEntity::class,
        WatermarkPresetEntity::class,
        BatchJobEntity::class,
        BatchJobItemEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(MarkCraftTypeConverters::class)
abstract class MarkCraftDatabase : RoomDatabase() {
    abstract fun watermarkHabitRuleDao(): WatermarkHabitRuleDao
    abstract fun watermarkPresetDao(): WatermarkPresetDao
    abstract fun batchJobDao(): BatchJobDao

    companion object {
        const val DATABASE_NAME: String = "markcraft.db"
    }
}
