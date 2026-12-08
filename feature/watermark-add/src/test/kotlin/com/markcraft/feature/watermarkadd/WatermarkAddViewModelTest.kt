package com.markcraft.feature.watermarkadd

import android.net.Uri
import com.markcraft.core.batch.BatchEnqueueItem
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.ComparisonImagePair
import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.batch.desktop.DesktopActiveEndpoint
import com.markcraft.core.batch.desktop.DesktopConnectionManager
import com.markcraft.core.batch.desktop.DesktopRemoteJobStore
import com.markcraft.core.batch.desktop.ProcessingRouter
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.DesktopCredentials
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.model.WatermarkGridPosition
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.PresetRepository
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.contract.StagedFile
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.loader.LoadedBitmap
import com.markcraft.core.media.watermark.TextWatermarkRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatermarkAddViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `global config and preset switch never overwrite per-item customConfig and reset restores global`() =
        runTest(testDispatcher) {
            val presetRepo = FakePresetRepository()
            val staging = FakeStagingManager()
            val queueFacade = FakeBatchQueueFacade()
            val configStore = WatermarkAddJobConfigStore()
            val viewModel = buildViewModel(
                presetRepo = presetRepo,
                staging = staging,
                queueFacade = queueFacade,
                configStore = configStore,
            )
            advanceUntilIdle()

            viewModel.onImagesPicked(
                listOf(
                    Uri.parse("content://media/1"),
                    Uri.parse("content://media/2"),
                ),
            )
            advanceUntilIdle()
            assertEquals(2, viewModel.uiState.value.items.size)

            val item0Id = viewModel.uiState.value.items[0].id
            val item1Id = viewModel.uiState.value.items[1].id

            // Override item 0 with independent customConfig
            viewModel.onUpdateItemCustomConfig(item0Id) {
                it.copy(textContent = "Custom Only", gridPosition = WatermarkGridPosition.TOP_LEFT)
            }
            assertEquals(1, viewModel.uiState.value.overriddenCount)
            assertEquals(1, viewModel.uiState.value.followingGlobalCount)

            // Mutate globalConfig and apply a different preset -> item 0 MUST stay isolated!
            viewModel.onUpdateGlobalConfig { it.copy(textContent = "Global Updated") }
            val otherPreset = presetRepo.presets.value[1]
            viewModel.onApplyPreset(otherPreset)

            val stateAfterGlobalChange = viewModel.uiState.value
            val item0 = stateAfterGlobalChange.items.first { it.id == item0Id }
            val item1 = stateAfterGlobalChange.items.first { it.id == item1Id }
            assertTrue(item0.hasCustomOverride)
            assertEquals("Custom Only", item0.customConfig?.textContent)
            assertEquals(WatermarkGridPosition.TOP_LEFT, item0.customConfig?.gridPosition)
            assertFalse(item1.hasCustomOverride)
            assertEquals(otherPreset.textContent, item1.effectiveConfig(stateAfterGlobalChange.globalConfig).textContent)

            // Reset item 0 back to follow global
            viewModel.onResetItemToGlobal(item0Id)
            val resetItem0 = viewModel.uiState.value.items.first { it.id == item0Id }
            assertNull(resetItem0.customConfig)
            assertEquals(0, viewModel.uiState.value.overriddenCount)
        }

    @Test
    fun `submitBatch registers snapshot with overrides and shows QueueBusyDialog when queue busy`() =
        runTest(testDispatcher) {
            val presetRepo = FakePresetRepository()
            val staging = FakeStagingManager()
            val queueFacade = FakeBatchQueueFacade()
            val configStore = WatermarkAddJobConfigStore()
            val viewModel = buildViewModel(
                presetRepo = presetRepo,
                staging = staging,
                queueFacade = queueFacade,
                configStore = configStore,
            )
            advanceUntilIdle()

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/10"), Uri.parse("content://media/11")))
            advanceUntilIdle()
            val firstId = viewModel.uiState.value.items[0].id
            viewModel.onUpdateItemCustomConfig(firstId) { it.copy(textContent = "Override 0") }

            // When queue is busy -> QueueBusyDialog is shown and enqueue is NOT called
            queueFacade.busyFlow.value = true
            viewModel.onSubmitBatch()
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.showQueueBusyDialog)
            assertEquals(0, queueFacade.enqueueCalls)

            // When queue becomes idle -> snapshot is registered & batch is enqueued
            viewModel.onDismissQueueBusyDialog()
            queueFacade.busyFlow.value = false
            val sessionIdBeforeSubmit = viewModel.uiState.value.sessionId
            viewModel.onSubmitBatch()
            advanceUntilIdle()

            assertEquals(1, queueFacade.enqueueCalls)
            assertEquals(sessionIdBeforeSubmit, viewModel.uiState.value.lastSubmittedJobId)
            assertTrue(viewModel.uiState.value.items.isEmpty())

            val snapshot = configStore.getSnapshot(sessionIdBeforeSubmit)
            assertNotNull(snapshot)
            assertEquals("Override 0", snapshot!!.resolvePresetFor(0).textContent)
            assertEquals(snapshot.globalPreset.textContent, snapshot.resolvePresetFor(1).textContent)
        }

    @Test
    fun `onImagesPicked enforces BatchConstants MAX_BATCH_SIZE`() = runTest(testDispatcher) {
        val viewModel = buildViewModel()
        advanceUntilIdle()

        val oversized = List(BatchConstants.MAX_BATCH_SIZE + 10) { idx ->
            Uri.parse("content://media/$idx")
        }
        viewModel.onImagesPicked(oversized)
        advanceUntilIdle()

        assertEquals(BatchConstants.MAX_BATCH_SIZE, viewModel.uiState.value.items.size)
    }

    @Test
    fun `removing item deletes staged file and config store enforces bounded capacity`() =
        runTest(testDispatcher) {
            val staging = FakeStagingManager()
            val configStore = WatermarkAddJobConfigStore()
            val viewModel = buildViewModel(
                staging = staging,
                configStore = configStore,
            )
            advanceUntilIdle()

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/55")))
            advanceUntilIdle()
            val item = viewModel.uiState.value.items.first()
            viewModel.onRemoveItem(item.id)
            advanceUntilIdle()

            assertEquals(listOf(item.stagingPath), staging.deletedFiles)

            val preset = WatermarkPresetValidator.builtInPresets(1_000L).first()
            for (i in 1..(WatermarkAddJobConfigStore.MAX_CAPACITY + 3)) {
                configStore.register("job-$i", WatermarkAddJobSnapshot(globalPreset = preset))
            }
            assertEquals(WatermarkAddJobConfigStore.MAX_CAPACITY, configStore.size())
            assertNull(configStore.getSnapshot("job-1"))
        }

    @Test
    fun `onCleared cleans up unsubmitted staging session but preserves submitted session`() =
        runTest(testDispatcher) {
            val onClearedMethod = androidx.lifecycle.ViewModel::class.java
                .getDeclaredMethod("onCleared")
                .apply { isAccessible = true }

            // Case 1: Picked images but abandoned before submission -> session MUST be cleaned
            val unsubmittedStaging = FakeStagingManager()
            val abandonedVm = buildViewModel(staging = unsubmittedStaging)
            advanceUntilIdle()
            val abandonedSessionId = abandonedVm.uiState.value.sessionId
            abandonedVm.onImagesPicked(listOf(Uri.parse("content://media/101")))
            advanceUntilIdle()

            onClearedMethod.invoke(abandonedVm)
            advanceUntilIdle()
            assertEquals(listOf(abandonedSessionId), unsubmittedStaging.cleanedSessions)

            // Case 2: Picked images and submitted -> onCleared MUST NOT delete submitted session
            val submittedStaging = FakeStagingManager()
            val submittedVm = buildViewModel(staging = submittedStaging)
            advanceUntilIdle()
            submittedVm.onImagesPicked(listOf(Uri.parse("content://media/102")))
            advanceUntilIdle()
            submittedVm.onSubmitBatch()
            advanceUntilIdle()

            onClearedMethod.invoke(submittedVm)
            advanceUntilIdle()
            assertTrue(
                "Submitted session must not be wiped by ViewModel.onCleared()",
                submittedStaging.cleanedSessions.isEmpty(),
            )
        }

    @Test
    fun `ONLINE routes ADD to DesktopRemoteJobStore while OFFLINE degrades locally with notice`() =
        runTest(testDispatcher) {
            val onlineManager = FakeDesktopConnectionManager(
                DesktopConnectionStatus(
                    state = DesktopConnectionState.ONLINE,
                    credentials = DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("192.168.1.50"), 8765, "tok", 1L),
                    activeIp = "192.168.1.50",
                ),
            )
            val remoteStore = DesktopRemoteJobStore()
            val localStore = WatermarkAddJobConfigStore()
            val onlineVm = buildViewModel(
                configStore = localStore,
                connectionManager = onlineManager,
                remoteJobStore = remoteStore,
            )
            advanceUntilIdle()
            val remoteJobId = onlineVm.uiState.value.sessionId
            onlineVm.onImagesPicked(listOf(Uri.parse("content://media/301")))
            advanceUntilIdle()
            onlineVm.onSubmitBatch()
            advanceUntilIdle()

            assertNotNull(remoteStore.get(remoteJobId))
            // H-2: Local snapshot is also retained for automatic fallback if desktop fails mid-submit
            assertNotNull(localStore.getSnapshot(remoteJobId))

            // Offline fallback -> uses local configStore and shows MSG_LOCAL_ADD_FALLBACK
            val offlineVm = buildViewModel(
                configStore = localStore,
                connectionManager = FakeDesktopConnectionManager(DesktopConnectionStatus(state = DesktopConnectionState.OFFLINE)),
                remoteJobStore = remoteStore,
            )
            advanceUntilIdle()
            val localJobId = offlineVm.uiState.value.sessionId
            offlineVm.onImagesPicked(listOf(Uri.parse("content://media/302")))
            advanceUntilIdle()
            offlineVm.onSubmitBatch()
            advanceUntilIdle()

            assertNotNull(localStore.getSnapshot(localJobId))
            assertNull(remoteStore.get(localJobId))
            assertEquals(DesktopConstants.MSG_LOCAL_ADD_FALLBACK, offlineVm.uiState.value.snackbarMessage)
        }

    private fun buildViewModel(
        presetRepo: FakePresetRepository = FakePresetRepository(),
        staging: FakeStagingManager = FakeStagingManager(),
        queueFacade: FakeBatchQueueFacade = FakeBatchQueueFacade(),
        configStore: WatermarkAddJobConfigStore = WatermarkAddJobConfigStore(),
        connectionManager: DesktopConnectionManager = FakeDesktopConnectionManager(
            DesktopConnectionStatus(state = DesktopConnectionState.UNPAIRED),
        ),
        remoteJobStore: DesktopRemoteJobStore = DesktopRemoteJobStore(),
        manifestStore: BatchJobManifestStore = BatchJobManifestStore(androidx.test.core.app.ApplicationProvider.getApplicationContext()),
    ): WatermarkAddViewModel = WatermarkAddViewModel(
        presetRepository = presetRepo,
        batchStagingManager = staging,
        bitmapLoader = FailingBitmapLoader(),
        textWatermarkRenderer = TextWatermarkRenderer(testDispatcher),
        batchQueueFacade = queueFacade,
        configStore = configStore,
        processingRouter = ProcessingRouter(connectionManager),
        desktopConnectionManager = connectionManager,
        desktopRemoteJobStore = remoteJobStore,
        manifestStore = manifestStore,
        ioDispatcher = testDispatcher,
        applicationScope = CoroutineScope(testDispatcher),
    )

    private class FakeDesktopConnectionManager(
        initial: DesktopConnectionStatus,
    ) : DesktopConnectionManager {
        private val _status = MutableStateFlow(initial)
        override val connectionStatus: StateFlow<DesktopConnectionStatus> = _status
        override suspend fun refreshHealth(): AppResult<DesktopHealthInfo> =
            if (_status.value.isOnline) {
                AppResult.Success(DesktopHealthInfo("ok", "srv_1", "DESKTOP-4060TI", "RTX 4060 Ti", 14000, 0))
            } else {
                AppResult.Failure(AppError.DesktopOffline("offline"))
            }
        override suspend fun pairWithPayload(payload: DesktopPairingPayload, fromBluetooth: Boolean): AppResult<DesktopCredentials> =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairWithRawInput(rawInput: String): AppResult<DesktopCredentials> =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairManually(ip: String, port: Int, pairingCode: String): AppResult<DesktopCredentials> =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun unpair() = Unit
        override fun activeEndpoint(): DesktopActiveEndpoint? =
            connectionStatus.value.takeIf { it.isOnline }?.let {
                DesktopActiveEndpoint(it.baseUrl!!, it.credentials!!.accessToken)
            }
        override fun markOffline(reason: String?) = Unit
    }

    private class FakePresetRepository : PresetRepository {
        val presets = MutableStateFlow(
            WatermarkPresetValidator.builtInPresets(1_000L).mapIndexed { idx, p ->
                p.copy(presetId = (idx + 1).toLong())
            },
        )

        override fun observePresets(): Flow<List<WatermarkPreset>> = presets
        override suspend fun getPresetById(presetId: Long): WatermarkPreset? =
            presets.value.firstOrNull { it.presetId == presetId }

        override suspend fun getDefaultPreset(): WatermarkPreset? =
            presets.value.firstOrNull { it.isDefault }

        override suspend fun savePreset(preset: WatermarkPreset): AppResult<Long> {
            val validated = WatermarkPresetValidator.validate(preset)
            if (validated is AppResult.Failure) return validated
            val id = if (preset.presetId == 0L) (presets.value.maxOfOrNull { it.presetId } ?: 0L) + 1L else preset.presetId
            val saved = (validated as AppResult.Success).data.copy(presetId = id)
            presets.value = presets.value.filterNot { it.presetId == id } + saved
            return AppResult.Success(id)
        }

        override suspend fun setDefaultPreset(presetId: Long, updatedAt: Long): AppResult<Unit> {
            presets.value = presets.value.map { it.copy(isDefault = it.presetId == presetId) }
            return AppResult.Success(Unit)
        }

        override suspend fun deletePreset(presetId: Long, nowMillis: Long): AppResult<Unit> {
            presets.value = presets.value.filterNot { it.presetId == presetId }
            return AppResult.Success(Unit)
        }
    }

    private class FakeStagingManager : BatchStagingManager {
        val deletedFiles = mutableListOf<String>()
        val cleanedSessions = mutableListOf<String>()

        override suspend fun stageUri(
            sessionId: String,
            sourceUri: Uri,
            preferredName: String?,
        ): AppResult<StagedFile> = AppResult.Success(
            StagedFile(
                sourceUri = sourceUri.toString(),
                stagingPath = "/cache/batch_staging/$sessionId/${sourceUri.lastPathSegment}.jpg",
                displayName = "${sourceUri.lastPathSegment ?: "img"}.jpg",
                mimeType = "image/jpeg",
            ),
        )

        override suspend fun stageUris(sessionId: String, sourceUris: List<Uri>): AppResult<List<StagedFile>> =
            AppResult.Success(emptyList())

        override suspend fun deleteStagedFile(stagingPath: String) {
            deletedFiles += stagingPath
        }

        override suspend fun cleanupSession(sessionId: String) {
            cleanedSessions += sessionId
        }

        override suspend fun cleanupOrphanedSessions(activeSessionIds: Set<String>) = Unit
    }

    private class FailingBitmapLoader : BitmapLoader {
        override suspend fun decodeUprightBounds(source: ImageSource): AppResult<ImageSize> =
            AppResult.Failure(AppError.NotFound("stub"))

        override suspend fun loadBitmap(
            source: ImageSource,
            maxLongEdgePx: Int?,
            checkHeapSafety: Boolean,
        ): AppResult<LoadedBitmap> = AppResult.Failure(AppError.NotFound("stub"))
    }

    private class FakeBatchQueueFacade : BatchQueueFacade {
        val busyFlow = MutableStateFlow(false)
        var enqueueCalls = 0

        override val isQueueBusy: StateFlow<Boolean> = busyFlow.asStateFlow()
        override fun observeActiveJob(): Flow<BatchJob?> = emptyFlow()
        override fun observeRecentHistory(): Flow<List<BatchJob>> = emptyFlow()
        override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> = emptyFlow()
        override suspend fun enqueueBatch(
            jobType: BatchJobType,
            items: List<BatchEnqueueItem>,
            jobId: String,
        ): AppResult<String> {
            if (busyFlow.value) return AppResult.Failure(AppError.QueueBusy())
            enqueueCalls++
            return AppResult.Success(jobId)
        }

        override suspend fun cancelActiveJob(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun clearFinishedHistory(): Int = 0
        override suspend fun loadComparisonPair(
            item: BatchJobItem,
            maxLongEdgePx: Int,
        ): AppResult<ComparisonImagePair> = AppResult.Failure(AppError.NotFound("stub"))
    }
}
