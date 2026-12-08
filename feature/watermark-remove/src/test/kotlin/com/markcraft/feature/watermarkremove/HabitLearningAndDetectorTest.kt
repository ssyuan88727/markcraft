package com.markcraft.feature.watermarkremove

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.common.model.WatermarkHabitRule
import com.markcraft.core.database.repository.HabitRepository
import com.markcraft.feature.watermarkremove.detector.HybridWatermarkCandidateDetector
import com.markcraft.feature.watermarkremove.habit.HabitLearningEngine
import com.markcraft.feature.watermarkremove.inpaint.MaskRasterizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HabitLearningAndDetectorTest {

    @Test
    fun `frequency gate blocks boost below 3 confirmations and promotes from 3 upward`() {
        assertEquals(0f, HabitLearningEngine.frequencyGate(0), 1e-5f)
        assertEquals(0f, HabitLearningEngine.frequencyGate(2), 1e-5f)
        assertEquals(0.5f, HabitLearningEngine.frequencyGate(3), 1e-5f)
        assertEquals(0.8f, HabitLearningEngine.frequencyGate(6), 1e-5f)
        assertEquals(1.0f, HabitLearningEngine.frequencyGate(10), 1e-5f)
    }

    @Test
    fun `time decay has 30 day half-life and chronic rejections suppress base score by 30 percent`() {
        assertEquals(1.0f, HabitLearningEngine.timeDecay(0.0), 1e-5f)
        assertEquals(0.5f, HabitLearningEngine.timeDecay(30.0), 1e-5f)
        assertEquals(0.25f, HabitLearningEngine.timeDecay(60.0), 1e-5f)

        val now = 10_000_000L
        val rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f)
        val chronicRejectedRule = WatermarkHabitRule(
            positionBucket = "R4_C4",
            aspectRatioBucket = AspectRatioBucket.WIDE_BANNER,
            featureType = HabitFeatureType.TEXT,
            normCenterX = rect.centerX,
            normCenterY = rect.centerY,
            normWidth = rect.width,
            normHeight = rect.height,
            confirmCount = 1,
            rejectCount = 4, // k >= 3 && k > n -> 30% suppression, G(1) = 0
            lastTriggeredAt = now,
            createdAt = now,
        )

        val suppressed = HabitLearningEngine.computeFinalScore(
            baseScore = 0.70f,
            candidateRect = rect,
            rule = chronicRejectedRule,
            nowMillis = now,
        )
        // 0.70 * (1 - 0.30) = 0.49
        assertEquals(0.49f, suppressed, 1e-4f)
        assertEquals(ConfidenceTier.LOW_PENDING_CONFIRM, HabitLearningEngine.classifyTier(suppressed))
    }

    @Test
    fun `NMS merges overlapping TEXT and GRAPHIC_EDGE candidates into HYBRID`() {
        val textCand = WatermarkCandidate(
            rect = NormalizedRect(0.70f, 0.85f, 0.95f, 0.95f),
            featureType = HabitFeatureType.TEXT,
            baseScore = 0.70f,
        )
        val edgeCand = WatermarkCandidate(
            rect = NormalizedRect(0.72f, 0.86f, 0.94f, 0.94f),
            featureType = HabitFeatureType.GRAPHIC_EDGE,
            baseScore = 0.60f,
        )
        val distantCand = WatermarkCandidate(
            rect = NormalizedRect(0.05f, 0.05f, 0.20f, 0.12f),
            featureType = HabitFeatureType.GRAPHIC_EDGE,
            baseScore = 0.55f,
        )

        val merged = HybridWatermarkCandidateDetector.applyNms(listOf(textCand, edgeCand, distantCand))
        assertEquals(2, merged.size)
        assertEquals(HabitFeatureType.HYBRID, merged.first().featureType)
        assertTrue(merged.first().baseScore > 0.70f)
    }

    @Test
    fun `recordCandidateRejected ignores manual boxes and increments reject_count only for detector candidates`() =
        runTest {
            val repo = InMemoryHabitRepository()
            val engine = HabitLearningEngine(repo)

            val manualBox = WatermarkCandidate(
                rect = NormalizedRect(0.75f, 0.85f, 0.95f, 0.95f),
                featureType = HabitFeatureType.TEXT,
                isFromDetector = false,
            )
            engine.recordCandidateRejected(manualBox, nowMillis = 1_000L)
            assertTrue(repo.getAllRules().isEmpty())

            val detectorBox = manualBox.copy(isFromDetector = true)
            engine.recordCandidateRejected(detectorBox, nowMillis = 2_000L)
            assertEquals(1, repo.getAllRules().size)
            assertEquals(1, repo.getAllRules().first().rejectCount)
        }

    @Test
    fun `MaskRasterizer detects large mask exceeding 50 percent threshold (EC-04)`() {
        val largeRect = NormalizedRect(0.1f, 0.1f, 0.9f, 0.9f) // 64% area
        val ratio = MaskRasterizer.computeMaskAreaRatio(listOf(largeRect), emptyList())
        assertTrue(ratio > BatchConstants.MASK_AREA_WARNING_THRESHOLD)
    }

    private class InMemoryHabitRepository : HabitRepository {
        private val rules = mutableListOf<WatermarkHabitRule>()

        override fun observeAllRules(): Flow<List<WatermarkHabitRule>> = emptyFlow()
        override suspend fun getAllRules(): List<WatermarkHabitRule> = rules.toList()
        override suspend fun findRule(
            positionBucket: String,
            aspectRatioBucket: AspectRatioBucket,
            featureType: HabitFeatureType,
        ): WatermarkHabitRule? = rules.firstOrNull {
            it.positionBucket == positionBucket &&
                it.aspectRatioBucket == aspectRatioBucket &&
                it.featureType == featureType
        }

        override suspend fun upsertRule(rule: WatermarkHabitRule): Long {
            val idx = rules.indexOfFirst {
                it.positionBucket == rule.positionBucket &&
                    it.aspectRatioBucket == rule.aspectRatioBucket &&
                    it.featureType == rule.featureType
            }
            return if (idx >= 0) {
                rules[idx] = rule.copy(ruleId = rules[idx].ruleId)
                rules[idx].ruleId
            } else {
                val id = (rules.size + 1).toLong()
                rules += rule.copy(ruleId = id)
                id
            }
        }

        override suspend fun resetAllRules(): Int {
            val count = rules.size
            rules.clear()
            return count
        }
    }
}
