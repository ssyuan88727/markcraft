package com.markcraft.feature.batchprogress

import com.markcraft.core.batch.ComparisonImagePair
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem

sealed interface ComparisonDialogState {
    data class Loading(val displayName: String) : ComparisonDialogState
    data class Ready(
        val item: BatchJobItem,
        val images: ComparisonImagePair,
    ) : ComparisonDialogState

    data class Error(
        val displayName: String,
        val message: String,
    ) : ComparisonDialogState
}

data class BatchProgressUiState(
    val activeJob: BatchJob? = null,
    val activeJobItems: List<BatchJobItem> = emptyList(),
    val showOnlyFailed: Boolean = false,
    val recentHistory: List<BatchJob> = emptyList(),
    val expandedHistoryJobId: String? = null,
    val expandedHistoryItems: List<BatchJobItem> = emptyList(),
    val comparisonState: ComparisonDialogState? = null,
    val showCancelJobConfirm: Boolean = false,
    val showClearHistoryConfirm: Boolean = false,
    val snackbarMessage: String? = null,
) {
    val visibleActiveItems: List<BatchJobItem>
        get() = if (showOnlyFailed) {
            activeJobItems.filter { it.status == BatchItemStatus.FAILED }
        } else {
            activeJobItems
        }

    val visibleExpandedHistoryItems: List<BatchJobItem>
        get() = if (showOnlyFailed) {
            expandedHistoryItems.filter { it.status == BatchItemStatus.FAILED }
        } else {
            expandedHistoryItems
        }

    val activeProcessedCount: Int
        get() = activeJob?.let { it.completedCount + it.failedCount } ?: 0

    val activeRemainingCount: Int
        get() = activeJob?.let { (it.totalCount - activeProcessedCount).coerceAtLeast(0) } ?: 0

    val activeProgressFraction: Float
        get() {
            val total = activeJob?.totalCount ?: 0
            return if (total > 0) (activeProcessedCount.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
        }
}
