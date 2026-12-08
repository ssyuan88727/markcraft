package com.markcraft.di

import com.markcraft.core.common.di.ApplicationScope
import com.markcraft.core.common.di.DefaultDispatcher
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.media.contract.BatchImageProcessor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ): CoroutineScope = CoroutineScope(SupervisorJob() + defaultDispatcher)

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    /**
     * Multibinding anchor for BatchImageProcessor implementations bound in Milestones 4 & 5.
     */
    @Provides
    @ElementsIntoSet
    fun provideInitialBatchProcessors(): Set<BatchImageProcessor> = emptySet()
}
