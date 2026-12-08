package com.markcraft.core.media.di

import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.DefaultBitmapLoader
import com.markcraft.core.media.saver.DefaultMediaStoreSaver
import com.markcraft.core.media.saver.MediaStoreSaver
import com.markcraft.core.media.staging.FileBatchStagingManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class MediaModule {

    @Binds
    @Singleton
    abstract fun bindBatchStagingManager(
        impl: FileBatchStagingManager,
    ): BatchStagingManager

    @Binds
    @Singleton
    abstract fun bindBitmapLoader(
        impl: DefaultBitmapLoader,
    ): BitmapLoader

    @Binds
    @Singleton
    abstract fun bindMediaStoreSaver(
        impl: DefaultMediaStoreSaver,
    ): MediaStoreSaver
}
