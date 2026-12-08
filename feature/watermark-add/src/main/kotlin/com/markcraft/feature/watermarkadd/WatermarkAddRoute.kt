package com.markcraft.feature.watermarkadd

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.ui.components.BatchBadgeTone
import com.markcraft.core.ui.components.BatchGridBadge
import com.markcraft.core.ui.components.BatchGridFilterOption
import com.markcraft.core.ui.components.BatchGridItem
import com.markcraft.core.ui.components.BatchThumbnailGrid
import com.markcraft.core.ui.components.BeforeAfterSlider
import com.markcraft.core.ui.components.MarkCraftConfirmDialog
import com.markcraft.core.ui.components.QueueBusyDialog

const val WATERMARK_ADD_ROUTE = "watermark_add"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatermarkAddRoute(
    modifier: Modifier = Modifier,
    onNavigateToProgress: () -> Unit = {},
    viewModel: WatermarkAddViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(BatchConstants.MAX_BATCH_SIZE),
        onResult = viewModel::onImagesPicked,
    )

    LaunchedEffect(state.snackbarMessage) {
        val message = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.onSnackbarShown()
    }

    LaunchedEffect(state.lastSubmittedJobId) {
        if (state.lastSubmittedJobId != null) {
            viewModel.onBatchSubmittedConsumed()
            onNavigateToProgress()
        }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = "上浮水印") },
                actions = {
                    IconButton(onClick = { viewModel.onTogglePresetSheet(true) }) {
                        Icon(
                            imageVector = Icons.Filled.Bookmark,
                            contentDescription = "範本管理",
                        )
                    }
                    IconButton(
                        onClick = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Filled.AddPhotoAlternate,
                            contentDescription = "選取圖片",
                        )
                    }
                },
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    if (!state.isDesktopOnline) {
                        Text(
                            text = DesktopConstants.MSG_LOCAL_ADD_FALLBACK,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                    state.validationError?.let { error ->
                        Text(
                            text = error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    Button(
                        onClick = viewModel::onSubmitBatch,
                        enabled = state.items.isNotEmpty() && !state.isSubmitting && !state.isStaging,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (state.isSubmitting) {
                                "送出中…"
                            } else {
                                "開始批次上浮水印（${state.items.size} 張）"
                            },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (state.isStaging) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }

            // Upper section: Batch thumbnail grid overview (reusing :core:ui BatchThumbnailGrid)
            val gridItems = remember(state.filteredItems) {
                state.filteredItems.map { item ->
                    BatchGridItem(
                        id = item.id,
                        displayName = item.displayName,
                        thumbnail = item.thumbnail?.asImageBitmap(),
                        badge = if (item.hasCustomOverride) {
                            BatchGridBadge(label = "已獨立微調", tone = BatchBadgeTone.INFO)
                        } else {
                            BatchGridBadge(label = "跟隨全局", tone = BatchBadgeTone.NEUTRAL)
                        },
                    )
                }
            }

            val filterOptions = listOf(
                BatchGridFilterOption(WatermarkAddFilter.ALL.key, WatermarkAddFilter.ALL.label, state.items.size),
                BatchGridFilterOption(
                    WatermarkAddFilter.CUSTOM_OVERRIDDEN.key,
                    WatermarkAddFilter.CUSTOM_OVERRIDDEN.label,
                    state.overriddenCount,
                ),
                BatchGridFilterOption(
                    WatermarkAddFilter.FOLLOWING_GLOBAL.key,
                    WatermarkAddFilter.FOLLOWING_GLOBAL.label,
                    state.followingGlobalCount,
                ),
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.45f),
            ) {
                BatchThumbnailGrid(
                    items = gridItems,
                    onItemClick = { clicked -> viewModel.onOpenItemEditor(clicked.id) },
                    onRemoveItem = { removed -> viewModel.onRemoveItem(removed.id) },
                    summaryText = if (state.items.isNotEmpty()) {
                        "共 ${state.items.size} 張 ｜ 已獨立微調 ${state.overriddenCount} 張 ｜ 跟隨全局 ${state.followingGlobalCount} 張（點擊縮圖可單張微調）"
                    } else {
                        null
                    },
                    filterOptions = if (state.items.isNotEmpty()) filterOptions else emptyList(),
                    selectedFilterKey = state.selectedFilter.key,
                    onSelectFilter = { key ->
                        WatermarkAddFilter.entries.firstOrNull { it.key == key }
                            ?.let(viewModel::onSelectFilter)
                    },
                    emptyText = "點擊右上角選取圖片（單次上限 ${BatchConstants.MAX_BATCH_SIZE} 張）",
                )
            }

            HorizontalDivider()

            // Lower section: Global watermark parameter panel
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.55f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                Text(
                    text = "全局浮水印參數（不覆蓋已獨立微調項目）",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                WatermarkPresetEditorPanel(
                    config = state.globalConfig,
                    onChange = viewModel::onUpdateGlobalConfig,
                )
            }
        }
    }

    if (state.showPresetSheet) {
        PresetManagementSheet(
            presets = state.presets,
            activePresetId = state.activePresetId,
            onDismiss = { viewModel.onTogglePresetSheet(false) },
            onApplyPreset = viewModel::onApplyPreset,
            onSaveNewPreset = viewModel::onSaveNewPreset,
            onUpdateActivePreset = { viewModel.onUpdateActivePreset() },
            onSetDefault = viewModel::onSetDefaultPreset,
            onDeletePreset = viewModel::onDeletePreset,
        )
    }

    state.editingItem?.let { editingItem ->
        SingleItemOverrideDialog(
            item = editingItem,
            effectiveConfig = state.effectiveEditingConfig,
            beforeBitmap = state.previewBeforeBitmap,
            afterBitmap = state.previewAfterBitmap,
            isLoading = state.isPreviewLoading,
            onUpdateCustom = { transform -> viewModel.onUpdateItemCustomConfig(editingItem.id, transform) },
            onResetToGlobal = { viewModel.onResetItemToGlobal(editingItem.id) },
            onDismiss = viewModel::onCloseItemEditor,
        )
    }

    if (state.showQueueBusyDialog) {
        QueueBusyDialog(
            onGoToProgress = {
                viewModel.onDismissQueueBusyDialog()
                onNavigateToProgress()
            },
            onDismiss = viewModel::onDismissQueueBusyDialog,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PresetManagementSheet(
    presets: List<WatermarkPreset>,
    activePresetId: Long?,
    onDismiss: () -> Unit,
    onApplyPreset: (WatermarkPreset) -> Unit,
    onSaveNewPreset: (String, Boolean) -> Unit,
    onUpdateActivePreset: () -> Unit,
    onSetDefault: (Long) -> Unit,
    onDeletePreset: (Long) -> Unit,
) {
    var newPresetName by remember { mutableStateOf("") }
    var pendingDeleteId by remember { mutableStateOf<Long?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = "浮水印範本管理", style = MaterialTheme.typography.titleMedium)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = newPresetName,
                    onValueChange = { newPresetName = it },
                    label = { Text("新範本名稱") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        if (newPresetName.isNotBlank()) {
                            onSaveNewPreset(newPresetName, false)
                            newPresetName = ""
                        }
                    },
                    enabled = newPresetName.isNotBlank(),
                ) {
                    Text("另存")
                }
            }

            if (activePresetId != null) {
                OutlinedButton(
                    onClick = onUpdateActivePreset,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("以目前全局參數覆寫現有範本")
                }
            }

            HorizontalDivider()

            presets.forEach { preset ->
                Surface(
                    tonalElevation = if (preset.presetId == activePresetId) 3.dp else 1.dp,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onApplyPreset(preset) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (preset.isDefault) "${preset.name}（預設）" else preset.name,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = preset.textContent.replace('\n', ' '),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = { onSetDefault(preset.presetId) }) {
                            Icon(
                                imageVector = if (preset.isDefault) Icons.Filled.Star else Icons.Outlined.StarOutline,
                                contentDescription = "設為預設",
                            )
                        }
                        IconButton(onClick = { pendingDeleteId = preset.presetId }) {
                            Icon(
                                imageVector = Icons.Filled.Delete,
                                contentDescription = "刪除範本",
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    pendingDeleteId?.let { targetId ->
        MarkCraftConfirmDialog(
            title = "刪除範本",
            message = "確定要刪除此浮水印範本嗎？",
            confirmText = "刪除",
            onConfirm = {
                onDeletePreset(targetId)
                pendingDeleteId = null
            },
            onDismiss = { pendingDeleteId = null },
        )
    }
}

@Composable
private fun SingleItemOverrideDialog(
    item: WatermarkAddBatchItem,
    effectiveConfig: WatermarkPreset,
    beforeBitmap: android.graphics.Bitmap?,
    afterBitmap: android.graphics.Bitmap?,
    isLoading: Boolean,
    onUpdateCustom: ((WatermarkPreset) -> WatermarkPreset) -> Unit,
    onResetToGlobal: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (item.hasCustomOverride) {
                        TextButton(onClick = onResetToGlobal) {
                            Text("重設為跟隨全局")
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(imageVector = Icons.Filled.Close, contentDescription = "關閉")
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.48f),
                    contentAlignment = Alignment.Center,
                ) {
                    if (beforeBitmap != null && afterBitmap != null) {
                        val beforeImage = remember(item.id, beforeBitmap) { beforeBitmap.asImageBitmap() }
                        val afterImage = remember(item.id, afterBitmap) { afterBitmap.asImageBitmap() }
                        var sliderFraction by remember(item.id) { mutableFloatStateOf(0.5f) }
                        BeforeAfterSlider(
                            beforeImage = beforeImage,
                            afterImage = afterImage,
                            sliderFraction = sliderFraction,
                            onSliderFractionChange = { sliderFraction = it },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (isLoading) {
                        CircularProgressIndicator()
                    } else {
                        Text(text = "預覽載入中…", color = Color.Gray)
                    }
                }

                HorizontalDivider()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.52f)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                ) {
                    Text(
                        text = if (item.hasCustomOverride) "單張獨立微調（已覆寫全局）" else "修改任一參數將為此圖片建立獨立微調",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    WatermarkPresetEditorPanel(
                        config = effectiveConfig,
                        onChange = onUpdateCustom,
                    )
                }
            }
        }
    }
}
