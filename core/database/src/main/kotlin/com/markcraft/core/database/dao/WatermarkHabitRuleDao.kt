package com.markcraft.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.database.entity.WatermarkHabitRuleEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface WatermarkHabitRuleDao {

    @Query("SELECT * FROM watermark_habit_rules ORDER BY confirm_count DESC, last_triggered_at DESC")
    fun observeAll(): Flow<List<WatermarkHabitRuleEntity>>

    @Query("SELECT * FROM watermark_habit_rules ORDER BY confirm_count DESC, last_triggered_at DESC")
    suspend fun getAll(): List<WatermarkHabitRuleEntity>

    @Query(
        """
        SELECT * FROM watermark_habit_rules
        WHERE position_bucket = :positionBucket
          AND aspect_ratio_bucket = :aspectRatioBucket
          AND feature_type = :featureType
        LIMIT 1
        """,
    )
    suspend fun findByBucket(
        positionBucket: String,
        aspectRatioBucket: AspectRatioBucket,
        featureType: HabitFeatureType,
    ): WatermarkHabitRuleEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(rule: WatermarkHabitRuleEntity): Long

    @Update
    suspend fun update(rule: WatermarkHabitRuleEntity): Int

    /**
     * Looks up an existing rule by composite unique key (position_bucket, aspect_ratio_bucket, feature_type).
     * Updates in-place preserving `rule_id` and `created_at` if present; otherwise inserts a new row.
     */
    @Transaction
    suspend fun upsertByUniqueKey(rule: WatermarkHabitRuleEntity): Long {
        val existing = findByBucket(
            positionBucket = rule.positionBucket,
            aspectRatioBucket = rule.aspectRatioBucket,
            featureType = rule.featureType,
        )
        return if (existing != null) {
            update(
                rule.copy(
                    ruleId = existing.ruleId,
                    createdAt = existing.createdAt,
                ),
            )
            existing.ruleId
        } else {
            insert(rule.copy(ruleId = 0L))
        }
    }

    @Query("DELETE FROM watermark_habit_rules")
    suspend fun deleteAll(): Int

    @Query("SELECT COUNT(*) FROM watermark_habit_rules")
    suspend fun count(): Int
}
