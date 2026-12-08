package com.markcraft.core.media.contract

import android.net.Uri
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult

/**
 * Abstraction for per-item image processing injected into :core:batch by :app DI,
 * keeping :core:batch decoupled from :feature:* implementations (SPEC.md 1.1).
 */
interface BatchImageProcessor {
    val supportedJobType: BatchJobType
    suspend fun process(item: BatchJobItem): AppResult<String>
}

/**
 * Metadata for a source image safely staged in app-private cacheDir/batch_staging/<session_id>/.
 */
data class StagedFile(
    val sourceUri: String,
    val stagingPath: String,
    val displayName: String,
    val mimeType: String?,
)

/**
 * Contract for staging selected source images into cacheDir/batch_staging/<session_id>/
 * and cleaning up completed or orphaned staging directories (SPEC.md 3.3.1 & 5.1).
 */
interface BatchStagingManager {
    suspend fun stageUri(
        sessionId: String,
        sourceUri: Uri,
        preferredName: String? = null,
    ): AppResult<StagedFile>

    suspend fun stageUris(
        sessionId: String,
        sourceUris: List<Uri>,
    ): AppResult<List<StagedFile>>

    suspend fun deleteStagedFile(stagingPath: String)

    suspend fun cleanupSession(sessionId: String)

    suspend fun cleanupOrphanedSessions(activeSessionIds: Set<String> = emptySet())
}

/**
 * No-op implementation retained solely for unit tests that do not exercise filesystem staging.
 */
class NoOpBatchStagingManager : BatchStagingManager {
    override suspend fun stageUri(
        sessionId: String,
        sourceUri: Uri,
        preferredName: String?,
    ): AppResult<StagedFile> = AppResult.Failure(AppError.Unknown("NoOpBatchStagingManager"))

    override suspend fun stageUris(
        sessionId: String,
        sourceUris: List<Uri>,
    ): AppResult<List<StagedFile>> = AppResult.Success(emptyList())

    override suspend fun deleteStagedFile(stagingPath: String) = Unit

    override suspend fun cleanupSession(sessionId: String) = Unit

    override suspend fun cleanupOrphanedSessions(activeSessionIds: Set<String>) = Unit
}
