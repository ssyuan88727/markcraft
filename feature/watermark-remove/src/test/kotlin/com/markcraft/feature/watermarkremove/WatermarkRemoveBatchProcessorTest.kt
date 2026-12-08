package com.markcraft.feature.watermarkremove

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkRemoveBatchProcessorTest {

    @Test
    fun `local fallback processor is disabled and returns DesktopOffline per SPEC_DELTA_V2`() = runTest {
        val processor = WatermarkRemoveBatchProcessor()
        assertEquals(BatchJobType.REMOVE, processor.supportedJobType)

        val result = processor.process(
            BatchJobItem(
                itemId = 1L,
                jobId = "rm-job-offline",
                sourceUri = "content://media/external/images/media/1",
                displayName = "photo.jpg",
                sequenceIndex = 0,
            ),
        )

        assertTrue(result is AppResult.Failure)
        val err = (result as AppResult.Failure).error
        assertTrue(err is AppError.DesktopOffline)
        assertEquals(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP, err.message)
    }
}
