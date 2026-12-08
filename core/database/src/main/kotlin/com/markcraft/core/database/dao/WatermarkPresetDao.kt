package com.markcraft.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.markcraft.core.database.entity.WatermarkPresetEntity
import com.markcraft.core.database.entity.WatermarkPresetTable
import kotlinx.coroutines.flow.Flow

@Dao
interface WatermarkPresetDao {

    @Query(
        "SELECT * FROM ${WatermarkPresetTable.TABLE_NAME} " +
            "ORDER BY ${WatermarkPresetTable.COL_IS_DEFAULT} DESC, " +
            "${WatermarkPresetTable.COL_UPDATED_AT} DESC, " +
            "${WatermarkPresetTable.COL_PRESET_ID} ASC",
    )
    fun observeAll(): Flow<List<WatermarkPresetEntity>>

    @Query("SELECT * FROM ${WatermarkPresetTable.TABLE_NAME} WHERE ${WatermarkPresetTable.COL_PRESET_ID} = :presetId LIMIT 1")
    suspend fun getById(presetId: Long): WatermarkPresetEntity?

    @Query("SELECT * FROM ${WatermarkPresetTable.TABLE_NAME} WHERE ${WatermarkPresetTable.COL_IS_DEFAULT} = 1 LIMIT 1")
    suspend fun getDefault(): WatermarkPresetEntity?

    @Query("SELECT COUNT(*) FROM ${WatermarkPresetTable.TABLE_NAME} WHERE ${WatermarkPresetTable.COL_IS_DEFAULT} = 1")
    suspend fun countDefaults(): Int

    @Query(
        "SELECT ${WatermarkPresetTable.COL_PRESET_ID} FROM ${WatermarkPresetTable.TABLE_NAME} " +
            "ORDER BY ${WatermarkPresetTable.COL_UPDATED_AT} DESC, ${WatermarkPresetTable.COL_PRESET_ID} DESC LIMIT 1",
    )
    suspend fun findLatestPresetId(): Long?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(preset: WatermarkPresetEntity): Long

    @Update
    suspend fun update(preset: WatermarkPresetEntity): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(preset: WatermarkPresetEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(presets: List<WatermarkPresetEntity>): List<Long>

    @Query("UPDATE ${WatermarkPresetTable.TABLE_NAME} SET ${WatermarkPresetTable.COL_IS_DEFAULT} = 0 WHERE ${WatermarkPresetTable.COL_IS_DEFAULT} = 1")
    suspend fun clearDefaultFlag()

    @Query(
        "UPDATE ${WatermarkPresetTable.TABLE_NAME} " +
            "SET ${WatermarkPresetTable.COL_IS_DEFAULT} = 1, ${WatermarkPresetTable.COL_UPDATED_AT} = :updatedAt " +
            "WHERE ${WatermarkPresetTable.COL_PRESET_ID} = :presetId",
    )
    suspend fun markDefault(presetId: Long, updatedAt: Long): Int

    @Transaction
    suspend fun setDefaultPreset(presetId: Long, updatedAt: Long): Boolean {
        clearDefaultFlag()
        return markDefault(presetId, updatedAt) > 0
    }

    /**
     * Saves a preset while strictly maintaining the single `is_default` invariant:
     * - If `preset.isDefault` is true, clears existing default flags first.
     * - If no default remains after saving, promotes the most recently updated preset.
     */
    @Transaction
    suspend fun upsertMaintainingSingleDefault(preset: WatermarkPresetEntity): Long {
        if (preset.isDefault) {
            clearDefaultFlag()
        }
        val savedId = if (preset.presetId == 0L) {
            insert(preset)
        } else {
            val updated = update(preset)
            if (updated > 0) preset.presetId else insert(preset)
        }
        if (countDefaults() == 0) {
            findLatestPresetId()?.let { latestId ->
                markDefault(latestId, preset.updatedAt)
            }
        }
        return savedId
    }

    @Query("DELETE FROM ${WatermarkPresetTable.TABLE_NAME} WHERE ${WatermarkPresetTable.COL_PRESET_ID} = :presetId")
    suspend fun deleteById(presetId: Long): Int

    /**
     * Deletes a preset and, if it was the default and other presets remain,
     * promotes the most recently updated remaining preset as the new default.
     */
    @Transaction
    suspend fun deleteByIdMaintainingDefault(presetId: Long, nowMillis: Long): Int {
        val deleted = deleteById(presetId)
        if (deleted > 0 && countDefaults() == 0) {
            findLatestPresetId()?.let { latestId ->
                markDefault(latestId, nowMillis)
            }
        }
        return deleted
    }

    @Query("SELECT COUNT(*) FROM ${WatermarkPresetTable.TABLE_NAME}")
    suspend fun count(): Int
}
