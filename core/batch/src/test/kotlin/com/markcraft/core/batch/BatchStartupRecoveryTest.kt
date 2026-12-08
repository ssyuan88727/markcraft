package com.markcraft.core.batch

import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.database.repository.BatchHistoryRepository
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

class BatchStartupRecoveryTest {

    @Test
    fun `tryAcquire suspends until startup recovery completes`() = runTest {
        val lockManager = SingleQueueLockManager()
        val gateRelease = CompletableDeferred<Unit>()
        val fakeRepo = FakeBatchHistoryRepository(
            residualJobs = emptyList(),
            beforeQueryHook = { gateRelease.await() },
        )
        val fakeStaging = RecordingStagingManager()
        val recovery = BatchStartupRecovery(
            batchHistoryRepository = fakeRepo,
            lockManager = lockManager,
            activeWorkerChecker = FakeActiveWorkerChecker(emptySet()),
            batchStagingManager = fakeStaging,
        )

        val acquireDeferred = async { lockManager.tryAcquire() }
        val recoveryDeferred = async { recovery.recoverOnStartup(startupTimeMillis = 5_000L) }

        testScheduler.runCurrent()
        assertFalse(acquireDeferred.isCompleted)
        assertFalse(lockManager.isStartupRecoveryCompleted)

        gateRelease.complete(Unit)
        assertEquals(0, recoveryDeferred.await())
        assertTrue(acquireDeferred.await())
        assertTrue(lockManager.isQueueBusy.value)
        assertEquals(listOf(emptySet<String>()), fakeStaging.cleanedActiveSessionSets)
    }

    @Test
    fun `recovery interrupts only zombie jobs and preserves live worker jobs`() = runTest {
        val lockManager = SingleQueueLockManager()
        val liveJob = BatchJob(
            jobId = "live-job",
            jobType = BatchJobType.ADD,
            status = BatchJobStatus.RUNNING,
            totalCount = 2,
            completedCount = 1,
            failedCount = 0,
            createdAt = 1_000L,
        )
        val zombieJob = BatchJob(
            jobId = "zombie-job",
            jobType = BatchJobType.REMOVE,
            status = BatchJobStatus.RUNNING,
            totalCount = 3,
            completedCount = 0,
            failedCount = 0,
            createdAt = 2_000L,
        )
        val fakeRepo = FakeBatchHistoryRepository(residualJobs = listOf(liveJob, zombieJob))
        val fakeStaging = RecordingStagingManager()
        val recovery = BatchStartupRecovery(
            batchHistoryRepository = fakeRepo,
            lockManager = lockManager,
            activeWorkerChecker = FakeActiveWorkerChecker(activeJobIds = setOf("live-job")),
            batchStagingManager = fakeStaging,
        )

        val recovered = recovery.recoverOnStartup(startupTimeMillis = 5_000L)
        assertEquals(1, recovered)
        assertEquals(listOf("zombie-job"), fakeRepo.recoveredJobIds)
        assertTrue(lockManager.isQueueBusy.value)
        assertFalse(lockManager.tryAcquire())
        assertEquals(listOf(setOf("live-job")), fakeStaging.cleanedActiveSessionSets)
    }

    @Test
    fun `recovery releases queue lock and cleans all orphaned sessions when only zombies exist (EC-08)`() =
        runTest {
            val lockManager = SingleQueueLockManager()
            val zombie1 = BatchJob(
                jobId = "zombie-1",
                jobType = BatchJobType.ADD,
                status = BatchJobStatus.RUNNING,
                totalCount = 5,
                completedCount = 2,
                failedCount = 0,
                createdAt = 1_000L,
            )
            val zombie2 = BatchJob(
                jobId = "zombie-2",
                jobType = BatchJobType.REMOVE,
                status = BatchJobStatus.QUEUED,
                totalCount = 3,
                completedCount = 0,
                failedCount = 0,
                createdAt = 2_000L,
            )
            val fakeRepo = FakeBatchHistoryRepository(residualJobs = listOf(zombie1, zombie2))
            val fakeStaging = RecordingStagingManager()
            val recovery = BatchStartupRecovery(
                batchHistoryRepository = fakeRepo,
                lockManager = lockManager,
                activeWorkerChecker = FakeActiveWorkerChecker(activeJobIds = emptySet()),
                batchStagingManager = fakeStaging,
            )

            val recovered = recovery.recoverOnStartup(startupTimeMillis = 5_000L)
            assertEquals(2, recovered)
            assertEquals(listOf("zombie-1", "zombie-2"), fakeRepo.recoveredJobIds)
            assertFalse(lockManager.isQueueBusy.value)
            assertTrue(lockManager.tryAcquire())
            assertEquals(listOf(emptySet<String>()), fakeStaging.cleanedActiveSessionSets)
        }

    @Test
    fun `manifestStore deleteOrphaned removes zombie manifests and preserves live manifests (R2-M3)`() {
        val tmpDir = java.nio.file.Files.createTempDirectory("mc_manifest_test_").toFile()
        try {
            val store = com.markcraft.core.batch.desktop.BatchJobManifestStore(tmpDir)
            store.save(
                com.markcraft.core.batch.desktop.PersistedBatchJobManifest(
                    jobId = "live-job",
                    executionTarget = com.markcraft.core.common.model.ExecutionTarget.DESKTOP_REMOTE,
                ),
            )
            store.save(
                com.markcraft.core.batch.desktop.PersistedBatchJobManifest(
                    jobId = "orphan-job",
                    executionTarget = com.markcraft.core.common.model.ExecutionTarget.LOCAL_FALLBACK,
                ),
            )

            store.deleteOrphaned(activeJobIds = setOf("live-job"))

            assertTrue(store.load("live-job") != null)
            assertTrue(store.load("orphan-job") == null)
            assertFalse(java.io.File(tmpDir, "orphan-job.json").exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private class FakeActiveWorkerChecker(
        private val activeJobIds: Set<String>,
    ) : ActiveWorkerChecker {
        override suspend fun hasActiveWorker(jobId: String): Boolean = jobId in activeJobIds
    }

    private class RecordingStagingManager(
        private val delegate: BatchStagingManager = NoOpBatchStagingManager(),
    ) : BatchStagingManager by delegate {
        val cleanedActiveSessionSets = mutableListOf<Set<String>>()
        override suspend fun cleanupOrphanedSessions(activeSessionIds: Set<String>) {
            cleanedActiveSessionSets += activeSessionIds
        }
    }

    private class FakeBatchHistoryRepository(
        private val residualJobs: List<BatchJob>,
        private val beforeQueryHook: suspend () -> Unit = {},
    ) : BatchHistoryRepository {
        val recoveredJobIds = mutableListOf<String>()

        override fun observeActiveJob(): Flow<BatchJob?> = emptyFlow()
        override fun observeRecentFinishedJobs(limit: Int): Flow<List<BatchJob>> = emptyFlow()
        override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> = emptyFlow()
        override suspend fun getJobById(jobId: String): BatchJob? = null
        override suspend fun getJobItems(jobId: String): List<BatchJobItem> = emptyList()

        override suspend fun getResidualUnfinishedJobs(createdBeforeMillis: Long): List<BatchJob> {
            beforeQueryHook()
            return residualJobs.filter { it.createdAt <= createdBeforeMillis }
        }

        override suspend fun createJob(job: BatchJob, items: List<BatchJobItem>) = Unit
        override suspend fun updateJobProgress(
            jobId: String,
            status: BatchJobStatus,
            completedCount: Int,
            failedCount: Int,
            finishedAt: Long?,
        ) = Unit

        override suspend fun updateItemStatus(
            itemId: Long,
            status: BatchItemStatus,
            outputUri: String?,
            errorCode: String?,
            errorMessage: String?,
        ) = Unit

        override suspend fun markRemainingItemsStatus(
            jobId: String,
            targetStatus: BatchItemStatus,
            errorCode: String?,
            errorMessage: String?,
        ): Int = 0

        override suspend fun finishJobAndPrune(
            jobId: String,
            terminalStatus: BatchJobStatus,
            completedCount: Int,
            failedCount: Int,
            finishedAt: Long,
        ): Int = 0

        override suspend fun clearFinishedHistory(): Int = 0

        override suspend fun recoverInterruptedJobs(jobIds: List<String>, nowMillis: Long): Int {
            recoveredJobIds += jobIds
            return jobIds.size
        }
    }
}
