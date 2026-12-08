package com.markcraft.core.database.mapper

import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.WatermarkHabitRule
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.database.entity.BatchJobEntity
import com.markcraft.core.database.entity.BatchJobItemEntity
import com.markcraft.core.database.entity.WatermarkHabitRuleEntity
import com.markcraft.core.database.entity.WatermarkPresetEntity

fun WatermarkHabitRuleEntity.toDomain(): WatermarkHabitRule = WatermarkHabitRule(
    ruleId = ruleId,
    positionBucket = positionBucket,
    aspectRatioBucket = aspectRatioBucket,
    featureType = featureType,
    normCenterX = normCenterX,
    normCenterY = normCenterY,
    normWidth = normWidth,
    normHeight = normHeight,
    confirmCount = confirmCount,
    rejectCount = rejectCount,
    lastTriggeredAt = lastTriggeredAt,
    createdAt = createdAt,
)

fun WatermarkHabitRule.toEntity(): WatermarkHabitRuleEntity = WatermarkHabitRuleEntity(
    ruleId = ruleId,
    positionBucket = positionBucket,
    aspectRatioBucket = aspectRatioBucket,
    featureType = featureType,
    normCenterX = normCenterX,
    normCenterY = normCenterY,
    normWidth = normWidth,
    normHeight = normHeight,
    confirmCount = confirmCount,
    rejectCount = rejectCount,
    lastTriggeredAt = lastTriggeredAt,
    createdAt = createdAt,
)

fun WatermarkPresetEntity.toDomain(): WatermarkPreset = WatermarkPreset(
    presetId = presetId,
    name = name,
    textContent = textContent,
    fontStyle = fontStyle,
    lineSpacingMultiplier = lineSpacingMultiplier,
    textAlignment = textAlignment,
    textColorArgb = textColorArgb,
    opacity = opacity,
    gridPosition = gridPosition,
    shortEdgeScaleRatio = shortEdgeScaleRatio,
    marginRatio = marginRatio,
    rotationDegrees = rotationDegrees,
    shadowEnabled = shadowEnabled,
    shadowColorArgb = shadowColorArgb,
    shadowRadiusRatio = shadowRadiusRatio,
    strokeEnabled = strokeEnabled,
    strokeColorArgb = strokeColorArgb,
    strokeWidthRatio = strokeWidthRatio,
    isDefault = isDefault,
    updatedAt = updatedAt,
)

fun WatermarkPreset.toEntity(): WatermarkPresetEntity = WatermarkPresetEntity(
    presetId = presetId,
    name = name,
    textContent = textContent,
    fontStyle = fontStyle,
    lineSpacingMultiplier = lineSpacingMultiplier,
    textAlignment = textAlignment,
    textColorArgb = textColorArgb,
    opacity = opacity,
    gridPosition = gridPosition,
    shortEdgeScaleRatio = shortEdgeScaleRatio,
    marginRatio = marginRatio,
    rotationDegrees = rotationDegrees,
    shadowEnabled = shadowEnabled,
    shadowColorArgb = shadowColorArgb,
    shadowRadiusRatio = shadowRadiusRatio,
    strokeEnabled = strokeEnabled,
    strokeColorArgb = strokeColorArgb,
    strokeWidthRatio = strokeWidthRatio,
    isDefault = isDefault,
    updatedAt = updatedAt,
)

fun BatchJobEntity.toDomain(): BatchJob = BatchJob(
    jobId = jobId,
    jobType = jobType,
    status = status,
    totalCount = totalCount,
    completedCount = completedCount,
    failedCount = failedCount,
    createdAt = createdAt,
    finishedAt = finishedAt,
)

fun BatchJob.toEntity(): BatchJobEntity = BatchJobEntity(
    jobId = jobId,
    jobType = jobType,
    status = status,
    totalCount = totalCount,
    completedCount = completedCount,
    failedCount = failedCount,
    createdAt = createdAt,
    finishedAt = finishedAt,
)

fun BatchJobItemEntity.toDomain(): BatchJobItem = BatchJobItem(
    itemId = itemId,
    jobId = jobId,
    sourceUri = sourceUri,
    stagingPath = stagingPath,
    outputUri = outputUri,
    displayName = displayName,
    status = status,
    errorCode = errorCode,
    errorMessage = errorMessage,
    sequenceIndex = sequenceIndex,
)

fun BatchJobItem.toEntity(): BatchJobItemEntity = BatchJobItemEntity(
    itemId = itemId,
    jobId = jobId,
    sourceUri = sourceUri,
    stagingPath = stagingPath,
    outputUri = outputUri,
    displayName = displayName,
    status = status,
    errorCode = errorCode,
    errorMessage = errorMessage,
    sequenceIndex = sequenceIndex,
)
