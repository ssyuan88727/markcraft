package com.markcraft.core.common.model

enum class BatchJobType {
    REMOVE,
    ADD,
}

enum class BatchJobStatus {
    IDLE,
    QUEUED,
    RUNNING,
    CANCELLING,
    COMPLETED_ALL,
    COMPLETED_WITH_ERRORS,
    CANCELLED,
    INTERRUPTED;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == CANCELLING

    val isTerminal: Boolean
        get() = this == COMPLETED_ALL ||
            this == COMPLETED_WITH_ERRORS ||
            this == CANCELLED ||
            this == INTERRUPTED
}

enum class BatchItemStatus {
    WAITING,
    PROCESSING,
    COMPLETED,
    FAILED,
    CANCELLED,
    INTERRUPTED;

    val isTerminal: Boolean
        get() = this == COMPLETED ||
            this == FAILED ||
            this == CANCELLED ||
            this == INTERRUPTED
}

data class BatchJob(
    val jobId: String,
    val jobType: BatchJobType,
    val status: BatchJobStatus,
    val totalCount: Int,
    val completedCount: Int,
    val failedCount: Int,
    val createdAt: Long,
    val finishedAt: Long? = null,
)

data class BatchJobItem(
    val itemId: Long = 0L,
    val jobId: String,
    val sourceUri: String,
    val stagingPath: String? = null,
    val outputUri: String? = null,
    val displayName: String,
    val status: BatchItemStatus = BatchItemStatus.WAITING,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val sequenceIndex: Int,
)
