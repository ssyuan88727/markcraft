package com.markcraft.feature.watermarkadd

import android.graphics.Bitmap
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import java.util.UUID

/**
 * Single image entry in the Watermark Add batch editor (SPEC.md 3.2.2).
 * - `customConfig == null` -> follows `globalConfig` automatically.
 * - `customConfig != null` -> isolated per-item override protected from global changes.
 */
data class WatermarkAddBatchItem(
    val id: String,
    val sourceUri: String,
    val stagingPath: String,
    val displayName: String,
    val thumbnail: Bitmap? = null,
    val customConfig: WatermarkPreset? = null,
) {
    val hasCustomOverride: Boolean get() = customConfig != null

    fun effectiveConfig(globalConfig: WatermarkPreset): WatermarkPreset =
        customConfig ?: globalConfig
}

enum class WatermarkAddFilter(val key: String, val label: String) {
    ALL("all", "全部"),
    CUSTOM_OVERRIDDEN("custom", "已獨立微調"),
    FOLLOWING_GLOBAL("global", "跟隨全局"),
}

data class WatermarkAddUiState(
    val sessionId: String = UUID.randomUUID().toString(),
    val presets: List<WatermarkPreset> = emptyList(),
    val activePresetId: Long? = null,
    val globalConfig: WatermarkPreset = WatermarkPresetValidator.builtInPresets(0L).first(),
    val items: List<WatermarkAddBatchItem> = emptyList(),
    val selectedFilter: WatermarkAddFilter = WatermarkAddFilter.ALL,
    val editingItemId: String? = null,
    val previewBeforeBitmap: Bitmap? = null,
    val previewAfterBitmap: Bitmap? = null,
    val isPreviewLoading: Boolean = false,
    val isStaging: Boolean = false,
    val isSubmitting: Boolean = false,
    val showPresetSheet: Boolean = false,
    val showQueueBusyDialog: Boolean = false,
    val validationError: String? = null,
    val snackbarMessage: String? = null,
    val lastSubmittedJobId: String? = null,
    val desktopConnectionStatus: DesktopConnectionStatus = DesktopConnectionStatus(),
) {
    val isDesktopOnline: Boolean
        get() = desktopConnectionStatus.isOnline
    val editingItem: WatermarkAddBatchItem?
        get() = editingItemId?.let { id -> items.firstOrNull { it.id == id } }

    val effectiveEditingConfig: WatermarkPreset
        get() = editingItem?.effectiveConfig(globalConfig) ?: globalConfig

    val overriddenCount: Int
        get() = items.count { it.hasCustomOverride }

    val followingGlobalCount: Int
        get() = items.size - overriddenCount

    val filteredItems: List<WatermarkAddBatchItem>
        get() = when (selectedFilter) {
            WatermarkAddFilter.ALL -> items
            WatermarkAddFilter.CUSTOM_OVERRIDDEN -> items.filter { it.hasCustomOverride }
            WatermarkAddFilter.FOLLOWING_GLOBAL -> items.filter { !it.hasCustomOverride }
        }
}
