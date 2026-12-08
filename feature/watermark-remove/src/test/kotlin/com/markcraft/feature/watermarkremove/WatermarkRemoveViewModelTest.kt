package com.markcraft.feature.watermarkremove

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.markcraft.core.batch.BatchEnqueueItem
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.ComparisonImagePair
import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.batch.desktop.DesktopActiveEndpoint
import com.markcraft.core.batch.desktop.DesktopApiClient
import com.markcraft.core.batch.desktop.DesktopConnectionManager
import com.markcraft.core.batch.desktop.DesktopCreateJobResponse
import com.markcraft.core.batch.desktop.DesktopJobStatusResponse
import com.markcraft.core.batch.desktop.DesktopPairResponse
import com.markcraft.core.batch.desktop.DesktopRemoteJobStore
import com.markcraft.core.batch.desktop.ProcessingRouter
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.DesktopCredentials
import com.markcraft.core.common.model.DesktopDetectedCandidate
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.model.HabitFeatureType
import java.io.File
import com.markcraft.core.common.model.WatermarkHabitRule
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.HabitRepository
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.contract.StagedFile
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.loader.LoadedBitmap
import com.markcraft.feature.watermarkremove.habit.HabitLearningEngine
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatermarkRemoveViewModelTest {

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
    fun `grid skip does NOT increment reject_count, only editor candidate deletion does`() =
        runTest(testDispatcher) {
            val habitRepo = InMemoryHabitRepository()
            val habitEngine = HabitLearningEngine(habitRepo)
            val detector = TestCandidateDetector { listOf(
                    WatermarkCandidate(
                        id = "cand-1",
                        rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f),
                        featureType = HabitFeatureType.TEXT,
                        baseScore = 0.72f,
                        isFromDetector = true,
                    ),
                )
            }
            val viewModel = buildViewModel(
                detector = detector,
                habitEngine = habitEngine,
                queueFacade = FakeBatchQueueFacade(),
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/1")))
            advanceUntilIdle()
            val item = viewModel.uiState.value.items.first()
            assertEquals(DetectionStatus.HIGH_CONFIDENCE, item.detectionStatus)

            // Grid-level skip toggle MUST NOT increment reject_count (SPEC.md 2.2.5)
            viewModel.onToggleItemSkipFromGrid(item.id)
            advanceUntilIdle()
            assertTrue(habitRepo.getAllRules().isEmpty())

            // Re-enable and explicitly delete candidate in single-item enlarged editor -> increments reject_count!
            viewModel.onToggleItemSkipFromGrid(item.id)
            val candId = viewModel.uiState.value.items.first().maskRects.first().id
            viewModel.onDeleteCandidateInEditor(item.id, candId)
            advanceUntilIdle()
            assertEquals(1, habitRepo.getAllRules().size)
            assertEquals(1, habitRepo.getAllRules().first().rejectCount)
        }

    @Test
    fun `undetected items default to skipped and submitBatch only enqueues ready items (EC-05)`() =
        runTest(testDispatcher) {
            val habitRepo = InMemoryHabitRepository()
            val queueFacade = FakeBatchQueueFacade()
            var callIndex = 0
            val detector = object : TestCandidateDetector {
                override suspend fun detect(bitmap: Bitmap): List<WatermarkCandidate> {
                    callIndex++
                    return if (callIndex == 1) {
                        listOf(
                            WatermarkCandidate(
                                rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f),
                                baseScore = 0.75f,
                            ),
                        )
                    } else {
                        emptyList()
                    }
                }
            }

            val viewModel = buildViewModel(
                detector = detector,
                habitEngine = HabitLearningEngine(habitRepo),
                queueFacade = queueFacade,
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/1"), Uri.parse("content://media/2")))
            advanceUntilIdle()

            assertEquals(1, viewModel.uiState.value.readyToRepairCount)
            assertEquals(1, viewModel.uiState.value.notDetectedSkippedCount)

            // Queue busy check
            queueFacade.busyFlow.value = true
            viewModel.onSubmitBatch()
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.showQueueBusyDialog)
            assertEquals(0, queueFacade.enqueuedItems.size)

            // Submit when idle -> only the 1 ready item is enqueued
            viewModel.onDismissQueueBusyDialog()
            queueFacade.busyFlow.value = false
            viewModel.onSubmitBatch()
            advanceUntilIdle()

            assertEquals(1, queueFacade.enqueuedItems.size)
            assertEquals(BatchJobType.REMOVE, queueFacade.lastJobType)
            assertTrue(viewModel.uiState.value.items.isEmpty())
            // Confirmed mask was learned into habit repo
            assertEquals(1, habitRepo.getAllRules().first().confirmCount)

            // Habit reset clears all rules
            viewModel.onRequestResetHabits()
            assertTrue(viewModel.uiState.value.showResetHabitsConfirm)
            viewModel.onConfirmResetHabits()
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.showResetHabitsConfirm)
            assertTrue(habitRepo.getAllRules().isEmpty())
        }

    @Test
    fun `LOW_PENDING_CONFIRM candidates default to unconfirmed and skipped until confirmed (P1-2)`() =
        runTest(testDispatcher) {
            val habitRepo = InMemoryHabitRepository()
            val queueFacade = FakeBatchQueueFacade()
            val lowConfDetector = object : TestCandidateDetector {
                override suspend fun detect(bitmap: Bitmap): List<WatermarkCandidate> = listOf(
                    WatermarkCandidate(
                        id = "low-1",
                        rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f),
                        featureType = HabitFeatureType.TEXT,
                        baseScore = 0.50f, // [0.40, 0.65) -> LOW_PENDING_CONFIRM
                        isFromDetector = true,
                    ),
                )
            }

            val viewModel = buildViewModel(
                detector = lowConfDetector,
                habitEngine = HabitLearningEngine(habitRepo),
                queueFacade = queueFacade,
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/low")))
            advanceUntilIdle()

            val item = viewModel.uiState.value.items.first()
            assertEquals(DetectionStatus.LOW_CONFIDENCE, item.detectionStatus)
            assertFalse(item.maskRects.first().isConfirmed)
            assertTrue(item.isSkipped)
            assertFalse(item.hasValidMask)
            assertEquals(0, viewModel.uiState.value.readyToRepairCount)

            // Submitting while unconfirmed must NOT enqueue or pollute habit rules
            viewModel.onSubmitBatch()
            advanceUntilIdle()
            assertEquals(0, queueFacade.enqueuedItems.size)
            assertTrue(habitRepo.getAllRules().isEmpty())

            // User explicitly confirms the pending candidate -> now ready for batch
            val lowCandId = viewModel.uiState.value.items.first().maskRects.first().id
            viewModel.onToggleCandidateConfirmed(item.id, lowCandId)
            advanceUntilIdle()
            assertEquals(1, viewModel.uiState.value.readyToRepairCount)
            assertTrue(viewModel.uiState.value.items.first().maskRects.first().isConfirmed)
        }

    @Test
    fun `updating candidate rect in-place does not increment reject_count and removing deletes staged file`() =
        runTest(testDispatcher) {
            val habitRepo = InMemoryHabitRepository()
            val staging = FakeStagingManager()
            val configStore = WatermarkRemoveJobConfigStore()
            val detector = TestCandidateDetector { listOf(
                    WatermarkCandidate(
                        id = "drag-1",
                        rect = NormalizedRect(0.70f, 0.80f, 0.90f, 0.90f),
                        baseScore = 0.72f,
                        isFromDetector = true,
                    ),
                )
            }
            val viewModel = buildViewModel(
                detector = detector,
                habitEngine = HabitLearningEngine(habitRepo),
                queueFacade = FakeBatchQueueFacade(),
                stagingManager = staging,
                configStore = configStore,
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/drag")))
            advanceUntilIdle()
            val item = viewModel.uiState.value.items.first()

            val movedRect = NormalizedRect(0.60f, 0.75f, 0.85f, 0.88f)
            val dragCandId = item.maskRects.first().id
            viewModel.onUpdateCandidateRect(item.id, dragCandId, movedRect)
            advanceUntilIdle()

            assertEquals(movedRect, viewModel.uiState.value.items.first().maskRects.first().rect)
            // Moving/resizing MUST NOT increment reject_count
            assertTrue(habitRepo.getAllRules().isEmpty())

            // Removing item from grid deletes its staged file
            viewModel.onRemoveItemFromGrid(item.id)
            advanceUntilIdle()
            assertEquals(listOf(item.stagingPath), staging.deletedFiles)

            // ConfigStore enforces bounded capacity
            for (i in 1..(WatermarkRemoveJobConfigStore.MAX_CAPACITY + 2)) {
                configStore.register("rm-$i", WatermarkRemoveJobSnapshot(emptyMap()))
            }
            assertEquals(WatermarkRemoveJobConfigStore.MAX_CAPACITY, configStore.size())
        }

    @Test
    fun `mask covering over 50 percent triggers non-blocking warning and still allows batch submit (EC-04)`() =
        runTest(testDispatcher) {
            val habitRepo = InMemoryHabitRepository()
            val queueFacade = FakeBatchQueueFacade()
            val emptyDetector = object : TestCandidateDetector {
                override suspend fun detect(bitmap: Bitmap): List<WatermarkCandidate> = emptyList()
            }
            val viewModel = buildViewModel(
                detector = emptyDetector,
                habitEngine = HabitLearningEngine(habitRepo),
                queueFacade = queueFacade,
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/huge_mask")))
            advanceUntilIdle()
            val item = viewModel.uiState.value.items.first()
            viewModel.onOpenItemEditor(item.id)
            advanceUntilIdle()

            // Add manual rect covering 0.8 x 0.8 = 64% (> 50% threshold)
            viewModel.onAddManualRect(item.id, NormalizedRect(0.1f, 0.1f, 0.9f, 0.9f))
            advanceUntilIdle()

            val updated = viewModel.uiState.value.items.first()
            assertTrue(
                "Expected maskAreaRatio > 0.50, got ${updated.maskAreaRatio}",
                updated.maskAreaRatio > BatchConstants.MASK_AREA_WARNING_THRESHOLD,
            )
            assertTrue("Expected showLargeMaskWarning for 64% mask", viewModel.uiState.value.showLargeMaskWarning)
            assertTrue(updated.isReadyForBatch)

            // Non-blocking: user must still be able to submit the batch
            viewModel.onSubmitBatch()
            advanceUntilIdle()
            assertEquals(1, queueFacade.enqueuedItems.size)
        }

    @Test
    fun `grid removal and deleting manual rect never increment reject_count`() =
        runTest(testDispatcher) {
            val habitRepo = InMemoryHabitRepository()
            val detector = TestCandidateDetector { listOf(
                    WatermarkCandidate(
                        id = "det-1",
                        rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f),
                        featureType = HabitFeatureType.TEXT,
                        baseScore = 0.72f,
                        isFromDetector = true,
                    ),
                )
            }
            val viewModel = buildViewModel(
                detector = detector,
                habitEngine = HabitLearningEngine(habitRepo),
                queueFacade = FakeBatchQueueFacade(),
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/a"), Uri.parse("content://media/b")))
            advanceUntilIdle()
            val itemA = viewModel.uiState.value.items[0]
            val itemB = viewModel.uiState.value.items[1]

            // Add a manual box (isFromDetector = false) on itemA and delete it in editor -> MUST NOT pollute reject_count
            viewModel.onAddManualRect(itemA.id, NormalizedRect(0.1f, 0.1f, 0.3f, 0.2f))
            advanceUntilIdle()
            val manualCand = viewModel.uiState.value.items.first { it.id == itemA.id }
                .maskRects.first { !it.isFromDetector }
            viewModel.onDeleteCandidateInEditor(itemA.id, manualCand.id)
            advanceUntilIdle()
            assertTrue(habitRepo.getAllRules().isEmpty())

            // Remove itemB (which has detector candidate det-1) from grid -> MUST NOT pollute reject_count
            viewModel.onRemoveItemFromGrid(itemB.id)
            advanceUntilIdle()
            assertTrue(habitRepo.getAllRules().isEmpty())
        }

    @Test
    fun `onCleared cleans unsubmitted staging session but preserves submitted session`() =
        runTest(testDispatcher) {
            val onClearedMethod = androidx.lifecycle.ViewModel::class.java
                .getDeclaredMethod("onCleared")
                .apply { isAccessible = true }
            val detector = TestCandidateDetector { listOf(
                    WatermarkCandidate(
                        rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f),
                        baseScore = 0.75f,
                    ),
                )
            }

            // Case 1: Abandoned before submit -> cleans unsubmitted session
            val abandonedStaging = FakeStagingManager()
            val abandonedVm = buildViewModel(
                detector = detector,
                habitEngine = HabitLearningEngine(InMemoryHabitRepository()),
                queueFacade = FakeBatchQueueFacade(),
                stagingManager = abandonedStaging,
            )
            val abandonedSessionId = abandonedVm.uiState.value.sessionId
            abandonedVm.onImagesPicked(listOf(Uri.parse("content://media/201")))
            advanceUntilIdle()
            onClearedMethod.invoke(abandonedVm)
            advanceUntilIdle()
            assertEquals(listOf(abandonedSessionId), abandonedStaging.cleanedSessions)

            // Case 2: Submitted -> preserves submitted session for background worker
            val submittedStaging = FakeStagingManager()
            val submittedVm = buildViewModel(
                detector = detector,
                habitEngine = HabitLearningEngine(InMemoryHabitRepository()),
                queueFacade = FakeBatchQueueFacade(),
                stagingManager = submittedStaging,
            )
            submittedVm.onImagesPicked(listOf(Uri.parse("content://media/202")))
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
    fun `OFFLINE desktop blocks REMOVE submit with clear message while still allowing manual masking`() =
        runTest(testDispatcher) {
            val queueFacade = FakeBatchQueueFacade()
            val offlineConnection = FakeDesktopConnectionManager(
                DesktopConnectionStatus(state = DesktopConnectionState.OFFLINE),
            )
            val viewModel = buildViewModel(
                detector = object : TestCandidateDetector {
                    override suspend fun detect(bitmap: Bitmap) = emptyList<WatermarkCandidate>()
                },
                habitEngine = HabitLearningEngine(InMemoryHabitRepository()),
                queueFacade = queueFacade,
                connectionManager = offlineConnection,
            )

            viewModel.onImagesPicked(listOf(Uri.parse("content://media/offline_img")))
            advanceUntilIdle()
            val item = viewModel.uiState.value.items.first()
            assertEquals(DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP, viewModel.uiState.value.snackbarMessage)

            // User can still manually draw mask in editor even when offline
            viewModel.onAddManualRect(item.id, NormalizedRect(0.7f, 0.8f, 0.9f, 0.9f))
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.items.first().hasValidMask)

            // Attempting to submit REMOVE while offline MUST be blocked
            viewModel.onSubmitBatch()
            advanceUntilIdle()
            assertEquals(0, queueFacade.enqueuedItems.size)
            assertEquals(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP, viewModel.uiState.value.snackbarMessage)

            // H-1: Trial preview while offline must NOT run local inpainting
            viewModel.onRunTrialPreview()
            assertEquals(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP, viewModel.uiState.value.snackbarMessage)
        }

    private fun interface TestCandidateDetector {
        suspend fun detect(bitmap: Bitmap): List<WatermarkCandidate>
    }

    private fun buildViewModel(
        detector: TestCandidateDetector,
        habitEngine: HabitLearningEngine,
        queueFacade: FakeBatchQueueFacade,
        stagingManager: BatchStagingManager = FakeStagingManager(),
        configStore: WatermarkRemoveJobConfigStore = WatermarkRemoveJobConfigStore(),
        connectionManager: DesktopConnectionManager = FakeDesktopConnectionManager(
            DesktopConnectionStatus(
                state = DesktopConnectionState.ONLINE,
                credentials = DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("192.168.1.50"), 8765, "tok", 1L),
                activeIp = "192.168.1.50",
            ),
        ),
        remoteJobStore: DesktopRemoteJobStore = DesktopRemoteJobStore(),
        manifestStore: BatchJobManifestStore = BatchJobManifestStore(androidx.test.core.app.ApplicationProvider.getApplicationContext()),
    ): WatermarkRemoveViewModel = WatermarkRemoveViewModel(
        habitLearningEngine = habitEngine,
        batchStagingManager = stagingManager,
        bitmapLoader = FakeBitmapLoader(),
        batchQueueFacade = queueFacade,
        configStore = configStore,
        processingRouter = ProcessingRouter(connectionManager),
        desktopConnectionManager = connectionManager,
        desktopApiClient = DetectorBridgingApiClient(detector),
        desktopRemoteJobStore = remoteJobStore,
        manifestStore = manifestStore,
        ioDispatcher = testDispatcher,
        applicationScope = CoroutineScope(testDispatcher),
    )

    private class FakeDesktopConnectionManager(
        initial: DesktopConnectionStatus,
    ) : DesktopConnectionManager {
        override val connectionStatus: StateFlow<DesktopConnectionStatus> = MutableStateFlow(initial)
        override suspend fun refreshHealth(): AppResult<DesktopHealthInfo> = AppResult.Failure(AppError.DesktopOffline("stub"))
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

    private class DetectorBridgingApiClient(
        private val detector: TestCandidateDetector,
    ) : DesktopApiClient {
        override suspend fun checkHealth(baseUrl: String) = AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pair(baseUrl: String, pairingCode: String, deviceName: String) =
            AppResult.Failure(AppError.DesktopOffline("stub"))

        override suspend fun detect(endpoint: DesktopActiveEndpoint, imageBytes: ByteArray, fileName: String): AppResult<List<DesktopDetectedCandidate>> {
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val cands = detector.detect(bmp)
            bmp.recycle()
            return AppResult.Success(
                cands.map { c ->
                    DesktopDetectedCandidate(
                        normLeft = c.rect.left,
                        normTop = c.rect.top,
                        normRight = c.rect.right,
                        normBottom = c.rect.bottom,
                        score = c.baseScore,
                        label = c.featureType.name,
                    )
                },
            )
        }

        override suspend fun createJob(
            endpoint: DesktopActiveEndpoint,
            mode: BatchJobType,
            totalItems: Int,
            saveBackupOnServer: Boolean,
            globalConfigJson: String?,
        ) = AppResult.Success(DesktopCreateJobResponse("r1", "QUEUED"))

        override suspend fun uploadJobItem(
            endpoint: DesktopActiveEndpoint,
            remoteJobId: String,
            clientItemId: String,
            imageFile: File,
            displayName: String,
            maskPngBytes: ByteArray?,
            itemConfigJson: String?,
        ) = AppResult.Success(Unit)

        override suspend fun startJob(endpoint: DesktopActiveEndpoint, remoteJobId: String) = AppResult.Success(Unit)
        override suspend fun getJobStatus(endpoint: DesktopActiveEndpoint, remoteJobId: String) =
            AppResult.Success(DesktopJobStatusResponse(remoteJobId, "COMPLETED"))

        override suspend fun cancelJob(endpoint: DesktopActiveEndpoint, remoteJobId: String) = AppResult.Success(Unit)
        override suspend fun downloadItemResult(endpoint: DesktopActiveEndpoint, remoteJobId: String, clientItemId: String) =
            AppResult.Success(byteArrayOf(1, 2, 3))
    }

    private class FakeStagingManager : BatchStagingManager {
        val deletedFiles = mutableListOf<String>()
        val cleanedSessions = mutableListOf<String>()

        override suspend fun stageUri(sessionId: String, sourceUri: Uri, preferredName: String?) =
            AppResult.Success(
                StagedFile(
                    sourceUri = sourceUri.toString(),
                    stagingPath = "/cache/batch_staging/$sessionId/${sourceUri.lastPathSegment}.jpg",
                    displayName = "${sourceUri.lastPathSegment ?: "img"}.jpg",
                    mimeType = "image/jpeg",
                ),
            )

        override suspend fun stageUris(sessionId: String, sourceUris: List<Uri>) = AppResult.Success(emptyList<StagedFile>())
        override suspend fun deleteStagedFile(stagingPath: String) {
            deletedFiles += stagingPath
        }

        override suspend fun cleanupSession(sessionId: String) {
            cleanedSessions += sessionId
        }

        override suspend fun cleanupOrphanedSessions(activeSessionIds: Set<String>) = Unit
    }

    private class FakeBitmapLoader : BitmapLoader {
        override suspend fun decodeUprightBounds(source: ImageSource) = AppResult.Success(ImageSize(100, 100))
        override suspend fun loadBitmap(source: ImageSource, maxLongEdgePx: Int?, checkHeapSafety: Boolean) =
            AppResult.Success(
                LoadedBitmap(
                    bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) },
                    originalSize = ImageSize(64, 64),
                    mimeType = "image/jpeg",
                    exifOrientation = 1,
                ),
            )
    }

    private class FakeBatchQueueFacade : BatchQueueFacade {
        val busyFlow = MutableStateFlow(false)
        val enqueuedItems = mutableListOf<BatchEnqueueItem>()
        var lastJobType: BatchJobType? = null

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
            lastJobType = jobType
            enqueuedItems += items
            return AppResult.Success(jobId)
        }

        override suspend fun cancelActiveJob(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun clearFinishedHistory(): Int = 0
        override suspend fun loadComparisonPair(item: BatchJobItem, maxLongEdgePx: Int): AppResult<ComparisonImagePair> =
            AppResult.Failure(AppError.NotFound("stub"))
    }

    private class InMemoryHabitRepository : HabitRepository {
        private val rules = mutableListOf<WatermarkHabitRule>()

        override fun observeAllRules(): Flow<List<WatermarkHabitRule>> = emptyFlow()
        override suspend fun getAllRules(): List<WatermarkHabitRule> = rules.toList()
        override suspend fun findRule(
            positionBucket: String,
            aspectRatioBucket: AspectRatioBucket,
            featureType: HabitFeatureType,
        ): WatermarkHabitRule? = rules.firstOrNull {
            it.positionBucket == positionBucket &&
                it.aspectRatioBucket == aspectRatioBucket &&
                it.featureType == featureType
        }

        override suspend fun upsertRule(rule: WatermarkHabitRule): Long {
            val idx = rules.indexOfFirst {
                it.positionBucket == rule.positionBucket &&
                    it.aspectRatioBucket == rule.aspectRatioBucket &&
                    it.featureType == rule.featureType
            }
            return if (idx >= 0) {
                rules[idx] = rule.copy(ruleId = rules[idx].ruleId)
                rules[idx].ruleId
            } else {
                val id = (rules.size + 1).toLong()
                rules += rule.copy(ruleId = id)
                id
            }
        }

        override suspend fun resetAllRules(): Int {
            val count = rules.size
            rules.clear()
            return count
        }
    }
}
