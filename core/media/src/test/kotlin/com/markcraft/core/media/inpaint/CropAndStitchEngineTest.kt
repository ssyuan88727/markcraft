package com.markcraft.core.media.inpaint

import android.graphics.Bitmap
import android.graphics.Color
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.geometry.PixelRect
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CropAndStitchEngineTest {

    @Test
    fun `groupMaskRois merges nearby rectangles and keeps distant ones separate`() {
        val r1 = PixelRect(10, 10, 50, 50)
        val r2 = PixelRect(60, 15, 100, 55) // within 24px of r1
        val r3 = PixelRect(400, 400, 450, 450) // far away

        val grouped = CropAndStitchEngine.groupMaskRois(listOf(r1, r2, r3), mergeDistancePx = 24)
        assertEquals(2, grouped.size)
        assertTrue(grouped.contains(PixelRect(10, 10, 100, 55)))
        assertTrue(grouped.contains(r3))
    }

    @Test
    fun `expandRoi enforces 20-30 percent padding, 32px minimum context, and image clamping`() {
        val imageSize = ImageSize(width = 1000, height = 1000)

        // Small stamp (20x10) should expand by at least MIN_CROP_PADDING_PX (32px)
        val tinyRoi = PixelRect(200, 200, 220, 210)
        val expandedTiny = CropAndStitchEngine.expandRoi(tinyRoi, imageSize)
        assertEquals(200 - BatchConstants.MIN_CROP_PADDING_PX, expandedTiny.left)
        assertEquals(200 - BatchConstants.MIN_CROP_PADDING_PX, expandedTiny.top)
        assertEquals(220 + BatchConstants.MIN_CROP_PADDING_PX, expandedTiny.right)
        assertEquals(210 + BatchConstants.MIN_CROP_PADDING_PX, expandedTiny.bottom)

        // Large ROI (400x200) at 25% -> padX = 100, padY = 50, clamped at edge 0
        val edgeRoi = PixelRect(10, 10, 410, 210)
        val expandedEdge = CropAndStitchEngine.expandRoi(edgeRoi, imageSize, paddingRatio = 0.25f)
        assertEquals(0, expandedEdge.left)
        assertEquals(0, expandedEdge.top)
        assertEquals(510, expandedEdge.right)
        assertEquals(260, expandedEdge.bottom)
    }

    @Test
    fun `buildFeatheredAlphaMap is 1 inside mask, smoothly decays in feather band, and 0 beyond`() {
        val w = 30
        val h = 30
        val mask = BooleanArray(w * h)
        for (y in 10 until 20) {
            for (x in 10 until 20) {
                mask[y * w + x] = true
            }
        }
        val radius = 6
        val alpha = CropAndStitchEngine.buildFeatheredAlphaMap(mask, w, h, featherRadiusPx = radius)

        // Strictly inside mask
        assertEquals(1f, alpha[15 * w + 15], 1e-5f)

        // 3 px outside right edge (x = 22, distance from x = 19 is 3) -> alpha = 1 - 3/6 = 0.5
        assertEquals(0.5f, alpha[15 * w + 22], 1e-4f)

        // Beyond feather radius (x = 0, distance = 10 >= 6) -> strictly 0.0
        assertEquals(0f, alpha[15 * w + 0], 1e-5f)
        assertEquals(0f, alpha[0], 1e-5f)
    }

    @Test
    fun `inpaintRegions replaces masked area and preserves 100 percent of unmasked pixels outside feather`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = CropAndStitchEngine(dispatcher)

            // Solid blue 120x120 original image
            val original = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.BLUE)
            }

            // Fake inpainter fills entire crop with solid RED
            val redInpainter = object : LocalInpainter {
                override suspend fun inpaint(cropBitmap: Bitmap, maskBitmap: Bitmap): AppResult<Bitmap> {
                    val result = Bitmap.createBitmap(
                        cropBitmap.width,
                        cropBitmap.height,
                        Bitmap.Config.ARGB_8888,
                    ).apply {
                        eraseColor(Color.RED)
                    }
                    return AppResult.Success(result)
                }
            }

            // Mask centered around [50, 50]..[70, 70]
            val maskRect = NormalizedRect(
                left = 50f / 120f,
                top = 50f / 120f,
                right = 70f / 120f,
                bottom = 70f / 120f,
            )

            val result = engine.inpaintRegions(
                originalBitmap = original,
                maskRects = listOf(maskRect),
                inpainter = redInpainter,
                config = CropAndStitchConfig(featherRadiusPx = 6),
            )

            assertTrue(result is AppResult.Success)
            val output = result.getOrNull()!!
            assertEquals(120, output.width)
            assertEquals(120, output.height)

            // Center of mask -> 100% RED
            assertEquals(Color.RED, output.getPixel(60, 60))

            // Far outside mask + 6px feather band -> 100% untouched BLUE
            assertEquals(Color.BLUE, output.getPixel(0, 0))
            assertEquals(Color.BLUE, output.getPixel(20, 20))
            assertEquals(Color.BLUE, output.getPixel(119, 119))

            // Inside feather band (3px outside mask at x=73, y=60) -> blended between RED and BLUE
            val blended = output.getPixel(73, 60)
            assertTrue(Color.red(blended) in 1..254)
            assertTrue(Color.blue(blended) in 1..254)

            original.recycle()
            output.recycle()
        }

    @Test
    fun `freehand L-shaped brush mask does not contaminate untouched pixels inside its bounding box`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = CropAndStitchEngine(dispatcher)

            // Solid blue 120x120 original image
            val original = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.BLUE)
            }

            // Paint an L-shaped freehand stroke:
            // Vertical arm: x in [20..30), y in [20..100)
            // Horizontal arm: x in [20..100), y in [90..100)
            // Bounding box is [20..100) x [20..100), leaving top-right quadrant [60..95) x [25..60) untouched!
            val freehandMask = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.TRANSPARENT)
                for (y in 20 until 100) {
                    for (x in 20 until 30) {
                        setPixel(x, y, Color.WHITE)
                    }
                }
                for (y in 90 until 100) {
                    for (x in 20 until 100) {
                        setPixel(x, y, Color.WHITE)
                    }
                }
            }

            val redInpainter = object : LocalInpainter {
                override suspend fun inpaint(cropBitmap: Bitmap, maskBitmap: Bitmap): AppResult<Bitmap> {
                    val result = Bitmap.createBitmap(
                        cropBitmap.width,
                        cropBitmap.height,
                        Bitmap.Config.ARGB_8888,
                    ).apply {
                        eraseColor(Color.RED)
                    }
                    return AppResult.Success(result)
                }
            }

            val result = engine.inpaintRegions(
                originalBitmap = original,
                maskRects = emptyList(),
                inpainter = redInpainter,
                config = CropAndStitchConfig(featherRadiusPx = 6),
                freehandMaskBitmap = freehandMask,
            )

            assertTrue(result is AppResult.Success)
            val output = result.getOrNull()!!

            // Painted stroke pixels become RED
            assertEquals(Color.RED, output.getPixel(25, 50))
            assertEquals(Color.RED, output.getPixel(70, 95))

            // Untouched pixels INSIDE the freehand bounding box (> 6px away from painted strokes)
            // MUST remain 100% BLUE
            assertEquals(Color.BLUE, output.getPixel(80, 40))
            assertEquals(Color.BLUE, output.getPixel(90, 30))
            assertEquals(Color.BLUE, output.getPixel(60, 50))

            original.recycle()
            freehandMask.recycle()
            output.recycle()
        }
}
