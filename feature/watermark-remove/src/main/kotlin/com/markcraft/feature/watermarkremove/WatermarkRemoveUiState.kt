package com.markcraft.feature.watermarkremove

import android.graphics.Bitmap
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.model.DesktopConnectionStatus
import java.util.UUID

data class WatermarkRemoveUiState(
    val sessionId: String = UUID.randomUUID().toString(),
    val items: List<WatermarkRemoveBatchItem> = emptyList(),
    val selectedFilter: WatermarkRemoveFilter = WatermarkRemoveFilter.ALL,
    val editingItemId: String? = null,
    val activeTool: MaskEditTool = MaskEditTool.RECT,
    val brushRadiusRatio: Float = FreehandStroke.DEFAULT_BRUSH_RATIO,
    val suggestedHabitRects: List<NormalizedRect> = emptyList(),
    val editorBeforeBitmap: Bitmap? = null,
    val editorAfterBitmap: Bitmap? = null,
    val showComparisonPreview: Boolean = false,
    val isEditorLoading: Boolean = false,
    val isStagingAndDetecting: Boolean = false,
    val isSubmitting: Boolean = false,
    val showResetHabitsConfirm: Boolean = false,
    val showQueueBusyDialog: Boolean = false,
    val snackbarMessage: String? = null,
    val lastSubmittedJobId: String? = null,
    val desktopConnectionStatus: DesktopConnectionStatus = DesktopConnectionStatus(),
) {
    val isDesktopOnline: Boolean
        get() = desktopConnectionStatus.isOnline
    val editingItem: WatermarkRemoveBatchItem?
        get() = editingItemId?.let { id -> items.firstOrNull { it.id == id } }

    val readyToRepairCount: Int
        get() = items.count { it.isReadyForBatch }

    val notDetectedSkippedCount: Int
        get() = items.count { it.detectionStatus == DetectionStatus.NOT_DETECTED && it.isSkipped }

    val lowConfidenceCount: Int
        get() = items.count { it.detectionStatus == DetectionStatus.LOW_CONFIDENCE }

    val showLargeMaskWarning: Boolean
        get() = (editingItem?.maskAreaRatio ?: 0f) > BatchConstants.MASK_AREA_WARNING_THRESHOLD

    val filteredItems: List<WatermarkRemoveBatchItem>
        get() = when (selectedFilter) {
            WatermarkRemoveFilter.ALL -> items
            WatermarkRemoveFilter.READY_TO_REPAIR -> items.filter { it.isReadyForBatch }
            WatermarkRemoveFilter.LOW_CONFIDENCE -> items.filter { it.detectionStatus == DetectionStatus.LOW_CONFIDENCE }
            WatermarkRemoveFilter.NOT_DETECTED -> items.filter { it.detectionStatus == DetectionStatus.NOT_DETECTED }
        }
}
