package com.markcraft.core.batch.desktop

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.markcraft.core.batch.BatchCancellationRegistry
import com.markcraft.core.batch.NotificationThrottler
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.DesktopCredentials
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.BatchHistoryRepository
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.contract.NoOpBatchStagingManager
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.loader.LoadedBitmap
import com.markcraft.core.media.saver.MediaStoreSaver
import com.markcraft.core.media.saver.SaveImageRequest
import com.markcraft.core.media.saver.SaveStreamImageRequest
import com.markcraft.core.media.saver.SavedImageResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DesktopRemoteBatchRunnerTest {

    @Test
    fun `happy path uploads, retries transient poll error, stream-saves PNG, and deletes staged file after save (H-4, M-4)`() =
        runTest {
            val stagedFile = File.createTempFile("mc_runner_ok_", ".png").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
                deleteOnExit()
            }
            val repo = FakeBatchHistoryRepository()
            val staging = RecordingStagingManager()
            val saver = RecordingStreamSaver()
            var pollCalls = 0

            val api = StubDesktopApiClient(
                onGetJobStatus = { _, jobId ->
                    pollCalls++
                    when (pollCalls) {
                        1 -> AppResult.Failure(AppError.NetworkError("transient wifi blip"))
                        else -> AppResult.Success(
                            DesktopJobStatusResponse(
                                jobId = jobId,
                                status = "COMPLETED",
                                items = listOf(DesktopRemoteItemStatus("1", "COMPLETED")),
                            ),
                        )
                    }
                },
                resultMimeType = "image/png",
                resultBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
            )

            val runner = buildRunner(api = api, repo = repo, staging = staging, saver = saver)
            val job = BatchJob("j1", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
            val item = BatchJobItem(1L, "j1", "content://in/1", stagedFile.absolutePath, null, "photo.png", BatchItemStatus.WAITING, null, null, 0)
            repo.createJob(job, listOf(item))

            val outcome = runner.run(
                job = job,
                items = listOf(item),
                payload = DesktopRemoteJobPayload(),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )

            assertEquals(BatchJobStatus.COMPLETED_ALL, outcome.terminalStatus)
            assertEquals(1, outcome.completedCount)
            assertEquals(0, outcome.failedCount)
            assertEquals(2, pollCalls)
            assertEquals(listOf("image/png"), saver.savedMimeTypes)
            assertEquals(listOf(stagedFile.absolutePath), staging.deletedFiles)
            stagedFile.delete()
        }

    @Test
    fun `remote FAILED terminal status converges unsettled items to FAILED and never returns COMPLETED_ALL (H-6)`() =
        runTest {
            val stagedFile = File.createTempFile("mc_runner_fail_", ".jpg").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                deleteOnExit()
            }
            val repo = FakeBatchHistoryRepository()
            val api = StubDesktopApiClient(
                onGetJobStatus = { _, jobId ->
                    // Remote job terminates FAILED without reporting item "1" as FAILED
                    AppResult.Success(
                        DesktopJobStatusResponse(
                            jobId = jobId,
                            status = "FAILED",
                            items = listOf(DesktopRemoteItemStatus("1", "PENDING")),
                        ),
                    )
                },
            )

            val runner = buildRunner(api = api, repo = repo)
            val job = BatchJob("j-fail", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
            val item = BatchJobItem(1L, "j-fail", "content://in/1", stagedFile.absolutePath, null, "a.jpg", BatchItemStatus.WAITING, null, null, 0)
            repo.createJob(job, listOf(item))

            val outcome = runner.run(
                job = job,
                items = listOf(item),
                payload = DesktopRemoteJobPayload(),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )

            assertEquals(BatchJobStatus.COMPLETED_WITH_ERRORS, outcome.terminalStatus)
            assertEquals(0, outcome.completedCount)
            assertEquals(1, outcome.failedCount)
            assertEquals(BatchItemStatus.FAILED, repo.getJobItems("j-fail").first().status)
            stagedFile.delete()
        }

    @Test
    fun `user cancel and timeout signal forward cancelJob and return CANCELLED or INTERRUPTED`() = runTest {
        val stagedFile = File.createTempFile("mc_runner_cancel_", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val repo = FakeBatchHistoryRepository()
        val cancelRegistry = BatchCancellationRegistry()
        val api = StubDesktopApiClient(
            onGetJobStatus = { _, jobId ->
                AppResult.Success(
                    DesktopJobStatusResponse(
                        jobId = jobId,
                        status = "CANCELLED",
                        items = listOf(DesktopRemoteItemStatus("1", "CANCELLED")),
                    ),
                )
            },
        )
        val runner = buildRunner(api = api, repo = repo, cancelRegistry = cancelRegistry)
        val job = BatchJob("j-cancel", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
        val item = BatchJobItem(1L, "j-cancel", "content://in/1", stagedFile.absolutePath, null, "c.jpg", BatchItemStatus.WAITING, null, null, 0)
        repo.createJob(job, listOf(item))

        cancelRegistry.requestCancel("j-cancel")
        val cancelOutcome = runner.run(
            job = job,
            items = listOf(item),
            payload = DesktopRemoteJobPayload(),
            onProgress = {},
            throttler = NotificationThrottler(),
            isTimeoutSignal = { false },
            pollIntervalMs = 1L,
        )
        assertEquals(BatchJobStatus.CANCELLED, cancelOutcome.terminalStatus)
        assertTrue(api.cancelCalls >= 1)

        // Timeout signal during upload -> INTERRUPTED
        val job2 = BatchJob("j-timeout", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
        val item2 = BatchJobItem(2L, "j-timeout", "content://in/2", stagedFile.absolutePath, null, "t.jpg", BatchItemStatus.WAITING, null, null, 0)
        repo.createJob(job2, listOf(item2))
        val timeoutOutcome = runner.run(
            job = job2,
            items = listOf(item2),
            payload = DesktopRemoteJobPayload(),
            onProgress = {},
            throttler = NotificationThrottler(),
            isTimeoutSignal = { true },
            pollIntervalMs = 1L,
        )
        assertEquals(BatchJobStatus.INTERRUPTED, timeoutOutcome.terminalStatus)
        stagedFile.delete()
    }

    @Test
    fun `ADD job signals fallbackToLocalRequired when desktop createJob fails with NetworkError (H-2)`() =
        runTest {
            val repo = FakeBatchHistoryRepository()
            val api = StubDesktopApiClient(
                createJobResult = AppResult.Failure(AppError.NetworkError("connection refused")),
            )
            val runner = buildRunner(api = api, repo = repo)
            val job = BatchJob("j-add-fallback", BatchJobType.ADD, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
            val item = BatchJobItem(1L, "j-add-fallback", "content://in/1", null, null, "a.jpg", BatchItemStatus.WAITING, null, null, 0)
            repo.createJob(job, listOf(item))

            val outcome = runner.run(
                job = job,
                items = listOf(item),
                payload = DesktopRemoteJobPayload(),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )

            assertTrue(outcome.fallbackToLocalRequired)

            // REMOVE job MUST NOT fall back locally
            val rmJob = BatchJob("j-rm-no-fallback", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
            repo.createJob(rmJob, listOf(item.copy(jobId = "j-rm-no-fallback")))
            val rmOutcome = runner.run(
                job = rmJob,
                items = listOf(item.copy(jobId = "j-rm-no-fallback")),
                payload = DesktopRemoteJobPayload(),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )
            assertFalse(rmOutcome.fallbackToLocalRequired)
            assertEquals(BatchJobStatus.COMPLETED_WITH_ERRORS, rmOutcome.terminalStatus)
        }

    @Test
    fun `PROCESSING item is resumed on re-entry and marked FAILED when staging file is missing (R2-M2)`() =
        runTest {
            val repo = FakeBatchHistoryRepository()
            val api = StubDesktopApiClient()
            val runner = buildRunner(api = api, repo = repo)
            val job = BatchJob("j-resume", BatchJobType.REMOVE, BatchJobStatus.RUNNING, 1, 0, 0, 1_000L)
            val stuckProcessing = BatchJobItem(
                itemId = 50L,
                jobId = "j-resume",
                sourceUri = "content://in/50",
                stagingPath = "/nonexistent/missing_50.jpg",
                outputUri = null,
                displayName = "stuck.jpg",
                status = BatchItemStatus.PROCESSING,
                errorCode = null,
                errorMessage = null,
                sequenceIndex = 0,
            )
            repo.createJob(job, listOf(stuckProcessing))

            val outcome = runner.run(
                job = job,
                items = listOf(stuckProcessing),
                payload = DesktopRemoteJobPayload(),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )

            assertEquals(BatchJobStatus.COMPLETED_WITH_ERRORS, outcome.terminalStatus)
            assertEquals(1, outcome.failedCount)
            assertEquals(BatchItemStatus.FAILED, repo.getJobItems("j-resume").first().status)
            assertEquals("STAGING_MISSING", repo.getJobItems("j-resume").first().errorCode)
        }

    @Test
    fun `rotated EXIF alignment failure marks item FAILED instead of uploading misaligned image (R2-L1)`() =
        runTest {
            val rotatedFile = File.createTempFile("mc_rotated_r2l1_", ".jpg").apply { deleteOnExit() }
            val bmp = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            rotatedFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            ExifInterface(rotatedFile).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }

            val repo = FakeBatchHistoryRepository()
            val api = StubDesktopApiClient()
            // StubBitmapLoader always returns Failure -> alignment fails -> must NOT upload unrotated file
            val runner = buildRunner(api = api, repo = repo)
            val job = BatchJob("j-exif", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
            val item = BatchJobItem(60L, "j-exif", "content://in/60", rotatedFile.absolutePath, null, "rot.jpg", BatchItemStatus.WAITING, null, null, 0)
            repo.createJob(job, listOf(item))

            val outcome = runner.run(
                job = job,
                items = listOf(item),
                payload = DesktopRemoteJobPayload(
                    perItemMaskPngProvider = mapOf(0 to { _, _ -> byteArrayOf(1, 2, 3) }),
                ),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )

            assertEquals(0, api.uploadCalls)
            assertEquals(1, outcome.failedCount)
            assertEquals(DesktopRemoteBatchRunner.EXIF_ALIGN_FAILED_CODE, repo.getJobItems("j-exif").first().errorCode)
            rotatedFile.delete()
        }

    @Test
    fun `HTTP 401 or 403 PermissionDenied marks DesktopConnectionManager offline immediately (R2-L2)`() =
        runTest {
            val repo = FakeBatchHistoryRepository()
            val connManager = OnlineConnectionManager()
            val api = StubDesktopApiClient(
                createJobResult = AppResult.Failure(AppError.PermissionDenied("HTTP 401")),
            )
            val runner = buildRunner(api = api, repo = repo, connectionManager = connManager)
            val job = BatchJob("j-401", BatchJobType.REMOVE, BatchJobStatus.QUEUED, 1, 0, 0, 1_000L)
            val item = BatchJobItem(70L, "j-401", "content://in/70", null, null, "a.jpg", BatchItemStatus.WAITING, null, null, 0)
            repo.createJob(job, listOf(item))

            runner.run(
                job = job,
                items = listOf(item),
                payload = DesktopRemoteJobPayload(),
                onProgress = {},
                throttler = NotificationThrottler(),
                isTimeoutSignal = { false },
                pollIntervalMs = 1L,
            )

            assertEquals(1, connManager.markOfflineCalls)
        }

    private fun buildRunner(
        api: DesktopApiClient,
        repo: BatchHistoryRepository,
        staging: BatchStagingManager = RecordingStagingManager(),
        saver: MediaStoreSaver = RecordingStreamSaver(),
        cancelRegistry: BatchCancellationRegistry = BatchCancellationRegistry(),
        connectionManager: DesktopConnectionManager = OnlineConnectionManager(),
    ): DesktopRemoteBatchRunner = DesktopRemoteBatchRunner(
        connectionManager = connectionManager,
        apiClient = api,
        batchHistoryRepository = repo,
        batchStagingManager = staging,
        bitmapLoader = StubBitmapLoader(),
        mediaStoreSaver = saver,
        cancellationRegistry = cancelRegistry,
        manifestStore = BatchJobManifestStore(manifestDir = null),
    )

    private class OnlineConnectionManager : DesktopConnectionManager {
        var markOfflineCalls = 0
        override val connectionStatus: StateFlow<DesktopConnectionStatus> = MutableStateFlow(
            DesktopConnectionStatus(
                state = DesktopConnectionState.ONLINE,
                credentials = DesktopCredentials("srv", "PC", listOf("192.168.1.50"), 8765, "tok", 1L),
                activeIp = "192.168.1.50",
            ),
        )
        override suspend fun refreshHealth(): AppResult<DesktopHealthInfo> = AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairWithPayload(payload: DesktopPairingPayload, fromBluetooth: Boolean) =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairWithRawInput(rawInput: String) = AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairManually(ip: String, port: Int, pairingCode: String) =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun unpair() = Unit
        override fun activeEndpoint(): DesktopActiveEndpoint = DesktopActiveEndpoint("http://192.168.1.50:8765", "tok")
        override fun markOffline(reason: String?) {
            markOfflineCalls++
        }
    }

    private class StubDesktopApiClient(
        private val createJobResult: AppResult<DesktopCreateJobResponse> = AppResult.Success(
            DesktopCreateJobResponse("remote-1", "QUEUED"),
        ),
        private val onGetJobStatus: (DesktopActiveEndpoint, String) -> AppResult<DesktopJobStatusResponse> = { _, id ->
            AppResult.Success(DesktopJobStatusResponse(id, "COMPLETED"))
        },
        private val resultMimeType: String? = "image/jpeg",
        private val resultBytes: ByteArray = byteArrayOf(1, 2, 3),
    ) : DesktopApiClient {
        var cancelCalls = 0
        var uploadCalls = 0
        override suspend fun checkHealth(baseUrl: String) = AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pair(baseUrl: String, pairingCode: String, deviceName: String) =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun detect(endpoint: DesktopActiveEndpoint, imageBytes: ByteArray, fileName: String) =
            AppResult.Success(emptyList<com.markcraft.core.common.model.DesktopDetectedCandidate>())
        override suspend fun createJob(
            endpoint: DesktopActiveEndpoint,
            mode: BatchJobType,
            totalItems: Int,
            saveBackupOnServer: Boolean,
            globalConfigJson: String?,
        ) = createJobResult
        override suspend fun uploadJobItem(
            endpoint: DesktopActiveEndpoint,
            remoteJobId: String,
            clientItemId: String,
            imageFile: File,
            displayName: String,
            maskPngBytes: ByteArray?,
            itemConfigJson: String?,
        ): AppResult<Unit> {
            uploadCalls++
            return AppResult.Success(Unit)
        }
        override suspend fun startJob(endpoint: DesktopActiveEndpoint, remoteJobId: String) = AppResult.Success(Unit)
        override suspend fun getJobStatus(endpoint: DesktopActiveEndpoint, remoteJobId: String) =
            onGetJobStatus(endpoint, remoteJobId)
        override suspend fun cancelJob(endpoint: DesktopActiveEndpoint, remoteJobId: String): AppResult<Unit> {
            cancelCalls++
            return AppResult.Success(Unit)
        }
        override suspend fun downloadItemResult(endpoint: DesktopActiveEndpoint, remoteJobId: String, clientItemId: String) =
            AppResult.Success(resultBytes)
        override suspend fun <T> downloadItemResultStream(
            endpoint: DesktopActiveEndpoint,
            remoteJobId: String,
            clientItemId: String,
            consumer: suspend (mimeType: String?, stream: InputStream) -> AppResult<T>,
        ): AppResult<T> = consumer(resultMimeType, ByteArrayInputStream(resultBytes))
    }

    private class RecordingStagingManager(
        private val delegate: BatchStagingManager = NoOpBatchStagingManager(),
    ) : BatchStagingManager by delegate {
        val deletedFiles = mutableListOf<String>()
        override suspend fun deleteStagedFile(stagingPath: String) {
            deletedFiles += stagingPath
        }
    }

    private class RecordingStreamSaver : MediaStoreSaver {
        val savedMimeTypes = mutableListOf<String?>()
        override suspend fun save(request: SaveImageRequest) = AppResult.Success(
            SavedImageResult(Uri.parse("content://out/1"), "out.jpg", "image/jpeg"),
        )
        override suspend fun saveFromStream(request: SaveStreamImageRequest): AppResult<SavedImageResult> {
            savedMimeTypes += request.responseMimeType
            request.inputStream.readBytes()
            return AppResult.Success(
                SavedImageResult(
                    outputUri = Uri.parse("content://out/stream"),
                    displayName = request.originalDisplayName,
                    mimeType = request.responseMimeType ?: "image/jpeg",
                ),
            )
        }
    }

    private class StubBitmapLoader : BitmapLoader {
        override suspend fun decodeUprightBounds(source: ImageSource) = AppResult.Success(ImageSize(100, 100))
        override suspend fun loadBitmap(source: ImageSource, maxLongEdgePx: Int?, checkHeapSafety: Boolean): AppResult<LoadedBitmap> =
            AppResult.Failure(AppError.NotFound("stub"))
    }

    private class FakeBatchHistoryRepository : BatchHistoryRepository {
        private val jobs = linkedMapOf<String, BatchJob>()
        private val items = linkedMapOf<String, MutableList<BatchJobItem>>()
        override fun observeActiveJob(): Flow<BatchJob?> = emptyFlow()
        override fun observeRecentFinishedJobs(limit: Int): Flow<List<BatchJob>> = emptyFlow()
        override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> = emptyFlow()
        override suspend fun getJobById(jobId: String): BatchJob? = jobs[jobId]
        override suspend fun getJobItems(jobId: String): List<BatchJobItem> = items[jobId]?.toList().orEmpty()
        override suspend fun getResidualUnfinishedJobs(createdBeforeMillis: Long): List<BatchJob> = emptyList()
        override suspend fun createJob(job: BatchJob, items: List<BatchJobItem>) {
            jobs[job.jobId] = job
            this.items[job.jobId] = items.toMutableList()
        }
        override suspend fun updateJobProgress(jobId: String, status: BatchJobStatus, completedCount: Int, failedCount: Int, finishedAt: Long?) {
            jobs[jobId]?.let { jobs[jobId] = it.copy(status = status, completedCount = completedCount, failedCount = failedCount, finishedAt = finishedAt) }
        }
        override suspend fun updateItemStatus(itemId: Long, status: BatchItemStatus, outputUri: String?, errorCode: String?, errorMessage: String?) {
            items.values.forEach { list ->
                val idx = list.indexOfFirst { it.itemId == itemId }
                if (idx >= 0) {
                    list[idx] = list[idx].copy(status = status, outputUri = outputUri ?: list[idx].outputUri, errorCode = errorCode, errorMessage = errorMessage)
                }
            }
        }
        override suspend fun markRemainingItemsStatus(jobId: String, targetStatus: BatchItemStatus, errorCode: String?, errorMessage: String?): Int = 0
        override suspend fun finishJobAndPrune(jobId: String, terminalStatus: BatchJobStatus, completedCount: Int, failedCount: Int, finishedAt: Long): Int = 0
        override suspend fun clearFinishedHistory(): Int = 0
        override suspend fun recoverInterruptedJobs(jobIds: List<String>, nowMillis: Long): Int = 0
    }
}
