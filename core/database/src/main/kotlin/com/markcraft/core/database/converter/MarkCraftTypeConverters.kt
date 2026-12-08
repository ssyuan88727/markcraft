package com.markcraft.core.database.converter

import androidx.room.TypeConverter
import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.common.model.WatermarkFontStyle
import com.markcraft.core.common.model.WatermarkGridPosition
import com.markcraft.core.common.model.WatermarkTextAlignment

class MarkCraftTypeConverters {

    @TypeConverter
    fun fromAspectRatioBucket(value: AspectRatioBucket): String = value.name

    @TypeConverter
    fun toAspectRatioBucket(value: String): AspectRatioBucket = AspectRatioBucket.valueOf(value)

    @TypeConverter
    fun fromHabitFeatureType(value: HabitFeatureType): String = value.name

    @TypeConverter
    fun toHabitFeatureType(value: String): HabitFeatureType = HabitFeatureType.valueOf(value)

    @TypeConverter
    fun fromWatermarkFontStyle(value: WatermarkFontStyle): String = value.name

    @TypeConverter
    fun toWatermarkFontStyle(value: String): WatermarkFontStyle = WatermarkFontStyle.valueOf(value)

    @TypeConverter
    fun fromWatermarkTextAlignment(value: WatermarkTextAlignment): String = value.name

    @TypeConverter
    fun toWatermarkTextAlignment(value: String): WatermarkTextAlignment =
        WatermarkTextAlignment.valueOf(value)

    @TypeConverter
    fun fromWatermarkGridPosition(value: WatermarkGridPosition): String = value.name

    @TypeConverter
    fun toWatermarkGridPosition(value: String): WatermarkGridPosition =
        WatermarkGridPosition.valueOf(value)

    @TypeConverter
    fun fromBatchJobType(value: BatchJobType): String = value.name

    @TypeConverter
    fun toBatchJobType(value: String): BatchJobType = BatchJobType.valueOf(value)

    @TypeConverter
    fun fromBatchJobStatus(value: BatchJobStatus): String = value.name

    @TypeConverter
    fun toBatchJobStatus(value: String): BatchJobStatus = BatchJobStatus.valueOf(value)

    @TypeConverter
    fun fromBatchItemStatus(value: BatchItemStatus): String = value.name

    @TypeConverter
    fun toBatchItemStatus(value: String): BatchItemStatus = BatchItemStatus.valueOf(value)
}
