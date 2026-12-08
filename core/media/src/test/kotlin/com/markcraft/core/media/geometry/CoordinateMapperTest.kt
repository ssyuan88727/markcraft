package com.markcraft.core.media.geometry

import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.geometry.NormalizedPoint
import com.markcraft.core.common.geometry.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Test

class CoordinateMapperTest {

    @Test
    fun `letterboxed viewport maps screen to normalized and pixel accurately`() {
        // 2000x1000 landscape image inside 1000x1000 square viewport -> drawn at [0, 250]..[1000, 750]
        val mapper = CoordinateMapper(
            imageSize = ImageSize(width = 2000, height = 1000),
            viewport = ViewportTransform(viewportWidth = 1000f, viewportHeight = 1000f),
        )

        assertEquals(0f, mapper.baseFitRect.left, 1e-4f)
        assertEquals(250f, mapper.baseFitRect.top, 1e-4f)
        assertEquals(1000f, mapper.baseFitRect.right, 1e-4f)
        assertEquals(750f, mapper.baseFitRect.bottom, 1e-4f)

        // Screen center -> Normalized (0.5, 0.5) -> Pixel (1000, 500)
        val normCenter = mapper.screenToNormalized(ScreenPoint(500f, 500f))
        assertEquals(0.5f, normCenter.x, 1e-4f)
        assertEquals(0.5f, normCenter.y, 1e-4f)

        val pixelCenter = mapper.screenToPixel(ScreenPoint(500f, 500f))
        assertEquals(1000f, pixelCenter.x, 1e-3f)
        assertEquals(500f, pixelCenter.y, 1e-3f)

        // Touch in top letterbox area clamps to v = 0
        val clampedTop = mapper.screenToNormalized(ScreenPoint(500f, 50f), clamp = true)
        assertEquals(0.5f, clampedTop.x, 1e-4f)
        assertEquals(0f, clampedTop.y, 1e-4f)
    }

    @Test
    fun `zoom and pan round-trip between screen, normalized, and pixel spaces`() {
        val mapper = CoordinateMapper(
            imageSize = ImageSize(width = 4000, height = 3000),
            viewport = ViewportTransform(
                viewportWidth = 1080f,
                viewportHeight = 1920f,
                zoomScale = 2.5f,
                panOffsetX = -120f,
                panOffsetY = 85f,
            ),
        )

        val originalNorm = NormalizedPoint(0.75f, 0.25f)
        val screen = mapper.normalizedToScreen(originalNorm)
        val backToNorm = mapper.screenToNormalized(screen, clamp = false)
        assertEquals(originalNorm.x, backToNorm.x, 1e-4f)
        assertEquals(originalNorm.y, backToNorm.y, 1e-4f)

        val pixel = mapper.normalizedToPixel(originalNorm)
        assertEquals(3000f, pixel.x, 1e-3f)
        assertEquals(750f, pixel.y, 1e-3f)

        val backToScreen = mapper.pixelToScreen(pixel)
        assertEquals(screen.x, backToScreen.x, 1e-3f)
        assertEquals(screen.y, backToScreen.y, 1e-3f)
    }

    @Test
    fun `rect conversion maps normalized rect to pixel rect and back`() {
        val imageSize = ImageSize(width = 1000, height = 500)
        val normRect = NormalizedRect(0.1f, 0.2f, 0.5f, 0.8f)
        val pixelRect = CoordinateMapper.normalizedToPixel(normRect, imageSize)
        assertEquals(PixelRect(100, 100, 500, 400), pixelRect)

        val back = CoordinateMapper.pixelToNormalized(pixelRect, imageSize)
        assertEquals(0.1f, back.left, 1e-5f)
        assertEquals(0.2f, back.top, 1e-5f)
        assertEquals(0.5f, back.right, 1e-5f)
        assertEquals(0.8f, back.bottom, 1e-5f)
    }
}
