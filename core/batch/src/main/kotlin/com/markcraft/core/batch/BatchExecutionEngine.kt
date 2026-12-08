package com.markcraft.core.batch

import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.batch.desktop.DesktopRemoteBatchRunner
import com.markcraft.core.batch.desktop.DesktopRemoteJobPayload
import com.markcraft.core.batch.desktop.DesktopRemoteJobStore
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.ExecutionTarget
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.BatchHistoryRepository
import com.markcraft.core.media.contract.BatchImageProcessor
import com.markcraft.core.media.contract.BatchStagingManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class BatchProgressNotification(
    val jobId: String,
    val jobType: BatchJobType,
    val status: BatchJobStatus,
    val completedCount: Int,
    val failedCount: Int,
    val totalCount: Int,
    val isTerminal: Boolean,
) {
    val processedCount: Int get() = completedCount + failedCount
}

/**
 * Core serial batch execution state machine (Concurrency = 1) decoupled from WorkManager
 * so all edge cases (EC-01, EC-03, EC-07, EC-09, 500ms notification throttling, and
 * 10-record history pruning) are deterministically unit-testable.
 */
@Singleton
class BatchExecutionEngine internal constructor(
    private val batchHistoryRepository: BatchHistoryRepository,
    private val batchStagingManager: BatchStagingManager,
    private val lockManager: SingleQueueLockManager,
    private val processors: Set<@JvmSuppressWildcards BatchImageProcessor>,
    private val cancellationRegistry: BatchCancellationRegistry,
) {
    private var desktopRemoteJobStore: DesktopRemoteJobStore = DesktopRemoteJobStore()
    private var desktopRemoteBatchRunner: DesktopRemoteBatchRunner? = null
    private var manifestStore: BatchJobManifestStore? = null

    @Inject
    constructor(
        batchHistoryRepository: BatchHistoryRepository,
        batchStagingManager: BatchStagingManager,
        lockManager: SingleQueueLockManager,
        processors: Set<@JvmSuppressWildcards BatchImageProcessor>,
        cancellationRegistry: BatchCancellationRegistry,
        desktopRemoteJobStore: DesktopRemoteJobStore,
        desktopRemoteBatchRunner: DesktopRemoteBatchRunner,
        manifestStore: BatchJobManifestStore,
    ) : this(
        batchHistoryRepository = batchHistoryRepository,
        batchStagingManager = batchStagingManager,
        lockManager = lockManager,
        processors = processors,
        cancellationRegistry = cancellationRegistry,
    ) {
        this.desktopRemoteJobStore = desktopRemoteJobStore
        this.desktopRemoteBatchRunner = desktopRemoteBatchRunner
        this.manifestStore = manifestStore
    }

    suspend fun execute(
        jobId: String,
        onProgress: suspend (BatchProgressNotification) -> Unit,
        throttler: NotificationThrottler = NotificationThrottler(),
        clock: () -> Long = System::currentTimeMillis,
        isTimeoutSignal: () -> Boolean = { false },
    ): BatchJobStatus {
        // Wait for startup zombie recovery to finish before inspecting or mutating job state
        lockManager.awaitStartupRecovery()

        val job = batchHistoryRepository.getJobById(jobId) ?: return BatchJobStatus.INTERRUPTED
        if (job.status.isTerminal) {
            return job.status
        }

        val items = batchHistoryRepository.getJobItems(jobId)
        val totalCount = items.size

        // SPEC_DELTA_V2 §4.1 & H-2 / H-3: Check in-memory remote payload or persisted disk manifest
        val persistedManifest = manifestStore?.load(jobId)
        val remotePayload = desktopRemoteJobStore.get(jobId) ?: persistedManifest?.takeIf {
            it.executionTarget == ExecutionTarget.DESKTOP_REMOTE && job.jobType == BatchJobType.ADD
        }?.let { m ->
            DesktopRemoteJobPayload(
                globalConfigJson = m.globalConfigJson,
                perItemConfigJson = m.perItemConfigJson,
                saveBackupOnServer = m.saveBackupOnServer,
                stripGpsMetadata = m.stripGpsMetadata,
            )
        }
        val runner = desktopRemoteBatchRunner
        if (remotePayload != null && runner != null) {
            // R2-M3: If a prior attempt already created a remoteJobId before Process Death,
            // cancel it best-effort so the Desktop GPU does not run duplicate work.
            persistedManifest?.remoteJobId?.let { priorRemoteId ->
                runner.cancelRemoteJobIfPresent(priorRemoteId)
            }
            var shouldFallbackToLocalAdd = false
            val remoteReturn = try {
                val outcome = runner.run(
                    job = job,
                    items = items,
                    payload = remotePayload,
                    onProgress = onProgress,
                    throttler = throttler,
                    isTimeoutSignal = isTimeoutSignal,
                )
                if (outcome.fallbackToLocalRequired && job.jobType == BatchJobType.ADD) {
                    shouldFallbackToLocalAdd = true
                    null
                } else {
                    when (outcome.terminalStatus) {
                        BatchJobStatus.CANCELLED -> finalizeCancelled(
                            jobId = jobId,
                            jobType = job.jobType,
                            totalCount = totalCount,
                            completedCount = outcome.completedCount,
                            failedCount = outcome.failedCount,
                            clock = clock,
                            onProgress = onProgress,
                        )

                        BatchJobStatus.INTERRUPTED -> finalizeInterrupted(
                            jobId = jobId,
                            jobType = job.jobType,
                            totalCount = totalCount,
                            completedCount = outcome.completedCount,
                            failedCount = outcome.failedCount,
                            clock = clock,
                            onProgress = onProgress,
                        )

                        else -> finalizeTerminal(
                            jobId = jobId,
                            jobType = job.jobType,
                            terminalStatus = outcome.terminalStatus,
                            totalCount = totalCount,
                            completedCount = outcome.completedCount,
                            failedCount = outcome.failedCount,
                            clock = clock,
                            onProgress = onProgress,
                        )
                    }
                }
            } catch (_: CancellationException) {
                val latest = batchHistoryRepository.getJobById(jobId)
                val c = latest?.completedCount ?: 0
                val f = latest?.failedCount ?: 0
                if (cancellationRegistry.isCancelRequested(jobId)) {
                    finalizeCancelled(jobId, job.jobType, totalCount, c, f, clock, onProgress)
                } else {
                    finalizeInterrupted(jobId, job.jobType, totalCount, c, f, clock, onProgress)
                }
            } finally {
                desktopRemoteJobStore.clear(jobId)
            }
            if (!shouldFallbackToLocalAdd && remoteReturn != null) {
                return remoteReturn
            }
        } else if (persistedManifest?.executionTarget == ExecutionTarget.DESKTOP_REMOTE && job.jobType == BatchJobType.REMOVE) {
            // H-3 & R2-M3: Process Death lost in-memory REMOVE masks / remote session ->
            // cancel any orphaned remoteJobId on Desktop and mark INTERRUPTED safely.
            runner?.cancelRemoteJobIfPresent(persistedManifest.remoteJobId)
            return finalizeInterrupted(
                jobId = jobId,
                jobType = job.jobType,
                totalCount = totalCount,
                completedCount = items.count { it.status == BatchItemStatus.COMPLETED },
                failedCount = items.count { it.status == BatchItemStatus.FAILED },
                clock = clock,
                onProgress = onProgress,
            )
        }

        val processor = processors.firstOrNull { it.supportedJobType == job.jobType }

        var completedCount = items.count { it.status == BatchItemStatus.COMPLETED }
        var failedCount = items.count { it.status == BatchItemStatus.FAILED }
        var consecutiveDiskFullCount = 0

        if (processor == null) {
            return finalizeWithError(
                jobId = jobId,
                jobType = job.jobType,
                totalCount = totalCount,
                completedCount = completedCount,
                failedCount = totalCount - completedCount,
                errorCode = "MISSING_PROCESSOR",
                errorMessage = "找不到對應的批次處理器 (${job.jobType})",
                clock = clock,
                onProgress = onProgress,
            )
        }

        try {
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

            // R2-M2: Include PROCESSING items so Process Death re-entry never permanently skips mid-flight items
            val pendingItems = items.filter {
                it.status == BatchItemStatus.WAITING || it.status == BatchItemStatus.PROCESSING
            }
            for ((index, item) in pendingItems.withIndex()) {
                if (cancellationRegistry.isCancelRequested(jobId)) {
                    return finalizeCancelled(
                        jobId = jobId,
                        jobType = job.jobType,
                        totalCount = totalCount,
                        completedCount = completedCount,
                        failedCount = failedCount,
                        clock = clock,
                        onProgress = onProgress,
                    )
                }
                if (isTimeoutSignal()) {
                    return finalizeInterrupted(
                        jobId = jobId,
                        jobType = job.jobType,
                        totalCount = totalCount,
                        completedCount = completedCount,
                        failedCount = failedCount,
                        clock = clock,
                        onProgress = onProgress,
                    )
                }
                currentCoroutineContext().ensureActive()

                batchHistoryRepository.updateItemStatus(
                    itemId = item.itemId,
                    status = BatchItemStatus.PROCESSING,
                )

                val itemResult = try {
                    processor.process(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppResult.Failure(
                        AppError.Unknown(
                            message = e.message ?: "處理圖片時發生未預期錯誤",
                            cause = e,
                        ),
                    )
                }

                var abortedByDiskFull = false
                withContext(NonCancellable) {
                    when (itemResult) {
                        is AppResult.Success -> {
                            consecutiveDiskFullCount = 0
                            completedCount++
                            batchHistoryRepository.updateItemStatus(
                                itemId = item.itemId,
                                status = BatchItemStatus.COMPLETED,
                                outputUri = itemResult.data,
                            )
                        }

                        is AppResult.Failure -> {
                            failedCount++
                            batchHistoryRepository.updateItemStatus(
                                itemId = item.itemId,
                                status = BatchItemStatus.FAILED,
                                errorCode = itemResult.error.code,
                                errorMessage = itemResult.error.message,
                            )

                            if (itemResult.error is AppError.DiskFull) {
                                consecutiveDiskFullCount++
                                if (consecutiveDiskFullCount >= BatchConstants.CONSECUTIVE_DISK_FULL_LIMIT) {
                                    // EC-07: Abort remaining items after 2 consecutive DiskFull failures
                                    val remainingCount = batchHistoryRepository.markRemainingItemsStatus(
                                        jobId = jobId,
                                        targetStatus = BatchItemStatus.FAILED,
                                        errorCode = DISK_FULL_ABORT_CODE,
                                        errorMessage = DISK_FULL_ABORT_MESSAGE,
                                    )
                                    failedCount += remainingCount
                                    abortedByDiskFull = true
                                }
                            } else {
                                consecutiveDiskFullCount = 0
                            }
                        }
                    }

                    if (!abortedByDiskFull) {
                        val currentStatus = if (cancellationRegistry.isCancelRequested(jobId)) {
                            BatchJobStatus.CANCELLING
                        } else {
                            BatchJobStatus.RUNNING
                        }
                        batchHistoryRepository.updateJobProgress(
                            jobId = jobId,
                            status = currentStatus,
                            completedCount = completedCount,
                            failedCount = failedCount,
                            finishedAt = null,
                        )
                    }
                }

                if (abortedByDiskFull) {
                    return finalizeTerminal(
                        jobId = jobId,
                        jobType = job.jobType,
                        terminalStatus = BatchJobStatus.COMPLETED_WITH_ERRORS,
                        totalCount = totalCount,
                        completedCount = completedCount,
                        failedCount = failedCount,
                        clock = clock,
                        onProgress = onProgress,
                    )
                }

                val isLastItem = index == pendingItems.lastIndex
                val currentStatus = if (cancellationRegistry.isCancelRequested(jobId)) {
                    BatchJobStatus.CANCELLING
                } else {
                    BatchJobStatus.RUNNING
                }

                if (throttler.shouldEmit(force = isLastItem)) {
                    onProgress(
                        BatchProgressNotification(
                            jobId = jobId,
                            jobType = job.jobType,
                            status = currentStatus,
                            completedCount = completedCount,
                            failedCount = failedCount,
                            totalCount = totalCount,
                            isTerminal = false,
                        ),
                    )
                }
            }

            val finalStatus = if (failedCount == 0) {
                BatchJobStatus.COMPLETED_ALL
            } else {
                BatchJobStatus.COMPLETED_WITH_ERRORS
            }
            return finalizeTerminal(
                jobId = jobId,
                jobType = job.jobType,
                terminalStatus = finalStatus,
                totalCount = totalCount,
                completedCount = completedCount,
                failedCount = failedCount,
                clock = clock,
                onProgress = onProgress,
            )
        } catch (_: CancellationException) {
            return if (cancellationRegistry.isCancelRequested(jobId)) {
                finalizeCancelled(
                    jobId = jobId,
                    jobType = job.jobType,
                    totalCount = totalCount,
                    completedCount = completedCount,
                    failedCount = failedCount,
                    clock = clock,
                    onProgress = onProgress,
                )
            } else {
                finalizeInterrupted(
                    jobId = jobId,
                    jobType = job.jobType,
                    totalCount = totalCount,
                    completedCount = completedCount,
                    failedCount = failedCount,
                    clock = clock,
                    onProgress = onProgress,
                )
            }
        }
    }

    private suspend fun finalizeCancelled(
        jobId: String,
        jobType: BatchJobType,
        totalCount: Int,
        completedCount: Int,
        failedCount: Int,
        clock: () -> Long,
        onProgress: suspend (BatchProgressNotification) -> Unit,
    ): BatchJobStatus = withContext(NonCancellable) {
        batchHistoryRepository.markRemainingItemsStatus(
            jobId = jobId,
            targetStatus = BatchItemStatus.CANCELLED,
        )
        finalizeTerminal(
            jobId = jobId,
            jobType = jobType,
            terminalStatus = BatchJobStatus.CANCELLED,
            totalCount = totalCount,
            completedCount = completedCount,
            failedCount = failedCount,
            clock = clock,
            onProgress = onProgress,
        )
    }

    private suspend fun finalizeInterrupted(
        jobId: String,
        jobType: BatchJobType,
        totalCount: Int,
        completedCount: Int,
        failedCount: Int,
        clock: () -> Long,
        onProgress: suspend (BatchProgressNotification) -> Unit,
    ): BatchJobStatus = withContext(NonCancellable) {
        batchHistoryRepository.markRemainingItemsStatus(
            jobId = jobId,
            targetStatus = BatchItemStatus.INTERRUPTED,
        )
        finalizeTerminal(
            jobId = jobId,
            jobType = jobType,
            terminalStatus = BatchJobStatus.INTERRUPTED,
            totalCount = totalCount,
            completedCount = completedCount,
            failedCount = failedCount,
            clock = clock,
            onProgress = onProgress,
        )
    }

    private suspend fun finalizeWithError(
        jobId: String,
        jobType: BatchJobType,
        totalCount: Int,
        completedCount: Int,
        failedCount: Int,
        errorCode: String,
        errorMessage: String,
        clock: () -> Long,
        onProgress: suspend (BatchProgressNotification) -> Unit,
    ): BatchJobStatus = withContext(NonCancellable) {
        batchHistoryRepository.markRemainingItemsStatus(
            jobId = jobId,
            targetStatus = BatchItemStatus.FAILED,
            errorCode = errorCode,
            errorMessage = errorMessage,
        )
        finalizeTerminal(
            jobId = jobId,
            jobType = jobType,
            terminalStatus = BatchJobStatus.COMPLETED_WITH_ERRORS,
            totalCount = totalCount,
            completedCount = completedCount,
            failedCount = failedCount,
            clock = clock,
            onProgress = onProgress,
        )
    }

    private suspend fun finalizeTerminal(
        jobId: String,
        jobType: BatchJobType,
        terminalStatus: BatchJobStatus,
        totalCount: Int,
        completedCount: Int,
        failedCount: Int,
        clock: () -> Long,
        onProgress: suspend (BatchProgressNotification) -> Unit,
    ): BatchJobStatus = withContext(NonCancellable) {
        try {
            batchHistoryRepository.finishJobAndPrune(
                jobId = jobId,
                terminalStatus = terminalStatus,
                completedCount = completedCount,
                failedCount = failedCount,
                finishedAt = clock(),
            )
            batchStagingManager.cleanupSession(jobId)
            onProgress(
                BatchProgressNotification(
                    jobId = jobId,
                    jobType = jobType,
                    status = terminalStatus,
                    completedCount = completedCount,
                    failedCount = failedCount,
                    totalCount = totalCount,
                    isTerminal = true,
                ),
            )
        } finally {
            manifestStore?.delete(jobId)
            desktopRemoteJobStore.clear(jobId)
            cancellationRegistry.clear(jobId)
            lockManager.release()
        }
        terminalStatus
    }

    companion object {
        const val DISK_FULL_ABORT_CODE: String = "DISK_FULL_ABORT"
        const val DISK_FULL_ABORT_MESSAGE: String = "裝置儲存空間不足，已自動中止剩餘任務"
    }
}
