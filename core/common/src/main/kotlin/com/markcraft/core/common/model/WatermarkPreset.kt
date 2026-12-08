package com.markcraft.core.common.model

/**
 * 3x3 anchor grid positions for text watermark placement.
 */
enum class WatermarkGridPosition {
    TOP_LEFT,
    TOP_CENTER,
    TOP_RIGHT,
    MIDDLE_LEFT,
    CENTER,
    MIDDLE_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_CENTER,
    BOTTOM_RIGHT;

    /**
     * Suggested default multi-line text alignment based on grid column.
     */
    fun suggestedTextAlignment(): WatermarkTextAlignment = when (this) {
        TOP_LEFT, MIDDLE_LEFT, BOTTOM_LEFT -> WatermarkTextAlignment.LEFT
        TOP_CENTER, CENTER, BOTTOM_CENTER -> WatermarkTextAlignment.CENTER
        TOP_RIGHT, MIDDLE_RIGHT, BOTTOM_RIGHT -> WatermarkTextAlignment.RIGHT
    }
}

/**
 * Supported typography styles for text watermarks.
 */
enum class WatermarkFontStyle {
    SANS_NORMAL,
    SANS_BOLD,
    SANS_ITALIC,
    SERIF_NORMAL,
    SERIF_BOLD,
    MONOSPACE,
}

/**
 * Multi-line text alignment for text watermarks.
 */
enum class WatermarkTextAlignment {
    LEFT,
    CENTER,
    RIGHT,
}

/**
 * Single Source of Truth (SSOT) domain model for text watermark presets.
 * Shared across UI forms, Room mappers, and the :core:media text renderer.
 */
data class WatermarkPreset(
    val presetId: Long = 0L,
    val name: String,
    val textContent: String,
    val fontStyle: WatermarkFontStyle = WatermarkPresetValidator.DEFAULT_FONT_STYLE,
    val lineSpacingMultiplier: Float = WatermarkPresetValidator.DEFAULT_LINE_SPACING_MULTIPLIER,
    val textAlignment: WatermarkTextAlignment = WatermarkPresetValidator.DEFAULT_TEXT_ALIGNMENT,
    val textColorArgb: Int = WatermarkPresetValidator.DEFAULT_TEXT_COLOR_ARGB,
    val opacity: Float = WatermarkPresetValidator.DEFAULT_OPACITY,
    val gridPosition: WatermarkGridPosition = WatermarkPresetValidator.DEFAULT_GRID_POSITION,
    val shortEdgeScaleRatio: Float = WatermarkPresetValidator.DEFAULT_SHORT_EDGE_SCALE_RATIO,
    val marginRatio: Float = WatermarkPresetValidator.DEFAULT_MARGIN_RATIO,
    val rotationDegrees: Float = WatermarkPresetValidator.DEFAULT_ROTATION_DEGREES,
    val shadowEnabled: Boolean = WatermarkPresetValidator.DEFAULT_SHADOW_ENABLED,
    val shadowColorArgb: Int = WatermarkPresetValidator.DEFAULT_SHADOW_COLOR_ARGB,
    val shadowRadiusRatio: Float = WatermarkPresetValidator.DEFAULT_SHADOW_RADIUS_RATIO,
    val strokeEnabled: Boolean = WatermarkPresetValidator.DEFAULT_STROKE_ENABLED,
    val strokeColorArgb: Int = WatermarkPresetValidator.DEFAULT_STROKE_COLOR_ARGB,
    val strokeWidthRatio: Float = WatermarkPresetValidator.DEFAULT_STROKE_WIDTH_RATIO,
    val isDefault: Boolean = false,
    val updatedAt: Long = 0L,
)
