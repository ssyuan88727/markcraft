package com.markcraft.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.markcraft.core.common.model.WatermarkFontStyle
import com.markcraft.core.common.model.WatermarkGridPosition
import com.markcraft.core.common.model.WatermarkTextAlignment

/**
 * Shared table and column constants for `watermark_presets` (SSOT for Entity & PresetSeedCallback).
 */
object WatermarkPresetTable {
    const val TABLE_NAME: String = "watermark_presets"
    const val COL_PRESET_ID: String = "preset_id"
    const val COL_NAME: String = "name"
    const val COL_TEXT_CONTENT: String = "text_content"
    const val COL_FONT_STYLE: String = "font_style"
    const val COL_LINE_SPACING_MULTIPLIER: String = "line_spacing_multiplier"
    const val COL_TEXT_ALIGNMENT: String = "text_alignment"
    const val COL_TEXT_COLOR_ARGB: String = "text_color_argb"
    const val COL_OPACITY: String = "opacity"
    const val COL_GRID_POSITION: String = "grid_position"
    const val COL_SHORT_EDGE_SCALE_RATIO: String = "short_edge_scale_ratio"
    const val COL_MARGIN_RATIO: String = "margin_ratio"
    const val COL_ROTATION_DEGREES: String = "rotation_degrees"
    const val COL_SHADOW_ENABLED: String = "shadow_enabled"
    const val COL_SHADOW_COLOR_ARGB: String = "shadow_color_argb"
    const val COL_SHADOW_RADIUS_RATIO: String = "shadow_radius_ratio"
    const val COL_STROKE_ENABLED: String = "stroke_enabled"
    const val COL_STROKE_COLOR_ARGB: String = "stroke_color_argb"
    const val COL_STROKE_WIDTH_RATIO: String = "stroke_width_ratio"
    const val COL_IS_DEFAULT: String = "is_default"
    const val COL_UPDATED_AT: String = "updated_at"
}

@Entity(tableName = WatermarkPresetTable.TABLE_NAME)
data class WatermarkPresetEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = WatermarkPresetTable.COL_PRESET_ID)
    val presetId: Long = 0L,
    @ColumnInfo(name = WatermarkPresetTable.COL_NAME)
    val name: String,
    @ColumnInfo(name = WatermarkPresetTable.COL_TEXT_CONTENT)
    val textContent: String,
    @ColumnInfo(name = WatermarkPresetTable.COL_FONT_STYLE, defaultValue = "'SANS_NORMAL'")
    val fontStyle: WatermarkFontStyle,
    @ColumnInfo(name = WatermarkPresetTable.COL_LINE_SPACING_MULTIPLIER, defaultValue = "1.2")
    val lineSpacingMultiplier: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_TEXT_ALIGNMENT, defaultValue = "'LEFT'")
    val textAlignment: WatermarkTextAlignment,
    @ColumnInfo(name = WatermarkPresetTable.COL_TEXT_COLOR_ARGB)
    val textColorArgb: Int,
    @ColumnInfo(name = WatermarkPresetTable.COL_OPACITY, defaultValue = "0.75")
    val opacity: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_GRID_POSITION, defaultValue = "'BOTTOM_RIGHT'")
    val gridPosition: WatermarkGridPosition,
    @ColumnInfo(name = WatermarkPresetTable.COL_SHORT_EDGE_SCALE_RATIO, defaultValue = "0.045")
    val shortEdgeScaleRatio: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_MARGIN_RATIO, defaultValue = "0.03")
    val marginRatio: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_ROTATION_DEGREES, defaultValue = "0.0")
    val rotationDegrees: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_SHADOW_ENABLED, defaultValue = "1")
    val shadowEnabled: Boolean,
    @ColumnInfo(name = WatermarkPresetTable.COL_SHADOW_COLOR_ARGB)
    val shadowColorArgb: Int,
    @ColumnInfo(name = WatermarkPresetTable.COL_SHADOW_RADIUS_RATIO, defaultValue = "0.08")
    val shadowRadiusRatio: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_STROKE_ENABLED, defaultValue = "0")
    val strokeEnabled: Boolean,
    @ColumnInfo(name = WatermarkPresetTable.COL_STROKE_COLOR_ARGB)
    val strokeColorArgb: Int,
    @ColumnInfo(name = WatermarkPresetTable.COL_STROKE_WIDTH_RATIO, defaultValue = "0.06")
    val strokeWidthRatio: Float,
    @ColumnInfo(name = WatermarkPresetTable.COL_IS_DEFAULT, defaultValue = "0")
    val isDefault: Boolean,
    @ColumnInfo(name = WatermarkPresetTable.COL_UPDATED_AT)
    val updatedAt: Long,
)
