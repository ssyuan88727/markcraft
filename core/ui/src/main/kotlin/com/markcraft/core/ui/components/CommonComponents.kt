package com.markcraft.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.markcraft.core.common.model.WatermarkGridPosition

/**
 * Shared 3x3 anchor position selector bound directly to `:core:common` [WatermarkGridPosition].
 */
@Composable
fun WatermarkGridPositionSelector(
    selectedPosition: WatermarkGridPosition,
    onSelectPosition: (WatermarkGridPosition) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = listOf(
        listOf(
            WatermarkGridPosition.TOP_LEFT to "左上",
            WatermarkGridPosition.TOP_CENTER to "中上",
            WatermarkGridPosition.TOP_RIGHT to "右上",
        ),
        listOf(
            WatermarkGridPosition.MIDDLE_LEFT to "左中",
            WatermarkGridPosition.CENTER to "正中",
            WatermarkGridPosition.MIDDLE_RIGHT to "右中",
        ),
        listOf(
            WatermarkGridPosition.BOTTOM_LEFT to "左下",
            WatermarkGridPosition.BOTTOM_CENTER to "中下",
            WatermarkGridPosition.BOTTOM_RIGHT to "右下",
        ),
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                rowItems.forEach { (position, label) ->
                    val selected = position == selectedPosition
                    val bgColor = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                    val borderColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                    val textColor = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1.6f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(bgColor)
                            .border(
                                width = if (selected) 2.dp else 1.dp,
                                color = borderColor,
                                shape = RoundedCornerShape(8.dp),
                            )
                            .clickable { onSelectPosition(position) }
                            .padding(4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            color = textColor,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Shared confirmation dialog for destructive or interruptive user actions.
 */
@Composable
fun MarkCraftConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    dismissText: String = "取消",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title) },
        text = { Text(text = message) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = dismissText)
            }
        },
    )
}

/**
 * Shared single-queue busy guard dialog (SPEC.md 3.4, EC-02).
 */
@Composable
fun QueueBusyDialog(
    onGoToProgress: () -> Unit,
    onDismiss: () -> Unit,
) {
    MarkCraftConfirmDialog(
        title = "批次任務執行中",
        message = "目前已有批次任務正在背景執行中，請等待當前佇列完成或至任務進度頁取消後再試。",
        confirmText = "前往任務進度",
        dismissText = "知道了",
        onConfirm = onGoToProgress,
        onDismiss = onDismiss,
    )
}
