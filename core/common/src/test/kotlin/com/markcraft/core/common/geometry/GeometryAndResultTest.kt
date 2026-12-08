package com.markcraft.core.common.geometry

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.common.result.flatMap
import com.markcraft.core.common.result.map
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryAndResultTest {

    @Test
    fun `batch constants match spec`() {
        assertEquals(100, BatchConstants.MAX_BATCH_SIZE)
        assertEquals(10, BatchConstants.MAX_HISTORY_RECORDS)
        assertEquals(500L, BatchConstants.NOTIFICATION_THROTTLE_MS)
        assertEquals("markcraft_batch_progress", BatchConstants.BATCH_NOTIFICATION_CHANNEL_ID)
        assertEquals("markcraft://batch-progress", BatchConstants.DEEP_LINK_BATCH_PROGRESS_URI)
        assertEquals("markcraft_batch_job_abc", BatchConstants.batchWorkTag("abc"))
    }

    @Test
    fun `normalized rect computes geometry and IoU accurately`() {
        val a = NormalizedRect(0.0f, 0.0f, 0.5f, 0.5f)
        val b = NormalizedRect(0.25f, 0.25f, 0.75f, 0.75f)
        assertTrue(a.isValid())
        assertEquals(0.25f, a.centerX, 1e-5f)
        assertEquals(0.25f, a.centerY, 1e-5f)
        assertEquals(0.25f, a.area, 1e-5f)
        // Intersection = 0.25*0.25 = 0.0625; Union = 0.25 + 0.25 - 0.0625 = 0.4375; IoU = 1/7
        assertEquals(1f / 7f, a.iou(b), 1e-5f)
    }

    @Test
    fun `aspect ratio bucket classifies wide square and tall`() {
        assertEquals(AspectRatioBucket.WIDE_BANNER, AspectRatioBucket.fromAspectRatio(2.5f))
        assertEquals(AspectRatioBucket.SQUARE_LOGO, AspectRatioBucket.fromAspectRatio(1.0f))
        assertEquals(AspectRatioBucket.TALL_STRIP, AspectRatioBucket.fromAspectRatio(0.4f))
    }

    @Test
    fun `position bucket maps corners to 5x5 grid`() {
        assertEquals("R0_C0", PositionBucket.fromNormalizedCenter(0.01f, 0.01f))
        assertEquals("R2_C2", PositionBucket.fromNormalizedCenter(0.5f, 0.5f))
        assertEquals("R4_C4", PositionBucket.fromNormalizedCenter(0.99f, 0.99f))
        assertEquals("R4_C4", PositionBucket.fromNormalizedCenter(1.0f, 1.0f))
    }

    @Test
    fun `app result map and flatMap propagate success and failure`() {
        val success: AppResult<Int> = AppResult.Success(10)
        assertEquals(20, success.map { it * 2 }.getOrNull())
        assertEquals("20", success.flatMap { AppResult.Success((it * 2).toString()) }.getOrNull())

        val failure: AppResult<Int> = AppResult.Failure(AppError.QueueBusy())
        assertFalse(failure.map { it * 2 }.isSuccess)
        assertEquals("QUEUE_BUSY", failure.errorOrNull()?.code)
    }
}
