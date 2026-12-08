package com.markcraft.core.database.repository

import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.common.model.WatermarkHabitRule
import com.markcraft.core.database.dao.WatermarkHabitRuleDao
import com.markcraft.core.database.mapper.toDomain
import com.markcraft.core.database.mapper.toEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

interface HabitRepository {
    fun observeAllRules(): Flow<List<WatermarkHabitRule>>
    suspend fun getAllRules(): List<WatermarkHabitRule>
    suspend fun findRule(
        positionBucket: String,
        aspectRatioBucket: AspectRatioBucket,
        featureType: HabitFeatureType,
    ): WatermarkHabitRule?
    suspend fun upsertRule(rule: WatermarkHabitRule): Long
    suspend fun resetAllRules(): Int
}

@Singleton
class RoomHabitRepository @Inject constructor(
    private val dao: WatermarkHabitRuleDao,
) : HabitRepository {

    override fun observeAllRules(): Flow<List<WatermarkHabitRule>> =
        dao.observeAll().map { entities -> entities.map { it.toDomain() } }

    override suspend fun getAllRules(): List<WatermarkHabitRule> =
        dao.getAll().map { it.toDomain() }

    override suspend fun findRule(
        positionBucket: String,
        aspectRatioBucket: AspectRatioBucket,
        featureType: HabitFeatureType,
    ): WatermarkHabitRule? =
        dao.findByBucket(positionBucket, aspectRatioBucket, featureType)?.toDomain()

    override suspend fun upsertRule(rule: WatermarkHabitRule): Long =
        dao.upsertByUniqueKey(rule.toEntity())

    override suspend fun resetAllRules(): Int = dao.deleteAll()
}
