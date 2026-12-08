package com.markcraft.core.common.model

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkPresetValidatorTest {

    private fun validPreset() = WatermarkPreset(
        name = "Test Preset",
        textContent = "Sample\nWatermark",
    )

    @Test
    fun `default preset passes validation`() {
        val result = WatermarkPresetValidator.validate(validPreset())
        assertTrue(result is AppResult.Success)
    }

    @Test
    fun `all built-in presets pass validation and exactly one is default`() {
        val presets = WatermarkPresetValidator.builtInPresets(nowMillis = 1_000L)
        assertTrue(presets.size in 2..3)
        assertEquals(1, presets.count { it.isDefault })
        presets.forEach { preset ->
            assertTrue(
                "Built-in preset '${preset.name}' must be valid",
                WatermarkPresetValidator.validate(preset).isSuccess,
            )
        }
    }

    @Test
    fun `blank name fails validation`() {
        val result = WatermarkPresetValidator.validate(validPreset().copy(name = "   "))
        assertTrue(result is AppResult.Failure)
        val error = (result as AppResult.Failure).error as AppError.InvalidInput
        assertEquals("name", error.field)
    }

    @Test
    fun `text exceeding max length fails validation`() {
        val longText = "a".repeat(BatchConstants.MAX_WATERMARK_TEXT_LENGTH + 1)
        val result = WatermarkPresetValidator.validate(validPreset().copy(textContent = longText))
        assertTrue(result is AppResult.Failure)
        val error = (result as AppResult.Failure).error as AppError.InvalidInput
        assertEquals("textContent", error.field)
    }

    @Test
    fun `out of range numeric fields fail validation`() {
        val invalidCases = listOf(
            "lineSpacingMultiplier" to validPreset().copy(lineSpacingMultiplier = 0.5f),
            "lineSpacingMultiplier" to validPreset().copy(lineSpacingMultiplier = 3.0f),
            "opacity" to validPreset().copy(opacity = 0.01f),
            "opacity" to validPreset().copy(opacity = 1.2f),
            "shortEdgeScaleRatio" to validPreset().copy(shortEdgeScaleRatio = 0.01f),
            "shortEdgeScaleRatio" to validPreset().copy(shortEdgeScaleRatio = 0.25f),
            "marginRatio" to validPreset().copy(marginRatio = -0.01f),
            "marginRatio" to validPreset().copy(marginRatio = 0.25f),
            "rotationDegrees" to validPreset().copy(rotationDegrees = -181f),
            "rotationDegrees" to validPreset().copy(rotationDegrees = 181f),
            "shadowRadiusRatio" to validPreset().copy(shadowRadiusRatio = -0.1f),
            "strokeWidthRatio" to validPreset().copy(strokeWidthRatio = Float.NaN),
        )

        invalidCases.forEach { (expectedField, preset) ->
            val result = WatermarkPresetValidator.validate(preset)
            assertTrue("Expected failure for $expectedField", result is AppResult.Failure)
            val error = (result as AppResult.Failure).error as AppError.InvalidInput
            assertEquals(expectedField, error.field)
        }
    }

    @Test
    fun `sanitize clamps extreme numeric values into valid range`() {
        val dirty = validPreset().copy(
            lineSpacingMultiplier = 10f,
            opacity = 0f,
            shortEdgeScaleRatio = 5f,
            marginRatio = -1f,
            rotationDegrees = 360f,
            shadowRadiusRatio = Float.POSITIVE_INFINITY,
            strokeWidthRatio = Float.NaN,
        )
        val sanitized = WatermarkPresetValidator.sanitize(dirty)
        assertTrue(WatermarkPresetValidator.validate(sanitized).isSuccess)
        assertEquals(WatermarkPresetValidator.MAX_LINE_SPACING_MULTIPLIER, sanitized.lineSpacingMultiplier)
        assertEquals(WatermarkPresetValidator.MIN_OPACITY, sanitized.opacity)
        assertEquals(WatermarkPresetValidator.MAX_SHORT_EDGE_SCALE_RATIO, sanitized.shortEdgeScaleRatio)
        assertEquals(WatermarkPresetValidator.MIN_MARGIN_RATIO, sanitized.marginRatio)
        assertEquals(WatermarkPresetValidator.MAX_ROTATION_DEGREES, sanitized.rotationDegrees)
    }
}
