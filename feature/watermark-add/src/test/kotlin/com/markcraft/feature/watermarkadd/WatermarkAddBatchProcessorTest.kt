package com.markcraft.feature.watermarkadd

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.loader.LoadedBitmap
import com.markcraft.core.media.saver.MediaStoreSaver
import com.markcraft.core.media.saver.SaveImageRequest
import com.markcraft.core.media.saver.SavedImageResult
import com.markcraft.core.media.watermark.TextWatermarkRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatermarkAddBatchProcessorTest {

    @Test
    fun `process renders watermark, saves with ADD jobType, and recycles both bitmaps in finally`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val sourceBitmap = Bitmap.createBitmap(200, 150, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.DKGRAY)
            }
            var capturedRenderedBitmap: Bitmap? = null
            var capturedJobType: BatchJobType? = null

            val loader = object : BitmapLoader {
                override suspend fun decodeUprightBounds(source: ImageSource) =
                    AppResult.Success(ImageSize(200, 150))

                override suspend fun loadBitmap(
                    source: ImageSource,
                    maxLongEdgePx: Int?,
                    checkHeapSafety: Boolean,
                ) = AppResult.Success(
                    LoadedBitmap(
                        bitmap = sourceBitmap,
                        originalSize = ImageSize(200, 150),
                        mimeType = "image/jpeg",
                        exifOrientation = 1,
                    ),
                )
            }

            val saver = object : MediaStoreSaver {
                override suspend fun save(request: SaveImageRequest): AppResult<SavedImageResult> {
                    capturedRenderedBitmap = request.bitmap
                    capturedJobType = request.jobType
                    return AppResult.Success(
                        SavedImageResult(
                            outputUri = Uri.parse("content://media/external/images/media/99"),
                            displayName = "sample_wm.jpg",
                            mimeType = "image/jpeg",
                        ),
                    )
                }
            }

            val configStore = WatermarkAddJobConfigStore().apply {
                register(
                    jobId = "job-1",
                    snapshot = WatermarkAddJobSnapshot(
                        globalPreset = WatermarkPresetValidator.builtInPresets(1_000L).first(),
                        perItemOverrides = mapOf(
                            0 to WatermarkPreset(name = "Custom", textContent = "Per-Item Override"),
                        ),
                    ),
                )
            }

            val processor = WatermarkAddBatchProcessor(
                bitmapLoader = loader,
                textWatermarkRenderer = TextWatermarkRenderer(dispatcher),
                mediaStoreSaver = saver,
                configStore = configStore,
            )

            assertEquals(BatchJobType.ADD, processor.supportedJobType)

            val result = processor.process(
                BatchJobItem(
                    itemId = 1L,
                    jobId = "job-1",
                    sourceUri = "content://media/external/images/media/1",
                    stagingPath = null,
                    displayName = "sample.jpg",
                    sequenceIndex = 0,
                ),
            )

            assertTrue(result is AppResult.Success)
            assertEquals("content://media/external/images/media/99", result.getOrNull())
            assertEquals(BatchJobType.ADD, capturedJobType)
            assertNotNull(capturedRenderedBitmap)
            assertTrue("Source bitmap must be recycled in finally", sourceBitmap.isRecycled)
            assertTrue("Rendered bitmap must be recycled in finally", capturedRenderedBitmap!!.isRecycled)
        }

    @Test
    fun `process recycles bitmaps even when MediaStoreSaver fails with DiskFull`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sourceBitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
        }
        var capturedRenderedBitmap: Bitmap? = null

        val loader = object : BitmapLoader {
            override suspend fun decodeUprightBounds(source: ImageSource) =
                AppResult.Success(ImageSize(120, 120))

            override suspend fun loadBitmap(
                source: ImageSource,
                maxLongEdgePx: Int?,
                checkHeapSafety: Boolean,
            ) = AppResult.Success(
                LoadedBitmap(sourceBitmap, ImageSize(120, 120), "image/png", 1),
            )
        }

        val failingSaver = object : MediaStoreSaver {
            override suspend fun save(request: SaveImageRequest): AppResult<SavedImageResult> {
                capturedRenderedBitmap = request.bitmap
                return AppResult.Failure(AppError.DiskFull("裝置儲存空間不足"))
            }
        }

        val configStore = WatermarkAddJobConfigStore().apply {
            register(
                jobId = "job-2",
                snapshot = WatermarkAddJobSnapshot(
                    globalPreset = WatermarkPresetValidator.builtInPresets(1_000L).first(),
                ),
            )
        }

        val processor = WatermarkAddBatchProcessor(
            bitmapLoader = loader,
            textWatermarkRenderer = TextWatermarkRenderer(dispatcher),
            mediaStoreSaver = failingSaver,
            configStore = configStore,
        )

        val result = processor.process(
            BatchJobItem(
                itemId = 2L,
                jobId = "job-2",
                sourceUri = "content://media/external/images/media/2",
                displayName = "fail.png",
                sequenceIndex = 0,
            ),
        )

        assertTrue(result is AppResult.Failure)
        assertTrue((result as AppResult.Failure).error is AppError.DiskFull)
        assertTrue(sourceBitmap.isRecycled)
        assertTrue(capturedRenderedBitmap!!.isRecycled)
    }

    @Test
    fun `process reads from local stagingPath instead of external ContentUri (EC-10)`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val stagedFile = File.createTempFile("markcraft_add_ec10_", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val sourceBitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        var capturedSource: ImageSource? = null

        val loader = object : BitmapLoader {
            override suspend fun decodeUprightBounds(source: ImageSource) =
                AppResult.Success(ImageSize(100, 100))

            override suspend fun loadBitmap(
                source: ImageSource,
                maxLongEdgePx: Int?,
                checkHeapSafety: Boolean,
            ): AppResult<LoadedBitmap> {
                capturedSource = source
                if (source is ImageSource.ContentUri) {
                    return AppResult.Failure(AppError.PermissionDenied("Photo Picker 權限已撤銷"))
                }
                return AppResult.Success(LoadedBitmap(sourceBitmap, ImageSize(100, 100), "image/jpeg", 1))
            }
        }

        val saver = object : MediaStoreSaver {
            override suspend fun save(request: SaveImageRequest) = AppResult.Success(
                SavedImageResult(
                    outputUri = Uri.parse("content://media/out/ec10_wm.jpg"),
                    displayName = "ec10_wm.jpg",
                    mimeType = "image/jpeg",
                ),
            )
        }

        val configStore = WatermarkAddJobConfigStore().apply {
            register(
                jobId = "job-ec10",
                snapshot = WatermarkAddJobSnapshot(
                    globalPreset = WatermarkPresetValidator.builtInPresets(1_000L).first(),
                ),
            )
        }

        val processor = WatermarkAddBatchProcessor(
            bitmapLoader = loader,
            textWatermarkRenderer = TextWatermarkRenderer(dispatcher),
            mediaStoreSaver = saver,
            configStore = configStore,
        )

        val result = processor.process(
            BatchJobItem(
                itemId = 10L,
                jobId = "job-ec10",
                sourceUri = "content://media/picker/revoked/10",
                stagingPath = stagedFile.absolutePath,
                displayName = "ec10.jpg",
                sequenceIndex = 0,
            ),
        )

        assertTrue("Expected success via local staging file, got $result", result is AppResult.Success)
        assertTrue("Expected ImageSource.LocalFile, got $capturedSource", capturedSource is ImageSource.LocalFile)
        assertEquals(stagedFile.absolutePath, (capturedSource as ImageSource.LocalFile).file.absolutePath)
        stagedFile.delete()
    }

    @Test
    fun `process fails with NotFound instead of printing default preset when config is lost (H-3)`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val processor = WatermarkAddBatchProcessor(
            bitmapLoader = object : BitmapLoader {
                override suspend fun decodeUprightBounds(source: ImageSource) = AppResult.Success(ImageSize(100, 100))
                override suspend fun loadBitmap(source: ImageSource, maxLongEdgePx: Int?, checkHeapSafety: Boolean) =
                    AppResult.Failure(AppError.NotFound("should not load"))
            },
            textWatermarkRenderer = TextWatermarkRenderer(dispatcher),
            mediaStoreSaver = object : MediaStoreSaver {
                override suspend fun save(request: SaveImageRequest) = AppResult.Failure(AppError.NotFound("should not save"))
            },
            configStore = WatermarkAddJobConfigStore(),
        )

        val result = processor.process(
            BatchJobItem(
                itemId = 99L,
                jobId = "missing-after-process-death",
                sourceUri = "content://media/99",
                displayName = "lost.jpg",
                sequenceIndex = 0,
            ),
        )

        assertTrue(result is AppResult.Failure)
        assertTrue((result as AppResult.Failure).error is AppError.NotFound)
    }
}
