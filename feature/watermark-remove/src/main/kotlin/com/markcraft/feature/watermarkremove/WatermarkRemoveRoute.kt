package com.markcraft.feature.watermarkremove

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.geometry.NormalizedPoint
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.media.geometry.CoordinateMapper
import com.markcraft.core.media.geometry.ScreenPoint
import com.markcraft.core.media.geometry.ScreenRect
import com.markcraft.core.media.geometry.ViewportTransform
import com.markcraft.core.ui.components.BatchBadgeTone
import com.markcraft.core.ui.components.BatchGridBadge
import com.markcraft.core.ui.components.BatchGridFilterOption
import com.markcraft.core.ui.components.BatchGridItem
import com.markcraft.core.ui.components.BatchThumbnailGrid
import com.markcraft.core.ui.components.BeforeAfterSlider
import com.markcraft.core.ui.components.MarkCraftConfirmDialog
import com.markcraft.core.ui.components.QueueBusyDialog
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val WATERMARK_REMOVE_ROUTE = "watermark_remove"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatermarkRemoveRoute(
    modifier: Modifier = Modifier,
    onNavigateToProgress: () -> Unit = {},
    viewModel: WatermarkRemoveViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(BatchConstants.MAX_BATCH_SIZE),
        onResult = viewModel::onImagesPicked,
    )

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.onSnackbarShown()
    }

    LaunchedEffect(state.lastSubmittedJobId) {
        if (state.lastSubmittedJobId != null) {
            viewModel.onBatchSubmittedConsumed()
            onNavigateToProgress()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = "去浮水印") },
                actions = {
                    IconButton(onClick = viewModel::onRequestResetHabits) {
                        Icon(
                            imageVector = Icons.Filled.RestartAlt,
                            contentDescription = "重置智慧偵測習性",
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
                            text = DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                    Button(
                        onClick = viewModel::onSubmitBatch,
                        enabled = state.readyToRepairCount > 0 && !state.isSubmitting && !state.isStagingAndDetecting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = if (state.isSubmitting) {
                                "送出中…"
                            } else {
                                "開始桌機批次修補（${state.readyToRepairCount} 張）"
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
            if (state.isStagingAndDetecting) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = if (state.isDesktopOnline) {
                            "正在透過桌機 Server 偵測浮水印…"
                        } else {
                            "正在匯入圖片（桌機未連線，可手動框選遮罩）…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
            }

            val gridItems = remember(state.filteredItems) {
                state.filteredItems.map { item ->
                    val badge = when (item.detectionStatus) {
                        DetectionStatus.HIGH_CONFIDENCE -> BatchGridBadge("高信心度", BatchBadgeTone.SUCCESS)
                        DetectionStatus.LOW_CONFIDENCE -> BatchGridBadge("低信心度", BatchBadgeTone.WARNING)
                        DetectionStatus.NOT_DETECTED -> BatchGridBadge("未偵測到", BatchBadgeTone.NEUTRAL)
                        DetectionStatus.MANUALLY_ADJUSTED -> BatchGridBadge("已手動微調", BatchBadgeTone.INFO)
                    }
                    BatchGridItem(
                        id = item.id,
                        displayName = item.displayName,
                        thumbnail = item.thumbnail?.asImageBitmap(),
                        badge = badge,
                        isSelected = item.isReadyForBatch,
                        isSkipped = item.isSkipped,
                    )
                }
            }

            val filterOptions = listOf(
                BatchGridFilterOption(WatermarkRemoveFilter.ALL.key, WatermarkRemoveFilter.ALL.label, state.items.size),
                BatchGridFilterOption(
                    WatermarkRemoveFilter.READY_TO_REPAIR.key,
                    WatermarkRemoveFilter.READY_TO_REPAIR.label,
                    state.readyToRepairCount,
                ),
                BatchGridFilterOption(
                    WatermarkRemoveFilter.LOW_CONFIDENCE.key,
                    WatermarkRemoveFilter.LOW_CONFIDENCE.label,
                    state.lowConfidenceCount,
                ),
                BatchGridFilterOption(
                    WatermarkRemoveFilter.NOT_DETECTED.key,
                    WatermarkRemoveFilter.NOT_DETECTED.label,
                    state.notDetectedSkippedCount,
                ),
            )

            BatchThumbnailGrid(
                items = gridItems,
                onItemClick = { clicked -> viewModel.onOpenItemEditor(clicked.id) },
                onRemoveItem = { removed -> viewModel.onRemoveItemFromGrid(removed.id) },
                summaryText = if (state.items.isNotEmpty()) {
                    "待修補 ${state.readyToRepairCount} 張 ｜ 未偵測略過 ${state.notDetectedSkippedCount} 張 ｜ 低信心度 ${state.lowConfidenceCount} 張"
                } else {
                    null
                },
                filterOptions = if (state.items.isNotEmpty()) filterOptions else emptyList(),
                selectedFilterKey = state.selectedFilter.key,
                onSelectFilter = { key ->
                    WatermarkRemoveFilter.entries.firstOrNull { it.key == key }
                        ?.let(viewModel::onSelectFilter)
                },
                emptyText = "點擊右上角選取圖片開始本地端智慧去浮水印（單次上限 ${BatchConstants.MAX_BATCH_SIZE} 張）",
            )
        }
    }

        state.editingItem?.let { editingItem ->
            MaskEditorDialog(
                item = editingItem,
                activeTool = state.activeTool,
                brushRadiusRatio = state.brushRadiusRatio,
                suggestedHabitRects = state.suggestedHabitRects,
                beforeBitmap = state.editorBeforeBitmap,
                afterBitmap = state.editorAfterBitmap,
                showComparisonPreview = state.showComparisonPreview,
                showLargeMaskWarning = state.showLargeMaskWarning,
                isLoading = state.isEditorLoading,
                onSelectTool = viewModel::onSelectTool,
                onChangeBrushRadius = viewModel::onChangeBrushRadius,
                onAddRect = { rect -> viewModel.onAddManualRect(editingItem.id, rect) },
                onUpdateCandidateRect = { candId, rect ->
                    viewModel.onUpdateCandidateRect(editingItem.id, candId, rect)
                },
                onToggleCandidateConfirmed = { candId ->
                    viewModel.onToggleCandidateConfirmed(editingItem.id, candId)
                },
                onDeleteCandidate = { candId -> viewModel.onDeleteCandidateInEditor(editingItem.id, candId) },
                onApplySuggestion = { rect -> viewModel.onApplySuggestedRect(editingItem.id, rect) },
                onAddStroke = { stroke -> viewModel.onAddFreehandStroke(editingItem.id, stroke) },
                onClearStrokes = { viewModel.onClearFreehandStrokes(editingItem.id) },
                onRunTrialPreview = viewModel::onRunTrialPreview,
                onExitTrialPreview = viewModel::onExitTrialPreview,
                onDismiss = viewModel::onCloseItemEditor,
            )
        }
    }

    if (state.showResetHabitsConfirm) {
        MarkCraftConfirmDialog(
            title = "重置智慧偵測習性",
            message = "確定要清除所有已學習的浮水印位置與習性評分紀錄嗎？",
            confirmText = "重置",
            onConfirm = viewModel::onConfirmResetHabits,
            onDismiss = viewModel::onDismissResetHabits,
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

@Composable
private fun MaskEditorDialog(
    item: WatermarkRemoveBatchItem,
    activeTool: MaskEditTool,
    brushRadiusRatio: Float,
    suggestedHabitRects: List<NormalizedRect>,
    beforeBitmap: Bitmap?,
    afterBitmap: Bitmap?,
    showComparisonPreview: Boolean,
    showLargeMaskWarning: Boolean,
    isLoading: Boolean,
    onSelectTool: (MaskEditTool) -> Unit,
    onChangeBrushRadius: (Float) -> Unit,
    onAddRect: (NormalizedRect) -> Unit,
    onUpdateCandidateRect: (String, NormalizedRect) -> Unit,
    onToggleCandidateConfirmed: (String) -> Unit,
    onDeleteCandidate: (String) -> Unit,
    onApplySuggestion: (NormalizedRect) -> Unit,
    onAddStroke: (FreehandStroke) -> Unit,
    onClearStrokes: () -> Unit,
    onRunTrialPreview: () -> Unit,
    onExitTrialPreview: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)

    // Rendered as an in-window full-bounds overlay inside MarkCraftApp's safe Scaffold area:
    // strictly below status/connection bar and strictly above bottom NavigationBar + 3-button system nav bar.
    Surface(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (showComparisonPreview) {
                        TextButton(onClick = onExitTrialPreview) { Text("返回編輯") }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(imageVector = Icons.Filled.Close, contentDescription = "關閉")
                    }
                }

                // EC-04: Non-blocking warning banner when confirmed mask exceeds 50% of image area
                if (showLargeMaskWarning) {
                    Surface(
                        color = Color(0xFFFFF3E0),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "選取修復範圍超過圖片面積 50%，局部修補可能影響周圍畫質，建議縮小範圍。",
                            color = Color(0xFFE65100),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .heightIn(min = 200.dp)
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showComparisonPreview && beforeBitmap != null && afterBitmap != null) {
                        val beforeImg = remember(item.id, beforeBitmap) { beforeBitmap.asImageBitmap() }
                        val afterImg = remember(item.id, afterBitmap) { afterBitmap.asImageBitmap() }
                        var sliderFraction by remember(item.id) { mutableFloatStateOf(0.5f) }
                        BeforeAfterSlider(
                            beforeImage = beforeImg,
                            afterImage = afterImg,
                            sliderFraction = sliderFraction,
                            onSliderFractionChange = { sliderFraction = it },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (beforeBitmap != null) {
                        MaskEditorCanvas(
                            bitmap = beforeBitmap,
                            candidates = item.maskRects,
                            suggestedHabitRects = suggestedHabitRects,
                            freehandStrokes = item.freehandStrokes,
                            activeTool = activeTool,
                            brushRadiusRatio = brushRadiusRatio,
                            onAddRect = onAddRect,
                            onUpdateCandidateRect = onUpdateCandidateRect,
                            onToggleCandidateConfirmed = onToggleCandidateConfirmed,
                            onApplySuggestion = onApplySuggestion,
                            onAddStroke = onAddStroke,
                        )
                    } else if (isLoading) {
                        CircularProgressIndicator()
                    }
                }

                HorizontalDivider()

                // Bottom controls: vertically scrollable tools/candidates + pinned confirm bar above 3-button nav bar
                Surface(
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 196.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilterChip(
                                    selected = activeTool == MaskEditTool.RECT,
                                    onClick = { onSelectTool(MaskEditTool.RECT) },
                                    label = { Text("矩形框選", maxLines = 1, softWrap = false) },
                                )
                                FilterChip(
                                    selected = activeTool == MaskEditTool.BRUSH,
                                    onClick = { onSelectTool(MaskEditTool.BRUSH) },
                                    label = { Text("自由筆刷", maxLines = 1, softWrap = false) },
                                )
                                FilterChip(
                                    selected = activeTool == MaskEditTool.ERASER,
                                    onClick = { onSelectTool(MaskEditTool.ERASER) },
                                    label = { Text("橡皮擦", maxLines = 1, softWrap = false) },
                                )
                                if (item.freehandStrokes.isNotEmpty()) {
                                    TextButton(onClick = onClearStrokes) {
                                        Text("清除塗抹", maxLines = 1, softWrap = false)
                                    }
                                }
                            }

                            if (activeTool == MaskEditTool.BRUSH || activeTool == MaskEditTool.ERASER) {
                                Text(
                                    text = "筆刷大小：${(brushRadiusRatio * 100).roundToInt()}%",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                Slider(
                                    value = brushRadiusRatio,
                                    onValueChange = onChangeBrushRadius,
                                    valueRange = FreehandStroke.MIN_BRUSH_RATIO..FreehandStroke.MAX_BRUSH_RATIO,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            if (item.maskRects.isNotEmpty()) {
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(horizontal = 2.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    itemsIndexed(item.maskRects, key = { _, c -> c.id }) { idx, candidate ->
                                        val statusTag = if (candidate.isConfirmed) "已確認" else "待確認"
                                        InputChip(
                                            selected = candidate.isConfirmed,
                                            onClick = { onToggleCandidateConfirmed(candidate.id) },
                                            label = { Text("框 #${idx + 1} ($statusTag)", maxLines = 1, softWrap = false) },
                                            leadingIcon = if (candidate.isConfirmed) {
                                                {
                                                    Icon(
                                                        imageVector = Icons.Filled.Check,
                                                        contentDescription = "已確認",
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            } else {
                                                null
                                            },
                                            trailingIcon = {
                                                IconButton(
                                                    onClick = { onDeleteCandidate(candidate.id) },
                                                    modifier = Modifier.size(20.dp),
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.Delete,
                                                        contentDescription = "刪除候選框",
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            if (suggestedHabitRects.isNotEmpty() && item.maskRects.isEmpty()) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    itemsIndexed(suggestedHabitRects) { idx, rect ->
                                        OutlinedButton(onClick = { onApplySuggestion(rect) }) {
                                            Text("套用常用位置 #${idx + 1}", maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider()

                        // Pinned bottom confirm bar inside MarkCraftApp safe bounds (100% unclipped above nav bar)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Button(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("完成遮罩編輯", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
        }
    }
}

private enum class RectDragMode {
    CREATE,
    MOVE,
    RESIZE_TL,
    RESIZE_TR,
    RESIZE_BL,
    RESIZE_BR,
}

@Composable
private fun MaskEditorCanvas(
    bitmap: Bitmap,
    candidates: List<WatermarkCandidate>,
    suggestedHabitRects: List<NormalizedRect>,
    freehandStrokes: List<FreehandStroke>,
    activeTool: MaskEditTool,
    brushRadiusRatio: Float,
    onAddRect: (NormalizedRect) -> Unit,
    onUpdateCandidateRect: (String, NormalizedRect) -> Unit,
    onToggleCandidateConfirmed: (String) -> Unit,
    onApplySuggestion: (NormalizedRect) -> Unit,
    onAddStroke: (FreehandStroke) -> Unit,
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    val imageSize = remember(bitmap) { ImageSize(bitmap.width, bitmap.height) }
    val cornerHitRadiusPx = with(LocalDensity.current) { 24.dp.toPx() }
    val latestCandidates by rememberUpdatedState(candidates)
    val latestSuggestions by rememberUpdatedState(suggestedHabitRects)

    // Interactive drag state for rect create/move/resize
    var dragMode by remember { mutableStateOf<RectDragMode?>(null) }
    var editingCandidateId by remember { mutableStateOf<String?>(null) }
    var editingDraftRect by remember { mutableStateOf<NormalizedRect?>(null) }
    var dragOriginNorm by remember { mutableStateOf<NormalizedPoint?>(null) }
    var dragInitialRect by remember { mutableStateOf<NormalizedRect?>(null) }
    var createStartOffset by remember { mutableStateOf<Offset?>(null) }
    var createEndOffset by remember { mutableStateOf<Offset?>(null) }

    val activeStrokePoints = remember { mutableStateListOf<NormalizedPoint>() }
    val dashedEffect = remember { PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f) }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val viewportW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val viewportH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val mapper = remember(imageSize, viewportW, viewportH) {
            CoordinateMapper(
                imageSize = imageSize,
                viewport = ViewportTransform(viewportWidth = viewportW, viewportHeight = viewportH),
            )
        }

        // Layer 1: Base preview image
        Image(
            bitmap = imageBitmap,
            contentDescription = "編輯預覽圖",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )

        // Layer 2: Dedicated offscreen brush/eraser layer so BlendMode.Clear erases ONLY strokes (P1-2)
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
        ) {
            val shortDisplayEdge = min(mapper.displayedRect.width, mapper.displayedRect.height)

            fun drawStrokePath(points: List<NormalizedPoint>, radiusRatio: Float, isEraser: Boolean) {
                if (points.isEmpty()) return
                val strokeWidth = (shortDisplayEdge * radiusRatio * 2f).coerceAtLeast(4f)
                val blend = if (isEraser) BlendMode.Clear else BlendMode.SrcOver
                val color = if (isEraser) Color.Transparent else Color(0xFFFF4081).copy(alpha = 0.55f)
                if (points.size == 1) {
                    val sp = mapper.normalizedToScreen(points[0])
                    drawCircle(
                        color = color,
                        radius = strokeWidth / 2f,
                        center = Offset(sp.x, sp.y),
                        blendMode = blend,
                    )
                } else {
                    val path = Path()
                    points.forEachIndexed { idx, pt ->
                        val sp = mapper.normalizedToScreen(pt)
                        if (idx == 0) path.moveTo(sp.x, sp.y) else path.lineTo(sp.x, sp.y)
                    }
                    drawPath(
                        path = path,
                        color = color,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        blendMode = blend,
                    )
                }
            }

            freehandStrokes.forEach { stroke ->
                drawStrokePath(stroke.points, stroke.radiusShortEdgeRatio, stroke.isEraser)
            }
            if (activeStrokePoints.isNotEmpty()) {
                drawStrokePath(
                    points = activeStrokePoints,
                    radiusRatio = brushRadiusRatio,
                    isEraser = activeTool == MaskEditTool.ERASER,
                )
            }
        }

        // Layer 3: Interactive rectangles, corner handles, and suggested habit dashed boxes (P1-2 & P2-1)
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(activeTool, mapper) {
                    detectTapGestures { tapOffset ->
                        if (activeTool != MaskEditTool.RECT) return@detectTapGestures
                        // 1. Tap inside a suggested habit dashed box -> one-tap apply
                        val tappedSuggestion = latestSuggestions.firstOrNull { rect ->
                            val sr = mapper.normalizedToScreen(rect)
                            tapOffset.x in sr.left..sr.right && tapOffset.y in sr.top..sr.bottom
                        }
                        if (tappedSuggestion != null) {
                            onApplySuggestion(tappedSuggestion)
                            return@detectTapGestures
                        }
                        // 2. Tap inside an unconfirmed LOW_PENDING_CONFIRM box -> confirm it
                        val tappedPending = latestCandidates.firstOrNull { cand ->
                            !cand.isConfirmed && run {
                                val sr = mapper.normalizedToScreen(cand.rect)
                                tapOffset.x in sr.left..sr.right && tapOffset.y in sr.top..sr.bottom
                            }
                        }
                        if (tappedPending != null) {
                            onToggleCandidateConfirmed(tappedPending.id)
                        }
                    }
                }
                .pointerInput(activeTool, brushRadiusRatio, mapper, cornerHitRadiusPx) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            if (activeTool == MaskEditTool.RECT) {
                                // Check corner handles of existing rects first, then inside-rect move, else create new
                                val hit = hitTestCandidate(latestCandidates, mapper, offset, cornerHitRadiusPx)
                                if (hit != null) {
                                    dragMode = hit.second
                                    editingCandidateId = hit.first.id
                                    dragInitialRect = hit.first.rect
                                    editingDraftRect = hit.first.rect
                                    dragOriginNorm = mapper.screenToNormalized(ScreenPoint(offset.x, offset.y))
                                } else {
                                    dragMode = RectDragMode.CREATE
                                    editingCandidateId = null
                                    createStartOffset = offset
                                    createEndOffset = offset
                                }
                            } else {
                                activeStrokePoints.clear()
                                activeStrokePoints += mapper.screenToNormalized(ScreenPoint(offset.x, offset.y))
                            }
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val pos = change.position
                            if (activeTool == MaskEditTool.RECT) {
                                when (val mode = dragMode) {
                                    RectDragMode.CREATE -> createEndOffset = pos
                                    RectDragMode.MOVE -> {
                                        val origin = dragOriginNorm ?: return@detectDragGestures
                                        val init = dragInitialRect ?: return@detectDragGestures
                                        val cur = mapper.screenToNormalized(ScreenPoint(pos.x, pos.y))
                                        val dx = cur.x - origin.x
                                        val dy = cur.y - origin.y
                                        val clampedLeft = (init.left + dx).coerceIn(0f, 1f - init.width)
                                        val clampedTop = (init.top + dy).coerceIn(0f, 1f - init.height)
                                        editingDraftRect = NormalizedRect(
                                            left = clampedLeft,
                                            top = clampedTop,
                                            right = clampedLeft + init.width,
                                            bottom = clampedTop + init.height,
                                        )
                                    }

                                    RectDragMode.RESIZE_TL,
                                    RectDragMode.RESIZE_TR,
                                    RectDragMode.RESIZE_BL,
                                    RectDragMode.RESIZE_BR,
                                    -> {
                                        val init = dragInitialRect ?: return@detectDragGestures
                                        val cur = mapper.screenToNormalized(ScreenPoint(pos.x, pos.y))
                                        val minSpan = 0.02f
                                        editingDraftRect = when (mode) {
                                            RectDragMode.RESIZE_TL -> NormalizedRect(
                                                left = cur.x.coerceIn(0f, init.right - minSpan),
                                                top = cur.y.coerceIn(0f, init.bottom - minSpan),
                                                right = init.right,
                                                bottom = init.bottom,
                                            )

                                            RectDragMode.RESIZE_TR -> NormalizedRect(
                                                left = init.left,
                                                top = cur.y.coerceIn(0f, init.bottom - minSpan),
                                                right = cur.x.coerceIn(init.left + minSpan, 1f),
                                                bottom = init.bottom,
                                            )

                                            RectDragMode.RESIZE_BL -> NormalizedRect(
                                                left = cur.x.coerceIn(0f, init.right - minSpan),
                                                top = init.top,
                                                right = init.right,
                                                bottom = cur.y.coerceIn(init.top + minSpan, 1f),
                                            )

                                            RectDragMode.RESIZE_BR -> NormalizedRect(
                                                left = init.left,
                                                top = init.top,
                                                right = cur.x.coerceIn(init.left + minSpan, 1f),
                                                bottom = cur.y.coerceIn(init.top + minSpan, 1f),
                                            )

                                            else -> init
                                        }
                                    }

                                    null -> Unit
                                }
                            } else {
                                activeStrokePoints += mapper.screenToNormalized(ScreenPoint(pos.x, pos.y))
                            }
                        },
                        onDragEnd = {
                            if (activeTool == MaskEditTool.RECT) {
                                when (dragMode) {
                                    RectDragMode.CREATE -> {
                                        val start = createStartOffset
                                        val end = createEndOffset
                                        if (start != null && end != null) {
                                            val screenRect = ScreenRect(
                                                left = min(start.x, end.x),
                                                top = min(start.y, end.y),
                                                right = max(start.x, end.x),
                                                bottom = max(start.y, end.y),
                                            )
                                            val norm = mapper.screenToNormalized(screenRect)
                                            if (norm.width > 0.01f && norm.height > 0.01f) {
                                                onAddRect(norm)
                                            }
                                        }
                                    }

                                    RectDragMode.MOVE,
                                    RectDragMode.RESIZE_TL,
                                    RectDragMode.RESIZE_TR,
                                    RectDragMode.RESIZE_BL,
                                    RectDragMode.RESIZE_BR,
                                    -> {
                                        val targetId = editingCandidateId
                                        val finalRect = editingDraftRect
                                        if (targetId != null && finalRect != null && finalRect.isValid()) {
                                            onUpdateCandidateRect(targetId, finalRect)
                                        }
                                    }

                                    null -> Unit
                                }
                                dragMode = null
                                editingCandidateId = null
                                editingDraftRect = null
                                dragOriginNorm = null
                                dragInitialRect = null
                                createStartOffset = null
                                createEndOffset = null
                            } else {
                                if (activeStrokePoints.isNotEmpty()) {
                                    onAddStroke(
                                        FreehandStroke(
                                            points = activeStrokePoints.toList(),
                                            radiusShortEdgeRatio = brushRadiusRatio,
                                            isEraser = activeTool == MaskEditTool.ERASER,
                                        ),
                                    )
                                }
                                activeStrokePoints.clear()
                            }
                        },
                        onDragCancel = {
                            dragMode = null
                            editingCandidateId = null
                            editingDraftRect = null
                            dragOriginNorm = null
                            dragInitialRect = null
                            createStartOffset = null
                            createEndOffset = null
                            activeStrokePoints.clear()
                        },
                    )
                },
        ) {
            // 1. Suggested high-stability habit boxes (cyan dashed, one-tap apply)
            suggestedHabitRects.forEach { suggestion ->
                val sr = mapper.normalizedToScreen(suggestion)
                drawRect(
                    color = Color(0xFF00BCD4).copy(alpha = 0.14f),
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width, sr.height),
                )
                drawRect(
                    color = Color(0xFF00E5FF),
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width, sr.height),
                    style = Stroke(width = 2.dp.toPx(), pathEffect = dashedEffect),
                )
            }

            // 2. Existing candidates & manual rects (confirmed = solid, unconfirmed low-confidence = amber dashed)
            val handleRadiusPx = 6.dp.toPx()
            candidates.forEach { cand ->
                val displayRect = if (cand.id == editingCandidateId && editingDraftRect != null) {
                    editingDraftRect!!
                } else {
                    cand.rect
                }
                val sr = mapper.normalizedToScreen(displayRect)
                val strokeColor = when {
                    !cand.isConfirmed -> Color(0xFFFFB300) // Amber dashed for LOW_PENDING_CONFIRM
                    cand.isFromDetector -> Color(0xFFFF5252)
                    else -> Color(0xFF448AFF)
                }
                val strokeStyle = if (cand.isConfirmed) {
                    Stroke(width = 2.dp.toPx())
                } else {
                    Stroke(width = 2.dp.toPx(), pathEffect = dashedEffect)
                }

                drawRect(
                    color = strokeColor.copy(alpha = if (cand.isConfirmed) 0.25f else 0.12f),
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width, sr.height),
                )
                drawRect(
                    color = strokeColor,
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width, sr.height),
                    style = strokeStyle,
                )

                // Corner resize handles
                listOf(
                    Offset(sr.left, sr.top),
                    Offset(sr.right, sr.top),
                    Offset(sr.left, sr.bottom),
                    Offset(sr.right, sr.bottom),
                ).forEach { corner ->
                    drawCircle(color = Color.White, radius = handleRadiusPx, center = corner)
                    drawCircle(color = strokeColor, radius = handleRadiusPx * 0.65f, center = corner)
                }
            }

            // 3. In-progress new rectangle creation
            val s = createStartOffset
            val e = createEndOffset
            if (dragMode == RectDragMode.CREATE && s != null && e != null) {
                val left = min(s.x, e.x)
                val top = min(s.y, e.y)
                drawRect(
                    color = Color(0xFF448AFF),
                    topLeft = Offset(left, top),
                    size = Size(abs(e.x - s.x), abs(e.y - s.y)),
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }
    }
}

private fun hitTestCandidate(
    candidates: List<WatermarkCandidate>,
    mapper: CoordinateMapper,
    point: Offset,
    cornerRadiusPx: Float,
): Pair<WatermarkCandidate, RectDragMode>? {
    // Pass 1: Corner handles (highest priority)
    for (cand in candidates.asReversed()) {
        val sr = mapper.normalizedToScreen(cand.rect)
        val corners = listOf(
            Offset(sr.left, sr.top) to RectDragMode.RESIZE_TL,
            Offset(sr.right, sr.top) to RectDragMode.RESIZE_TR,
            Offset(sr.left, sr.bottom) to RectDragMode.RESIZE_BL,
            Offset(sr.right, sr.bottom) to RectDragMode.RESIZE_BR,
        )
        for ((corner, mode) in corners) {
            if (hypot((point.x - corner.x).toDouble(), (point.y - corner.y).toDouble()) <= cornerRadiusPx) {
                return cand to mode
            }
        }
    }
    // Pass 2: Inside-rect drag-move
    for (cand in candidates.asReversed()) {
        val sr = mapper.normalizedToScreen(cand.rect)
        if (point.x in sr.left..sr.right && point.y in sr.top..sr.bottom) {
            return cand to RectDragMode.MOVE
        }
    }
    return null
}
