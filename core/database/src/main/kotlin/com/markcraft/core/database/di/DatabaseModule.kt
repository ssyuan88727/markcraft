package com.markcraft.core.database.di

import android.content.Context
import androidx.room.Room
import com.markcraft.core.database.MarkCraftDatabase
import com.markcraft.core.database.PresetSeedCallback
import com.markcraft.core.database.dao.BatchJobDao
import com.markcraft.core.database.dao.WatermarkHabitRuleDao
import com.markcraft.core.database.dao.WatermarkPresetDao
import com.markcraft.core.database.repository.BatchHistoryRepository
import com.markcraft.core.database.repository.HabitRepository
import com.markcraft.core.database.repository.PresetRepository
import com.markcraft.core.database.repository.RoomBatchHistoryRepository
import com.markcraft.core.database.repository.RoomHabitRepository
import com.markcraft.core.database.repository.RoomPresetRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideMarkCraftDatabase(
        @ApplicationContext context: Context,
    ): MarkCraftDatabase = Room.databaseBuilder(
        context,
        MarkCraftDatabase::class.java,
        MarkCraftDatabase.DATABASE_NAME,
    )
        .addCallback(PresetSeedCallback())
        .build()

    @Provides
    fun provideWatermarkHabitRuleDao(database: MarkCraftDatabase): WatermarkHabitRuleDao =
        database.watermarkHabitRuleDao()

    @Provides
    fun provideWatermarkPresetDao(database: MarkCraftDatabase): WatermarkPresetDao =
        database.watermarkPresetDao()

    @Provides
    fun provideBatchJobDao(database: MarkCraftDatabase): BatchJobDao =
        database.batchJobDao()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DatabaseRepositoryModule {

    @Binds
    @Singleton
    abstract fun bindHabitRepository(impl: RoomHabitRepository): HabitRepository

    @Binds
    @Singleton
    abstract fun bindPresetRepository(impl: RoomPresetRepository): PresetRepository

    @Binds
    @Singleton
    abstract fun bindBatchHistoryRepository(impl: RoomBatchHistoryRepository): BatchHistoryRepository
}
