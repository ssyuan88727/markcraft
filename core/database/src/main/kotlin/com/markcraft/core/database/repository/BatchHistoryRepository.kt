package com.markcraft.core.database.repository

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.database.dao.BatchJobDao
import com.markcraft.core.database.mapper.toDomain
import com.markcraft.core.database.mapper.toEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

interface BatchHistoryRepository {
    fun observeActiveJob(): Flow<BatchJob?>
    fun observeRecentFinishedJobs(limit: Int = BatchConstants.MAX_HISTORY_RECORDS): Flow<List<BatchJob>>
    fun observeJobItems(jobId: String): Flow<List<BatchJobItem>>
    suspend fun getJobById(jobId: String): BatchJob?
    suspend fun getJobItems(jobId: String): List<BatchJobItem>
    suspend fun getResidualUnfinishedJobs(createdBeforeMillis: Long): List<BatchJob>
    suspend fun createJob(job: BatchJob, items: List<BatchJobItem>)
    suspend fun updateJobProgress(
        jobId: String,
        status: BatchJobStatus,
        completedCount: Int,
        failedCount: Int,
        finishedAt: Long? = null,
    )
    suspend fun updateItemStatus(
        itemId: Long,
        status: BatchItemStatus,
        outputUri: String? = null,
        errorCode: String? = null,
        errorMessage: String? = null,
    )

    suspend fun markRemainingItemsStatus(
        jobId: String,
        targetStatus: BatchItemStatus,
        errorCode: String? = null,
        errorMessage: String? = null,
    ): Int

    /**
     * Atomically marks a job as finished and prunes history records beyond MAX_HISTORY_RECORDS.
     */
    suspend fun finishJobAndPrune(
        jobId: String,
        terminalStatus: BatchJobStatus,
        completedCount: Int,
        failedCount: Int,
        finishedAt: Long = System.currentTimeMillis(),
    ): Int

    /**
     * Manually clears finished job history without touching any active job.
     */
    suspend fun clearFinishedHistory(): Int

    /**
     * Startup zombie recovery: transitions the specified residual unfinished [jobIds]
     * and their WAITING/PROCESSING items to INTERRUPTED.
     */
    suspend fun recoverInterruptedJobs(
        jobIds: List<String>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int
}

@Singleton
class RoomBatchHistoryRepository @Inject constructor(
    private val dao: BatchJobDao,
) : BatchHistoryRepository {

    override fun observeActiveJob(): Flow<BatchJob?> =
        dao.observeActiveJob().map { it?.toDomain() }

    override fun observeRecentFinishedJobs(limit: Int): Flow<List<BatchJob>> =
        dao.observeFinishedJobs(limit).map { entities -> entities.map { it.toDomain() } }

    override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> =
        dao.observeItemsForJob(jobId).map { entities -> entities.map { it.toDomain() } }

    override suspend fun getJobById(jobId: String): BatchJob? =
        dao.getJobById(jobId)?.toDomain()

    override suspend fun getJobItems(jobId: String): List<BatchJobItem> =
        dao.getItemsForJob(jobId).map { it.toDomain() }

    override suspend fun getResidualUnfinishedJobs(createdBeforeMillis: Long): List<BatchJob> =
        dao.getResidualUnfinishedJobs(createdBeforeMillis).map { it.toDomain() }

    override suspend fun createJob(job: BatchJob, items: List<BatchJobItem>) {
        require(job.status != BatchJobStatus.IDLE) {
            "BatchJobStatus.IDLE is an in-memory state and must not be persisted to batch_jobs"
        }
        dao.insertJobWithItems(
            job = job.toEntity(),
            items = items.map { it.toEntity() },
        )
    }

    override suspend fun updateJobProgress(
        jobId: String,
        status: BatchJobStatus,
        completedCount: Int,
        failedCount: Int,
        finishedAt: Long?,
    ) {
        require(status != BatchJobStatus.IDLE) {
            "BatchJobStatus.IDLE is an in-memory state and must not be persisted to batch_jobs"
        }
        dao.updateJobProgress(
            jobId = jobId,
            status = status,
            completedCount = completedCount,
            failedCount = failedCount,
            finishedAt = finishedAt,
        )
    }

    override suspend fun updateItemStatus(
        itemId: Long,
        status: BatchItemStatus,
        outputUri: String?,
        errorCode: String?,
        errorMessage: String?,
    ) {
        dao.updateItemStatus(
            itemId = itemId,
            status = status,
            outputUri = outputUri,
            errorCode = errorCode,
            errorMessage = errorMessage,
        )
    }

    override suspend fun markRemainingItemsStatus(
        jobId: String,
        targetStatus: BatchItemStatus,
        errorCode: String?,
        errorMessage: String?,
    ): Int = dao.markRemainingItemsStatus(
        jobId = jobId,
        targetStatus = targetStatus,
        errorCode = errorCode,
        errorMessage = errorMessage,
    )

    override suspend fun finishJobAndPrune(
        jobId: String,
        terminalStatus: BatchJobStatus,
        completedCount: Int,
        failedCount: Int,
        finishedAt: Long,
    ): Int {
        require(terminalStatus.isTerminal) {
            "Expected terminal BatchJobStatus, got $terminalStatus"
        }
        return dao.finishJobAndPrune(
            jobId = jobId,
            terminalStatus = terminalStatus,
            completedCount = completedCount,
            failedCount = failedCount,
            finishedAt = finishedAt,
            maxKeep = BatchConstants.MAX_HISTORY_RECORDS,
        )
    }

    override suspend fun clearFinishedHistory(): Int = dao.deleteAllFinishedJobs()

    override suspend fun recoverInterruptedJobs(
        jobIds: List<String>,
        nowMillis: Long,
    ): Int = dao.recoverInterruptedJobs(
        jobIds = jobIds,
        nowMillis = nowMillis,
        maxKeep = BatchConstants.MAX_HISTORY_RECORDS,
    )
}
