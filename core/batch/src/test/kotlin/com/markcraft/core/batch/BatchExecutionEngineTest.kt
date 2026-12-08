package com.markcraft.core.batch

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.BatchHistoryRepository
import com.markcraft.core.media.contract.BatchImageProcessor
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.contract.NoOpBatchStagingManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchExecutionEngineTest {

    @Test
    fun `NotificationThrottler enforces 500ms interval and honors forced terminal emits`() {
        var now = 1_000L
        val throttler = NotificationThrottler(
            intervalMs = BatchConstants.NOTIFICATION_THROTTLE_MS,
            clock = { now },
        )

        assertTrue(throttler.shouldEmit(force = true))
        now = 1_200L
        assertFalse(throttler.shouldEmit(force = false))
        now = 1_499L
        assertFalse(throttler.shouldEmit(force = false))
        now = 1_500L
        assertTrue(throttler.shouldEmit(force = false))
        now = 1_510L
        assertTrue(throttler.shouldEmit(force = true))
    }

    @Test
    fun `single item failure is skipped without aborting batch and 10-record history is pruned`() =
        runTest {
            val repo = InMemoryBatchHistoryRepository()
            val staging = RecordingStagingManager()
            val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
            assertTrue(lockManager.tryAcquire())

            // Seed 10 prior finished jobs so finishing this job triggers pruning to MAX_HISTORY_RECORDS
            for (i in 1..BatchConstants.MAX_HISTORY_RECORDS) {
                repo.createJob(
                    BatchJob(
                        jobId = "old-$i",
                        jobType = BatchJobType.ADD,
                        status = BatchJobStatus.COMPLETED_ALL,
                        totalCount = 1,
                        completedCount = 1,
                        failedCount = 0,
                        createdAt = i * 100L,
                        finishedAt = i * 100L + 50L,
                    ),
                    emptyList(),
                )
            }

            val jobId = "job-partial-fail"
            repo.createJob(
                job = BatchJob(
                    jobId = jobId,
                    jobType = BatchJobType.ADD,
                    status = BatchJobStatus.QUEUED,
                    totalCount = 3,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = 5_000L,
                ),
                items = listOf(
                    item(1, jobId, "ok1.jpg", 0),
                    item(2, jobId, "corrupt.jpg", 1),
                    item(3, jobId, "ok2.jpg", 2),
                ),
            )

            val processor = object : BatchImageProcessor {
                override val supportedJobType = BatchJobType.ADD
                override suspend fun process(item: BatchJobItem): AppResult<String> =
                    if (item.displayName == "corrupt.jpg") {
                        AppResult.Failure(AppError.DecodeError("圖片檔案損毀或格式不支援"))
                    } else {
                        AppResult.Success("content://media/out/${item.displayName}")
                    }
            }

            val engine = BatchExecutionEngine(
                batchHistoryRepository = repo,
                batchStagingManager = staging,
                lockManager = lockManager,
                processors = setOf(processor),
                cancellationRegistry = BatchCancellationRegistry(),
            )

            val emitted = mutableListOf<BatchProgressNotification>()
            var clockMs = 10_000L
            val status = engine.execute(
                jobId = jobId,
                onProgress = { emitted += it },
                throttler = NotificationThrottler(clock = { clockMs }),
                clock = { clockMs },
            )

            assertEquals(BatchJobStatus.COMPLETED_WITH_ERRORS, status)
            assertFalse(lockManager.isQueueBusy.value)
            assertEquals(listOf(jobId), staging.cleanedSessions)

            val items = repo.getJobItems(jobId)
            assertEquals(BatchItemStatus.COMPLETED, items[0].status)
            assertEquals(BatchItemStatus.FAILED, items[1].status)
            assertEquals("DECODE_ERROR", items[1].errorCode)
            assertEquals(BatchItemStatus.COMPLETED, items[2].status)

            // Terminal notification must be emitted & history pruned to MAX_HISTORY_RECORDS
            assertTrue(emitted.last().isTerminal)
            assertEquals(BatchConstants.MAX_HISTORY_RECORDS, repo.finishedJobsCount())
        }

    @Test
    fun `two consecutive DiskFull errors abort remaining items (EC-07)`() = runTest {
        val repo = InMemoryBatchHistoryRepository()
        val staging = RecordingStagingManager()
        val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
        assertTrue(lockManager.tryAcquire())

        val jobId = "job-disk-full"
        repo.createJob(
            job = BatchJob(
                jobId = jobId,
                jobType = BatchJobType.REMOVE,
                status = BatchJobStatus.QUEUED,
                totalCount = 4,
                completedCount = 0,
                failedCount = 0,
                createdAt = 1_000L,
            ),
            items = listOf(
                item(1, jobId, "1.jpg", 0),
                item(2, jobId, "2.jpg", 1),
                item(3, jobId, "3.jpg", 2),
                item(4, jobId, "4.jpg", 3),
            ),
        )

        val processedNames = mutableListOf<String>()
        val processor = object : BatchImageProcessor {
            override val supportedJobType = BatchJobType.REMOVE
            override suspend fun process(item: BatchJobItem): AppResult<String> {
                processedNames += item.displayName
                return if (item.sequenceIndex == 0) {
                    AppResult.Success("content://out/1.jpg")
                } else {
                    AppResult.Failure(AppError.DiskFull("裝置儲存空間不足"))
                }
            }
        }

        val engine = BatchExecutionEngine(
            batchHistoryRepository = repo,
            batchStagingManager = staging,
            lockManager = lockManager,
            processors = setOf(processor),
            cancellationRegistry = BatchCancellationRegistry(),
        )

        val status = engine.execute(jobId = jobId, onProgress = {})

        assertEquals(BatchJobStatus.COMPLETED_WITH_ERRORS, status)
        // Item 4 must NOT be attempted after items 2 & 3 failed with DiskFull
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), processedNames)

        val items = repo.getJobItems(jobId)
        assertEquals(BatchItemStatus.COMPLETED, items[0].status)
        assertEquals(BatchItemStatus.FAILED, items[1].status)
        assertEquals(BatchItemStatus.FAILED, items[2].status)
        assertEquals(BatchItemStatus.FAILED, items[3].status)
        assertEquals(BatchExecutionEngine.DISK_FULL_ABORT_CODE, items[3].errorCode)
        assertEquals(listOf(jobId), staging.cleanedSessions)
        assertFalse(lockManager.isQueueBusy.value)
    }

    @Test
    fun `user cancellation preserves completed outputs, marks remaining CANCELLED, and cleans staging`() =
        runTest {
            val repo = InMemoryBatchHistoryRepository()
            val staging = RecordingStagingManager()
            val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
            val cancelRegistry = BatchCancellationRegistry()
            assertTrue(lockManager.tryAcquire())

            val jobId = "job-cancel"
            repo.createJob(
                job = BatchJob(
                    jobId = jobId,
                    jobType = BatchJobType.ADD,
                    status = BatchJobStatus.QUEUED,
                    totalCount = 3,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = 1_000L,
                ),
                items = listOf(
                    item(1, jobId, "1.jpg", 0),
                    item(2, jobId, "2.jpg", 1),
                    item(3, jobId, "3.jpg", 2),
                ),
            )

            val processor = object : BatchImageProcessor {
                override val supportedJobType = BatchJobType.ADD
                override suspend fun process(item: BatchJobItem): AppResult<String> {
                    if (item.sequenceIndex == 0) {
                        // User requests cancel while item 0 finishes
                        cancelRegistry.requestCancel(jobId)
                    }
                    return AppResult.Success("content://out/${item.displayName}")
                }
            }

            val engine = BatchExecutionEngine(
                batchHistoryRepository = repo,
                batchStagingManager = staging,
                lockManager = lockManager,
                processors = setOf(processor),
                cancellationRegistry = cancelRegistry,
            )

            val status = engine.execute(jobId = jobId, onProgress = {})

            assertEquals(BatchJobStatus.CANCELLED, status)
            val items = repo.getJobItems(jobId)
            assertEquals(BatchItemStatus.COMPLETED, items[0].status)
            assertEquals("content://out/1.jpg", items[0].outputUri)
            assertEquals(BatchItemStatus.CANCELLED, items[1].status)
            assertEquals(BatchItemStatus.CANCELLED, items[2].status)
            assertEquals(listOf(jobId), staging.cleanedSessions)
            assertFalse(lockManager.isQueueBusy.value)
        }

    @Test
    fun `foreground service timeout marks remaining items INTERRUPTED and preserves completed outputs`() =
        runTest {
            val repo = InMemoryBatchHistoryRepository()
            val staging = RecordingStagingManager()
            val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
            assertTrue(lockManager.tryAcquire())

            val jobId = "job-timeout"
            repo.createJob(
                job = BatchJob(
                    jobId = jobId,
                    jobType = BatchJobType.REMOVE,
                    status = BatchJobStatus.QUEUED,
                    totalCount = 3,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = 1_000L,
                ),
                items = listOf(
                    item(1, jobId, "1.jpg", 0),
                    item(2, jobId, "2.jpg", 1),
                    item(3, jobId, "3.jpg", 2),
                ),
            )

            var timedOut = false
            val processor = object : BatchImageProcessor {
                override val supportedJobType = BatchJobType.REMOVE
                override suspend fun process(item: BatchJobItem): AppResult<String> {
                    timedOut = true
                    return AppResult.Success("content://out/${item.displayName}")
                }
            }

            val engine = BatchExecutionEngine(
                batchHistoryRepository = repo,
                batchStagingManager = staging,
                lockManager = lockManager,
                processors = setOf(processor),
                cancellationRegistry = BatchCancellationRegistry(),
            )

            val status = engine.execute(
                jobId = jobId,
                onProgress = {},
                isTimeoutSignal = { timedOut },
            )

            assertEquals(BatchJobStatus.INTERRUPTED, status)
            val items = repo.getJobItems(jobId)
            assertEquals(BatchItemStatus.COMPLETED, items[0].status)
            assertEquals(BatchItemStatus.INTERRUPTED, items[1].status)
            assertEquals(BatchItemStatus.INTERRUPTED, items[2].status)
            assertEquals(listOf(jobId), staging.cleanedSessions)
            assertFalse(lockManager.isQueueBusy.value)
        }

    @Test
    fun `execute awaits startup recovery and skips missing or already-terminal jobs without releasing lock`() =
        runTest {
            val repo = InMemoryBatchHistoryRepository()
            val staging = RecordingStagingManager()
            val lockManager = SingleQueueLockManager()

            val terminalJobId = "already-interrupted"
            repo.createJob(
                job = BatchJob(
                    jobId = terminalJobId,
                    jobType = BatchJobType.ADD,
                    status = BatchJobStatus.INTERRUPTED,
                    totalCount = 1,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = 1_000L,
                    finishedAt = 2_000L,
                ),
                items = listOf(item(1, terminalJobId, "a.jpg", 0)),
            )

            val engine = BatchExecutionEngine(
                batchHistoryRepository = repo,
                batchStagingManager = staging,
                lockManager = lockManager,
                processors = emptySet(),
                cancellationRegistry = BatchCancellationRegistry(),
            )

            // Launch execute BEFORE startup recovery completes -> must suspend on gate
            val terminalDeferred = async { engine.execute(jobId = terminalJobId, onProgress = {}) }
            testScheduler.runCurrent()
            assertFalse(terminalDeferred.isCompleted)

            // Complete startup recovery with another live job holding the queue lock
            lockManager.completeStartupRecovery(hasActiveLiveJob = true)
            assertEquals(BatchJobStatus.INTERRUPTED, terminalDeferred.await())
            // Must NOT release the live job's lock or clean staging
            assertTrue(lockManager.isQueueBusy.value)
            assertTrue(staging.cleanedSessions.isEmpty())

            // Missing job must also return INTERRUPTED without releasing lock
            val missingStatus = engine.execute(jobId = "does-not-exist", onProgress = {})
            assertEquals(BatchJobStatus.INTERRUPTED, missingStatus)
            assertTrue(lockManager.isQueueBusy.value)
        }

    @Test
    fun `completed item status and outputUri survive coroutine cancellation via NonCancellable`() =
        runTest {
            val repo = InMemoryBatchHistoryRepository()
            val staging = RecordingStagingManager()
            val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
            val cancelRegistry = BatchCancellationRegistry()
            assertTrue(lockManager.tryAcquire())

            val jobId = "job-cancel-mid-item"
            repo.createJob(
                job = BatchJob(
                    jobId = jobId,
                    jobType = BatchJobType.ADD,
                    status = BatchJobStatus.QUEUED,
                    totalCount = 2,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = 1_000L,
                ),
                items = listOf(
                    item(1, jobId, "first.jpg", 0),
                    item(2, jobId, "second.jpg", 1),
                ),
            )

            val firstProcessed = CompletableDeferred<Unit>()
            val allowFirstReturn = CompletableDeferred<Unit>()
            val processor = object : BatchImageProcessor {
                override val supportedJobType = BatchJobType.ADD
                override suspend fun process(item: BatchJobItem): AppResult<String> {
                    if (item.sequenceIndex == 0) {
                        firstProcessed.complete(Unit)
                        allowFirstReturn.await()
                    }
                    return AppResult.Success("content://out/${item.displayName}")
                }
            }

            val engine = BatchExecutionEngine(
                batchHistoryRepository = repo,
                batchStagingManager = staging,
                lockManager = lockManager,
                processors = setOf(processor),
                cancellationRegistry = cancelRegistry,
            )

            val execJob = async { engine.execute(jobId = jobId, onProgress = {}) }
            firstProcessed.await()
            cancelRegistry.requestCancel(jobId)
            allowFirstReturn.complete(Unit)

            assertEquals(BatchJobStatus.CANCELLED, execJob.await())
            val items = repo.getJobItems(jobId)
            assertEquals(BatchItemStatus.COMPLETED, items[0].status)
            assertEquals("content://out/first.jpg", items[0].outputUri)
            assertEquals(BatchItemStatus.CANCELLED, items[1].status)
        }

    @Test
    fun `SingleQueueLockManager enforces mutual exclusion and releases cleanly (EC-02)`() = runTest {
        val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
        assertFalse(lockManager.isQueueBusy.value)
        assertTrue(lockManager.tryAcquire())
        assertTrue(lockManager.isQueueBusy.value)
        // Second concurrent caller must be rejected while first holds lock
        assertFalse(lockManager.tryAcquire())

        lockManager.release()
        assertFalse(lockManager.isQueueBusy.value)
        // Next batch can acquire once released
        assertTrue(lockManager.tryAcquire())
        lockManager.release()
    }

    @Test
    fun `non-consecutive DiskFull errors reset streak and do not abort batch (EC-07)`() = runTest {
        val repo = InMemoryBatchHistoryRepository()
        val staging = RecordingStagingManager()
        val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
        assertTrue(lockManager.tryAcquire())

        val jobId = "job-non-consecutive-disk-full"
        repo.createJob(
            job = BatchJob(
                jobId = jobId,
                jobType = BatchJobType.ADD,
                status = BatchJobStatus.QUEUED,
                totalCount = 4,
                completedCount = 0,
                failedCount = 0,
                createdAt = 1_000L,
            ),
            items = listOf(
                item(1, jobId, "1.jpg", 0),
                item(2, jobId, "2.jpg", 1),
                item(3, jobId, "3.jpg", 2),
                item(4, jobId, "4.jpg", 3),
            ),
        )

        val processedNames = mutableListOf<String>()
        val processor = object : BatchImageProcessor {
            override val supportedJobType = BatchJobType.ADD
            override suspend fun process(item: BatchJobItem): AppResult<String> {
                processedNames += item.displayName
                return when (item.sequenceIndex) {
                    0, 2 -> AppResult.Failure(AppError.DiskFull("裝置儲存空間不足"))
                    else -> AppResult.Success("content://out/${item.displayName}")
                }
            }
        }

        val engine = BatchExecutionEngine(
            batchHistoryRepository = repo,
            batchStagingManager = staging,
            lockManager = lockManager,
            processors = setOf(processor),
            cancellationRegistry = BatchCancellationRegistry(),
        )

        val status = engine.execute(jobId = jobId, onProgress = {})

        assertEquals(BatchJobStatus.COMPLETED_WITH_ERRORS, status)
        // Streak reset after item 2 succeeded -> item 4 must still be processed
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg", "4.jpg"), processedNames)
        val items = repo.getJobItems(jobId)
        assertEquals(BatchItemStatus.FAILED, items[0].status)
        assertEquals(BatchItemStatus.COMPLETED, items[1].status)
        assertEquals(BatchItemStatus.FAILED, items[2].status)
        assertEquals(BatchItemStatus.COMPLETED, items[3].status)
        assertFalse(lockManager.isQueueBusy.value)
    }

    @Test
    fun `re-entry after Process Death resumes PROCESSING items instead of skipping them (R2-M2)`() = runTest {
        val repo = InMemoryBatchHistoryRepository()
        val staging = RecordingStagingManager()
        val lockManager = SingleQueueLockManager().apply { completeStartupRecovery() }
        assertTrue(lockManager.tryAcquire())

        val jobId = "job-resume-processing"
        repo.createJob(
            job = BatchJob(
                jobId = jobId,
                jobType = BatchJobType.ADD,
                status = BatchJobStatus.RUNNING,
                totalCount = 2,
                completedCount = 1,
                failedCount = 0,
                createdAt = 1_000L,
            ),
            items = listOf(
                item(1, jobId, "done.jpg", 0).copy(status = BatchItemStatus.COMPLETED, outputUri = "content://out/done.jpg"),
                item(2, jobId, "midflight.jpg", 1).copy(status = BatchItemStatus.PROCESSING),
            ),
        )

        val processedNames = mutableListOf<String>()
        val processor = object : BatchImageProcessor {
            override val supportedJobType = BatchJobType.ADD
            override suspend fun process(item: BatchJobItem): AppResult<String> {
                processedNames += item.displayName
                return AppResult.Success("content://out/${item.displayName}")
            }
        }

        val engine = BatchExecutionEngine(
            batchHistoryRepository = repo,
            batchStagingManager = staging,
            lockManager = lockManager,
            processors = setOf(processor),
            cancellationRegistry = BatchCancellationRegistry(),
        )

        val status = engine.execute(jobId = jobId, onProgress = {})
        assertEquals(BatchJobStatus.COMPLETED_ALL, status)
        assertEquals(listOf("midflight.jpg"), processedNames)
        assertEquals(BatchItemStatus.COMPLETED, repo.getJobItems(jobId)[1].status)
    }

    private fun item(id: Long, jobId: String, name: String, index: Int) = BatchJobItem(
        itemId = id,
        jobId = jobId,
        sourceUri = "content://in/$name",
        stagingPath = "/cache/batch_staging/$jobId/$name",
        displayName = name,
        status = BatchItemStatus.WAITING,
        sequenceIndex = index,
    )

    private class RecordingStagingManager(
        private val delegate: BatchStagingManager = NoOpBatchStagingManager(),
    ) : BatchStagingManager by delegate {
        val cleanedSessions = mutableListOf<String>()
        override suspend fun cleanupSession(sessionId: String) {
            cleanedSessions += sessionId
        }
    }

    private class InMemoryBatchHistoryRepository : BatchHistoryRepository {
        private val jobs = linkedMapOf<String, BatchJob>()
        private val itemsByJob = linkedMapOf<String, MutableList<BatchJobItem>>()

        fun finishedJobsCount(): Int = jobs.values.count { it.status.isTerminal }

        override fun observeActiveJob(): Flow<BatchJob?> = emptyFlow()
        override fun observeRecentFinishedJobs(limit: Int): Flow<List<BatchJob>> = emptyFlow()
        override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> = emptyFlow()
        override suspend fun getJobById(jobId: String): BatchJob? = jobs[jobId]
        override suspend fun getJobItems(jobId: String): List<BatchJobItem> =
            itemsByJob[jobId]?.toList().orEmpty()

        override suspend fun getResidualUnfinishedJobs(createdBeforeMillis: Long): List<BatchJob> =
            jobs.values.filter { it.status.isActive && it.createdAt <= createdBeforeMillis }

        override suspend fun createJob(job: BatchJob, items: List<BatchJobItem>) {
            jobs[job.jobId] = job
            itemsByJob[job.jobId] = items.toMutableList()
        }

        override suspend fun updateJobProgress(
            jobId: String,
            status: BatchJobStatus,
            completedCount: Int,
            failedCount: Int,
            finishedAt: Long?,
        ) {
            jobs[jobId]?.let { current ->
                jobs[jobId] = current.copy(
                    status = status,
                    completedCount = completedCount,
                    failedCount = failedCount,
                    finishedAt = finishedAt,
                )
            }
        }

        override suspend fun updateItemStatus(
            itemId: Long,
            status: BatchItemStatus,
            outputUri: String?,
            errorCode: String?,
            errorMessage: String?,
        ) {
            itemsByJob.values.forEach { list ->
                val idx = list.indexOfFirst { it.itemId == itemId }
                if (idx >= 0) {
                    list[idx] = list[idx].copy(
                        status = status,
                        outputUri = outputUri ?: list[idx].outputUri,
                        errorCode = errorCode ?: list[idx].errorCode,
                        errorMessage = errorMessage ?: list[idx].errorMessage,
                    )
                }
            }
        }

        override suspend fun markRemainingItemsStatus(
            jobId: String,
            targetStatus: BatchItemStatus,
            errorCode: String?,
            errorMessage: String?,
        ): Int {
            var count = 0
            val list = itemsByJob[jobId] ?: return 0
            for (i in list.indices) {
                if (list[i].status == BatchItemStatus.WAITING || list[i].status == BatchItemStatus.PROCESSING) {
                    list[i] = list[i].copy(
                        status = targetStatus,
                        errorCode = errorCode ?: list[i].errorCode,
                        errorMessage = errorMessage ?: list[i].errorMessage,
                    )
                    count++
                }
            }
            return count
        }

        override suspend fun finishJobAndPrune(
            jobId: String,
            terminalStatus: BatchJobStatus,
            completedCount: Int,
            failedCount: Int,
            finishedAt: Long,
        ): Int {
            updateJobProgress(jobId, terminalStatus, completedCount, failedCount, finishedAt)
            val finished = jobs.values
                .filter { it.status.isTerminal }
                .sortedByDescending { it.finishedAt ?: it.createdAt }
            val toDrop = finished.drop(BatchConstants.MAX_HISTORY_RECORDS)
            toDrop.forEach {
                jobs.remove(it.jobId)
                itemsByJob.remove(it.jobId)
            }
            return toDrop.size
        }

        override suspend fun clearFinishedHistory(): Int {
            val finishedIds = jobs.values.filter { it.status.isTerminal }.map { it.jobId }
            finishedIds.forEach {
                jobs.remove(it)
                itemsByJob.remove(it)
            }
            return finishedIds.size
        }

        override suspend fun recoverInterruptedJobs(jobIds: List<String>, nowMillis: Long): Int = 0
    }
}
