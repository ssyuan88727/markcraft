package com.markcraft.feature.watermarkadd

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.markcraft.core.batch.BatchEnqueueItem
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.batch.desktop.DesktopConnectionManager
import com.markcraft.core.batch.desktop.DesktopPresetJsonSerializer
import com.markcraft.core.batch.desktop.DesktopRemoteJobPayload
import com.markcraft.core.batch.desktop.DesktopRemoteJobStore
import com.markcraft.core.batch.desktop.PersistedBatchJobManifest
import com.markcraft.core.batch.desktop.ProcessingRouter
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.di.ApplicationScope
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.ExecutionTarget
import com.markcraft.core.common.model.ProcessingOperation
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.PresetRepository
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.watermark.TextWatermarkRenderer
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
 * ViewModel for Text Watermark Add feature (SPEC.md 3.2 & WBS 4.1-4.3).
 */
@HiltViewModel
class WatermarkAddViewModel @Inject constructor(
    private val presetRepository: PresetRepository,
    private val batchStagingManager: BatchStagingManager,
    private val bitmapLoader: BitmapLoader,
    private val textWatermarkRenderer: TextWatermarkRenderer,
    private val batchQueueFacade: BatchQueueFacade,
    private val configStore: WatermarkAddJobConfigStore,
    private val processingRouter: ProcessingRouter,
    private val desktopConnectionManager: DesktopConnectionManager,
    private val desktopRemoteJobStore: DesktopRemoteJobStore,
    private val manifestStore: BatchJobManifestStore,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WatermarkAddUiState())
    val uiState: StateFlow<WatermarkAddUiState> = _uiState.asStateFlow()

    private var initializedFromDefaultPreset = false
    private var previewRenderJob: Job? = null
    private var hasUnsubmittedStagedFiles = false

    init {
        viewModelScope.launch {
            processingRouter.connectionStatus.collect { status ->
                _uiState.update { it.copy(desktopConnectionStatus = status) }
            }
        }
        viewModelScope.launch {
            presetRepository.observePresets().collect { presets ->
                _uiState.update { current ->
                    val defaultPreset = presets.firstOrNull { it.isDefault } ?: presets.firstOrNull()
                    if (!initializedFromDefaultPreset && defaultPreset != null) {
                        initializedFromDefaultPreset = true
                        current.copy(
                            presets = presets,
                            activePresetId = defaultPreset.presetId,
                            globalConfig = defaultPreset,
                        )
                    } else {
                        current.copy(presets = presets)
                    }
                }
            }
        }
    }

    // --- WBS 4.1: Preset CRUD & Default Management ---

    fun onTogglePresetSheet(show: Boolean) {
        _uiState.update { it.copy(showPresetSheet = show) }
    }

    /**
     * Applies [preset] to `globalConfig` ONLY — strictly preserves any per-item `customConfig`.
     */
    fun onApplyPreset(preset: WatermarkPreset) {
        _uiState.update {
            it.copy(
                activePresetId = preset.presetId,
                globalConfig = preset,
                showPresetSheet = false,
                validationError = null,
                snackbarMessage = "已套用範本「${preset.name}」",
            )
        }
        refreshActivePreviewIfFollowingGlobal()
    }

    fun onSaveNewPreset(name: String, setAsDefault: Boolean = false) {
        val candidate = _uiState.value.globalConfig.copy(
            presetId = 0L,
            name = name.trim(),
            isDefault = setAsDefault,
            updatedAt = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            when (val result = presetRepository.savePreset(candidate)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            activePresetId = result.data,
                            globalConfig = candidate.copy(presetId = result.data),
                            validationError = null,
                            snackbarMessage = "已新增範本「${candidate.name}」",
                        )
                    }
                }

                is AppResult.Failure -> {
                    _uiState.update { it.copy(validationError = result.error.message) }
                }
            }
        }
    }

    fun onUpdateActivePreset(newName: String? = null) {
        val current = _uiState.value
        val activeId = current.activePresetId ?: run {
            _uiState.update { it.copy(snackbarMessage = "尚未選擇要覆寫的現有範本，請改用另存新範本") }
            return
        }
        val existing = current.presets.firstOrNull { it.presetId == activeId }
        val candidate = current.globalConfig.copy(
            presetId = activeId,
            name = newName?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.name ?: current.globalConfig.name,
            isDefault = existing?.isDefault ?: current.globalConfig.isDefault,
            updatedAt = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            when (val result = presetRepository.savePreset(candidate)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            globalConfig = candidate,
                            validationError = null,
                            snackbarMessage = "已更新範本「${candidate.name}」",
                        )
                    }
                }

                is AppResult.Failure -> {
                    _uiState.update { it.copy(validationError = result.error.message) }
                }
            }
        }
    }

    fun onSetDefaultPreset(presetId: Long) {
        viewModelScope.launch {
            when (val result = presetRepository.setDefaultPreset(presetId)) {
                is AppResult.Success -> {
                    _uiState.update { it.copy(snackbarMessage = "已設為預設範本") }
                }

                is AppResult.Failure -> {
                    _uiState.update { it.copy(snackbarMessage = result.error.message) }
                }
            }
        }
    }

    fun onDeletePreset(presetId: Long) {
        viewModelScope.launch {
            when (val result = presetRepository.deletePreset(presetId)) {
                is AppResult.Success -> {
                    _uiState.update { current ->
                        val nextActive = if (current.activePresetId == presetId) null else current.activePresetId
                        current.copy(
                            activePresetId = nextActive,
                            snackbarMessage = "已刪除範本",
                        )
                    }
                }

                is AppResult.Failure -> {
                    _uiState.update { it.copy(snackbarMessage = result.error.message) }
                }
            }
        }
    }

    // --- WBS 4.2: Selection, Global & Per-Item Custom Override, Live Preview ---

    fun onSelectFilter(filter: WatermarkAddFilter) {
        _uiState.update { it.copy(selectedFilter = filter) }
    }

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

        _uiState.update { it.copy(isStaging = true) }
        viewModelScope.launch {
            val newItems = mutableListOf<WatermarkAddBatchItem>()
            var failedCount = 0

            for (uri in acceptedUris) {
                when (val staged = batchStagingManager.stageUri(sessionId = sessionId, sourceUri = uri)) {
                    is AppResult.Success -> {
                        val thumb = loadThumbnailSafely(staged.data.stagingPath, staged.data.sourceUri)
                        newItems += WatermarkAddBatchItem(
                            id = UUID.randomUUID().toString(),
                            sourceUri = staged.data.sourceUri,
                            stagingPath = staged.data.stagingPath,
                            displayName = staged.data.displayName,
                            thumbnail = thumb,
                            customConfig = null,
                        )
                    }

                    is AppResult.Failure -> failedCount++
                }
            }

            if (newItems.isNotEmpty()) {
                hasUnsubmittedStagedFiles = true
            }

            _uiState.update { state ->
                val message = when {
                    failedCount > 0 -> "已載入 ${newItems.size} 張圖片（$failedCount 張暫存失敗）"
                    truncated -> "已達上限 ${BatchConstants.MAX_BATCH_SIZE} 張，已截斷超出項目"
                    else -> null
                }
                state.copy(
                    items = state.items + newItems,
                    isStaging = false,
                    snackbarMessage = message ?: state.snackbarMessage,
                )
            }
        }
    }

    fun onRemoveItem(itemId: String) {
        val removedItem = _uiState.value.items.firstOrNull { it.id == itemId }
        _uiState.update { current ->
            val updated = current.items.filterNot { it.id == itemId }
            val stillEditing = if (current.editingItemId == itemId) null else current.editingItemId
            current.copy(
                items = updated,
                editingItemId = stillEditing,
                previewBeforeBitmap = if (stillEditing == null) null else current.previewBeforeBitmap,
                previewAfterBitmap = if (stillEditing == null) null else current.previewAfterBitmap,
            )
        }
        if (removedItem != null) {
            viewModelScope.launch {
                batchStagingManager.deleteStagedFile(removedItem.stagingPath)
            }
        }
    }

    /**
     * Updates `globalConfig` while preserving all per-item `customConfig != null` overrides.
     */
    fun onUpdateGlobalConfig(transform: (WatermarkPreset) -> WatermarkPreset) {
        _uiState.update { current ->
            val updated = WatermarkPresetValidator.sanitize(transform(current.globalConfig))
            current.copy(
                globalConfig = updated,
                validationError = null,
            )
        }
        refreshActivePreviewIfFollowingGlobal()
    }

    fun onOpenItemEditor(itemId: String) {
        val item = _uiState.value.items.firstOrNull { it.id == itemId } ?: return
        _uiState.update {
            it.copy(
                editingItemId = itemId,
                previewBeforeBitmap = null,
                previewAfterBitmap = null,
                isPreviewLoading = true,
            )
        }
        renderPreviewForItem(item, item.effectiveConfig(_uiState.value.globalConfig))
    }

    fun onCloseItemEditor() {
        previewRenderJob?.cancel()
        previewRenderJob = null
        _uiState.update {
            it.copy(
                editingItemId = null,
                previewBeforeBitmap = null,
                previewAfterBitmap = null,
                isPreviewLoading = false,
            )
        }
    }

    /**
     * Writes an isolated `customConfig` override for [itemId] without mutating `globalConfig`.
     */
    fun onUpdateItemCustomConfig(
        itemId: String,
        transform: (WatermarkPreset) -> WatermarkPreset,
    ) {
        var updatedItem: WatermarkAddBatchItem? = null
        var effectivePreset: WatermarkPreset? = null

        _uiState.update { current ->
            val nextItems = current.items.map { item ->
                if (item.id != itemId) {
                    item
                } else {
                    val base = item.customConfig ?: current.globalConfig
                    val nextCustom = WatermarkPresetValidator.sanitize(transform(base))
                    effectivePreset = nextCustom
                    item.copy(customConfig = nextCustom).also { updatedItem = it }
                }
            }
            current.copy(items = nextItems, validationError = null)
        }

        val item = updatedItem
        val preset = effectivePreset
        if (item != null && preset != null && _uiState.value.editingItemId == itemId) {
            renderPreviewForItem(item, preset)
        }
    }

    /**
     * Resets [itemId]'s `customConfig` back to `null` ("重設為跟隨全局").
     */
    fun onResetItemToGlobal(itemId: String) {
        var resetItem: WatermarkAddBatchItem? = null
        _uiState.update { current ->
            val nextItems = current.items.map { item ->
                if (item.id == itemId) {
                    item.copy(customConfig = null).also { resetItem = it }
                } else {
                    item
                }
            }
            current.copy(
                items = nextItems,
                snackbarMessage = "已重設為跟隨全局參數",
            )
        }
        val item = resetItem
        if (item != null && _uiState.value.editingItemId == itemId) {
            renderPreviewForItem(item, _uiState.value.globalConfig)
        }
    }

    // --- WBS 4.3: Batch Submission & Single-Queue Lock ---

    fun onSubmitBatch() {
        val current = _uiState.value
        if (current.items.isEmpty()) {
            _uiState.update { it.copy(snackbarMessage = "請先選取至少一張圖片") }
            return
        }

        // Validate global config and every per-item override via SSOT validator
        val globalValidation = WatermarkPresetValidator.validate(current.globalConfig)
        if (globalValidation is AppResult.Failure) {
            _uiState.update { it.copy(validationError = globalValidation.error.message) }
            return
        }
        val overrides = mutableMapOf<Int, WatermarkPreset>()
        current.items.forEachIndexed { index, item ->
            val custom = item.customConfig
            if (custom != null) {
                when (val customValidation = WatermarkPresetValidator.validate(custom)) {
                    is AppResult.Failure -> {
                        _uiState.update {
                            it.copy(
                                validationError = "圖片「${item.displayName}」參數無效：${customValidation.error.message}",
                            )
                        }
                        return
                    }

                    is AppResult.Success -> overrides[index] = customValidation.data
                }
            }
        }

        if (batchQueueFacade.isQueueBusy.value) {
            _uiState.update { it.copy(showQueueBusyDialog = true) }
            return
        }

        val jobId = current.sessionId
        val globalPreset = (globalValidation as AppResult.Success).data
        val snapshot = WatermarkAddJobSnapshot(
            globalPreset = globalPreset,
            perItemOverrides = overrides,
        )
        val enqueueItems = current.items.map { item ->
            BatchEnqueueItem(
                sourceUri = item.sourceUri,
                stagingPath = item.stagingPath,
                displayName = item.displayName,
            )
        }

        _uiState.update { it.copy(isSubmitting = true, validationError = null) }
        viewModelScope.launch {
            // H-2: Live reachability check when paired so stale ONLINE status never causes silent failure
            if (desktopConnectionManager.connectionStatus.value.credentials != null) {
                desktopConnectionManager.refreshHealth()
            }

            // SPEC_DELTA_V2 §1.1 & §4.1: Route ADD to Desktop when ONLINE, else auto-fallback locally
            val routeDecision = processingRouter.route(ProcessingOperation.ADD)
            val useDesktopRemote = routeDecision.target == ExecutionTarget.DESKTOP_REMOTE

            val globalJson = DesktopPresetJsonSerializer.toJson(globalPreset)
            val overridesJson = overrides.mapValues { (_, preset) ->
                DesktopPresetJsonSerializer.toJson(preset)
            }

            // H-2 & H-3: Always retain local snapshot & persist disk manifest so auto-fallback
            // and Process Death recovery never lose user preset overrides or print wrong default text.
            configStore.register(jobId, snapshot)
            manifestStore.save(
                PersistedBatchJobManifest(
                    jobId = jobId,
                    executionTarget = routeDecision.target,
                    globalConfigJson = globalJson,
                    perItemConfigJson = overridesJson,
                    saveBackupOnServer = true,
                    stripGpsMetadata = snapshot.stripGpsMetadata,
                ),
            )
            if (useDesktopRemote) {
                desktopRemoteJobStore.register(
                    jobId = jobId,
                    payload = DesktopRemoteJobPayload(
                        globalConfigJson = globalJson,
                        perItemConfigJson = overridesJson,
                        saveBackupOnServer = true,
                        stripGpsMetadata = snapshot.stripGpsMetadata,
                    ),
                )
            }

            when (
                val result = batchQueueFacade.enqueueBatch(
                    jobType = BatchJobType.ADD,
                    items = enqueueItems,
                    jobId = jobId,
                )
            ) {
                is AppResult.Success -> {
                    hasUnsubmittedStagedFiles = false
                    previewRenderJob?.cancel()
                    val successNotice = if (useDesktopRemote) {
                        "已送出 ${enqueueItems.size} 張圖片至桌機加速佇列"
                    } else {
                        routeDecision.noticeMessage ?: DesktopConstants.MSG_LOCAL_ADD_FALLBACK
                    }
                    _uiState.update { state ->
                        state.copy(
                            sessionId = UUID.randomUUID().toString(),
                            items = emptyList(),
                            editingItemId = null,
                            previewBeforeBitmap = null,
                            previewAfterBitmap = null,
                            isSubmitting = false,
                            lastSubmittedJobId = result.data,
                            snackbarMessage = successNotice,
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
        previewRenderJob?.cancel()
        previewRenderJob = null
        if (hasUnsubmittedStagedFiles) {
            val unsubmittedSessionId = _uiState.value.sessionId
            applicationScope.launch {
                batchStagingManager.cleanupSession(unsubmittedSessionId)
            }
        }
        super.onCleared()
    }

    private fun refreshActivePreviewIfFollowingGlobal() {
        val current = _uiState.value
        val editing = current.editingItem ?: return
        if (!editing.hasCustomOverride) {
            renderPreviewForItem(editing, current.globalConfig)
        }
    }

    private fun renderPreviewForItem(item: WatermarkAddBatchItem, preset: WatermarkPreset) {
        previewRenderJob?.cancel()
        previewRenderJob = viewModelScope.launch {
            _uiState.update { it.copy(isPreviewLoading = true) }

            val existingBefore = _uiState.value.previewBeforeBitmap
            val beforeBitmap = if (existingBefore != null && !existingBefore.isRecycled && _uiState.value.editingItemId == item.id) {
                existingBefore
            } else {
                val source = resolveImageSource(item.stagingPath, item.sourceUri)
                when (
                    val loaded = bitmapLoader.loadBitmap(
                        source = source,
                        maxLongEdgePx = BatchConstants.PREVIEW_MAX_LONG_EDGE_PX,
                        checkHeapSafety = true,
                    )
                ) {
                    is AppResult.Success -> loaded.data.bitmap
                    is AppResult.Failure -> {
                        if (isActive) {
                            _uiState.update {
                                it.copy(isPreviewLoading = false, snackbarMessage = loaded.error.message)
                            }
                        }
                        return@launch
                    }
                }
            }

            if (!isActive) {
                if (beforeBitmap !== existingBefore && !beforeBitmap.isRecycled) beforeBitmap.recycle()
                return@launch
            }

            val afterResult = textWatermarkRenderer.render(beforeBitmap, preset)
            when (afterResult) {
                is AppResult.Success -> {
                    if (!isActive) {
                        if (!afterResult.data.isRecycled) afterResult.data.recycle()
                        if (beforeBitmap !== existingBefore && !beforeBitmap.isRecycled) beforeBitmap.recycle()
                        return@launch
                    }
                    _uiState.update {
                        it.copy(
                            previewBeforeBitmap = beforeBitmap,
                            previewAfterBitmap = afterResult.data,
                            isPreviewLoading = false,
                        )
                    }
                }

                is AppResult.Failure -> {
                    if (isActive) {
                        _uiState.update {
                            it.copy(
                                previewBeforeBitmap = beforeBitmap,
                                isPreviewLoading = false,
                                validationError = afterResult.error.message,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun loadThumbnailSafely(stagingPath: String, sourceUri: String) =
        withContext(ioDispatcher) {
            val source = resolveImageSource(stagingPath, sourceUri)
            when (
                val res = bitmapLoader.loadBitmap(
                    source = source,
                    maxLongEdgePx = BatchConstants.THUMBNAIL_MAX_LONG_EDGE_PX,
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
