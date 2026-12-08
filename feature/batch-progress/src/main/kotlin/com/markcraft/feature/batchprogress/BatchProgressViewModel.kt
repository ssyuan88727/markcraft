package com.markcraft.feature.batchprogress

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.result.AppResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for the Batch Progress tab (SPEC.md 1.2 & 3.4).
 * Consumes exclusively [BatchQueueFacade] — never accesses Room, :core:media, or WorkManager.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BatchProgressViewModel @Inject constructor(
    private val batchQueueFacade: BatchQueueFacade,
) : ViewModel() {

    private data class LocalControlsState(
        val showOnlyFailed: Boolean = false,
        val expandedHistoryJobId: String? = null,
        val comparisonState: ComparisonDialogState? = null,
        val showCancelJobConfirm: Boolean = false,
        val showClearHistoryConfirm: Boolean = false,
        val snackbarMessage: String? = null,
    )

    private val localState = MutableStateFlow(LocalControlsState())
    private var comparisonLoadJob: Job? = null

    private val activeJobFlow = batchQueueFacade.observeActiveJob()

    private val activeJobItemsFlow = activeJobFlow.flatMapLatest { job ->
        if (job == null) flowOf(emptyList()) else batchQueueFacade.observeJobItems(job.jobId)
    }

    private val expandedHistoryItemsFlow = localState.flatMapLatest { local ->
        val expandedId = local.expandedHistoryJobId
        if (expandedId == null) flowOf(emptyList()) else batchQueueFacade.observeJobItems(expandedId)
    }

    val uiState: StateFlow<BatchProgressUiState> = combine(
        activeJobFlow,
        activeJobItemsFlow,
        batchQueueFacade.observeRecentHistory(),
        expandedHistoryItemsFlow,
        localState,
    ) { activeJob, activeItems, history, expandedItems, local ->
        BatchProgressUiState(
            activeJob = activeJob,
            activeJobItems = activeItems,
            showOnlyFailed = local.showOnlyFailed,
            recentHistory = history,
            expandedHistoryJobId = local.expandedHistoryJobId,
            expandedHistoryItems = expandedItems,
            comparisonState = local.comparisonState,
            showCancelJobConfirm = local.showCancelJobConfirm,
            showClearHistoryConfirm = local.showClearHistoryConfirm,
            snackbarMessage = local.snackbarMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = BatchProgressUiState(),
    )

    fun onToggleShowOnlyFailed() {
        localState.update { it.copy(showOnlyFailed = !it.showOnlyFailed) }
    }

    fun onToggleHistoryJobExpanded(jobId: String) {
        localState.update { current ->
            val next = if (current.expandedHistoryJobId == jobId) null else jobId
            current.copy(expandedHistoryJobId = next)
        }
    }

    fun onRequestCancelActiveJob() {
        localState.update { it.copy(showCancelJobConfirm = true) }
    }

    fun onDismissCancelDialog() {
        localState.update { it.copy(showCancelJobConfirm = false) }
    }

    fun onConfirmCancelActiveJob() {
        localState.update { it.copy(showCancelJobConfirm = false) }
        viewModelScope.launch {
            when (val result = batchQueueFacade.cancelActiveJob()) {
                is AppResult.Success -> {
                    localState.update { it.copy(snackbarMessage = "已送出取消指令，當前張完成後將停止佇列") }
                }

                is AppResult.Failure -> {
                    localState.update { it.copy(snackbarMessage = result.error.message) }
                }
            }
        }
    }

    fun onRequestClearHistory() {
        localState.update { it.copy(showClearHistoryConfirm = true) }
    }

    fun onDismissClearHistoryDialog() {
        localState.update { it.copy(showClearHistoryConfirm = false) }
    }

    fun onConfirmClearHistory() {
        localState.update { it.copy(showClearHistoryConfirm = false, expandedHistoryJobId = null) }
        viewModelScope.launch {
            val deleted = batchQueueFacade.clearFinishedHistory()
            localState.update {
                it.copy(
                    snackbarMessage = if (deleted > 0) {
                        "已清除 $deleted 筆已結束歷史紀錄"
                    } else {
                        "目前沒有可清除的已結束紀錄"
                    },
                )
            }
        }
    }

    fun onOpenComparison(item: BatchJobItem) {
        if (item.status != BatchItemStatus.COMPLETED) return
        comparisonLoadJob?.cancel()
        // Drop previous UI state reference so GC reclaims UI-bound bitmaps safely without
        // racing with Compose draw frames.
        localState.update {
            it.copy(comparisonState = ComparisonDialogState.Loading(item.displayName))
        }
        comparisonLoadJob = viewModelScope.launch {
            when (val result = batchQueueFacade.loadComparisonPair(item)) {
                is AppResult.Success -> {
                    if (!isActive) {
                        // Orphan load result never exposed to Compose UI -> safe to recycle immediately
                        if (!result.data.beforeBitmap.isRecycled) result.data.beforeBitmap.recycle()
                        if (!result.data.afterBitmap.isRecycled) result.data.afterBitmap.recycle()
                        return@launch
                    }
                    localState.update {
                        it.copy(comparisonState = ComparisonDialogState.Ready(item, result.data))
                    }
                }

                is AppResult.Failure -> {
                    if (!isActive) return@launch
                    localState.update {
                        it.copy(
                            comparisonState = ComparisonDialogState.Error(
                                displayName = item.displayName,
                                message = result.error.message,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun onCloseComparison() {
        comparisonLoadJob?.cancel()
        comparisonLoadJob = null
        localState.update { it.copy(comparisonState = null) }
    }

    fun onSnackbarShown() {
        localState.update { it.copy(snackbarMessage = null) }
    }

    override fun onCleared() {
        comparisonLoadJob?.cancel()
        comparisonLoadJob = null
        super.onCleared()
    }
}
