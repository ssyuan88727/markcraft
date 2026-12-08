package com.markcraft.feature.watermarkremove.detector

import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.feature.watermarkremove.WatermarkCandidate
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Non-Maximum Suppression (NMS) utility for merging overlapping watermark candidate boxes
 * returned by the Desktop Server detector (SPEC_DELTA_V2 & H-1: ML Kit local OCR removed).
 */
object HybridWatermarkCandidateDetector {
    private const val NMS_IOU_THRESHOLD = 0.40f

    internal fun applyNms(candidates: List<WatermarkCandidate>): List<WatermarkCandidate> {
        if (candidates.size <= 1) return candidates
        val sorted = candidates.sortedByDescending { it.baseScore }
        val kept = mutableListOf<WatermarkCandidate>()

        for (cand in sorted) {
            val matchIdx = kept.indexOfFirst { existing ->
                computeIoU(existing.rect, cand.rect) >= NMS_IOU_THRESHOLD
            }
            if (matchIdx < 0) {
                kept += cand
            } else {
                val existing = kept[matchIdx]
                val mergedType = if (existing.featureType != cand.featureType) {
                    HabitFeatureType.HYBRID
                } else {
                    existing.featureType
                }
                val boostedScore = min(0.95f, max(existing.baseScore, cand.baseScore) + 0.08f)
                kept[matchIdx] = existing.copy(
                    featureType = mergedType,
                    baseScore = boostedScore,
                )
            }
        }
        return kept
    }

    internal fun computeIoU(a: NormalizedRect, b: NormalizedRect): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return 0f
        val unionArea = a.area + b.area - interArea
        return if (unionArea <= 0f) 0f else (interArea / unionArea)
    }
}
