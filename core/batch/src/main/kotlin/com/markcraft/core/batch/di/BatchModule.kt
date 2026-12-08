package com.markcraft.core.batch.di

import com.markcraft.core.batch.ActiveWorkerChecker
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.DefaultBatchQueueFacade
import com.markcraft.core.batch.WorkManagerActiveWorkerChecker
import com.markcraft.core.batch.desktop.AndroidBluetoothPairingHelper
import com.markcraft.core.batch.desktop.BluetoothPairingHelper
import com.markcraft.core.batch.desktop.DefaultDesktopConnectionManager
import com.markcraft.core.batch.desktop.DesktopApiClient
import com.markcraft.core.batch.desktop.DesktopConnectionManager
import com.markcraft.core.batch.desktop.DesktopCredentialsStore
import com.markcraft.core.batch.desktop.EncryptedDesktopCredentialsStore
import com.markcraft.core.batch.desktop.OkHttpDesktopApiClient
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class BatchModule {

    @Binds
    @Singleton
    abstract fun bindBatchQueueFacade(impl: DefaultBatchQueueFacade): BatchQueueFacade

    @Binds
    @Singleton
    abstract fun bindActiveWorkerChecker(
        impl: WorkManagerActiveWorkerChecker,
    ): ActiveWorkerChecker

    @Binds
    @Singleton
    abstract fun bindDesktopCredentialsStore(
        impl: EncryptedDesktopCredentialsStore,
    ): DesktopCredentialsStore

    @Binds
    @Singleton
    abstract fun bindDesktopApiClient(
        impl: OkHttpDesktopApiClient,
    ): DesktopApiClient

    @Binds
    @Singleton
    abstract fun bindBluetoothPairingHelper(
        impl: AndroidBluetoothPairingHelper,
    ): BluetoothPairingHelper

    @Binds
    @Singleton
    abstract fun bindDesktopConnectionManager(
        impl: DefaultDesktopConnectionManager,
    ): DesktopConnectionManager
}
