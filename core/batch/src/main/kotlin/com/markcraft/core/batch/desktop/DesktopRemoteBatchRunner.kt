package com.markcraft.core.batch.desktop

import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import com.markcraft.core.batch.BatchCancellationRegistry
import com.markcraft.core.batch.BatchProgressNotification
import com.markcraft.core.batch.NotificationThrottler
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.BatchHistoryRepository
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.saver.MediaStoreSaver
import com.markcraft.core.media.saver.OutputImageFormat
import com.markcraft.core.media.saver.SaveStreamImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Executes a batch job on the paired Desktop GPU Server via API v1 (SPEC_DELTA_V2.md §3 & §4):
 * - **H-2**: If `ADD` fails before processing starts due to offline/network error, signals
 *   `fallbackToLocalRequired = true` so [com.markcraft.core.batch.BatchExecutionEngine] seamlessly
 *   degrades to local phone rendering.
 * - **H-4**: Streams completed results directly from OkHttp into [MediaStoreSaver.saveFromStream]
 *   preserving PNG/WebP/JPEG encoding, EXIF, and `stripGpsMetadata` without double compression or
 *   full-res heap spikes; deletes each staged file only after its output is persisted.
 * - **H-5**: Aligns rotated EXIF images upright before uploading alongside upright `mask.png`.
 * - **H-6**: Strictly maps remote terminal statuses (`FAILED`/`INTERRUPTED`/`CANCELLED`) and
 *   converges all unsettled items so nothing stays stuck in `WAITING` or falsely reports `COMPLETED_ALL`.
 * - **M-4**: Retries transient polling `NetworkError` up to [DesktopConstants.JOB_POLL_MAX_CONSECUTIVE_RETRIES].
 */
@Singleton
class DesktopRemoteBatchRunner @Inject constructor(
    private val connectionManager: DesktopConnectionManager,
    private val apiClient: DesktopApiClient,
    private val batchHistoryRepository: BatchHistoryRepository,
    private val batchStagingManager: BatchStagingManager,
    private val bitmapLoader: BitmapLoader,
    private val mediaStoreSaver: MediaStoreSaver,
    private val cancellationRegistry: BatchCancellationRegistry,
    private val manifestStore: BatchJobManifestStore,
) {

    data class RemoteExecutionOutcome(
        val terminalStatus: BatchJobStatus,
        val completedCount: Int,
        val failedCount: Int,
        val fallbackToLocalRequired: Boolean = false,
    )

    /**
     * R2-M3: Best-effort cancellation of a persisted remote job (e.g., after Process Death)
     * so the Desktop GPU does not keep running an orphaned job or duplicate work.
     */
    suspend fun cancelRemoteJobIfPresent(remoteJobId: String?) {
        if (remoteJobId.isNullOrBlank()) return
        val endpoint = connectionManager.activeEndpoint() ?: return
        runCatching { apiClient.cancelJob(endpoint, remoteJobId) }
    }

    suspend fun run(
        job: BatchJob,
        items: List<BatchJobItem>,
        payload: DesktopRemoteJobPayload,
        onProgress: suspend (BatchProgressNotification) -> Unit,
        throttler: NotificationThrottler,
        isTimeoutSignal: () -> Boolean,
        pollIntervalMs: Long = DesktopConstants.JOB_POLL_INTERVAL_MS,
    ): RemoteExecutionOutcome {
        val jobId = job.jobId
        val totalCount = items.size
        var completedCount = items.count { it.status == BatchItemStatus.COMPLETED }
        var failedCount = items.count { it.status == BatchItemStatus.FAILED }

        val endpoint = connectionManager.activeEndpoint()
        if (endpoint == null) {
            // H-2: Auto-fallback ADD to local phone rendering when Desktop is unreachable
            if (job.jobType == BatchJobType.ADD) {
                return RemoteExecutionOutcome(
                    terminalStatus = BatchJobStatus.RUNNING,
                    completedCount = completedCount,
                    failedCount = failedCount,
                    fallbackToLocalRequired = true,
                )
            }
            return failAllRemaining(
                jobId = jobId,
                error = AppError.DesktopOffline(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP),
                completedCount = completedCount,
                totalCount = totalCount,
            )
        }

        batchHistoryRepository.updateJobProgress(
            jobId = jobId,
            status = BatchJobStatus.RUNNING,
            completedCount = completedCount,
            failedCount = failedCount,
            finishedAt = null,
        )
        if (throttler.shouldEmit(force = true)) {
            onProgress(
                BatchProgressNotification(
                    jobId = jobId,
                    jobType = job.jobType,
                    status = BatchJobStatus.RUNNING,
                    completedCount = completedCount,
                    failedCount = failedCount,
                    totalCount = totalCount,
                    isTerminal = false,
                ),
            )
        }

        val createResult = apiClient.createJob(
            endpoint = endpoint,
            mode = job.jobType,
            totalItems = items.size,
            saveBackupOnServer = payload.saveBackupOnServer,
            globalConfigJson = payload.globalConfigJson,
        )
        val remoteJobId = when (createResult) {
            is AppResult.Success -> {
                manifestStore.updateRemoteJobId(jobId, createResult.data.jobId)
                createResult.data.jobId
            }

            is AppResult.Failure -> {
                // R2-L2: Mark desktop offline/re-auth required on HTTP 401/403 as well as network errors
                if (createResult.error is AppError.PermissionDenied) {
                    connectionManager.markOffline(createResult.error.message)
                }
                val isReachabilityError = createResult.error is AppError.NetworkError ||
                    createResult.error is AppError.DesktopOffline
                if (isReachabilityError) {
                    connectionManager.markOffline(createResult.error.message)
                    // H-2: Before any item was processed on Desktop, auto-fallback ADD locally
                    if (job.jobType == BatchJobType.ADD) {
                        return RemoteExecutionOutcome(
                            terminalStatus = BatchJobStatus.RUNNING,
                            completedCount = completedCount,
                            failedCount = failedCount,
                            fallbackToLocalRequired = true,
                        )
                    }
                }
                return failAllRemaining(jobId, createResult.error, completedCount, totalCount)
            }
        }

        val uploadedByClientId = linkedMapOf<String, BatchJobItem>()
        // R2-M2: Include PROCESSING items so Process Death re-entry never skips mid-flight items
        val pendingItems = items.filter {
            it.status == BatchItemStatus.WAITING || it.status == BatchItemStatus.PROCESSING
        }

        // Phase 1: Upload staged images (EXIF-aligned for REMOVE per H-5) & masks
        for (item in pendingItems) {
            if (cancellationRegistry.isCancelRequested(jobId)) {
                apiClient.cancelJob(endpoint, remoteJobId)
                return RemoteExecutionOutcome(BatchJobStatus.CANCELLED, completedCount, failedCount)
            }
            if (isTimeoutSignal()) {
                apiClient.cancelJob(endpoint, remoteJobId)
                return RemoteExecutionOutcome(BatchJobStatus.INTERRUPTED, completedCount, failedCount)
            }
            currentCoroutineContext().ensureActive()

            val stagedFile = item.stagingPath?.let(::File)?.takeIf { it.exists() }
            if (stagedFile == null) {
                failedCount++
                batchHistoryRepository.updateItemStatus(
                    itemId = item.itemId,
                    status = BatchItemStatus.FAILED,
                    errorCode = "STAGING_MISSING",
                    errorMessage = "找不到待上傳暫存檔",
                )
                continue
            }

            val maskProvider = payload.perItemMaskPngProvider[item.sequenceIndex]
            var tempUprightFile: File? = null
            try {
                // H-5 & R2-L1: If EXIF orientation is rotated, bake an upright upload copy so image & mask.png align 1:1.
                // NEVER fall back to unrotated stagedFile if alignment fails (would misalign mask coordinates).
                val alignedFile = prepareOrientationAlignedUploadFile(stagedFile, needsAlignment = maskProvider != null)
                if (alignedFile == null) {
                    failedCount++
                    batchHistoryRepository.updateItemStatus(
                        itemId = item.itemId,
                        status = BatchItemStatus.FAILED,
                        errorCode = EXIF_ALIGN_FAILED_CODE,
                        errorMessage = "旋轉方向校正失敗，已略過以避免遮罩錯位",
                    )
                    continue
                }
                if (alignedFile !== stagedFile) {
                    tempUprightFile = alignedFile
                }

                val maskBytes = if (maskProvider != null) {
                    val bounds = bitmapLoader.decodeUprightBounds(ImageSource.LocalFile(alignedFile))
                    val size = bounds.getOrNull()
                    if (size != null && size.width > 0 && size.height > 0) {
                        maskProvider(size.width, size.height)
                    } else {
                        null
                    }
                } else {
                    null
                }

                val clientItemId = item.itemId.toString()
                val uploadResult = apiClient.uploadJobItem(
                    endpoint = endpoint,
                    remoteJobId = remoteJobId,
                    clientItemId = clientItemId,
                    imageFile = alignedFile,
                    displayName = item.displayName,
                    maskPngBytes = maskBytes,
                    itemConfigJson = payload.perItemConfigJson[item.sequenceIndex],
                )
                when (uploadResult) {
                    is AppResult.Success -> {
                        uploadedByClientId[clientItemId] = item
                    }

                    is AppResult.Failure -> {
                        if (uploadResult.error is AppError.NetworkError ||
                            uploadResult.error is AppError.DesktopOffline ||
                            uploadResult.error is AppError.PermissionDenied
                        ) {
                            connectionManager.reportRequestFailure(uploadResult.error)
                        }
                        failedCount++
                        batchHistoryRepository.updateItemStatus(
                            itemId = item.itemId,
                            status = BatchItemStatus.FAILED,
                            errorCode = uploadResult.error.code,
                            errorMessage = uploadResult.error.message,
                        )
                    }
                }
            } finally {
                tempUprightFile?.delete()
            }
        }

        if (uploadedByClientId.isEmpty()) {
            return RemoteExecutionOutcome(
                terminalStatus = BatchJobStatus.COMPLETED_WITH_ERRORS,
                completedCount = completedCount,
                failedCount = failedCount,
            )
        }

        // Phase 2: Start remote GPU job
        when (val startResult = apiClient.startJob(endpoint, remoteJobId)) {
            is AppResult.Success -> Unit
            is AppResult.Failure -> {
                if (startResult.error is AppError.NetworkError || startResult.error is AppError.PermissionDenied) {
                    connectionManager.markOffline(startResult.error.message)
                }
                return failAllRemaining(jobId, startResult.error, completedCount, totalCount)
            }
        }

        // Phase 3: Poll remote status with transient retry (M-4) & stream-save completed items (H-4)
        val settledClientIds = mutableSetOf<String>()
        var cancelSentToDesktop = false
        var consecutivePollErrors = 0
        var lastRemoteStatus: String? = null

        try {
            while (settledClientIds.size < uploadedByClientId.size) {
                if (cancellationRegistry.isCancelRequested(jobId) && !cancelSentToDesktop) {
                    cancelSentToDesktop = true
                    apiClient.cancelJob(endpoint, remoteJobId)
                }
                if (isTimeoutSignal()) {
                    apiClient.cancelJob(endpoint, remoteJobId)
                    return RemoteExecutionOutcome(BatchJobStatus.INTERRUPTED, completedCount, failedCount)
                }
                currentCoroutineContext().ensureActive()

                val statusResult = apiClient.getJobStatus(endpoint, remoteJobId)
                val statusResp = when (statusResult) {
                    is AppResult.Success -> {
                        consecutivePollErrors = 0
                        statusResult.data
                    }

                    is AppResult.Failure -> {
                        // M-4 & R2-L2: Auth errors (401/403) mark offline & fail immediately;
                        // transient NetworkError retries up to limit.
                        if (statusResult.error is AppError.NetworkError &&
                            consecutivePollErrors < DesktopConstants.JOB_POLL_MAX_CONSECUTIVE_RETRIES
                        ) {
                            consecutivePollErrors++
                            delay(pollIntervalMs)
                            continue
                        }
                        if (statusResult.error is AppError.NetworkError ||
                            statusResult.error is AppError.PermissionDenied
                        ) {
                            connectionManager.markOffline(statusResult.error.message)
                        }
                        return RemoteExecutionOutcome(BatchJobStatus.INTERRUPTED, completedCount, failedCount)
                    }
                }

                lastRemoteStatus = statusResp.status

                for (remoteItem in statusResp.items) {
                    val localItem = uploadedByClientId[remoteItem.clientItemId] ?: continue
                    if (remoteItem.clientItemId in settledClientIds) continue

                    when (remoteItem.status) {
                        "PROCESSING" -> {
                            batchHistoryRepository.updateItemStatus(
                                itemId = localItem.itemId,
                                status = BatchItemStatus.PROCESSING,
                            )
                        }

                        "COMPLETED" -> {
                            val saveOutcome = downloadAndStreamSaveItem(
                                endpoint = endpoint,
                                remoteJobId = remoteJobId,
                                clientItemId = remoteItem.clientItemId,
                                localItem = localItem,
                                job = job,
                                stripGps = payload.stripGpsMetadata,
                            )
                            withContext(NonCancellable) {
                                settledClientIds += remoteItem.clientItemId
                                when (saveOutcome) {
                                    is AppResult.Success -> {
                                        completedCount++
                                        batchHistoryRepository.updateItemStatus(
                                            itemId = localItem.itemId,
                                            status = BatchItemStatus.COMPLETED,
                                            outputUri = saveOutcome.data,
                                        )
                                        // H-4: Delete staged file only AFTER result is persisted with EXIF
                                        localItem.stagingPath?.let { batchStagingManager.deleteStagedFile(it) }
                                    }

                                    is AppResult.Failure -> {
                                        if (saveOutcome.error is AppError.NetworkError ||
                                            saveOutcome.error is AppError.DesktopOffline ||
                                            saveOutcome.error is AppError.PermissionDenied
                                        ) {
                                            connectionManager.reportRequestFailure(saveOutcome.error)
                                        }
                                        failedCount++
                                        batchHistoryRepository.updateItemStatus(
                                            itemId = localItem.itemId,
                                            status = BatchItemStatus.FAILED,
                                            errorCode = saveOutcome.error.code,
                                            errorMessage = saveOutcome.error.message,
                                        )
                                    }
                                }
                            }
                        }

                        "FAILED", "SKIPPED" -> {
                            withContext(NonCancellable) {
                                settledClientIds += remoteItem.clientItemId
                                failedCount++
                                batchHistoryRepository.updateItemStatus(
                                    itemId = localItem.itemId,
                                    status = BatchItemStatus.FAILED,
                                    errorCode = "DESKTOP_${remoteItem.status}",
                                    errorMessage = remoteItem.errorMessage ?: "桌機處理失敗",
                                )
                            }
                        }

                        "CANCELLED" -> {
                            withContext(NonCancellable) {
                                settledClientIds += remoteItem.clientItemId
                                batchHistoryRepository.updateItemStatus(
                                    itemId = localItem.itemId,
                                    status = BatchItemStatus.CANCELLED,
                                )
                            }
                        }
                    }
                }

                val currentJobStatus = if (cancelSentToDesktop || cancellationRegistry.isCancelRequested(jobId)) {
                    BatchJobStatus.CANCELLING
                } else {
                    BatchJobStatus.RUNNING
                }
                withContext(NonCancellable) {
                    batchHistoryRepository.updateJobProgress(
                        jobId = jobId,
                        status = currentJobStatus,
                        completedCount = completedCount,
                        failedCount = failedCount,
                        finishedAt = null,
                    )
                }
                if (throttler.shouldEmit(force = false)) {
                    onProgress(
                        BatchProgressNotification(
                            jobId = jobId,
                            jobType = job.jobType,
                            status = currentJobStatus,
                            completedCount = completedCount,
                            failedCount = failedCount,
                            totalCount = totalCount,
                            isTerminal = false,
                        ),
                    )
                }

                if (statusResp.status in REMOTE_TERMINAL_STATUSES) {
                    break
                }
                delay(pollIntervalMs)
            }

            // H-6: Strictly converge any unsettled items and map remote terminal status accurately
            val unsettledItems = uploadedByClientId.filterKeys { it !in settledClientIds }.values
            val finalStatus = when {
                cancelSentToDesktop || cancellationRegistry.isCancelRequested(jobId) || lastRemoteStatus == "CANCELLED" -> {
                    withContext(NonCancellable) {
                        unsettledItems.forEach {
                            batchHistoryRepository.updateItemStatus(it.itemId, BatchItemStatus.CANCELLED)
                        }
                    }
                    BatchJobStatus.CANCELLED
                }

                lastRemoteStatus == "INTERRUPTED" -> {
                    withContext(NonCancellable) {
                        unsettledItems.forEach {
                            batchHistoryRepository.updateItemStatus(it.itemId, BatchItemStatus.INTERRUPTED)
                        }
                    }
                    BatchJobStatus.INTERRUPTED
                }

                lastRemoteStatus == "FAILED" -> {
                    withContext(NonCancellable) {
                        unsettledItems.forEach {
                            failedCount++
                            batchHistoryRepository.updateItemStatus(
                                itemId = it.itemId,
                                status = BatchItemStatus.FAILED,
                                errorCode = "DESKTOP_JOB_FAILED",
                                errorMessage = "桌機任務異常失敗",
                            )
                        }
                    }
                    BatchJobStatus.COMPLETED_WITH_ERRORS
                }

                else -> {
                    if (unsettledItems.isNotEmpty()) {
                        withContext(NonCancellable) {
                            unsettledItems.forEach {
                                failedCount++
                                batchHistoryRepository.updateItemStatus(
                                    itemId = it.itemId,
                                    status = BatchItemStatus.FAILED,
                                    errorCode = "DESKTOP_ITEM_UNSETTLED",
                                    errorMessage = "桌機任務已結束但未回傳此項目結果",
                                )
                            }
                        }
                    }
                    if (failedCount == 0 && lastRemoteStatus != "PARTIAL_SUCCESS" && lastRemoteStatus != "COMPLETED_WITH_ERRORS") {
                        BatchJobStatus.COMPLETED_ALL
                    } else {
                        BatchJobStatus.COMPLETED_WITH_ERRORS
                    }
                }
            }

            return RemoteExecutionOutcome(
                terminalStatus = finalStatus,
                completedCount = completedCount,
                failedCount = failedCount,
            )
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching { apiClient.cancelJob(endpoint, remoteJobId) }
            }
            throw e
        }
    }

    /**
     * H-5: Checks EXIF orientation of [stagedFile]; if rotated, bakes an upright temporary copy
     * so uploaded pixels match upright `mask.png` 1:1. Returns [stagedFile] untouched if already normal.
     */
    private suspend fun prepareOrientationAlignedUploadFile(
        stagedFile: File,
        needsAlignment: Boolean,
    ): File? {
        if (!needsAlignment) return stagedFile
        val orientation = runCatching {
            ExifInterface(stagedFile).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
            return stagedFile
        }

        val loaded = when (
            val res = bitmapLoader.loadBitmap(
                source = ImageSource.LocalFile(stagedFile),
                maxLongEdgePx = null,
                checkHeapSafety = true,
            )
        ) {
            is AppResult.Success -> res.data
            is AppResult.Failure -> return null
        }

        val uprightBmp = loaded.bitmap
        val format = OutputImageFormat.resolve(loaded.mimeType)
        val tempFile = File(stagedFile.parentFile, "upright_${stagedFile.nameWithoutExtension}.${format.extension}")
        return try {
            FileOutputStream(tempFile).use { out ->
                uprightBmp.compress(format.compressFormat, format.quality, out)
                out.flush()
            }
            tempFile
        } catch (_: Throwable) {
            tempFile.delete()
            null
        } finally {
            if (!uprightBmp.isRecycled) uprightBmp.recycle()
        }
    }

    /**
     * H-4: Streams desktop result directly into [MediaStoreSaver.saveFromStream], preserving format
     * & EXIF without double compression or allocating a full-res ByteArray + Bitmap simultaneously.
     */
    private suspend fun downloadAndStreamSaveItem(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
        localItem: BatchJobItem,
        job: BatchJob,
        stripGps: Boolean,
    ): AppResult<String> {
        val stagedExifFile = localItem.stagingPath?.let(::File)?.takeIf { it.exists() }
        return apiClient.downloadItemResultStream(
            endpoint = endpoint,
            remoteJobId = remoteJobId,
            clientItemId = clientItemId,
        ) { responseMimeType, stream ->
            when (
                val saveRes = mediaStoreSaver.saveFromStream(
                    SaveStreamImageRequest(
                        inputStream = stream,
                        originalDisplayName = localItem.displayName,
                        jobType = job.jobType,
                        responseMimeType = responseMimeType,
                        sourceMimeType = null,
                        sourceExifFile = stagedExifFile,
                        stripGpsMetadata = stripGps,
                    ),
                )
            ) {
                is AppResult.Success -> AppResult.Success(saveRes.data.outputUri.toString())
                is AppResult.Failure -> saveRes
            }
        }
    }

    private suspend fun failAllRemaining(
        jobId: String,
        error: AppError,
        completedCount: Int,
        totalCount: Int,
    ): RemoteExecutionOutcome {
        batchHistoryRepository.markRemainingItemsStatus(
            jobId = jobId,
            targetStatus = BatchItemStatus.FAILED,
            errorCode = error.code,
            errorMessage = error.message,
        )
        return RemoteExecutionOutcome(
            terminalStatus = BatchJobStatus.COMPLETED_WITH_ERRORS,
            completedCount = completedCount,
            failedCount = (totalCount - completedCount).coerceAtLeast(0),
        )
    }

    companion object {
        const val EXIF_ALIGN_FAILED_CODE: String = "EXIF_ALIGN_FAILED"

        private val REMOTE_TERMINAL_STATUSES = setOf(
            "COMPLETED",
            "COMPLETED_ALL",
            "PARTIAL_SUCCESS",
            "COMPLETED_WITH_ERRORS",
            "FAILED",
            "CANCELLED",
            "INTERRUPTED",
        )
    }
}
