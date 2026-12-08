package com.markcraft.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.database.entity.BatchJobEntity
import com.markcraft.core.database.entity.BatchJobItemEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BatchJobDao {

    @Query(
        """
        SELECT * FROM batch_jobs
        WHERE status IN ('QUEUED', 'RUNNING', 'CANCELLING')
        ORDER BY created_at DESC
        LIMIT 1
        """,
    )
    fun observeActiveJob(): Flow<BatchJobEntity?>

    @Query(
        """
        SELECT * FROM batch_jobs
        WHERE status IN ('QUEUED', 'RUNNING', 'CANCELLING')
          AND created_at <= :createdBeforeMillis
        ORDER BY created_at ASC
        """,
    )
    suspend fun getResidualUnfinishedJobs(createdBeforeMillis: Long): List<BatchJobEntity>

    @Query(
        """
        SELECT * FROM batch_jobs
        WHERE status IN ('COMPLETED_ALL', 'COMPLETED_WITH_ERRORS', 'CANCELLED', 'INTERRUPTED')
        ORDER BY COALESCE(finished_at, created_at) DESC, created_at DESC
        LIMIT :limit
        """,
    )
    fun observeFinishedJobs(limit: Int = BatchConstants.MAX_HISTORY_RECORDS): Flow<List<BatchJobEntity>>

    @Query("SELECT * FROM batch_jobs WHERE job_id = :jobId LIMIT 1")
    suspend fun getJobById(jobId: String): BatchJobEntity?

    @Query("SELECT * FROM batch_job_items WHERE job_id = :jobId ORDER BY sequence_index ASC")
    fun observeItemsForJob(jobId: String): Flow<List<BatchJobItemEntity>>

    @Query("SELECT * FROM batch_job_items WHERE job_id = :jobId ORDER BY sequence_index ASC")
    suspend fun getItemsForJob(jobId: String): List<BatchJobItemEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertJob(job: BatchJobEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertItems(items: List<BatchJobItemEntity>)

    @Transaction
    suspend fun insertJobWithItems(job: BatchJobEntity, items: List<BatchJobItemEntity>) {
        insertJob(job)
        insertItems(items)
    }

    @Update
    suspend fun updateJob(job: BatchJobEntity)

    @Query(
        """
        UPDATE batch_jobs
        SET status = :status,
            completed_count = :completedCount,
            failed_count = :failedCount,
            finished_at = :finishedAt
        WHERE job_id = :jobId
        """,
    )
    suspend fun updateJobProgress(
        jobId: String,
        status: BatchJobStatus,
        completedCount: Int,
        failedCount: Int,
        finishedAt: Long?,
    )

    @Query(
        """
        UPDATE batch_job_items
        SET status = :status,
            output_uri = :outputUri,
            error_code = :errorCode,
            error_message = :errorMessage
        WHERE item_id = :itemId
        """,
    )
    suspend fun updateItemStatus(
        itemId: Long,
        status: BatchItemStatus,
        outputUri: String? = null,
        errorCode: String? = null,
        errorMessage: String? = null,
    )

    /**
     * Updates only unfinished (WAITING / PROCESSING) items of [jobId] to [targetStatus],
     * strictly preserving already COMPLETED or FAILED items.
     */
    @Query(
        """
        UPDATE batch_job_items
        SET status = :targetStatus,
            error_code = COALESCE(:errorCode, error_code),
            error_message = COALESCE(:errorMessage, error_message)
        WHERE job_id = :jobId
          AND status IN ('WAITING', 'PROCESSING')
        """,
    )
    suspend fun markRemainingItemsStatus(
        jobId: String,
        targetStatus: BatchItemStatus,
        errorCode: String? = null,
        errorMessage: String? = null,
    ): Int

    /**
     * Retains only the most recent [maxKeep] finished batch jobs (default: BatchConstants.MAX_HISTORY_RECORDS).
     * Older finished jobs and their child items (via ON DELETE CASCADE) are pruned.
     */
    @Query(
        """
        DELETE FROM batch_jobs
        WHERE status IN ('COMPLETED_ALL', 'COMPLETED_WITH_ERRORS', 'CANCELLED', 'INTERRUPTED')
          AND job_id NOT IN (
            SELECT job_id FROM batch_jobs
            WHERE status IN ('COMPLETED_ALL', 'COMPLETED_WITH_ERRORS', 'CANCELLED', 'INTERRUPTED')
            ORDER BY COALESCE(finished_at, created_at) DESC, created_at DESC
            LIMIT :maxKeep
          )
        """,
    )
    suspend fun pruneOldFinishedJobs(maxKeep: Int = BatchConstants.MAX_HISTORY_RECORDS): Int

    /**
     * Atomically updates a job to its terminal state and prunes finished history beyond [maxKeep].
     */
    @Transaction
    suspend fun finishJobAndPrune(
        jobId: String,
        terminalStatus: BatchJobStatus,
        completedCount: Int,
        failedCount: Int,
        finishedAt: Long,
        maxKeep: Int = BatchConstants.MAX_HISTORY_RECORDS,
    ): Int {
        updateJobProgress(
            jobId = jobId,
            status = terminalStatus,
            completedCount = completedCount,
            failedCount = failedCount,
            finishedAt = finishedAt,
        )
        return pruneOldFinishedJobs(maxKeep)
    }

    /**
     * Manually clears finished batch job history without affecting any active job.
     */
    @Query(
        """
        DELETE FROM batch_jobs
        WHERE status IN ('COMPLETED_ALL', 'COMPLETED_WITH_ERRORS', 'CANCELLED', 'INTERRUPTED')
        """,
    )
    suspend fun deleteAllFinishedJobs(): Int

    @Query(
        """
        UPDATE batch_job_items
        SET status = 'INTERRUPTED'
        WHERE status IN ('WAITING', 'PROCESSING')
          AND job_id IN (:jobIds)
        """,
    )
    suspend fun markItemsInterruptedForJobs(jobIds: List<String>): Int

    @Query(
        """
        UPDATE batch_jobs
        SET status = 'INTERRUPTED',
            finished_at = :nowMillis
        WHERE status IN ('QUEUED', 'RUNNING', 'CANCELLING')
          AND job_id IN (:jobIds)
        """,
    )
    suspend fun markJobsInterrupted(jobIds: List<String>, nowMillis: Long): Int

    /**
     * Atomically transitions the specified residual unfinished [jobIds] and their
     * WAITING/PROCESSING items to INTERRUPTED, then prunes history to [maxKeep].
     */
    @Transaction
    suspend fun recoverInterruptedJobs(
        jobIds: List<String>,
        nowMillis: Long,
        maxKeep: Int = BatchConstants.MAX_HISTORY_RECORDS,
    ): Int {
        if (jobIds.isEmpty()) return 0
        markItemsInterruptedForJobs(jobIds)
        val recoveredJobs = markJobsInterrupted(jobIds, nowMillis)
        if (recoveredJobs > 0) {
            pruneOldFinishedJobs(maxKeep)
        }
        return recoveredJobs
    }

    @Query("SELECT COUNT(*) FROM batch_job_items WHERE job_id = :jobId")
    suspend fun countItemsForJob(jobId: String): Int
}
