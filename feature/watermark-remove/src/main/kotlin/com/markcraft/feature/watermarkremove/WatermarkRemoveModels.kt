package com.markcraft.feature.watermarkremove

import android.graphics.Bitmap
import com.markcraft.core.common.geometry.NormalizedPoint
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.model.HabitFeatureType
import java.util.UUID

/**
 * Stage 2 confidence classification tiers (SPEC.md 2.2).
 */
enum class ConfidenceTier {
    HIGH_AUTO_SELECT,
    LOW_PENDING_CONFIRM,
    IGNORED,
}

/**
 * Watermark region candidate produced by Stage 1 detection and scored by Stage 2 habit learning,
 * or manually added by the user (`isFromDetector = false`).
 */
data class WatermarkCandidate(
    val id: String = UUID.randomUUID().toString(),
    val rect: NormalizedRect,
    val featureType: HabitFeatureType = HabitFeatureType.HYBRID,
    val baseScore: Float = 0.5f,
    val finalScore: Float = baseScore,
    val tier: ConfidenceTier = ConfidenceTier.HIGH_AUTO_SELECT,
    val isFromDetector: Boolean = true,
    val isConfirmed: Boolean = (tier == ConfidenceTier.HIGH_AUTO_SELECT),
)

/**
 * Vector freehand brush or eraser stroke stored in resolution-independent normalized space [0, 1]
 * (SPEC.md 3.1.2).
 */
data class FreehandStroke(
    val id: String = UUID.randomUUID().toString(),
    val points: List<NormalizedPoint>,
    val radiusShortEdgeRatio: Float = DEFAULT_BRUSH_RATIO,
    val isEraser: Boolean = false,
) {
    companion object {
        const val MIN_BRUSH_RATIO: Float = 0.01f
        const val MAX_BRUSH_RATIO: Float = 0.12f
        const val DEFAULT_BRUSH_RATIO: Float = 0.035f
    }
}

enum class DetectionStatus {
    HIGH_CONFIDENCE,
    LOW_CONFIDENCE,
    NOT_DETECTED,
    MANUALLY_ADJUSTED,
}

enum class WatermarkRemoveFilter(val key: String, val label: String) {
    ALL("all", "全部"),
    READY_TO_REPAIR("ready", "待修補"),
    LOW_CONFIDENCE("low", "低信心度"),
    NOT_DETECTED("none", "未偵測到"),
}

enum class MaskEditTool {
    RECT,
    BRUSH,
    ERASER,
}

/**
 * Single image entry in the Watermark Remove batch review & editor flow (SPEC.md 3.3.2).
 */
data class WatermarkRemoveBatchItem(
    val id: String = UUID.randomUUID().toString(),
    val sourceUri: String,
    val stagingPath: String,
    val displayName: String,
    val thumbnail: Bitmap? = null,
    val maskRects: List<WatermarkCandidate> = emptyList(),
    val freehandStrokes: List<FreehandStroke> = emptyList(),
    val detectionStatus: DetectionStatus = DetectionStatus.NOT_DETECTED,
    val isSkipped: Boolean = true,
    val maskAreaRatio: Float = 0f,
) {
    val confirmedMaskRects: List<WatermarkCandidate>
        get() = maskRects.filter { it.isConfirmed && it.rect.isValid() }

    val hasValidMask: Boolean
        get() = confirmedMaskRects.isNotEmpty() ||
            freehandStrokes.any { !it.isEraser && it.points.isNotEmpty() }

    val isReadyForBatch: Boolean
        get() = !isSkipped && hasValidMask
}
