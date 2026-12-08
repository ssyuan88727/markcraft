package com.markcraft.feature.watermarkadd.di

import com.markcraft.core.media.contract.BatchImageProcessor
import com.markcraft.feature.watermarkadd.WatermarkAddBatchProcessor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class WatermarkAddModule {

    @Binds
    @Singleton
    @IntoSet
    abstract fun bindWatermarkAddBatchProcessor(
        impl: WatermarkAddBatchProcessor,
    ): BatchImageProcessor
}
