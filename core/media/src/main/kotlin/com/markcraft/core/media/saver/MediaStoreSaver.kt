package com.markcraft.core.media.saver

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.util.isDiskFullError
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolved output format & extension following SPEC.md 4.4:
 * preserves JPEG / PNG / WebP; degrades HEIC / AVIF / unknown safely to JPEG.
 */
data class OutputImageFormat(
    val mimeType: String,
    val extension: String,
    val compressFormat: Bitmap.CompressFormat,
    val quality: Int,
) {
    companion object {
        const val DEFAULT_JPEG_QUALITY: Int = 95

        @Suppress("DEPRECATION")
        fun resolve(sourceMimeType: String?, jpegQuality: Int = DEFAULT_JPEG_QUALITY): OutputImageFormat =
            when (sourceMimeType?.lowercase()) {
                "image/png" -> OutputImageFormat(
                    mimeType = "image/png",
                    extension = "png",
                    compressFormat = Bitmap.CompressFormat.PNG,
                    quality = 100,
                )

                "image/webp" -> OutputImageFormat(
                    mimeType = "image/webp",
                    extension = "webp",
                    compressFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        Bitmap.CompressFormat.WEBP
                    },
                    quality = jpegQuality,
                )

                else -> OutputImageFormat(
                    mimeType = "image/jpeg",
                    extension = "jpg",
                    compressFormat = Bitmap.CompressFormat.JPEG,
                    quality = jpegQuality,
                )
            }
    }
}

/**
 * Pure filename & anti-overwrite collision resolver (SPEC.md 4.4).
 */
object OutputFileNameResolver {
    fun suffixFor(jobType: BatchJobType): String = when (jobType) {
        BatchJobType.REMOVE -> BatchConstants.WATERMARK_REMOVE_SUFFIX
        BatchJobType.ADD -> BatchConstants.WATERMARK_ADD_SUFFIX
    }

    fun stripExtension(displayName: String): String {
        val clean = displayName.substringAfterLast('/').substringAfterLast('\\').trim()
        val dotIdx = clean.lastIndexOf('.')
        val base = if (dotIdx > 0) clean.substring(0, dotIdx) else clean
        return base.ifBlank { "image" }
    }

    /**
     * Resolves a collision-free filename against [existingNames] (case-insensitive):
     * `<base>_clean.<ext>`, `<base>_clean_1.<ext>`, `<base>_clean_2.<ext>`, ...
     */
    fun resolveUniqueName(
        originalDisplayName: String,
        jobType: BatchJobType,
        extension: String,
        existingNames: Set<String>,
    ): String {
        val base = stripExtension(originalDisplayName)
        val suffix = suffixFor(jobType)
        val lowerExisting = existingNames.map { it.lowercase() }.toSet()

        val initial = "$base$suffix.$extension"
        if (initial.lowercase() !in lowerExisting) return initial

        var counter = 1
        while (true) {
            val candidate = "${base}${suffix}_$counter.$extension"
            if (candidate.lowercase() !in lowerExisting) return candidate
            counter++
        }
    }
}

data class SaveImageRequest(
    val bitmap: Bitmap,
    val originalDisplayName: String,
    val jobType: BatchJobType,
    val sourceMimeType: String? = null,
    val sourceExifFile: File? = null,
    val stripGpsMetadata: Boolean = true,
    val appFolderName: String = DEFAULT_APP_FOLDER_NAME,
    val jpegQuality: Int = OutputImageFormat.DEFAULT_JPEG_QUALITY,
) {
    companion object {
        const val DEFAULT_APP_FOLDER_NAME: String = "MarkCraft"
    }
}

data class SaveStreamImageRequest(
    val inputStream: InputStream,
    val originalDisplayName: String,
    val jobType: BatchJobType,
    val responseMimeType: String? = null,
    val sourceMimeType: String? = null,
    val sourceExifFile: File? = null,
    val stripGpsMetadata: Boolean = true,
    val appFolderName: String = SaveImageRequest.DEFAULT_APP_FOLDER_NAME,
)

data class SavedImageResult(
    val outputUri: Uri,
    val displayName: String,
    val mimeType: String,
)

interface MediaStoreSaver {
    suspend fun save(request: SaveImageRequest): AppResult<SavedImageResult>

    /**
     * Streams encoded image bytes directly into MediaStore without decoding into a full-size Bitmap,
     * preserving original PNG/WebP/JPEG encoding and applying EXIF / GPS stripping (H-4).
     */
    suspend fun saveFromStream(request: SaveStreamImageRequest): AppResult<SavedImageResult> {
        val bytes = request.inputStream.readBytes()
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: return AppResult.Failure(AppError.DecodeError("無法解碼輸出圖片"))
        return try {
            save(
                SaveImageRequest(
                    bitmap = bmp,
                    originalDisplayName = request.originalDisplayName,
                    jobType = request.jobType,
                    sourceMimeType = request.responseMimeType ?: request.sourceMimeType,
                    sourceExifFile = request.sourceExifFile,
                    stripGpsMetadata = request.stripGpsMetadata,
                    appFolderName = request.appFolderName,
                ),
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }
}

/**
 * Atomically saves processed upright bitmaps to `Pictures/<AppName>/` via MediaStore
 * (`IS_PENDING = 1` -> write + EXIF -> `IS_PENDING = 0`), with collision-free naming,
 * `ORIENTATION_NORMAL` baking, non-sensitive EXIF preservation, and optional GPS removal
 * (SPEC.md 4.4, EC-07).
 */
@Singleton
class DefaultMediaStoreSaver @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : MediaStoreSaver {

    override suspend fun save(request: SaveImageRequest): AppResult<SavedImageResult> =
        withContext(ioDispatcher) {
            val format = OutputImageFormat.resolve(request.sourceMimeType, request.jpegQuality)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStoreApi29Plus(request, format)
            } else {
                saveViaLegacyPicturesDir(request, format)
            }
        }

    override suspend fun saveFromStream(request: SaveStreamImageRequest): AppResult<SavedImageResult> =
        withContext(ioDispatcher) {
            val effectiveMime = normalizeMimeType(request.responseMimeType)
                ?: normalizeMimeType(request.sourceMimeType)
                ?: inferMimeFromDisplayName(request.originalDisplayName)
            val format = OutputImageFormat.resolve(effectiveMime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveStreamViaMediaStoreApi29Plus(request, format)
            } else {
                saveStreamViaLegacyPicturesDir(request, format)
            }
        }

    private fun normalizeMimeType(raw: String?): String? {
        val clean = raw?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return if (clean.startsWith("image/")) clean else null
    }

    private fun inferMimeFromDisplayName(displayName: String): String? = when (
        displayName.substringAfterLast('.', "").lowercase()
    ) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        else -> null
    }

    private fun saveStreamViaMediaStoreApi29Plus(
        request: SaveStreamImageRequest,
        format: OutputImageFormat,
    ): AppResult<SavedImageResult> {
        val relativePath = "${Environment.DIRECTORY_PICTURES}/${request.appFolderName}/"
        val existingNames = queryExistingNamesApi29Plus(relativePath)
        val targetDisplayName = OutputFileNameResolver.resolveUniqueName(
            originalDisplayName = request.originalDisplayName,
            jobType = request.jobType,
            extension = format.extension,
            existingNames = existingNames,
        )

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, targetDisplayName)
            put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val insertedUri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: SecurityException) {
            return AppResult.Failure(AppError.PermissionDenied("無權限寫入相簿 MediaStore"))
        } ?: return AppResult.Failure(AppError.IoError("無法在 MediaStore 建立輸出檔案項目"))

        try {
            val outStream = resolver.openOutputStream(insertedUri)
                ?: throw IOException("無法開啟 MediaStore 輸出串流")
            outStream.use { out ->
                val copied = request.inputStream.copyTo(out, bufferSize = 8 * 1024)
                if (copied <= 0L) throw IOException("桌機回傳空的成品串流")
                out.flush()
            }

            if (supportsExifWrite(format.mimeType)) {
                applyExifToUri(
                    targetUri = insertedUri,
                    sourceExifFile = request.sourceExifFile,
                    stripGps = request.stripGpsMetadata,
                )
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(insertedUri, publishValues, null, null)

            return AppResult.Success(
                SavedImageResult(
                    outputUri = insertedUri,
                    displayName = targetDisplayName,
                    mimeType = format.mimeType,
                ),
            )
        } catch (e: SecurityException) {
            runCatching { resolver.delete(insertedUri, null, null) }
            return AppResult.Failure(AppError.PermissionDenied("無權限寫入輸出圖片"))
        } catch (e: IOException) {
            runCatching { resolver.delete(insertedUri, null, null) }
            return if (e.isDiskFullError()) {
                AppResult.Failure(AppError.DiskFull("裝置儲存空間不足", cause = e))
            } else {
                AppResult.Failure(AppError.IoError("寫入輸出圖片失敗：${e.message}", cause = e))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun saveStreamViaLegacyPicturesDir(
        request: SaveStreamImageRequest,
        format: OutputImageFormat,
    ): AppResult<SavedImageResult> {
        val picturesDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            request.appFolderName,
        )
        if (!picturesDir.exists() && !picturesDir.mkdirs()) {
            return AppResult.Failure(AppError.IoError("無法建立輸出目錄：${picturesDir.absolutePath}"))
        }

        val existingNames = picturesDir.list()?.toSet().orEmpty()
        val targetDisplayName = OutputFileNameResolver.resolveUniqueName(
            originalDisplayName = request.originalDisplayName,
            jobType = request.jobType,
            extension = format.extension,
            existingNames = existingNames,
        )
        val outFile = File(picturesDir, targetDisplayName)

        try {
            FileOutputStream(outFile).use { out ->
                val copied = request.inputStream.copyTo(out, bufferSize = 8 * 1024)
                if (copied <= 0L) throw IOException("桌機回傳空的成品串流")
                out.flush()
            }

            if (supportsExifWrite(format.mimeType)) {
                applyExifToFile(
                    targetFile = outFile,
                    sourceExifFile = request.sourceExifFile,
                    stripGps = request.stripGpsMetadata,
                )
            }

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, targetDisplayName)
                put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
                put(MediaStore.Images.Media.DATA, outFile.absolutePath)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: Uri.fromFile(outFile)

            return AppResult.Success(
                SavedImageResult(
                    outputUri = uri,
                    displayName = targetDisplayName,
                    mimeType = format.mimeType,
                ),
            )
        } catch (e: SecurityException) {
            outFile.delete()
            return AppResult.Failure(AppError.PermissionDenied("無權限寫入外部儲存空間"))
        } catch (e: IOException) {
            outFile.delete()
            return if (e.isDiskFullError()) {
                AppResult.Failure(AppError.DiskFull("裝置儲存空間不足", cause = e))
            } else {
                AppResult.Failure(AppError.IoError("寫入輸出圖片失敗：${e.message}", cause = e))
            }
        }
    }

    private fun saveViaMediaStoreApi29Plus(
        request: SaveImageRequest,
        format: OutputImageFormat,
    ): AppResult<SavedImageResult> {
        val relativePath = "${Environment.DIRECTORY_PICTURES}/${request.appFolderName}/"
        val existingNames = queryExistingNamesApi29Plus(relativePath)
        val targetDisplayName = OutputFileNameResolver.resolveUniqueName(
            originalDisplayName = request.originalDisplayName,
            jobType = request.jobType,
            extension = format.extension,
            existingNames = existingNames,
        )

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, targetDisplayName)
            put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val insertedUri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: SecurityException) {
            return AppResult.Failure(AppError.PermissionDenied("無權限寫入相簿 MediaStore"))
        } ?: return AppResult.Failure(AppError.IoError("無法在 MediaStore 建立輸出檔案項目"))

        try {
            val stream = resolver.openOutputStream(insertedUri)
                ?: throw IOException("無法開啟 MediaStore 輸出串流")
            stream.use { out ->
                val ok = request.bitmap.compress(format.compressFormat, format.quality, out)
                if (!ok) throw IOException("壓縮輸出圖片失敗")
                out.flush()
            }

            if (supportsExifWrite(format.mimeType)) {
                applyExifToUri(
                    targetUri = insertedUri,
                    sourceExifFile = request.sourceExifFile,
                    stripGps = request.stripGpsMetadata,
                )
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(insertedUri, publishValues, null, null)

            return AppResult.Success(
                SavedImageResult(
                    outputUri = insertedUri,
                    displayName = targetDisplayName,
                    mimeType = format.mimeType,
                ),
            )
        } catch (e: SecurityException) {
            runCatching { resolver.delete(insertedUri, null, null) }
            return AppResult.Failure(AppError.PermissionDenied("無權限寫入輸出圖片"))
        } catch (e: IOException) {
            runCatching { resolver.delete(insertedUri, null, null) }
            return if (e.isDiskFullError()) {
                AppResult.Failure(AppError.DiskFull("裝置儲存空間不足", cause = e))
            } else {
                AppResult.Failure(AppError.IoError("寫入輸出圖片失敗：${e.message}", cause = e))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun saveViaLegacyPicturesDir(
        request: SaveImageRequest,
        format: OutputImageFormat,
    ): AppResult<SavedImageResult> {
        val picturesDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            request.appFolderName,
        )
        if (!picturesDir.exists() && !picturesDir.mkdirs()) {
            return AppResult.Failure(AppError.IoError("無法建立輸出目錄：${picturesDir.absolutePath}"))
        }

        val existingNames = picturesDir.list()?.toSet().orEmpty()
        val targetDisplayName = OutputFileNameResolver.resolveUniqueName(
            originalDisplayName = request.originalDisplayName,
            jobType = request.jobType,
            extension = format.extension,
            existingNames = existingNames,
        )
        val outFile = File(picturesDir, targetDisplayName)

        try {
            FileOutputStream(outFile).use { out ->
                val ok = request.bitmap.compress(format.compressFormat, format.quality, out)
                if (!ok) throw IOException("壓縮輸出圖片失敗")
                out.flush()
            }

            if (supportsExifWrite(format.mimeType)) {
                applyExifToFile(
                    targetFile = outFile,
                    sourceExifFile = request.sourceExifFile,
                    stripGps = request.stripGpsMetadata,
                )
            }

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, targetDisplayName)
                put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
                put(MediaStore.Images.Media.DATA, outFile.absolutePath)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: Uri.fromFile(outFile)

            return AppResult.Success(
                SavedImageResult(
                    outputUri = uri,
                    displayName = targetDisplayName,
                    mimeType = format.mimeType,
                ),
            )
        } catch (e: SecurityException) {
            outFile.delete()
            return AppResult.Failure(AppError.PermissionDenied("無權限寫入外部儲存空間"))
        } catch (e: IOException) {
            outFile.delete()
            return if (e.isDiskFullError()) {
                AppResult.Failure(AppError.DiskFull("裝置儲存空間不足", cause = e))
            } else {
                AppResult.Failure(AppError.IoError("寫入輸出圖片失敗：${e.message}", cause = e))
            }
        }
    }

    private fun queryExistingNamesApi29Plus(relativePath: String): Set<String> {
        val names = mutableSetOf<String>()
        val trimmedPath = relativePath.trimEnd('/')
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media.DISPLAY_NAME),
                "${MediaStore.Images.Media.RELATIVE_PATH} = ? OR ${MediaStore.Images.Media.RELATIVE_PATH} = ?",
                arrayOf(relativePath, trimmedPath),
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                if (idx >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(idx)?.let { names += it }
                    }
                }
            }
        }
        return names
    }

    private fun applyExifToUri(
        targetUri: Uri,
        sourceExifFile: File?,
        stripGps: Boolean,
    ) {
        try {
            context.contentResolver.openFileDescriptor(targetUri, "rw")?.use { pfd ->
                val targetExif = ExifInterface(pfd.fileDescriptor)
                applyExifMetadata(targetExif, sourceExifFile, stripGps)
            }
        } catch (e: Throwable) {
            if (e.isDiskFullError()) {
                throw if (e is IOException) e else IOException("裝置儲存空間不足", e)
            }
            // Non-ENOSPC EXIF write issues are non-fatal so the saved image remains usable
        }
    }

    internal fun applyExifToFile(
        targetFile: File,
        sourceExifFile: File?,
        stripGps: Boolean,
    ) {
        val targetExif = ExifInterface(targetFile)
        applyExifMetadata(targetExif, sourceExifFile, stripGps)
    }

    private fun applyExifMetadata(
        targetExif: ExifInterface,
        sourceExifFile: File?,
        stripGps: Boolean,
    ) {
        val sourceExif = sourceExifFile
            ?.takeIf { it.exists() }
            ?.let { runCatching { ExifInterface(it) }.getOrNull() }

        if (sourceExif != null) {
            NON_SENSITIVE_EXIF_TAGS.forEach { tag ->
                sourceExif.getAttribute(tag)?.let { value ->
                    targetExif.setAttribute(tag, value)
                }
            }
            if (!stripGps) {
                GPS_EXIF_TAGS.forEach { tag ->
                    sourceExif.getAttribute(tag)?.let { value ->
                        targetExif.setAttribute(tag, value)
                    }
                }
            }
        }

        if (stripGps) {
            GPS_EXIF_TAGS.forEach { tag ->
                targetExif.setAttribute(tag, null)
            }
        }

        // Pixels are already baked upright; always record ORIENTATION_NORMAL (1)
        targetExif.setAttribute(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL.toString(),
        )
        targetExif.saveAttributes()
    }

    private fun supportsExifWrite(mimeType: String): Boolean =
        mimeType.equals("image/jpeg", ignoreCase = true) ||
            mimeType.equals("image/png", ignoreCase = true) ||
            mimeType.equals("image/webp", ignoreCase = true)

    companion object {
        internal val NON_SENSITIVE_EXIF_TAGS: List<String> = listOf(
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        )

        internal val GPS_EXIF_TAGS: List<String> = listOf(
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE,
            ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_GPS_DATESTAMP,
            ExifInterface.TAG_GPS_PROCESSING_METHOD,
            ExifInterface.TAG_GPS_AREA_INFORMATION,
        )
    }
}
