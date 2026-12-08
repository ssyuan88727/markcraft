package com.markcraft.core.common.model

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult

/**
 * Single Source of Truth (SSOT) for WatermarkPreset defaults, boundary limits,
 * validation rules, and built-in starter presets.
 */
object WatermarkPresetValidator {
    // Field limits
    const val MAX_NAME_LENGTH: Int = 60
    const val MAX_TEXT_LENGTH: Int = BatchConstants.MAX_WATERMARK_TEXT_LENGTH

    const val MIN_LINE_SPACING_MULTIPLIER: Float = 0.8f
    const val MAX_LINE_SPACING_MULTIPLIER: Float = 2.5f
    const val DEFAULT_LINE_SPACING_MULTIPLIER: Float = 1.2f

    const val MIN_OPACITY: Float = 0.05f
    const val MAX_OPACITY: Float = 1.0f
    const val DEFAULT_OPACITY: Float = 0.75f

    const val MIN_SHORT_EDGE_SCALE_RATIO: Float = 0.015f
    const val MAX_SHORT_EDGE_SCALE_RATIO: Float = 0.15f
    const val DEFAULT_SHORT_EDGE_SCALE_RATIO: Float = 0.045f

    const val MIN_MARGIN_RATIO: Float = 0.0f
    const val MAX_MARGIN_RATIO: Float = 0.20f
    const val DEFAULT_MARGIN_RATIO: Float = 0.03f

    const val MIN_ROTATION_DEGREES: Float = -180f
    const val MAX_ROTATION_DEGREES: Float = 180f
    const val DEFAULT_ROTATION_DEGREES: Float = 0f

    const val MIN_SHADOW_RADIUS_RATIO: Float = 0.0f
    const val MAX_SHADOW_RADIUS_RATIO: Float = 0.50f
    const val DEFAULT_SHADOW_RADIUS_RATIO: Float = 0.08f

    const val MIN_STROKE_WIDTH_RATIO: Float = 0.0f
    const val MAX_STROKE_WIDTH_RATIO: Float = 0.50f
    const val DEFAULT_STROKE_WIDTH_RATIO: Float = 0.06f

    // Defaults
    val DEFAULT_FONT_STYLE: WatermarkFontStyle = WatermarkFontStyle.SANS_NORMAL
    val DEFAULT_TEXT_ALIGNMENT: WatermarkTextAlignment = WatermarkTextAlignment.LEFT
    val DEFAULT_GRID_POSITION: WatermarkGridPosition = WatermarkGridPosition.BOTTOM_RIGHT

    const val DEFAULT_TEXT_COLOR_ARGB: Int = 0xFFFFFFFF.toInt()
    const val DEFAULT_SHADOW_ENABLED: Boolean = true
    const val DEFAULT_SHADOW_COLOR_ARGB: Int = 0x80000000.toInt()
    const val DEFAULT_STROKE_ENABLED: Boolean = false
    const val DEFAULT_STROKE_COLOR_ARGB: Int = 0xCC000000.toInt()

    /**
     * Validates all fields of [preset] against SPEC.md v1.1.0 constraints.
     */
    fun validate(preset: WatermarkPreset): AppResult<WatermarkPreset> {
        val trimmedName = preset.name.trim()
        if (trimmedName.isEmpty()) {
            return invalid("name", "範本名稱不可為空白")
        }
        if (trimmedName.length > MAX_NAME_LENGTH) {
            return invalid("name", "範本名稱不可超過 $MAX_NAME_LENGTH 字元")
        }
        if (preset.textContent.isBlank()) {
            return invalid("textContent", "浮水印文字內容不可為空白")
        }
        if (preset.textContent.length > MAX_TEXT_LENGTH) {
            return invalid("textContent", "浮水印文字內容不可超過 $MAX_TEXT_LENGTH 字元")
        }
        if (!preset.lineSpacingMultiplier.isFinite() ||
            preset.lineSpacingMultiplier !in MIN_LINE_SPACING_MULTIPLIER..MAX_LINE_SPACING_MULTIPLIER
        ) {
            return invalid(
                "lineSpacingMultiplier",
                "行距倍率須介於 $MIN_LINE_SPACING_MULTIPLIER 與 $MAX_LINE_SPACING_MULTIPLIER 之間",
            )
        }
        if (!preset.opacity.isFinite() || preset.opacity !in MIN_OPACITY..MAX_OPACITY) {
            return invalid("opacity", "透明度須介於 $MIN_OPACITY 與 $MAX_OPACITY 之間")
        }
        if (!preset.shortEdgeScaleRatio.isFinite() ||
            preset.shortEdgeScaleRatio !in MIN_SHORT_EDGE_SCALE_RATIO..MAX_SHORT_EDGE_SCALE_RATIO
        ) {
            return invalid(
                "shortEdgeScaleRatio",
                "字體短邊比例須介於 $MIN_SHORT_EDGE_SCALE_RATIO 與 $MAX_SHORT_EDGE_SCALE_RATIO 之間",
            )
        }
        if (!preset.marginRatio.isFinite() || preset.marginRatio !in MIN_MARGIN_RATIO..MAX_MARGIN_RATIO) {
            return invalid("marginRatio", "邊距比例須介於 $MIN_MARGIN_RATIO 與 $MAX_MARGIN_RATIO 之間")
        }
        if (!preset.rotationDegrees.isFinite() ||
            preset.rotationDegrees !in MIN_ROTATION_DEGREES..MAX_ROTATION_DEGREES
        ) {
            return invalid(
                "rotationDegrees",
                "旋轉角度須介於 $MIN_ROTATION_DEGREES° 與 $MAX_ROTATION_DEGREES° 之間",
            )
        }
        if (!preset.shadowRadiusRatio.isFinite() ||
            preset.shadowRadiusRatio !in MIN_SHADOW_RADIUS_RATIO..MAX_SHADOW_RADIUS_RATIO
        ) {
            return invalid(
                "shadowRadiusRatio",
                "陰影半徑比例須介於 $MIN_SHADOW_RADIUS_RATIO 與 $MAX_SHADOW_RADIUS_RATIO 之間",
            )
        }
        if (!preset.strokeWidthRatio.isFinite() ||
            preset.strokeWidthRatio !in MIN_STROKE_WIDTH_RATIO..MAX_STROKE_WIDTH_RATIO
        ) {
            return invalid(
                "strokeWidthRatio",
                "描邊寬度比例須介於 $MIN_STROKE_WIDTH_RATIO 與 $MAX_STROKE_WIDTH_RATIO 之間",
            )
        }
        return AppResult.Success(preset.copy(name = trimmedName))
    }

    /**
     * Clamps numeric fields of [preset] into valid ranges for safe live preview rendering.
     */
    fun sanitize(preset: WatermarkPreset): WatermarkPreset = preset.copy(
        name = preset.name.trim().take(MAX_NAME_LENGTH),
        textContent = preset.textContent.take(MAX_TEXT_LENGTH),
        lineSpacingMultiplier = preset.lineSpacingMultiplier
            .finiteOr(DEFAULT_LINE_SPACING_MULTIPLIER)
            .coerceIn(MIN_LINE_SPACING_MULTIPLIER, MAX_LINE_SPACING_MULTIPLIER),
        opacity = preset.opacity
            .finiteOr(DEFAULT_OPACITY)
            .coerceIn(MIN_OPACITY, MAX_OPACITY),
        shortEdgeScaleRatio = preset.shortEdgeScaleRatio
            .finiteOr(DEFAULT_SHORT_EDGE_SCALE_RATIO)
            .coerceIn(MIN_SHORT_EDGE_SCALE_RATIO, MAX_SHORT_EDGE_SCALE_RATIO),
        marginRatio = preset.marginRatio
            .finiteOr(DEFAULT_MARGIN_RATIO)
            .coerceIn(MIN_MARGIN_RATIO, MAX_MARGIN_RATIO),
        rotationDegrees = preset.rotationDegrees
            .finiteOr(DEFAULT_ROTATION_DEGREES)
            .coerceIn(MIN_ROTATION_DEGREES, MAX_ROTATION_DEGREES),
        shadowRadiusRatio = preset.shadowRadiusRatio
            .finiteOr(DEFAULT_SHADOW_RADIUS_RATIO)
            .coerceIn(MIN_SHADOW_RADIUS_RATIO, MAX_SHADOW_RADIUS_RATIO),
        strokeWidthRatio = preset.strokeWidthRatio
            .finiteOr(DEFAULT_STROKE_WIDTH_RATIO)
            .coerceIn(MIN_STROKE_WIDTH_RATIO, MAX_STROKE_WIDTH_RATIO),
    )

    /**
     * Built-in starter presets seeded on first app database creation (SPEC.md 3.2.3).
     */
    fun builtInPresets(nowMillis: Long): List<WatermarkPreset> = listOf(
        WatermarkPreset(
            name = "簡約白字微陰影（右下）",
            textContent = "@MarkCraft",
            fontStyle = WatermarkFontStyle.SANS_NORMAL,
            lineSpacingMultiplier = DEFAULT_LINE_SPACING_MULTIPLIER,
            textAlignment = WatermarkTextAlignment.RIGHT,
            textColorArgb = DEFAULT_TEXT_COLOR_ARGB,
            opacity = 0.80f,
            gridPosition = WatermarkGridPosition.BOTTOM_RIGHT,
            shortEdgeScaleRatio = 0.045f,
            marginRatio = 0.03f,
            rotationDegrees = 0f,
            shadowEnabled = true,
            shadowColorArgb = DEFAULT_SHADOW_COLOR_ARGB,
            shadowRadiusRatio = DEFAULT_SHADOW_RADIUS_RATIO,
            strokeEnabled = false,
            strokeColorArgb = DEFAULT_STROKE_COLOR_ARGB,
            strokeWidthRatio = DEFAULT_STROKE_WIDTH_RATIO,
            isDefault = true,
            updatedAt = nowMillis,
        ),
        WatermarkPreset(
            name = "置中防盜斜紋",
            textContent = "CONFIDENTIAL\n僅供參考請勿轉載",
            fontStyle = WatermarkFontStyle.SANS_BOLD,
            lineSpacingMultiplier = 1.3f,
            textAlignment = WatermarkTextAlignment.CENTER,
            textColorArgb = DEFAULT_TEXT_COLOR_ARGB,
            opacity = 0.40f,
            gridPosition = WatermarkGridPosition.CENTER,
            shortEdgeScaleRatio = 0.065f,
            marginRatio = 0.04f,
            rotationDegrees = -30f,
            shadowEnabled = true,
            shadowColorArgb = DEFAULT_SHADOW_COLOR_ARGB,
            shadowRadiusRatio = DEFAULT_SHADOW_RADIUS_RATIO,
            strokeEnabled = true,
            strokeColorArgb = DEFAULT_STROKE_COLOR_ARGB,
            strokeWidthRatio = 0.04f,
            isDefault = false,
            updatedAt = nowMillis,
        ),
        WatermarkPreset(
            name = "攝影簽名（左下襯線）",
            textContent = "Photo by MarkCraft",
            fontStyle = WatermarkFontStyle.SERIF_BOLD,
            lineSpacingMultiplier = DEFAULT_LINE_SPACING_MULTIPLIER,
            textAlignment = WatermarkTextAlignment.LEFT,
            textColorArgb = DEFAULT_TEXT_COLOR_ARGB,
            opacity = 0.85f,
            gridPosition = WatermarkGridPosition.BOTTOM_LEFT,
            shortEdgeScaleRatio = 0.04f,
            marginRatio = 0.035f,
            rotationDegrees = 0f,
            shadowEnabled = true,
            shadowColorArgb = DEFAULT_SHADOW_COLOR_ARGB,
            shadowRadiusRatio = 0.10f,
            strokeEnabled = false,
            strokeColorArgb = DEFAULT_STROKE_COLOR_ARGB,
            strokeWidthRatio = DEFAULT_STROKE_WIDTH_RATIO,
            isDefault = false,
            updatedAt = nowMillis,
        ),
    )

    private fun invalid(field: String, message: String): AppResult.Failure =
        AppResult.Failure(AppError.InvalidInput(message = message, field = field))

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback
}
