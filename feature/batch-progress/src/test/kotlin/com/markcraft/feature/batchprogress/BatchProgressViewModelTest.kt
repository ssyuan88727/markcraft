package com.markcraft.feature.batchprogress

import com.markcraft.core.batch.BatchEnqueueItem
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.ComparisonImagePair
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BatchProgressViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `active job stats and failed-only filter update uiState accurately`() = runTest(testDispatcher) {
        val facade = FakeBatchQueueFacade()
        val viewModel = BatchProgressViewModel(facade)
        val collector = startCollecting(viewModel)

        val activeJob = BatchJob(
            jobId = "active-1",
            jobType = BatchJobType.REMOVE,
            status = BatchJobStatus.RUNNING,
            totalCount = 4,
            completedCount = 2,
            failedCount = 1,
            createdAt = 1_000L,
        )
        facade.activeJob.value = activeJob
        facade.itemsMap.value = mapOf(
            "active-1" to listOf(
                BatchJobItem(1, "active-1", "u1", null, "o1", "a.jpg", BatchItemStatus.COMPLETED, null, null, 0),
                BatchJobItem(2, "active-1", "u2", null, null, "b.jpg", BatchItemStatus.FAILED, "DECODE_ERROR", "損毀", 1),
                BatchJobItem(3, "active-1", "u3", null, "o3", "c.jpg", BatchItemStatus.COMPLETED, null, null, 2),
                BatchJobItem(4, "active-1", "u4", null, null, "d.jpg", BatchItemStatus.WAITING, null, null, 3),
            ),
        )
        advanceUntilIdle()

        val state1 = viewModel.uiState.value
        assertEquals(3, state1.activeProcessedCount)
        assertEquals(1, state1.activeRemainingCount)
        assertEquals(0.75f, state1.activeProgressFraction, 1e-4f)
        assertEquals(4, state1.visibleActiveItems.size)

        viewModel.onToggleShowOnlyFailed()
        advanceUntilIdle()
        val state2 = viewModel.uiState.value
        assertTrue(state2.showOnlyFailed)
        assertEquals(1, state2.visibleActiveItems.size)
        assertEquals("b.jpg", state2.visibleActiveItems.first().displayName)

        collector.cancel()
    }

    @Test
    fun `cancel active job and clear history flows invoke facade and show feedback`() =
        runTest(testDispatcher) {
            val facade = FakeBatchQueueFacade()
            facade.history.value = listOf(
                BatchJob("h1", BatchJobType.ADD, BatchJobStatus.COMPLETED_ALL, 2, 2, 0, 100L, 200L),
            )
            val viewModel = BatchProgressViewModel(facade)
            val collector = startCollecting(viewModel)
            advanceUntilIdle()

            // Cancel confirmation flow
            viewModel.onRequestCancelActiveJob()
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.showCancelJobConfirm)

            viewModel.onConfirmCancelActiveJob()
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.showCancelJobConfirm)
            assertEquals(1, facade.cancelCalls)

            // Expand history then clear history confirmation flow
            viewModel.onToggleHistoryJobExpanded("h1")
            advanceUntilIdle()
            assertEquals("h1", viewModel.uiState.value.expandedHistoryJobId)

            viewModel.onRequestClearHistory()
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.showClearHistoryConfirm)

            viewModel.onConfirmClearHistory()
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.showClearHistoryConfirm)
            assertNull(viewModel.uiState.value.expandedHistoryJobId)
            assertEquals(1, facade.clearHistoryCalls)
            assertTrue(viewModel.uiState.value.recentHistory.isEmpty())

            collector.cancel()
        }

    @Test
    fun `openComparison ignores non-completed items and surfaces error state on load failure`() =
        runTest(testDispatcher) {
            val facade = FakeBatchQueueFacade()
            val viewModel = BatchProgressViewModel(facade)
            val collector = startCollecting(viewModel)

            val failedItem = BatchJobItem(
                1,
                "j1",
                "u1",
                null,
                null,
                "fail.jpg",
                BatchItemStatus.FAILED,
                "ERR",
                "bad",
                0,
            )
            viewModel.onOpenComparison(failedItem)
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.comparisonState)

            val completedItem = BatchJobItem(
                2,
                "j1",
                "u2",
                null,
                "o2",
                "ok.jpg",
                BatchItemStatus.COMPLETED,
                null,
                null,
                1,
            )
            viewModel.onOpenComparison(completedItem)
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.comparisonState is ComparisonDialogState.Error)

            viewModel.onCloseComparison()
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.comparisonState)

            collector.cancel()
        }

    @Test
    fun `closing comparison cancels in-flight load and prevents stale state overwrite`() =
        runTest(testDispatcher) {
            val loadGate = CompletableDeferred<Unit>()
            val facade = FakeBatchQueueFacade(loadDelayGate = loadGate)
            val viewModel = BatchProgressViewModel(facade)
            val collector = startCollecting(viewModel)

            val completedItem = BatchJobItem(
                10,
                "j1",
                "u10",
                null,
                "o10",
                "slow.jpg",
                BatchItemStatus.COMPLETED,
                null,
                null,
                0,
            )

            viewModel.onOpenComparison(completedItem)
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.comparisonState is ComparisonDialogState.Loading)

            // User closes dialog before load completes
            viewModel.onCloseComparison()
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.comparisonState)

            // Even after gate completes, cancelled job must NOT overwrite closed state
            loadGate.complete(Unit)
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.comparisonState)

            collector.cancel()
        }

    private fun TestScope.startCollecting(viewModel: BatchProgressViewModel) =
        backgroundScope.launch { viewModel.uiState.collect {} }

    private class FakeBatchQueueFacade(
        private val loadDelayGate: CompletableDeferred<Unit>? = null,
    ) : BatchQueueFacade {
        val activeJob = MutableStateFlow<BatchJob?>(null)
        val history = MutableStateFlow<List<BatchJob>>(emptyList())
        val itemsMap = MutableStateFlow<Map<String, List<BatchJobItem>>>(emptyMap())
        private val _busy = MutableStateFlow(false)

        var cancelCalls = 0
        var clearHistoryCalls = 0

        override val isQueueBusy: StateFlow<Boolean> = _busy.asStateFlow()
        override fun observeActiveJob(): Flow<BatchJob?> = activeJob
        override fun observeRecentHistory(): Flow<List<BatchJob>> = history
        override fun observeJobItems(jobId: String): Flow<List<BatchJobItem>> =
            itemsMap.map { it[jobId].orEmpty() }

        override suspend fun enqueueBatch(
            jobType: BatchJobType,
            items: List<BatchEnqueueItem>,
            jobId: String,
        ): AppResult<String> = AppResult.Success(jobId)

        override suspend fun cancelActiveJob(): AppResult<Unit> {
            cancelCalls++
            return AppResult.Success(Unit)
        }

        override suspend fun clearFinishedHistory(): Int {
            clearHistoryCalls++
            val count = history.value.size
            history.value = emptyList()
            return count
        }

        override suspend fun loadComparisonPair(
            item: BatchJobItem,
            maxLongEdgePx: Int,
        ): AppResult<ComparisonImagePair> {
            loadDelayGate?.await()
            return AppResult.Failure(AppError.NotFound("測試圖片不存在"))
        }
    }
}
