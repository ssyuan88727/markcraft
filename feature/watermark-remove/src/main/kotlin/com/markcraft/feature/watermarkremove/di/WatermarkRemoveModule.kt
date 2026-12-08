package com.markcraft.feature.watermarkremove.di

import com.markcraft.core.media.contract.BatchImageProcessor
import com.markcraft.feature.watermarkremove.WatermarkRemoveBatchProcessor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

/**
 * Hilt bindings for `:feature:watermark-remove` (SPEC_DELTA_V2 & H-1).
 * Local inpainting (`OnDeviceLocalInpainter`) and local ML Kit detector bindings are removed;
 * detection and inpainting run exclusively on the paired Desktop RTX GPU Server.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class WatermarkRemoveModule {

    @Binds
    @Singleton
    @IntoSet
    abstract fun bindWatermarkRemoveBatchProcessor(
        impl: WatermarkRemoveBatchProcessor,
    ): BatchImageProcessor
}
