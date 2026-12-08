package com.markcraft.feature.watermarkremove.habit

import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.geometry.PositionBucket
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.common.model.WatermarkHabitRule
import com.markcraft.core.database.repository.HabitRepository
import com.markcraft.feature.watermarkremove.ConfidenceTier
import com.markcraft.feature.watermarkremove.WatermarkCandidate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Centralized Stage 2 Habit Learning & Scoring Engine (SPEC.md 1.3 & 2.2).
 *
 * Anti-pollution guarantees:
 * - Frequency gate: rules with `confirm_count < 3` yield zero boost (`G(n) = 0`).
 * - Time decay: 30-day half-life (`D(dt) = 2^(-dt / 30)`).
 * - Rejection penalty & suppression: `P_reject(n, k) = (n + 1) / (n + 1 + 2k)`, plus 30% base-score
 *   suppression whenever `k >= 3 && k > n`.
 * - `recordCandidateRejected` MUST ONLY be called when the user explicitly deletes a
 *   detector-generated candidate in the single-item enlarged editor (never from batch grid toggles).
 */
@Singleton
class HabitLearningEngine @Inject constructor(
    private val habitRepository: HabitRepository,
) {

    suspend fun scoreCandidates(
        candidates: List<WatermarkCandidate>,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<WatermarkCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val rulesByKey = habitRepository.getAllRules().associateBy {
            RuleKey(it.positionBucket, it.aspectRatioBucket, it.featureType)
        }

        return candidates.mapNotNull { candidate ->
            val key = RuleKey(
                positionBucket = PositionBucket.fromNormalizedCenter(
                    candidate.rect.centerX,
                    candidate.rect.centerY,
                ),
                aspectRatioBucket = AspectRatioBucket.fromRect(candidate.rect),
                featureType = candidate.featureType,
            )
            val rule = rulesByKey[key]
            val finalScore = computeFinalScore(
                baseScore = candidate.baseScore,
                candidateRect = candidate.rect,
                rule = rule,
                nowMillis = nowMillis,
            )
            val tier = classifyTier(finalScore)
            if (tier == ConfidenceTier.IGNORED) {
                null
            } else {
                candidate.copy(
                    finalScore = finalScore,
                    tier = tier,
                    isConfirmed = (tier == ConfidenceTier.HIGH_AUTO_SELECT),
                )
            }
        }
    }

    /**
     * Returns suggested bounding boxes from high-stability rules (`confirm_count >= 5`)
     * for optional dashed-line hints when Stage 1 detects nothing (SPEC.md 3.1.1).
     */
    suspend fun getSuggestedHabitRects(): List<NormalizedRect> =
        habitRepository.getAllRules()
            .filter { it.confirmCount >= SUGGESTION_MIN_CONFIRMS && it.confirmCount >= it.rejectCount }
            .map { rule ->
                NormalizedRect.fromCenter(
                    centerX = rule.normCenterX,
                    centerY = rule.normCenterY,
                    width = rule.normWidth,
                    height = rule.normHeight,
                )
            }
            .filter { it.isValid() }

    /**
     * Records confirmed masks upon batch execution using EMA (`alpha = 0.2`) and `confirm_count += 1`.
     */
    suspend fun recordConfirmedMasks(
        masks: List<WatermarkCandidate>,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        for (mask in masks) {
            if (!mask.rect.isValid()) continue
            val posBucket = PositionBucket.fromNormalizedCenter(mask.rect.centerX, mask.rect.centerY)
            val arBucket = AspectRatioBucket.fromRect(mask.rect)
            val existing = habitRepository.findRule(posBucket, arBucket, mask.featureType)

            val updated = if (existing == null) {
                WatermarkHabitRule(
                    positionBucket = posBucket,
                    aspectRatioBucket = arBucket,
                    featureType = mask.featureType,
                    normCenterX = mask.rect.centerX,
                    normCenterY = mask.rect.centerY,
                    normWidth = mask.rect.width,
                    normHeight = mask.rect.height,
                    confirmCount = 1,
                    rejectCount = 0,
                    lastTriggeredAt = nowMillis,
                    createdAt = nowMillis,
                )
            } else {
                existing.copy(
                    normCenterX = ema(existing.normCenterX, mask.rect.centerX),
                    normCenterY = ema(existing.normCenterY, mask.rect.centerY),
                    normWidth = ema(existing.normWidth, mask.rect.width),
                    normHeight = ema(existing.normHeight, mask.rect.height),
                    confirmCount = existing.confirmCount + 1,
                    lastTriggeredAt = nowMillis,
                )
            }
            habitRepository.upsertRule(updated)
        }
    }

    /**
     * Records an explicit candidate rejection triggered ONLY when the user deletes a
     * detector-generated candidate inside the single-item enlarged editor (SPEC.md 2.2.5).
     */
    suspend fun recordCandidateRejected(
        candidate: WatermarkCandidate,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        if (!candidate.isFromDetector || !candidate.rect.isValid()) return
        val posBucket = PositionBucket.fromNormalizedCenter(candidate.rect.centerX, candidate.rect.centerY)
        val arBucket = AspectRatioBucket.fromRect(candidate.rect)
        val existing = habitRepository.findRule(posBucket, arBucket, candidate.featureType)

        val updated = if (existing == null) {
            WatermarkHabitRule(
                positionBucket = posBucket,
                aspectRatioBucket = arBucket,
                featureType = candidate.featureType,
                normCenterX = candidate.rect.centerX,
                normCenterY = candidate.rect.centerY,
                normWidth = candidate.rect.width,
                normHeight = candidate.rect.height,
                confirmCount = 0,
                rejectCount = 1,
                lastTriggeredAt = nowMillis,
                createdAt = nowMillis,
            )
        } else {
            existing.copy(
                rejectCount = existing.rejectCount + 1,
                lastTriggeredAt = nowMillis,
            )
        }
        habitRepository.upsertRule(updated)
    }

    suspend fun resetHabits(): Int = habitRepository.resetAllRules()

    private data class RuleKey(
        val positionBucket: String,
        val aspectRatioBucket: AspectRatioBucket,
        val featureType: HabitFeatureType,
    )

    companion object {
        const val D_MAX: Float = 0.25f
        const val PROMOTION_MIN_CONFIRMS: Int = 3
        const val SUGGESTION_MIN_CONFIRMS: Int = 5
        const val HALF_LIFE_DAYS: Double = 30.0
        const val W_HABIT: Float = 0.45f
        const val SUPPRESSION_PENALTY: Float = 0.30f
        const val HIGH_CONFIDENCE_THRESHOLD: Float = 0.65f
        const val LOW_CONFIDENCE_THRESHOLD: Float = 0.40f
        const val EMA_ALPHA: Float = 0.2f
        private const val MILLIS_PER_DAY: Double = 86_400_000.0

        fun spatialSimilarity(cX: Float, cY: Float, rX: Float, rY: Float): Float {
            val dist = hypot((cX - rX).toDouble(), (cY - rY).toDouble()).toFloat()
            return max(0f, 1f - dist / D_MAX)
        }

        fun frequencyGate(confirmCount: Int): Float =
            if (confirmCount < PROMOTION_MIN_CONFIRMS) {
                0f
            } else {
                min(1f, 0.5f + 0.1f * (confirmCount - PROMOTION_MIN_CONFIRMS))
            }

        fun timeDecay(deltaDays: Double): Float {
            val safeDays = max(0.0, deltaDays)
            return 2.0.pow(-safeDays / HALF_LIFE_DAYS).toFloat()
        }

        fun rejectionPenalty(confirmCount: Int, rejectCount: Int): Float {
            val n = max(0, confirmCount).toFloat()
            val k = max(0, rejectCount).toFloat()
            return (n + 1f) / (n + 1f + 2f * k)
        }

        fun ema(oldValue: Float, newValue: Float, alpha: Float = EMA_ALPHA): Float =
            (1f - alpha) * oldValue + alpha * newValue

        fun computeFinalScore(
            baseScore: Float,
            candidateRect: NormalizedRect,
            rule: WatermarkHabitRule?,
            nowMillis: Long,
        ): Float {
            val clampedBase = baseScore.coerceIn(0f, 1f)
            if (rule == null) return clampedBase

            val deltaDays = max(0L, nowMillis - rule.lastTriggeredAt) / MILLIS_PER_DAY
            val g = frequencyGate(rule.confirmCount)
            val d = timeDecay(deltaDays)
            val pReject = rejectionPenalty(rule.confirmCount, rule.rejectCount)
            val sSpatial = spatialSimilarity(
                candidateRect.centerX,
                candidateRect.centerY,
                rule.normCenterX,
                rule.normCenterY,
            )
            val sHabit = g * d * pReject * sSpatial

            val suppressionFactor = if (rule.rejectCount >= 3 && rule.rejectCount > rule.confirmCount) {
                1f - SUPPRESSION_PENALTY
            } else {
                1f
            }

            return (clampedBase * suppressionFactor + W_HABIT * sHabit).coerceIn(0f, 1f)
        }

        fun classifyTier(finalScore: Float): ConfidenceTier = when {
            finalScore >= HIGH_CONFIDENCE_THRESHOLD -> ConfidenceTier.HIGH_AUTO_SELECT
            finalScore >= LOW_CONFIDENCE_THRESHOLD -> ConfidenceTier.LOW_PENDING_CONFIRM
            else -> ConfidenceTier.IGNORED
        }
    }
}
