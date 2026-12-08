package com.markcraft.feature.watermarkremove

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.markcraft.core.batch.BatchEnqueueItem
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.batch.desktop.DesktopApiClient
import com.markcraft.core.batch.desktop.DesktopConnectionManager
import com.markcraft.core.batch.desktop.DesktopRemoteJobPayload
import com.markcraft.core.batch.desktop.DesktopRemoteJobStore
import com.markcraft.core.batch.desktop.PersistedBatchJobManifest
import com.markcraft.core.batch.desktop.ProcessingRouter
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.di.ApplicationScope
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.ExecutionTarget
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.common.model.ProcessingOperation
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.feature.watermarkremove.habit.HabitLearningEngine
import com.markcraft.feature.watermarkremove.inpaint.MaskRasterizer
import java.io.ByteArrayOutputStream
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject

/**
 * ViewModel for 100% On-Device Watermark Removal (SPEC.md 3.1, 3.3 & WBS 5.1-5.3).
 */
@HiltViewModel
class WatermarkRemoveViewModel @Inject constructor(
    private val habitLearningEngine: HabitLearningEngine,
    private val batchStagingManager: BatchStagingManager,
    private val bitmapLoader: BitmapLoader,
    private val batchQueueFacade: BatchQueueFacade,
    private val configStore: WatermarkRemoveJobConfigStore,
    private val processingRouter: ProcessingRouter,
    private val desktopConnectionManager: DesktopConnectionManager,
    private val desktopApiClient: DesktopApiClient,
    private val desktopRemoteJobStore: DesktopRemoteJobStore,
    private val manifestStore: BatchJobManifestStore,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WatermarkRemoveUiState())
    val uiState: StateFlow<WatermarkRemoveUiState> = _uiState.asStateFlow()

    private var editorLoadJob: Job? = null
    private var trialPreviewJob: Job? = null
    private var hasUnsubmittedStagedFiles = false

    init {
        viewModelScope.launch {
            processingRouter.connectionStatus.collect { status ->
                _uiState.update { it.copy(desktopConnectionStatus = status) }
            }
        }
    }

    fun onSelectFilter(filter: WatermarkRemoveFilter) {
        _uiState.update { it.copy(selectedFilter = filter) }
    }

    /**
     * Stages picked images (up to [BatchConstants.MAX_BATCH_SIZE]), loads 320px thumbnails,
     * and runs Stage 1 (<= 1024px) + Stage 2 habit scoring per image.
     */
    fun onImagesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val current = _uiState.value
        val remainingCapacity = BatchConstants.MAX_BATCH_SIZE - current.items.size
        if (remainingCapacity <= 0) {
            _uiState.update {
                it.copy(snackbarMessage = "單次批次最多僅支援 ${BatchConstants.MAX_BATCH_SIZE} 張圖片")
            }
            return
        }

        val acceptedUris = uris.take(remainingCapacity)
        val truncated = uris.size > acceptedUris.size
        val sessionId = current.sessionId

        _uiState.update { it.copy(isStagingAndDetecting = true) }
        viewModelScope.launch {
            val detectedItems = mutableListOf<WatermarkRemoveBatchItem>()
            var failedCount = 0

            for (uri in acceptedUris) {
                when (val staged = batchStagingManager.stageUri(sessionId = sessionId, sourceUri = uri)) {
                    is AppResult.Success -> {
                        val source = resolveImageSource(staged.data.stagingPath, staged.data.sourceUri)
                        val thumbnail = loadDownsampledSafely(source, BatchConstants.THUMBNAIL_MAX_LONG_EDGE_PX)
                        val scoredCandidates = runTwoStageDetection(source)

                        val hasHigh = scoredCandidates.any { it.tier == ConfidenceTier.HIGH_AUTO_SELECT }
                        val hasLow = scoredCandidates.any { it.tier == ConfidenceTier.LOW_PENDING_CONFIRM }
                        val confirmedCandidates = scoredCandidates.filter { it.isConfirmed }
                        val status = when {
                            hasHigh -> DetectionStatus.HIGH_CONFIDENCE
                            hasLow -> DetectionStatus.LOW_CONFIDENCE
                            else -> DetectionStatus.NOT_DETECTED
                        }
                        // P1-2 & EC-05: Only HIGH_AUTO_SELECT (isConfirmed) boxes auto-select;
                        // LOW_PENDING_CONFIRM-only and undetected images default to skipped until confirmed.
                        val isSkipped = confirmedCandidates.isEmpty()
                        val areaRatio = MaskRasterizer.computeMaskAreaRatio(
                            maskRects = confirmedCandidates.map { it.rect },
                            freehandStrokes = emptyList(),
                        )

                        detectedItems += WatermarkRemoveBatchItem(
                            id = UUID.randomUUID().toString(),
                            sourceUri = staged.data.sourceUri,
                            stagingPath = staged.data.stagingPath,
                            displayName = staged.data.displayName,
                            thumbnail = thumbnail,
                            maskRects = scoredCandidates,
                            freehandStrokes = emptyList(),
                            detectionStatus = status,
                            isSkipped = isSkipped,
                            maskAreaRatio = areaRatio,
                        )
                    }

                    is AppResult.Failure -> failedCount++
                }
            }

            if (detectedItems.isNotEmpty()) {
                hasUnsubmittedStagedFiles = true
            }

            val detectDecision = processingRouter.route(ProcessingOperation.DETECT)
            val detectOfflineNotice = if (detectDecision.target == ExecutionTarget.BLOCKED_OFFLINE) {
                detectDecision.noticeMessage ?: DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP
            } else {
                null
            }

            _uiState.update { state ->
                val msg = when {
                    failedCount > 0 -> "已載入 ${detectedItems.size} 張圖片（$failedCount 張暫存失敗）"
                    truncated -> "已達上限 ${BatchConstants.MAX_BATCH_SIZE} 張，已截斷超出項目"
                    detectOfflineNotice != null -> detectOfflineNotice
                    else -> null
                }
                state.copy(
                    items = state.items + detectedItems,
                    isStagingAndDetecting = false,
                    snackbarMessage = msg ?: state.snackbarMessage,
                )
            }
        }
    }

    /**
     * Grid-level removal / skip toggle.
     * Per SPEC.md 2.2.5, grid-level actions MUST NEVER increment `reject_count`.
     */
    fun onRemoveItemFromGrid(itemId: String) {
        val removedItem = _uiState.value.items.firstOrNull { it.id == itemId }
        _uiState.update { current ->
            val updated = current.items.filterNot { it.id == itemId }
            val stillEditing = if (current.editingItemId == itemId) null else current.editingItemId
            current.copy(
                items = updated,
                editingItemId = stillEditing,
                editorBeforeBitmap = if (stillEditing == null) null else current.editorBeforeBitmap,
                editorAfterBitmap = if (stillEditing == null) null else current.editorAfterBitmap,
                showComparisonPreview = if (stillEditing == null) false else current.showComparisonPreview,
            )
        }
        if (removedItem != null) {
            viewModelScope.launch {
                batchStagingManager.deleteStagedFile(removedItem.stagingPath)
            }
        }
    }

    fun onToggleItemSkipFromGrid(itemId: String) {
        _uiState.update { current ->
            current.copy(
                items = current.items.map { item ->
                    if (item.id == itemId) item.copy(isSkipped = !item.isSkipped) else item
                },
            )
        }
    }

    // --- Single-Item Enlarged Mask Editor (WBS 5.2) ---

    fun onOpenItemEditor(itemId: String) {
        val item = _uiState.value.items.firstOrNull { it.id == itemId } ?: return
        editorLoadJob?.cancel()
        trialPreviewJob?.cancel()
        _uiState.update {
            it.copy(
                editingItemId = itemId,
                editorBeforeBitmap = null,
                editorAfterBitmap = null,
                showComparisonPreview = false,
                isEditorLoading = true,
            )
        }
        editorLoadJob = viewModelScope.launch {
            val source = resolveImageSource(item.stagingPath, item.sourceUri)
            val previewResult = bitmapLoader.loadBitmap(
                source = source,
                maxLongEdgePx = BatchConstants.PREVIEW_MAX_LONG_EDGE_PX,
                checkHeapSafety = true,
            )
            val suggestions = if (item.maskRects.isEmpty()) {
                habitLearningEngine.getSuggestedHabitRects()
            } else {
                emptyList()
            }

            when (previewResult) {
                is AppResult.Success -> {
                    if (!isActive) {
                        if (!previewResult.data.bitmap.isRecycled) previewResult.data.bitmap.recycle()
                        return@launch
                    }
                    _uiState.update {
                        it.copy(
                            editorBeforeBitmap = previewResult.data.bitmap,
                            suggestedHabitRects = suggestions,
                            isEditorLoading = false,
                        )
                    }
                }

                is AppResult.Failure -> {
                    if (isActive) {
                        _uiState.update {
                            it.copy(
                                isEditorLoading = false,
                                snackbarMessage = previewResult.error.message,
                            )
                        }
                    }
                }
            }
        }
    }

    fun onCloseItemEditor() {
        editorLoadJob?.cancel()
        trialPreviewJob?.cancel()
        editorLoadJob = null
        trialPreviewJob = null
        _uiState.update {
            it.copy(
                editingItemId = null,
                editorBeforeBitmap = null,
                editorAfterBitmap = null,
                showComparisonPreview = false,
                suggestedHabitRects = emptyList(),
                isEditorLoading = false,
            )
        }
    }

    fun onSelectTool(tool: MaskEditTool) {
        _uiState.update { it.copy(activeTool = tool) }
    }

    fun onChangeBrushRadius(ratio: Float) {
        _uiState.update {
            it.copy(
                brushRadiusRatio = ratio.coerceIn(
                    FreehandStroke.MIN_BRUSH_RATIO,
                    FreehandStroke.MAX_BRUSH_RATIO,
                ),
            )
        }
    }

    fun onAddManualRect(itemId: String, rect: NormalizedRect) {
        val clamped = rect.clamped()
        if (!clamped.isValid()) return
        val candidate = WatermarkCandidate(
            rect = clamped,
            featureType = HabitFeatureType.HYBRID,
            baseScore = 1f,
            finalScore = 1f,
            tier = ConfidenceTier.HIGH_AUTO_SELECT,
            isFromDetector = false,
            isConfirmed = true,
        )
        mutateItemMasks(itemId) { item ->
            item.copy(maskRects = item.maskRects + candidate)
        }
    }

    /**
     * Updates an existing candidate's coordinates in-place (drag-move or corner resize in editor).
     * Never triggers `recordCandidateRejected` (P2-1).
     */
    fun onUpdateCandidateRect(itemId: String, candidateId: String, newRect: NormalizedRect) {
        val clamped = newRect.clamped()
        if (!clamped.isValid()) return
        mutateItemMasks(itemId) { item ->
            item.copy(
                maskRects = item.maskRects.map { cand ->
                    if (cand.id == candidateId) {
                        cand.copy(rect = clamped, isConfirmed = true)
                    } else {
                        cand
                    }
                },
            )
        }
    }

    /**
     * Toggles confirmation state of a candidate box (e.g., confirming a LOW_PENDING_CONFIRM box).
     */
    fun onToggleCandidateConfirmed(itemId: String, candidateId: String) {
        mutateItemMasks(itemId) { item ->
            item.copy(
                maskRects = item.maskRects.map { cand ->
                    if (cand.id == candidateId) cand.copy(isConfirmed = !cand.isConfirmed) else cand
                },
            )
        }
    }

    fun onApplySuggestedRect(itemId: String, rect: NormalizedRect) {
        onAddManualRect(itemId, rect)
        _uiState.update {
            it.copy(suggestedHabitRects = it.suggestedHabitRects.filterNot { s -> s == rect })
        }
    }

    /**
     * Explicit candidate deletion inside the single-item enlarged editor.
     * This is the SOLE path allowed to increment `reject_count` (SPEC.md 2.2.5).
     */
    fun onDeleteCandidateInEditor(itemId: String, candidateId: String) {
        var deletedCandidate: WatermarkCandidate? = null
        mutateItemMasks(itemId) { item ->
            deletedCandidate = item.maskRects.firstOrNull { it.id == candidateId }
            item.copy(maskRects = item.maskRects.filterNot { it.id == candidateId })
        }
        val target = deletedCandidate
        if (target != null && target.isFromDetector) {
            viewModelScope.launch {
                habitLearningEngine.recordCandidateRejected(target)
            }
        }
    }

    fun onAddFreehandStroke(itemId: String, stroke: FreehandStroke) {
        if (stroke.points.isEmpty()) return
        mutateItemMasks(itemId) { item ->
            item.copy(freehandStrokes = item.freehandStrokes + stroke)
        }
    }

    fun onClearFreehandStrokes(itemId: String) {
        mutateItemMasks(itemId) { item ->
            item.copy(freehandStrokes = emptyList())
        }
    }

    /**
     * H-1: Local OnDeviceLocalInpainter is disabled per SPEC_DELTA_V2 §1.1.
     * - OFFLINE/UNPAIRED: blocks with [DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP].
     * - ONLINE: guides user to submit to Desktop RTX GPU queue without running low-quality local inpainting.
     */
    fun onRunTrialPreview() {
        val decision = processingRouter.route(ProcessingOperation.REMOVE)
        val message = if (decision.target != ExecutionTarget.DESKTOP_REMOTE) {
            decision.errorMessage ?: DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP
        } else {
            DesktopConstants.MSG_TRIAL_PREVIEW_REQUIRES_DESKTOP
        }
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun onExitTrialPreview() {
        trialPreviewJob?.cancel()
        _uiState.update {
            it.copy(
                showComparisonPreview = false,
                editorAfterBitmap = null,
            )
        }
    }

    // --- Habit Reset ---

    fun onRequestResetHabits() {
        _uiState.update { it.copy(showResetHabitsConfirm = true) }
    }

    fun onDismissResetHabits() {
        _uiState.update { it.copy(showResetHabitsConfirm = false) }
    }

    fun onConfirmResetHabits() {
        _uiState.update { it.copy(showResetHabitsConfirm = false) }
        viewModelScope.launch {
            habitLearningEngine.resetHabits()
            _uiState.update { it.copy(snackbarMessage = "已重置智慧偵測習性資料") }
        }
    }

    // --- WBS 5.3: Batch Submission ---

    fun onSubmitBatch() {
        // SPEC_DELTA_V2 §1.1 & §4.1: REMOVE strictly requires ONLINE desktop server; never run local fallback
        val removeDecision = processingRouter.route(ProcessingOperation.REMOVE)
        if (removeDecision.target != ExecutionTarget.DESKTOP_REMOTE) {
            _uiState.update {
                it.copy(
                    snackbarMessage = removeDecision.errorMessage ?: DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP,
                )
            }
            return
        }

        val current = _uiState.value
        val readyItems = current.items.filter { it.isReadyForBatch }
        if (readyItems.isEmpty()) {
            _uiState.update { it.copy(snackbarMessage = "請至少框選一張包含浮水印遮罩的圖片") }
            return
        }

        if (batchQueueFacade.isQueueBusy.value) {
            _uiState.update { it.copy(showQueueBusyDialog = true) }
            return
        }

        val jobId = current.sessionId
        val maskMap = mutableMapOf<Int, WatermarkRemoveMaskSpec>()
        val maskProviders = mutableMapOf<Int, suspend (Int, Int) -> ByteArray?>()
        val confirmedMasks = mutableListOf<WatermarkCandidate>()
        val enqueueItems = readyItems.mapIndexed { index, item ->
            val confirmed = item.confirmedMaskRects
            val rectList = confirmed.map { it.rect }
            val strokeList = item.freehandStrokes
            maskMap[index] = WatermarkRemoveMaskSpec(
                maskRects = rectList,
                freehandStrokes = strokeList,
            )
            maskProviders[index] = { width, height ->
                MaskRasterizer.rasterizeCombinedMaskPngBytes(
                    maskRects = rectList,
                    freehandStrokes = strokeList,
                    width = width,
                    height = height,
                )
            }
            confirmedMasks += confirmed
            BatchEnqueueItem(
                sourceUri = item.sourceUri,
                stagingPath = item.stagingPath,
                displayName = item.displayName,
            )
        }

        _uiState.update { it.copy(isSubmitting = true) }
        viewModelScope.launch {
            configStore.register(jobId, WatermarkRemoveJobSnapshot(perItemMasks = maskMap))
            manifestStore.save(
                PersistedBatchJobManifest(
                    jobId = jobId,
                    executionTarget = ExecutionTarget.DESKTOP_REMOTE,
                    saveBackupOnServer = true,
                    stripGpsMetadata = true,
                ),
            )
            desktopRemoteJobStore.register(
                jobId = jobId,
                payload = DesktopRemoteJobPayload(
                    perItemMaskPngProvider = maskProviders,
                    saveBackupOnServer = true,
                    stripGpsMetadata = true,
                ),
            )
            when (
                val result = batchQueueFacade.enqueueBatch(
                    jobType = BatchJobType.REMOVE,
                    items = enqueueItems,
                    jobId = jobId,
                )
            ) {
                is AppResult.Success -> {
                    hasUnsubmittedStagedFiles = false
                    habitLearningEngine.recordConfirmedMasks(confirmedMasks)
                    editorLoadJob?.cancel()
                    trialPreviewJob?.cancel()
                    _uiState.update { state ->
                        state.copy(
                            sessionId = UUID.randomUUID().toString(),
                            items = emptyList(),
                            editingItemId = null,
                            editorBeforeBitmap = null,
                            editorAfterBitmap = null,
                            showComparisonPreview = false,
                            isSubmitting = false,
                            lastSubmittedJobId = result.data,
                            snackbarMessage = "已送出 ${enqueueItems.size} 張圖片至桌機 GPU 去浮水印佇列",
                        )
                    }
                }

                is AppResult.Failure -> {
                    configStore.clear(jobId)
                    desktopRemoteJobStore.clear(jobId)
                    manifestStore.delete(jobId)
                    val isBusy = result.error is AppError.QueueBusy
                    _uiState.update { state ->
                        state.copy(
                            isSubmitting = false,
                            showQueueBusyDialog = isBusy,
                            snackbarMessage = if (isBusy) null else result.error.message,
                        )
                    }
                }
            }
        }
    }

    fun onDismissQueueBusyDialog() {
        _uiState.update { it.copy(showQueueBusyDialog = false) }
    }

    fun onSnackbarShown() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun onBatchSubmittedConsumed() {
        _uiState.update { it.copy(lastSubmittedJobId = null) }
    }

    override fun onCleared() {
        editorLoadJob?.cancel()
        trialPreviewJob?.cancel()
        if (hasUnsubmittedStagedFiles) {
            val unsubmittedSessionId = _uiState.value.sessionId
            applicationScope.launch {
                batchStagingManager.cleanupSession(unsubmittedSessionId)
            }
        }
        super.onCleared()
    }

    private fun mutateItemMasks(
        itemId: String,
        transform: (WatermarkRemoveBatchItem) -> WatermarkRemoveBatchItem,
    ) {
        _uiState.update { current ->
            current.copy(
                showComparisonPreview = false,
                editorAfterBitmap = null,
                items = current.items.map { item ->
                    if (item.id != itemId) {
                        item
                    } else {
                        val next = transform(item)
                        val areaRatio = MaskRasterizer.computeMaskAreaRatio(
                            maskRects = next.confirmedMaskRects.map { it.rect },
                            freehandStrokes = next.freehandStrokes,
                        )
                        val hasMask = next.hasValidMask
                        next.copy(
                            detectionStatus = when {
                                hasMask -> DetectionStatus.MANUALLY_ADJUSTED
                                next.maskRects.any { it.tier == ConfidenceTier.LOW_PENDING_CONFIRM } ->
                                    DetectionStatus.LOW_CONFIDENCE

                                else -> DetectionStatus.NOT_DETECTED
                            },
                            isSkipped = !hasMask,
                            maskAreaRatio = areaRatio,
                        )
                    }
                },
            )
        }
    }

    private suspend fun runTwoStageDetection(source: ImageSource): List<WatermarkCandidate> {
        // SPEC_DELTA_V2 §1.1: Detection runs on Desktop Server when ONLINE; offline allows manual masking
        val detectDecision = processingRouter.route(ProcessingOperation.DETECT)
        if (detectDecision.target != ExecutionTarget.DESKTOP_REMOTE) {
            return emptyList()
        }
        val endpoint = desktopConnectionManager.activeEndpoint() ?: return emptyList()

        val loaded = bitmapLoader.loadBitmap(
            source = source,
            maxLongEdgePx = BatchConstants.DETECTION_MAX_LONG_EDGE_PX,
            checkHeapSafety = false,
        )
        val detectionBitmap = (loaded as? AppResult.Success)?.data?.bitmap ?: return emptyList()
        return try {
            val jpegBytes = withContext(ioDispatcher) {
                val out = ByteArrayOutputStream()
                detectionBitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                out.toByteArray()
            }
            when (val remoteResult = desktopApiClient.detect(endpoint, jpegBytes)) {
                is AppResult.Success -> {
                    val rawCandidates = remoteResult.data.map { c ->
                        val featureType = when (c.label.uppercase()) {
                            "VISUAL", "LOGO", "GRAPHIC_EDGE" -> HabitFeatureType.GRAPHIC_EDGE
                            "HYBRID" -> HabitFeatureType.HYBRID
                            else -> HabitFeatureType.TEXT
                        }
                        WatermarkCandidate(
                            rect = NormalizedRect(c.normLeft, c.normTop, c.normRight, c.normBottom).clamped(),
                            featureType = featureType,
                            baseScore = c.score,
                            isFromDetector = true,
                        )
                    }
                    habitLearningEngine.scoreCandidates(rawCandidates)
                }

                is AppResult.Failure -> {
                    if (remoteResult.error is AppError.NetworkError ||
                        remoteResult.error is AppError.DesktopOffline ||
                        remoteResult.error is AppError.PermissionDenied
                    ) {
                        desktopConnectionManager.reportRequestFailure(remoteResult.error)
                    }
                    emptyList()
                }
            }
        } finally {
            if (!detectionBitmap.isRecycled) detectionBitmap.recycle()
        }
    }

    private suspend fun loadDownsampledSafely(source: ImageSource, maxLongEdgePx: Int) =
        withContext(ioDispatcher) {
            when (
                val res = bitmapLoader.loadBitmap(
                    source = source,
                    maxLongEdgePx = maxLongEdgePx,
                    checkHeapSafety = false,
                )
            ) {
                is AppResult.Success -> res.data.bitmap
                is AppResult.Failure -> null
            }
        }

    private fun resolveImageSource(stagingPath: String, sourceUri: String): ImageSource {
        val file = File(stagingPath)
        return if (file.exists()) {
            ImageSource.LocalFile(file)
        } else {
            ImageSource.ContentUri(Uri.parse(sourceUri))
        }
    }
}
