package com.markcraft.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.model.HabitFeatureType

@Entity(
    tableName = "watermark_habit_rules",
    indices = [
        Index(value = ["position_bucket"]),
        Index(
            value = ["position_bucket", "aspect_ratio_bucket", "feature_type"],
            unique = true,
        ),
    ],
)
data class WatermarkHabitRuleEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "rule_id")
    val ruleId: Long = 0L,
    @ColumnInfo(name = "position_bucket")
    val positionBucket: String,
    @ColumnInfo(name = "aspect_ratio_bucket")
    val aspectRatioBucket: AspectRatioBucket,
    @ColumnInfo(name = "feature_type")
    val featureType: HabitFeatureType,
    @ColumnInfo(name = "norm_center_x")
    val normCenterX: Float,
    @ColumnInfo(name = "norm_center_y")
    val normCenterY: Float,
    @ColumnInfo(name = "norm_width")
    val normWidth: Float,
    @ColumnInfo(name = "norm_height")
    val normHeight: Float,
    @ColumnInfo(name = "confirm_count", defaultValue = "0")
    val confirmCount: Int = 0,
    @ColumnInfo(name = "reject_count", defaultValue = "0")
    val rejectCount: Int = 0,
    @ColumnInfo(name = "last_triggered_at")
    val lastTriggeredAt: Long,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
)
