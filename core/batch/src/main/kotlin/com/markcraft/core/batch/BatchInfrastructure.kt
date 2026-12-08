package com.markcraft.core.batch

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.di.IoDispatcher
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
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Checks whether a batch job still has a live WorkManager worker running or enqueued.
 */
interface ActiveWorkerChecker {
    suspend fun hasActiveWorker(jobId: String): Boolean
}

@Singleton
class WorkManagerActiveWorkerChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ActiveWorkerChecker {

    override suspend fun hasActiveWorker(jobId: String): Boolean = withContext(ioDispatcher) {
        runCatching {
            val workInfos = WorkManager.getInstance(context)
                .getWorkInfosByTag(BatchConstants.batchWorkTag(jobId))
                .get()
            workInfos.any { info ->
                info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING
            }
        }.getOrDefault(false)
    }
}

/**
 * Global single-queue mutual exclusion lock with a startup recovery gate (SPEC.md 2.3 & 3.4).
 * Any caller attempting to acquire the queue suspends until startup zombie recovery finishes,
 * preventing races between startup cleanup and newly enqueued jobs.
 */
@Singleton
class SingleQueueLockManager @Inject constructor() {
    private val startupGate = CompletableDeferred<Unit>()
    private val lockMutex = Mutex()

    private val _isQueueBusy = MutableStateFlow(false)
    val isQueueBusy: StateFlow<Boolean> = _isQueueBusy.asStateFlow()

    val isStartupRecoveryCompleted: Boolean
        get() = startupGate.isCompleted

    suspend fun awaitStartupRecovery() {
        startupGate.await()
    }

    suspend fun completeStartupRecovery(hasActiveLiveJob: Boolean = false) {
        lockMutex.withLock {
            _isQueueBusy.value = hasActiveLiveJob
            if (!startupGate.isCompleted) {
                startupGate.complete(Unit)
            }
        }
    }

    suspend fun tryAcquire(): Boolean {
        startupGate.await()
        return lockMutex.withLock {
            if (_isQueueBusy.value) {
                false
            } else {
                _isQueueBusy.value = true
                true
            }
        }
    }

    suspend fun release() {
        lockMutex.withLock {
            _isQueueBusy.value = false
        }
    }
}

/**
 * Startup zombie job recovery coordinator invoked from Application.onCreate() (SPEC.md 2.3).
 */
@Singleton
class BatchStartupRecovery internal constructor(
    private val batchHistoryRepository: BatchHistoryRepository,
    private val lockManager: SingleQueueLockManager,
    private val activeWorkerChecker: ActiveWorkerChecker,
    private val batchStagingManager: BatchStagingManager,
) {
    private var manifestStore: BatchJobManifestStore? = null

    @Inject
    constructor(
        batchHistoryRepository: BatchHistoryRepository,
        lockManager: SingleQueueLockManager,
        activeWorkerChecker: ActiveWorkerChecker,
        batchStagingManager: BatchStagingManager,
        manifestStore: BatchJobManifestStore,
    ) : this(
        batchHistoryRepository = batchHistoryRepository,
        lockManager = lockManager,
        activeWorkerChecker = activeWorkerChecker,
        batchStagingManager = batchStagingManager,
    ) {
        this.manifestStore = manifestStore
    }

    private val recoveryMutex = Mutex()
    private var recoveredOnce = false

    suspend fun recoverOnStartup(
        startupTimeMillis: Long = System.currentTimeMillis(),
    ): Int = recoveryMutex.withLock {
        if (recoveredOnce) return 0

        var hasActiveLiveJob = false
        try {
            val residualJobs = batchHistoryRepository.getResidualUnfinishedJobs(
                createdBeforeMillis = startupTimeMillis,
            )

            val liveJobIds = mutableSetOf<String>()
            val zombieJobIds = mutableListOf<String>()

            for (job in residualJobs) {
                if (activeWorkerChecker.hasActiveWorker(job.jobId)) {
                    liveJobIds += job.jobId
                } else {
                    zombieJobIds += job.jobId
                }
            }

            hasActiveLiveJob = liveJobIds.isNotEmpty()

            val recoveredCount = if (zombieJobIds.isNotEmpty()) {
                batchHistoryRepository.recoverInterruptedJobs(
                    jobIds = zombieJobIds,
                    nowMillis = startupTimeMillis,
                )
            } else {
                0
            }

            batchStagingManager.cleanupOrphanedSessions(activeSessionIds = liveJobIds)
            // R2-M3: Clean up zombie & orphaned job manifests on startup
            zombieJobIds.forEach { manifestStore?.delete(it) }
            manifestStore?.deleteOrphaned(activeJobIds = liveJobIds)
            recoveredOnce = true
            recoveredCount
        } finally {
            lockManager.completeStartupRecovery(hasActiveLiveJob = hasActiveLiveJob)
        }
    }
}

/**
 * Input descriptor for enqueuing a single image into a batch job.
 */
data class BatchEnqueueItem(
    val sourceUri: String,
    val stagingPath: String? = null,
    val displayName: String,
)

/**
 * Loaded before/after bitmaps exposed by [BatchQueueFacade] so `:feature:batch-progress`
 * can display `BeforeAfterSlider` without directly depending on `:core:media`.
 */
data class ComparisonImagePair(
    val beforeBitmap: Bitmap,
    val afterBitmap: Bitmap,
)

/**
 * Public facade for :feature:* modules to observe batch queue state, items, history,
 * enqueue/cancel jobs, and load comparison pairs without accessing WorkManager,
 * :core:database, or :core:media directly (SPEC.md 1.2).
 */
interface BatchQueueFacade {
    val isQueueBusy: StateFlow<Boolean>
    fun observeActiveJob(): Flow<BatchJob?>
    fun observeRecentHistory(): Flow<List<BatchJob>>
    fun observeJobItems(jobId: String): Flow<List<BatchJobItem>>
    suspend fun enqueueBatch(
        jobType: BatchJobType,
        items: List<BatchEnqueueItem>,
        jobId: String = UUID.randomUUID().toString(),
    ): AppResult<String>
    suspend fun cancelActiveJob(): AppResult<Unit>
    suspend fun clearFinishedHistory(): Int
    suspend fun loadComparisonPair(
        item: BatchJobItem,
        maxLongEdgePx: Int = DEFAULT_COMPARISON_MAX_LONG_EDGE_PX,
    ): AppResult<ComparisonImagePair>

    companion object {
        const val DEFAULT_COMPARISON_MAX_LONG_EDGE_PX: Int = BatchConstants.PREVIEW_MAX_LONG_EDGE_PX
    }
}

@Singleton
class DefaultBatchQueueFacade @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lockManager: SingleQueueLockManager,
    private val batchHistoryRepository: BatchHistoryRepository,
    private val cancellationRegistry: BatchCancellationRegistry,
    private val activeWorkerChecker: ActiveWorkerChecker,
    private val batchStagingManager: BatchStagingManager,
    private val bitmapLoader: BitmapLoader,
    private val manifestStore: BatchJobManifestStore,
) : BatchQueueFacade {

    override val isQueueBusy: StateFlow<Boolean> = lockManager.isQueueBusy

    override fun observeActiveJob(): Flow<BatchJob?> =
        batchHistoryRepository.observeActiveJob()

    override fun observeRecentHistory(): Flow<List<BatchJob>> =
        batchHistoryRepository.observeRecentFinishedJobs(BatchConstants.MAX_HISTORY_RECORDS)

    override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> =
        batchHistoryRepository.observeJobItems(jobId)

    override suspend fun enqueueBatch(
        jobType: BatchJobType,
        items: List<BatchEnqueueItem>,
        jobId: String,
    ): AppResult<String> {
        if (items.isEmpty()) {
            return AppResult.Failure(AppError.InvalidInput("批次清單不可為空", field = "items"))
        }
        if (items.size > BatchConstants.MAX_BATCH_SIZE) {
            return AppResult.Failure(
                AppError.InvalidInput(
                    message = "單次批次最多僅支援 ${BatchConstants.MAX_BATCH_SIZE} 張圖片",
                    field = "items",
                ),
            )
        }

        if (!lockManager.tryAcquire()) {
            return AppResult.Failure(AppError.QueueBusy())
        }

        try {
            val now = System.currentTimeMillis()
            val job = BatchJob(
                jobId = jobId,
                jobType = jobType,
                status = BatchJobStatus.QUEUED,
                totalCount = items.size,
                completedCount = 0,
                failedCount = 0,
                createdAt = now,
            )
            val jobItems = items.mapIndexed { index, input ->
                BatchJobItem(
                    jobId = jobId,
                    sourceUri = input.sourceUri,
                    stagingPath = input.stagingPath,
                    displayName = input.displayName,
                    status = BatchItemStatus.WAITING,
                    sequenceIndex = index,
                )
            }
            batchHistoryRepository.createJob(job, jobItems)

            val request = OneTimeWorkRequestBuilder<BatchProcessingWorker>()
                .setInputData(workDataOf(BatchProcessingWorker.KEY_JOB_ID to jobId))
                .addTag(BatchConstants.batchWorkTag(jobId))
                .build()

            // M-3: Use APPEND_OR_REPLACE instead of KEEP so a newly acquired batch is never
            // silently dropped if the previous worker has released SingleQueueLockManager but
            // has not yet returned Result.success() to WorkManager.
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_BATCH_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
            return AppResult.Success(jobId)
        } catch (e: Throwable) {
            lockManager.release()
            return AppResult.Failure(
                AppError.Unknown(message = "建立批次任務失敗：${e.message}", cause = e),
            )
        }
    }

    override suspend fun cancelActiveJob(): AppResult<Unit> {
        val activeJob = batchHistoryRepository.observeActiveJob().first()
            ?: return AppResult.Failure(AppError.NotFound("目前沒有進行中的批次任務"))

        cancellationRegistry.requestCancel(activeJob.jobId)
        batchHistoryRepository.updateJobProgress(
            jobId = activeJob.jobId,
            status = BatchJobStatus.CANCELLING,
            completedCount = activeJob.completedCount,
            failedCount = activeJob.failedCount,
            finishedAt = null,
        )
        runCatching {
            WorkManager.getInstance(context)
                .cancelAllWorkByTag(BatchConstants.batchWorkTag(activeJob.jobId))
        }

        // If the job was still QUEUED and its worker never started, finalize cancellation
        // immediately so the job does not remain stranded in CANCELLING.
        if (activeJob.status == BatchJobStatus.QUEUED && !activeWorkerChecker.hasActiveWorker(activeJob.jobId)) {
            batchHistoryRepository.markRemainingItemsStatus(
                jobId = activeJob.jobId,
                targetStatus = BatchItemStatus.CANCELLED,
            )
            batchHistoryRepository.finishJobAndPrune(
                jobId = activeJob.jobId,
                terminalStatus = BatchJobStatus.CANCELLED,
                completedCount = activeJob.completedCount,
                failedCount = activeJob.failedCount,
                finishedAt = System.currentTimeMillis(),
            )
            batchStagingManager.cleanupSession(activeJob.jobId)
            manifestStore.delete(activeJob.jobId)
            cancellationRegistry.clear(activeJob.jobId)
            lockManager.release()
        }
        return AppResult.Success(Unit)
    }

    override suspend fun clearFinishedHistory(): Int =
        batchHistoryRepository.clearFinishedHistory()

    override suspend fun loadComparisonPair(
        item: BatchJobItem,
        maxLongEdgePx: Int,
    ): AppResult<ComparisonImagePair> {
        val outputUriString = item.outputUri
            ?: return AppResult.Failure(AppError.NotFound("找不到此項目的輸出圖片"))

        val beforeSource = item.stagingPath
            ?.let(::File)
            ?.takeIf { it.exists() }
            ?.let { ImageSource.LocalFile(it) }
            ?: ImageSource.ContentUri(Uri.parse(item.sourceUri))

        val beforeResult = bitmapLoader.loadBitmap(
            source = beforeSource,
            maxLongEdgePx = maxLongEdgePx,
        )
        val beforeBitmap = when (beforeResult) {
            is AppResult.Success -> beforeResult.data.bitmap
            is AppResult.Failure -> return beforeResult
        }

        val afterResult = bitmapLoader.loadBitmap(
            source = ImageSource.ContentUri(Uri.parse(outputUriString)),
            maxLongEdgePx = maxLongEdgePx,
        )
        return when (afterResult) {
            is AppResult.Success -> AppResult.Success(
                ComparisonImagePair(
                    beforeBitmap = beforeBitmap,
                    afterBitmap = afterResult.data.bitmap,
                ),
            )

            is AppResult.Failure -> {
                if (!beforeBitmap.isRecycled) beforeBitmap.recycle()
                afterResult
            }
        }
    }

    companion object {
        private const val UNIQUE_BATCH_WORK_NAME: String = "markcraft_single_batch_queue"
    }
}
