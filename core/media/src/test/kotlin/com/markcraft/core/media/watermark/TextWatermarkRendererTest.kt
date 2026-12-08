package com.markcraft.core.media.watermark

import android.graphics.Bitmap
import android.graphics.Color
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.model.WatermarkFontStyle
import com.markcraft.core.common.model.WatermarkGridPosition
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkTextAlignment
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextWatermarkRendererTest {

    @Test
    fun `computeTypographyMetrics shrinks font and shadow-stroke proportionally on 80 percent width overflow`() {
        val imageSize = ImageSize(width = 1000, height = 1000)
        val preset = WatermarkPreset(
            name = "Overflow Test",
            textContent = "A very long watermark line exceeding eighty percent width",
            shortEdgeScaleRatio = 0.10f, // initial font = 100px
            shadowEnabled = true,
            shadowRadiusRatio = 0.08f,
            strokeEnabled = true,
            strokeWidthRatio = 0.06f,
        )

        // Synthetic measure: width = line.length * fontSize * 0.6
        val metrics = TextWatermarkRenderer.computeTypographyMetrics(
            imageSize = imageSize,
            preset = preset,
            measureLineWidth = { line, fontSize -> line.length * fontSize * 0.6f },
        )

        assertTrue(metrics.wasWidthClamped)
        assertTrue(metrics.finalFontSizePx < metrics.initialFontSizePx)
        assertTrue(metrics.layoutWidthPx <= (imageSize.width * BatchConstants.TEXT_MAX_WIDTH_RATIO).toInt())
        // Shadow & stroke rescaled proportionally to finalFontSizePx
        assertEquals(metrics.finalFontSizePx * preset.shadowRadiusRatio, metrics.shadowRadiusPx, 1e-4f)
        assertEquals(metrics.finalFontSizePx * preset.strokeWidthRatio, metrics.strokeWidthPx, 1e-4f)
    }

    @Test
    fun `EC-06 extreme narrow screenshot respects MIN_READABLE_TEXT_SIZE_PX floor`() {
        val narrowScreenshot = ImageSize(width = 120, height = 2400)
        val preset = WatermarkPreset(
            name = "Long Screenshot",
            textContent = "VeryLongContinuousWatermarkStringWithoutSpacesForNarrowScreenshotTest",
            shortEdgeScaleRatio = 0.10f,
        )

        val metrics = TextWatermarkRenderer.computeTypographyMetrics(
            imageSize = narrowScreenshot,
            preset = preset,
            measureLineWidth = { line, fontSize -> line.length * fontSize * 0.6f },
        )

        assertTrue(metrics.wasWidthClamped)
        assertEquals(BatchConstants.MIN_READABLE_TEXT_SIZE_PX, metrics.finalFontSizePx, 1e-4f)
        assertTrue(metrics.layoutWidthPx <= (narrowScreenshot.width * BatchConstants.TEXT_MAX_WIDTH_RATIO).toInt())
    }

    @Test
    fun `computePlacement keeps rotated AABB inside safe margin bounds`() {
        val imageSize = ImageSize(width = 1000, height = 800)
        val marginPx = 30f
        val placement = TextWatermarkRenderer.computePlacement(
            imageSize = imageSize,
            boxWidth = 200f,
            boxHeight = 60f,
            marginPx = marginPx,
            gridPosition = WatermarkGridPosition.BOTTOM_RIGHT,
            rotationDegrees = -45f,
        )

        val aabb = placement.rotatedAabb()
        assertTrue("left ${aabb[0]} >= $marginPx", aabb[0] >= marginPx - 0.5f)
        assertTrue("top ${aabb[1]} >= $marginPx", aabb[1] >= marginPx - 0.5f)
        assertTrue("right ${aabb[2]} <= ${imageSize.width - marginPx}", aabb[2] <= imageSize.width - marginPx + 0.5f)
        assertTrue("bottom ${aabb[3]} <= ${imageSize.height - marginPx}", aabb[3] <= imageSize.height - marginPx + 0.5f)
    }

    @Test
    fun `render produces full-resolution bitmap without mutating source`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val renderer = TextWatermarkRenderer(dispatcher)

        val source = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.DKGRAY)
        }
        val preset = WatermarkPreset(
            name = "Full Render",
            textContent = "MarkCraft\nLine 2",
            fontStyle = WatermarkFontStyle.SERIF_BOLD,
            lineSpacingMultiplier = 1.4f,
            textAlignment = WatermarkTextAlignment.CENTER,
            gridPosition = WatermarkGridPosition.CENTER,
            rotationDegrees = -15f,
            shadowEnabled = true,
            strokeEnabled = true,
        )

        val result = renderer.render(source, preset)
        assertTrue(result is AppResult.Success)
        val output = result.getOrNull()!!
        assertEquals(400, output.width)
        assertEquals(300, output.height)
        assertFalse(source.isRecycled)

        source.recycle()
        output.recycle()
    }

    @Test
    fun `render with shadow enabled preserves target opacity without double-blending inflation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val renderer = TextWatermarkRenderer(dispatcher)

            val transparentBg = Bitmap.createBitmap(300, 150, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.TRANSPARENT)
            }
            val targetOpacity = 0.50f
            val preset = WatermarkPreset(
                name = "Half Opacity Shadow",
                textContent = "WATERMARK",
                textColorArgb = Color.WHITE,
                opacity = targetOpacity,
                gridPosition = WatermarkGridPosition.CENTER,
                shortEdgeScaleRatio = 0.15f,
                shadowEnabled = true,
                shadowColorArgb = 0x80000000.toInt(),
                strokeEnabled = false,
            )

            val result = renderer.render(transparentBg, preset)
            assertTrue(result is AppResult.Success)
            val output = result.getOrNull()!!

            val pixels = IntArray(output.width * output.height)
            output.getPixels(pixels, 0, output.width, 0, 0, output.width, output.height)
            val maxAlpha = pixels.maxOf { Color.alpha(it) }

            // Expected max alpha around 0.5 * 255 = 128; if double-blended it would inflate to ~191
            assertTrue("Expected maxAlpha <= 145 without double-blending, got $maxAlpha", maxAlpha <= 145)

            transparentBg.recycle()
            output.recycle()
        }

    @Test
    fun `EC-06 render succeeds on extreme narrow vertical screenshot with 120-char multiline rotated text`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val renderer = TextWatermarkRenderer(dispatcher)

            val narrowScreenshot = Bitmap.createBitmap(120, 1200, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
            }
            val longMultiline = buildString {
                append("MarkCraftVeryLongWatermarkLineOne1234567890\n")
                append("SecondLineAlsoExceedingEightyPercentWidth\n")
                append("ThirdLineForSafeAutoShrinkTest")
            }.take(BatchConstants.MAX_WATERMARK_TEXT_LENGTH)

            val preset = WatermarkPreset(
                name = "EC-06 Narrow Render",
                textContent = longMultiline,
                shortEdgeScaleRatio = 0.15f,
                lineSpacingMultiplier = 1.6f,
                rotationDegrees = -30f,
                gridPosition = WatermarkGridPosition.BOTTOM_RIGHT,
                shadowEnabled = true,
                strokeEnabled = true,
            )

            val result = renderer.render(narrowScreenshot, preset)
            assertTrue("Expected render success, got $result", result is AppResult.Success)
            val output = result.getOrNull()!!
            assertEquals(120, output.width)
            assertEquals(1200, output.height)

            narrowScreenshot.recycle()
            output.recycle()
        }
}
