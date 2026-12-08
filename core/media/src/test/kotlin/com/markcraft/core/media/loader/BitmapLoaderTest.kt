package com.markcraft.core.media.loader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BitmapLoaderTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `computeInSampleSize guarantees sampled long edge never exceeds 320, 1024, or 1920`() {
        val limits = listOf(320, 1024, 1920)
        val rawSizes = listOf(
            4000 to 3000,
            2500 to 1800,
            1921 to 1080,
            1025 to 768,
            640 to 480,
            320 to 240,
        )

        for (limit in limits) {
            for ((w, h) in rawSizes) {
                val sampleSize = DefaultBitmapLoader.computeInSampleSize(w, h, limit)
                val sampledLongEdge = max(w, h) / sampleSize
                assertTrue(
                    "For ${w}x$h with limit=$limit, sampleSize=$sampleSize produced longEdge=$sampledLongEdge",
                    sampledLongEdge <= limit,
                )
            }
        }
    }

    @Test
    fun `loadBitmap enforces 320, 1024, and 1920 maxLongEdgePx bounds`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val loader = DefaultBitmapLoader(context, dispatcher)

        val file = File(context.cacheDir, "large_test.png")
        val raw = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GREEN)
        }
        FileOutputStream(file).use { raw.compress(Bitmap.CompressFormat.PNG, 100, it) }
        raw.recycle()

        for (limit in listOf(320, 1024, 1920)) {
            val result = loader.loadBitmap(
                source = ImageSource.LocalFile(file),
                maxLongEdgePx = limit,
                checkHeapSafety = false,
            )
            assertTrue("Expected success for limit=$limit", result is AppResult.Success)
            val loaded = result.getOrNull()!!
            val actualLongEdge = max(loaded.bitmap.width, loaded.bitmap.height)
            assertTrue(
                "Expected longEdge <= $limit, got $actualLongEdge",
                actualLongEdge <= limit,
            )
            assertEquals(2400, loaded.originalSize.width)
            assertEquals(1200, loaded.originalSize.height)
            loaded.bitmap.recycle()
        }
    }

    @Test
    fun `loadBitmap corrects EXIF ORIENTATION_ROTATE_90 into upright dimensions`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val loader = DefaultBitmapLoader(context, dispatcher)

        val file = File(context.cacheDir, "rotated_90.jpg")
        val raw = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.CYAN)
        }
        FileOutputStream(file).use { raw.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        raw.recycle()

        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }

        val bounds = loader.decodeUprightBounds(ImageSource.LocalFile(file))
        assertTrue(bounds is AppResult.Success)
        assertEquals(200, bounds.getOrNull()!!.width)
        assertEquals(400, bounds.getOrNull()!!.height)

        val loaded = loader.loadBitmap(
            source = ImageSource.LocalFile(file),
            maxLongEdgePx = null,
            checkHeapSafety = false,
        )
        assertTrue(loaded is AppResult.Success)
        val bmp = loaded.getOrNull()!!.bitmap
        assertEquals(200, bmp.width)
        assertEquals(400, bmp.height)
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, loaded.getOrNull()!!.exifOrientation)
        bmp.recycle()
    }

    @Test
    fun `loadBitmap returns DecodeError for corrupted image file`() = runTest {
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val loader = DefaultBitmapLoader(context, dispatcher)

            val corrupt = File(context.cacheDir, "corrupt.jpg").apply {
                writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
            }

            val result = loader.loadBitmap(ImageSource.LocalFile(corrupt))
            assertTrue("Expected Failure, got $result", result is AppResult.Failure)
            assertTrue(
                "Expected DecodeError, got ${(result as AppResult.Failure).error}",
                result.error is AppError.DecodeError,
            )
        } finally {
            ShadowBitmapFactory.setAllowInvalidImageData(true)
        }
    }
}
