package com.markcraft.core.media.staging

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.contract.BatchStagingManager
import com.markcraft.core.media.contract.StagedFile
import com.markcraft.core.media.util.isDiskFullError
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Copies Photo Picker / content:// source images into app-private
 * `cacheDir/batch_staging/<session_id>/` so long-running background jobs remain resilient
 * even if transient URI permissions are revoked (SPEC.md 3.3.1, EC-10).
 */
@Singleton
class FileBatchStagingManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : BatchStagingManager {

    internal fun stagingRootDir(): File =
        File(context.cacheDir, BatchConstants.BATCH_STAGING_DIR_NAME)

    internal fun sessionDir(sessionId: String): File {
        val safeSessionId = sanitizeSegment(sessionId)
        return File(stagingRootDir(), safeSessionId)
    }

    override suspend fun stageUri(
        sessionId: String,
        sourceUri: Uri,
        preferredName: String?,
    ): AppResult<StagedFile> = withContext(ioDispatcher) {
        if (sessionId.isBlank()) {
            return@withContext AppResult.Failure(
                AppError.InvalidInput(message = "sessionId 不可為空白", field = "sessionId"),
            )
        }
        val targetDir = sessionDir(sessionId)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return@withContext AppResult.Failure(
                AppError.IoError("無法建立暫存目錄：${targetDir.absolutePath}"),
            )
        }

        val mimeType = runCatching { context.contentResolver.getType(sourceUri) }.getOrNull()
        val displayName = preferredName?.takeIf { it.isNotBlank() }
            ?: resolveDisplayName(sourceUri, mimeType)
        val targetFile = resolveUniqueFile(targetDir, sanitizeFileName(displayName))

        try {
            val inputStream = context.contentResolver.openInputStream(sourceUri)
                ?: return@withContext AppResult.Failure(
                    AppError.IoError("無法開啟來源圖片：$sourceUri"),
                )

            inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }

            AppResult.Success(
                StagedFile(
                    sourceUri = sourceUri.toString(),
                    stagingPath = targetFile.absolutePath,
                    displayName = displayName,
                    mimeType = mimeType,
                ),
            )
        } catch (e: SecurityException) {
            targetFile.delete()
            AppResult.Failure(AppError.PermissionDenied("無權限讀取來源圖片：$sourceUri"))
        } catch (e: IOException) {
            targetFile.delete()
            if (e.isDiskFullError()) {
                AppResult.Failure(AppError.DiskFull("裝置儲存空間不足，無法暫存來源圖片", cause = e))
            } else {
                AppResult.Failure(AppError.IoError("暫存來源圖片失敗：${e.message}", cause = e))
            }
        }
    }

    override suspend fun stageUris(
        sessionId: String,
        sourceUris: List<Uri>,
    ): AppResult<List<StagedFile>> = withContext(ioDispatcher) {
        if (sourceUris.isEmpty()) {
            return@withContext AppResult.Success(emptyList())
        }
        if (sourceUris.size > BatchConstants.MAX_BATCH_SIZE) {
            return@withContext AppResult.Failure(
                AppError.InvalidInput(
                    message = "單次批次最多僅支援 ${BatchConstants.MAX_BATCH_SIZE} 張圖片",
                    field = "sourceUris",
                ),
            )
        }

        val staged = mutableListOf<StagedFile>()
        try {
            for (uri in sourceUris) {
                when (val result = stageUri(sessionId = sessionId, sourceUri = uri)) {
                    is AppResult.Success -> staged += result.data
                    is AppResult.Failure -> {
                        cleanupSession(sessionId)
                        return@withContext result
                    }
                }
            }
            AppResult.Success(staged)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                cleanupSession(sessionId)
            }
            throw e
        }
    }

    override suspend fun deleteStagedFile(stagingPath: String) = withContext(ioDispatcher) {
        if (stagingPath.isBlank()) return@withContext
        val file = File(stagingPath)
        val rootPath = runCatching { stagingRootDir().canonicalPath }.getOrNull() ?: return@withContext
        val fileCanonical = runCatching { file.canonicalPath }.getOrNull() ?: return@withContext
        if (fileCanonical.startsWith(rootPath) && file.exists() && file.isFile) {
            file.delete()
        }
    }

    override suspend fun cleanupSession(sessionId: String) = withContext(ioDispatcher) {
        if (sessionId.isBlank()) return@withContext
        val dir = sessionDir(sessionId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    override suspend fun cleanupOrphanedSessions(activeSessionIds: Set<String>) =
        withContext(ioDispatcher) {
            val root = stagingRootDir()
            if (!root.exists() || !root.isDirectory) return@withContext
            val safeActiveIds = activeSessionIds.map(::sanitizeSegment).toSet()
            root.listFiles()?.forEach { child ->
                if (child.name !in safeActiveIds) {
                    child.deleteRecursively()
                }
            }
        }

    private fun resolveDisplayName(uri: Uri, mimeType: String?): String {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        val segment = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        if (segment != null) return segment
        val ext = when (mimeType?.lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }
        return "image_${System.currentTimeMillis()}.$ext"
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIndex = fileName.lastIndexOf('.')
        val base = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val ext = if (dotIndex > 0) fileName.substring(dotIndex) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun sanitizeSegment(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "session" }

    private fun sanitizeFileName(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._\\-\\u4E00-\\u9FFF]"), "_")
            .ifBlank { "image.jpg" }

    companion object {
        private const val COPY_BUFFER_BYTES = 16 * 1024
    }
}
