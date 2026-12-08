package com.markcraft.core.common.model

import com.markcraft.core.common.geometry.AspectRatioBucket

enum class HabitFeatureType {
    TEXT,
    GRAPHIC_EDGE,
    HYBRID,
}

data class WatermarkHabitRule(
    val ruleId: Long = 0L,
    val positionBucket: String,
    val aspectRatioBucket: AspectRatioBucket,
    val featureType: HabitFeatureType,
    val normCenterX: Float,
    val normCenterY: Float,
    val normWidth: Float,
    val normHeight: Float,
    val confirmCount: Int = 0,
    val rejectCount: Int = 0,
    val lastTriggeredAt: Long,
    val createdAt: Long,
)
