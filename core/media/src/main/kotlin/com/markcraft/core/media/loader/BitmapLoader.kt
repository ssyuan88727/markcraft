package com.markcraft.core.media.loader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Unified image source supporting either a staged local file (preferred) or a content URI.
 */
sealed interface ImageSource {
    data class LocalFile(val file: File) : ImageSource
    data class ContentUri(val uri: Uri) : ImageSource
}

/**
 * Decoded upright (EXIF-corrected) bitmap along with its original metadata.
 */
data class LoadedBitmap(
    val bitmap: Bitmap,
    val originalSize: ImageSize,
    val mimeType: String?,
    val exifOrientation: Int,
)

interface BitmapLoader {
    suspend fun decodeUprightBounds(source: ImageSource): AppResult<ImageSize>

    suspend fun loadBitmap(
        source: ImageSource,
        maxLongEdgePx: Int? = null,
        checkHeapSafety: Boolean = true,
    ): AppResult<LoadedBitmap>
}

/**
 * Safe image decoder providing power-of-two `inSampleSize` downsampling,
 * JVM Heap OOM pre-check for ultra-high-resolution images, and EXIF orientation correction
 * (SPEC.md 4.4 & 5.1).
 */
@Singleton
class DefaultBitmapLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : BitmapLoader {

    override suspend fun decodeUprightBounds(source: ImageSource): AppResult<ImageSize> =
        withContext(ioDispatcher) {
            try {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val boundsStream = openStream(source)
                    ?: return@withContext AppResult.Failure(AppError.IoError("無法開啟圖片來源"))
                boundsStream.use { BitmapFactory.decodeStream(it, null, options) }

                if (options.outWidth <= 0 || options.outHeight <= 0) {
                    return@withContext AppResult.Failure(
                        AppError.DecodeError("圖片檔案損毀或格式不支援"),
                    )
                }

                val orientation = readExifOrientation(source)
                val upright = uprightDimensions(options.outWidth, options.outHeight, orientation)
                AppResult.Success(upright)
            } catch (e: SecurityException) {
                AppResult.Failure(AppError.PermissionDenied("無權限存取圖片來源"))
            } catch (e: IOException) {
                AppResult.Failure(AppError.IoError("讀取圖片尺寸失敗：${e.message}", cause = e))
            }
        }

    override suspend fun loadBitmap(
        source: ImageSource,
        maxLongEdgePx: Int?,
        checkHeapSafety: Boolean,
    ): AppResult<LoadedBitmap> = withContext(ioDispatcher) {
        try {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = openStream(source)
                ?: return@withContext AppResult.Failure(AppError.IoError("無法開啟圖片來源"))
            boundsStream.use { BitmapFactory.decodeStream(it, null, boundsOptions) }

            val rawWidth = boundsOptions.outWidth
            val rawHeight = boundsOptions.outHeight
            if (rawWidth <= 0 || rawHeight <= 0) {
                return@withContext AppResult.Failure(
                    AppError.DecodeError("圖片檔案損毀或格式不支援"),
                )
            }

            val orientation = readExifOrientation(source)
            val uprightOriginalSize = uprightDimensions(rawWidth, rawHeight, orientation)
            val sampleSize = computeInSampleSize(rawWidth, rawHeight, maxLongEdgePx)

            if (checkHeapSafety) {
                val sampledW = max(1, rawWidth / sampleSize)
                val sampledH = max(1, rawHeight / sampleSize)
                val estimatedBytes = sampledW.toLong() * sampledH.toLong() * BYTES_PER_ARGB_PIXEL
                if (!hasSufficientHeap(estimatedBytes)) {
                    return@withContext AppResult.Failure(
                        AppError.OutOfMemory(
                            "圖片解析度過高（${uprightOriginalSize.width}x${uprightOriginalSize.height}），目前可用記憶體不足",
                        ),
                    )
                }
            }

            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            val decoded = openStream(source)?.use { BitmapFactory.decodeStream(it, null, decodeOptions) }
                ?: return@withContext AppResult.Failure(
                    AppError.DecodeError("圖片解碼失敗或格式不支援"),
                )

            val uprightBitmap = applyExifOrientation(decoded, orientation)
            val finalBitmap = scaleDownIfExceedsMaxLongEdge(uprightBitmap, maxLongEdgePx)
            val mimeType = boundsOptions.outMimeType ?: resolveMimeType(source)

            AppResult.Success(
                LoadedBitmap(
                    bitmap = finalBitmap,
                    originalSize = uprightOriginalSize,
                    mimeType = mimeType,
                    exifOrientation = orientation,
                ),
            )
        } catch (e: OutOfMemoryError) {
            AppResult.Failure(AppError.OutOfMemory("載入圖片時發生記憶體不足", cause = e))
        } catch (e: SecurityException) {
            AppResult.Failure(AppError.PermissionDenied("無權限讀取圖片來源"))
        } catch (e: IOException) {
            AppResult.Failure(AppError.IoError("讀取圖片失敗：${e.message}", cause = e))
        }
    }

    private fun openStream(source: ImageSource): InputStream? = when (source) {
        is ImageSource.LocalFile -> if (source.file.exists()) source.file.inputStream() else null
        is ImageSource.ContentUri -> context.contentResolver.openInputStream(source.uri)
    }

    private fun resolveMimeType(source: ImageSource): String? = when (source) {
        is ImageSource.LocalFile -> null
        is ImageSource.ContentUri -> runCatching {
            context.contentResolver.getType(source.uri)
        }.getOrNull()
    }

    private fun readExifOrientation(source: ImageSource): Int = runCatching {
        when (source) {
            is ImageSource.LocalFile -> ExifInterface(source.file).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )

            is ImageSource.ContentUri -> context.contentResolver.openInputStream(source.uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun hasSufficientHeap(estimatedBitmapBytes: Long): Boolean {
        val runtime = Runtime.getRuntime()
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        val availableBytes = runtime.maxMemory() - usedBytes
        // Require 2.5x headroom to safely hold decoded bitmap + optional EXIF rotation copy
        return availableBytes > (estimatedBitmapBytes * HEAP_SAFETY_MULTIPLIER).toLong()
    }

    companion object {
        private const val BYTES_PER_ARGB_PIXEL = 4L
        private const val HEAP_SAFETY_MULTIPLIER = 2.5

        internal fun computeInSampleSize(
            rawWidth: Int,
            rawHeight: Int,
            maxLongEdgePx: Int?,
        ): Int {
            if (maxLongEdgePx == null || maxLongEdgePx <= 0) return 1
            val longEdge = max(rawWidth, rawHeight)
            var sampleSize = 1
            while ((longEdge / sampleSize) > maxLongEdgePx) {
                sampleSize *= 2
            }
            return sampleSize
        }

        internal fun scaleDownIfExceedsMaxLongEdge(
            bitmap: Bitmap,
            maxLongEdgePx: Int?,
        ): Bitmap {
            if (maxLongEdgePx == null || maxLongEdgePx <= 0) return bitmap
            val longEdge = max(bitmap.width, bitmap.height)
            if (longEdge <= maxLongEdgePx) return bitmap

            val scale = maxLongEdgePx.toFloat() / longEdge.toFloat()
            val targetW = max(1, (bitmap.width * scale).roundToInt())
            val targetH = max(1, (bitmap.height * scale).roundToInt())
            val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            if (scaled !== bitmap) {
                bitmap.recycle()
            }
            return scaled
        }

        internal fun uprightDimensions(width: Int, height: Int, orientation: Int): ImageSize =
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_TRANSVERSE,
                -> ImageSize(width = height, height = width)

                else -> ImageSize(width = width, height = height)
            }

        internal fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                    matrix.setRotate(180f)
                    matrix.postScale(-1f, 1f)
                }

                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.setRotate(90f)
                    matrix.postScale(-1f, 1f)
                }

                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.setRotate(-90f)
                    matrix.postScale(-1f, 1f)
                }

                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
                else -> return bitmap
            }

            val rotated = Bitmap.createBitmap(
                bitmap,
                0,
                0,
                bitmap.width,
                bitmap.height,
                matrix,
                true,
            )
            if (rotated !== bitmap) {
                bitmap.recycle()
            }
            return rotated
        }
    }
}
