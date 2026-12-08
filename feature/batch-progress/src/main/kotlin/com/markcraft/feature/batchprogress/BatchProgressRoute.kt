package com.markcraft.feature.batchprogress

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.ui.components.BeforeAfterSlider
import com.markcraft.core.ui.components.MarkCraftConfirmDialog

const val BATCH_PROGRESS_ROUTE = "batch_progress"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchProgressRoute(
    modifier: Modifier = Modifier,
    viewModel: BatchProgressViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.snackbarMessage) {
        val message = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.onSnackbarShown()
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = "任務進度") },
                actions = {
                    IconButton(
                        onClick = viewModel::onRequestClearHistory,
                        enabled = state.recentHistory.isNotEmpty(),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteSweep,
                            contentDescription = "清除已結束紀錄",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "active_job_section") {
                if (state.activeJob != null) {
                    ActiveBatchJobCard(
                        job = state.activeJob!!,
                        processedCount = state.activeProcessedCount,
                        remainingCount = state.activeRemainingCount,
                        progressFraction = state.activeProgressFraction,
                        onCancelClick = viewModel::onRequestCancelActiveJob,
                    )
                } else {
                    EmptyActiveJobCard()
                }
            }

            item(key = "filter_bar") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (state.activeJob != null) "進行中逐張狀態" else "項目篩選",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    FilterChip(
                        selected = state.showOnlyFailed,
                        onClick = viewModel::onToggleShowOnlyFailed,
                        label = { Text(text = "僅顯示失敗項目") },
                    )
                }
            }

            if (state.activeJob != null) {
                if (state.visibleActiveItems.isEmpty()) {
                    item(key = "empty_active_items") {
                        Text(
                            text = if (state.showOnlyFailed) "目前無失敗項目" else "正在載入任務項目…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    items(state.visibleActiveItems, key = { "active_${it.itemId}_${it.sequenceIndex}" }) { item ->
                        BatchJobItemRow(
                            item = item,
                            onClick = { viewModel.onOpenComparison(item) },
                        )
                    }
                }
            }

            item(key = "history_header") {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "最近 ${BatchConstants.MAX_HISTORY_RECORDS} 筆已結束紀錄",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (state.recentHistory.isEmpty()) {
                item(key = "empty_history") {
                    Text(
                        text = "尚無已結束的批次任務紀錄",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(state.recentHistory, key = { it.jobId }) { historyJob ->
                    val expanded = state.expandedHistoryJobId == historyJob.jobId
                    HistoryJobCard(
                        job = historyJob,
                        expanded = expanded,
                        items = if (expanded) state.visibleExpandedHistoryItems else emptyList(),
                        showOnlyFailed = state.showOnlyFailed,
                        onToggleExpand = { viewModel.onToggleHistoryJobExpanded(historyJob.jobId) },
                        onItemClick = viewModel::onOpenComparison,
                    )
                }
            }
        }
    }

    if (state.showCancelJobConfirm) {
        MarkCraftConfirmDialog(
            title = "取消剩餘任務",
            message = "確定要取消目前批次嗎？所有已完成的輸出檔案將完整保留，尚未處理的項目將轉為已取消。",
            confirmText = "取消剩餘任務",
            dismissText = "繼續執行",
            onConfirm = viewModel::onConfirmCancelActiveJob,
            onDismiss = viewModel::onDismissCancelDialog,
        )
    }

    if (state.showClearHistoryConfirm) {
        MarkCraftConfirmDialog(
            title = "清除已結束紀錄",
            message = "確定要清除所有已結束的批次歷史紀錄嗎？此操作不會刪除相簿輸出圖片，也不會影響進行中的任務。",
            confirmText = "清除紀錄",
            onConfirm = viewModel::onConfirmClearHistory,
            onDismiss = viewModel::onDismissClearHistoryDialog,
        )
    }

    state.comparisonState?.let { dialogState ->
        ComparisonPreviewDialog(
            state = dialogState,
            onDismiss = viewModel::onCloseComparison,
        )
    }
}

@Composable
private fun ActiveBatchJobCard(
    job: BatchJob,
    processedCount: Int,
    remainingCount: Int,
    progressFraction: Float,
    onCancelClick: () -> Unit,
) {
    var elapsedSeconds by remember(job.jobId, job.createdAt) {
        mutableLongStateOf(((System.currentTimeMillis() - job.createdAt).coerceAtLeast(0L)) / 1_000L)
    }

    LaunchedEffect(job.jobId, job.createdAt) {
        while (true) {
            elapsedSeconds = ((System.currentTimeMillis() - job.createdAt).coerceAtLeast(0L)) / 1_000L
            delay(1_000L)
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${jobTypeLabel(job.jobType)}（${jobStatusLabel(job.status)}）",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "$processedCount / ${job.totalCount} 張",
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            LinearProgressIndicator(
                progress = { progressFraction },
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = "成功 ${job.completedCount} 張 ｜ 失敗 ${job.failedCount} 張 ｜ 剩餘 $remainingCount 張 ｜ 已耗時 ${formatElapsedSeconds(elapsedSeconds)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = onCancelClick,
                enabled = job.status != BatchJobStatus.CANCELLING,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (job.status == BatchJobStatus.CANCELLING) "正在取消中…" else "取消剩餘任務",
                )
            }
        }
    }
}

@Composable
private fun EmptyActiveJobCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "目前無進行中的批次任務",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = "可前往「去浮水印」或「上浮水印」頁籤選取圖片送出批次處理。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun HistoryJobCard(
    job: BatchJob,
    expanded: Boolean,
    items: List<BatchJobItem>,
    showOnlyFailed: Boolean,
    onToggleExpand: () -> Unit,
    onItemClick: (BatchJobItem) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${jobTypeLabel(job.jobType)} · ${jobStatusLabel(job.status)}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = "總計 ${job.totalCount} 張 ｜ 成功 ${job.completedCount} 張 ｜ 失敗 ${job.failedCount} 張",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "收合" else "展開",
                )
            }

            if (expanded) {
                HorizontalDivider()
                if (items.isEmpty()) {
                    Text(
                        text = if (showOnlyFailed) "此批次無失敗項目" else "無項目明細",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items.forEach { item ->
                            BatchJobItemRow(
                                item = item,
                                onClick = { onItemClick(item) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchJobItemRow(
    item: BatchJobItem,
    onClick: () -> Unit,
) {
    val canCompare = item.status == BatchItemStatus.COMPLETED && !item.outputUri.isNullOrBlank()
    Surface(
        tonalElevation = 1.dp,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = canCompare, onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = itemStatusLabel(item.status),
                    style = MaterialTheme.typography.labelMedium,
                    color = itemStatusColor(item.status),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (item.status == BatchItemStatus.FAILED && !item.errorMessage.isNullOrBlank()) {
                Text(
                    text = item.errorMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else if (canCompare) {
                Text(
                    text = "點擊檢視前後對比",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun ComparisonPreviewDialog(
    state: ComparisonDialogState,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val title = when (state) {
                        is ComparisonDialogState.Loading -> state.displayName
                        is ComparisonDialogState.Ready -> state.item.displayName
                        is ComparisonDialogState.Error -> state.displayName
                    }
                    Text(
                        text = title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "關閉對比檢視",
                            tint = Color.White,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    when (state) {
                        is ComparisonDialogState.Loading -> CircularProgressIndicator()
                        is ComparisonDialogState.Error -> Text(
                            text = state.message,
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(24.dp),
                        )

                        is ComparisonDialogState.Ready -> {
                            val beforeImage = remember(state.item.itemId, state.images) {
                                state.images.beforeBitmap.asImageBitmap()
                            }
                            val afterImage = remember(state.item.itemId, state.images) {
                                state.images.afterBitmap.asImageBitmap()
                            }
                            var sliderFraction by remember(state.item.itemId) {
                                mutableFloatStateOf(0.5f)
                            }
                            BeforeAfterSlider(
                                beforeImage = beforeImage,
                                afterImage = afterImage,
                                sliderFraction = sliderFraction,
                                onSliderFractionChange = { sliderFraction = it },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatElapsedSeconds(totalSeconds: Long): String {
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d".format(minutes, seconds)
}

private fun jobTypeLabel(type: BatchJobType): String = when (type) {
    BatchJobType.REMOVE -> "去浮水印"
    BatchJobType.ADD -> "上浮水印"
}

private fun jobStatusLabel(status: BatchJobStatus): String = when (status) {
    BatchJobStatus.IDLE -> "閒置"
    BatchJobStatus.QUEUED -> "排隊中"
    BatchJobStatus.RUNNING -> "處理中"
    BatchJobStatus.CANCELLING -> "取消中"
    BatchJobStatus.COMPLETED_ALL -> "全部完成"
    BatchJobStatus.COMPLETED_WITH_ERRORS -> "完成（含失敗）"
    BatchJobStatus.CANCELLED -> "已取消"
    BatchJobStatus.INTERRUPTED -> "已中斷"
}

private fun itemStatusLabel(status: BatchItemStatus): String = when (status) {
    BatchItemStatus.WAITING -> "等待中"
    BatchItemStatus.PROCESSING -> "處理中"
    BatchItemStatus.COMPLETED -> "已完成"
    BatchItemStatus.FAILED -> "失敗"
    BatchItemStatus.CANCELLED -> "已取消"
    BatchItemStatus.INTERRUPTED -> "已中斷"
}

private fun itemStatusColor(status: BatchItemStatus): Color = when (status) {
    BatchItemStatus.COMPLETED -> Color(0xFF2E7D32)
    BatchItemStatus.FAILED -> Color(0xFFC62828)
    BatchItemStatus.PROCESSING -> Color(0xFF1565C0)
    BatchItemStatus.CANCELLED, BatchItemStatus.INTERRUPTED -> Color(0xFFED6C02)
    BatchItemStatus.WAITING -> Color(0xFF616161)
}
