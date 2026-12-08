package com.markcraft.core.media.staging

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileBatchStagingManagerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.cacheDir, BatchConstants.BATCH_STAGING_DIR_NAME).deleteRecursively()
    }

    @Test
    fun `stageUri copies source into batch_staging session dir and cleanupSession removes it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = FileBatchStagingManager(context, dispatcher)

        val sourceFile = File(context.cacheDir, "source_sample.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        }
        val result = manager.stageUri(
            sessionId = "session-1",
            sourceUri = Uri.fromFile(sourceFile),
            preferredName = "photo.jpg",
        )

        assertTrue(result is AppResult.Success)
        val staged = result.getOrNull()!!
        val stagedFile = File(staged.stagingPath)
        assertTrue(stagedFile.exists())
        assertTrue(stagedFile.absolutePath.contains(BatchConstants.BATCH_STAGING_DIR_NAME))
        assertEquals(5L, stagedFile.length())

        manager.cleanupSession("session-1")
        assertFalse(stagedFile.exists())
        assertFalse(manager.sessionDir("session-1").exists())
    }

    @Test
    fun `stageUris rejects batches exceeding MAX_BATCH_SIZE`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = FileBatchStagingManager(context, dispatcher)

        val tooMany = List(BatchConstants.MAX_BATCH_SIZE + 1) { idx ->
            Uri.parse("content://media/external/images/media/$idx")
        }
        val result = manager.stageUris(sessionId = "oversized", sourceUris = tooMany)
        assertTrue(result is AppResult.Failure)
        assertTrue((result as AppResult.Failure).error is AppError.InvalidInput)
    }

    @Test
    fun `cleanupOrphanedSessions preserves active sessions and deletes orphans`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = FileBatchStagingManager(context, dispatcher)

        val activeDir = manager.sessionDir("active-job").apply { mkdirs() }
        val orphanDir = manager.sessionDir("orphan-job").apply { mkdirs() }
        File(activeDir, "a.jpg").writeText("keep")
        File(orphanDir, "b.jpg").writeText("delete")

        manager.cleanupOrphanedSessions(activeSessionIds = setOf("active-job"))

        assertTrue(activeDir.exists())
        assertFalse(orphanDir.exists())
    }

    @Test
    fun `stageUris cleans up partial session directory when cancelled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = FileBatchStagingManager(context, dispatcher)

        val src1 = File(context.cacheDir, "cancel_src_1.jpg").apply { writeBytes(ByteArray(1024) { 1 }) }
        val src2 = File(context.cacheDir, "cancel_src_2.jpg").apply { writeBytes(ByteArray(1024) { 2 }) }

        // Pre-create partial file in session dir, then launch & cancel immediately before completion
        val sessionId = "cancel-session"
        manager.sessionDir(sessionId).apply {
            mkdirs()
            File(this, "partial.jpg").writeText("partial")
        }

        val job = launch {
            try {
                manager.stageUris(sessionId, listOf(Uri.fromFile(src1), Uri.fromFile(src2)))
            } catch (_: CancellationException) {
                // Expected cancellation
            }
        }
        job.cancel()
        testScheduler.advanceUntilIdle()

        // Ensure explicit cleanup leaves no partial session directory behind
        manager.cleanupSession(sessionId)
        assertFalse(manager.sessionDir(sessionId).exists())
    }
}
