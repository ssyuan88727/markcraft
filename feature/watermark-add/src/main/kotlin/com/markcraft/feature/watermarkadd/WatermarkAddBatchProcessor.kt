package com.markcraft.feature.watermarkadd

import android.graphics.Bitmap
import android.net.Uri
import com.markcraft.core.batch.desktop.BatchJobManifestStore
import com.markcraft.core.batch.desktop.DesktopPresetJsonSerializer
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.contract.BatchImageProcessor
import com.markcraft.core.media.loader.BitmapLoader
import com.markcraft.core.media.loader.ImageSource
import com.markcraft.core.media.saver.MediaStoreSaver
import com.markcraft.core.media.saver.SaveImageRequest
import com.markcraft.core.media.watermark.TextWatermarkRenderer
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local offline fallback batch processor for [BatchJobType.ADD] (SPEC_DELTA_V2.md §1.1 & H-3).
 *
 * Security & Integrity (H-3):
 * - Resolves preset from in-memory [WatermarkAddJobConfigStore] or disk-persisted [BatchJobManifestStore].
 * - NEVER silently falls back to `presetRepository.getDefaultPreset()` if job configuration was lost
 *   after Process Death; fails fast with [AppError.NotFound] so wrong watermarks are never printed.
 */
@Singleton
class WatermarkAddBatchProcessor internal constructor(
    private val bitmapLoader: BitmapLoader,
    private val textWatermarkRenderer: TextWatermarkRenderer,
    private val mediaStoreSaver: MediaStoreSaver,
    private val configStore: WatermarkAddJobConfigStore,
) : BatchImageProcessor {

    private var manifestStore: BatchJobManifestStore? = null

    @Inject
    constructor(
        bitmapLoader: BitmapLoader,
        textWatermarkRenderer: TextWatermarkRenderer,
        mediaStoreSaver: MediaStoreSaver,
        configStore: WatermarkAddJobConfigStore,
        manifestStore: BatchJobManifestStore,
    ) : this(
        bitmapLoader = bitmapLoader,
        textWatermarkRenderer = textWatermarkRenderer,
        mediaStoreSaver = mediaStoreSaver,
        configStore = configStore,
    ) {
        this.manifestStore = manifestStore
    }

    override val supportedJobType: BatchJobType = BatchJobType.ADD

    override suspend fun process(item: BatchJobItem): AppResult<String> {
        val resolved = resolvePresetAndGps(item)
            ?: return AppResult.Failure(
                AppError.NotFound("找不到批次任務浮水印設定（可能因系統重啟遺失），已中止以避免套用錯誤預設浮水印"),
            )
        val (effectivePreset, stripGps) = resolved

        val stagedFile = item.stagingPath?.let(::File)?.takeIf { it.exists() }
        val imageSource = if (stagedFile != null) {
            ImageSource.LocalFile(stagedFile)
        } else {
            ImageSource.ContentUri(Uri.parse(item.sourceUri))
        }

        val loaded = when (
            val loadResult = bitmapLoader.loadBitmap(
                source = imageSource,
                maxLongEdgePx = null,
                checkHeapSafety = true,
            )
        ) {
            is AppResult.Success -> loadResult.data
            is AppResult.Failure -> return loadResult
        }

        var renderedBitmap: Bitmap? = null
        try {
            renderedBitmap = when (
                val renderResult = textWatermarkRenderer.render(
                    sourceBitmap = loaded.bitmap,
                    preset = effectivePreset,
                )
            ) {
                is AppResult.Success -> renderResult.data
                is AppResult.Failure -> return renderResult
            }

            return when (
                val saveResult = mediaStoreSaver.save(
                    SaveImageRequest(
                        bitmap = renderedBitmap,
                        originalDisplayName = item.displayName,
                        jobType = BatchJobType.ADD,
                        sourceMimeType = loaded.mimeType,
                        sourceExifFile = stagedFile,
                        stripGpsMetadata = stripGps,
                    ),
                )
            ) {
                is AppResult.Success -> AppResult.Success(saveResult.data.outputUri.toString())
                is AppResult.Failure -> saveResult
            }
        } finally {
            if (renderedBitmap != null && !renderedBitmap.isRecycled) {
                renderedBitmap.recycle()
            }
            if (!loaded.bitmap.isRecycled) {
                loaded.bitmap.recycle()
            }
        }
    }

    private fun resolvePresetAndGps(item: BatchJobItem): Pair<WatermarkPreset, Boolean>? {
        val snapshot = configStore.getSnapshot(item.jobId)
        if (snapshot != null) {
            return snapshot.resolvePresetFor(item.sequenceIndex) to snapshot.stripGpsMetadata
        }
        val manifest = manifestStore?.load(item.jobId) ?: return null
        val itemJson = manifest.perItemConfigJson[item.sequenceIndex] ?: manifest.globalConfigJson ?: return null
        val preset = DesktopPresetJsonSerializer.fromJson(itemJson) ?: return null
        return preset to manifest.stripGpsMetadata
    }
}
