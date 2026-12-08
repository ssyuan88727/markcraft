package com.markcraft.core.database.repository

import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.dao.WatermarkPresetDao
import com.markcraft.core.database.mapper.toDomain
import com.markcraft.core.database.mapper.toEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

interface PresetRepository {
    fun observePresets(): Flow<List<WatermarkPreset>>
    suspend fun getPresetById(presetId: Long): WatermarkPreset?
    suspend fun getDefaultPreset(): WatermarkPreset?
    suspend fun savePreset(preset: WatermarkPreset): AppResult<Long>
    suspend fun setDefaultPreset(presetId: Long, updatedAt: Long = System.currentTimeMillis()): AppResult<Unit>
    suspend fun deletePreset(presetId: Long, nowMillis: Long = System.currentTimeMillis()): AppResult<Unit>
}

@Singleton
class RoomPresetRepository @Inject constructor(
    private val dao: WatermarkPresetDao,
) : PresetRepository {

    override fun observePresets(): Flow<List<WatermarkPreset>> =
        dao.observeAll().map { entities -> entities.map { it.toDomain() } }

    override suspend fun getPresetById(presetId: Long): WatermarkPreset? =
        dao.getById(presetId)?.toDomain()

    override suspend fun getDefaultPreset(): WatermarkPreset? =
        dao.getDefault()?.toDomain()

    override suspend fun savePreset(preset: WatermarkPreset): AppResult<Long> {
        val validated = WatermarkPresetValidator.validate(preset)
        return when (validated) {
            is AppResult.Failure -> validated
            is AppResult.Success -> {
                val id = dao.upsertMaintainingSingleDefault(validated.data.toEntity())
                AppResult.Success(id)
            }
        }
    }

    override suspend fun setDefaultPreset(presetId: Long, updatedAt: Long): AppResult<Unit> {
        val updated = dao.setDefaultPreset(presetId, updatedAt)
        return if (updated) {
            AppResult.Success(Unit)
        } else {
            AppResult.Failure(AppError.NotFound("找不到指定範本 (id=$presetId)"))
        }
    }

    override suspend fun deletePreset(presetId: Long, nowMillis: Long): AppResult<Unit> {
        val deleted = dao.deleteByIdMaintainingDefault(presetId, nowMillis)
        return if (deleted > 0) {
            AppResult.Success(Unit)
        } else {
            AppResult.Failure(AppError.NotFound("找不到指定範本 (id=$presetId)"))
        }
    }
}
