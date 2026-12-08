package com.markcraft.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType

@Entity(
    tableName = "batch_jobs",
    indices = [
        Index(value = ["status"]),
        Index(value = ["finished_at"]),
    ],
)
data class BatchJobEntity(
    @PrimaryKey
    @ColumnInfo(name = "job_id")
    val jobId: String,
    @ColumnInfo(name = "job_type")
    val jobType: BatchJobType,
    @ColumnInfo(name = "status")
    val status: BatchJobStatus,
    @ColumnInfo(name = "total_count")
    val totalCount: Int,
    @ColumnInfo(name = "completed_count")
    val completedCount: Int,
    @ColumnInfo(name = "failed_count")
    val failedCount: Int,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "finished_at")
    val finishedAt: Long? = null,
)

@Entity(
    tableName = "batch_job_items",
    foreignKeys = [
        ForeignKey(
            entity = BatchJobEntity::class,
            parentColumns = ["job_id"],
            childColumns = ["job_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["job_id"]),
        Index(value = ["job_id", "sequence_index"]),
    ],
)
data class BatchJobItemEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "item_id")
    val itemId: Long = 0L,
    @ColumnInfo(name = "job_id")
    val jobId: String,
    @ColumnInfo(name = "source_uri")
    val sourceUri: String,
    @ColumnInfo(name = "staging_path")
    val stagingPath: String? = null,
    @ColumnInfo(name = "output_uri")
    val outputUri: String? = null,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "status")
    val status: BatchItemStatus,
    @ColumnInfo(name = "error_code")
    val errorCode: String? = null,
    @ColumnInfo(name = "error_message")
    val errorMessage: String? = null,
    @ColumnInfo(name = "sequence_index")
    val sequenceIndex: Int,
)
