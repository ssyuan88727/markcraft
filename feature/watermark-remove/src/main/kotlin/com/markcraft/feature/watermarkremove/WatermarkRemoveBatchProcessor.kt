package com.markcraft.feature.watermarkremove

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.contract.BatchImageProcessor
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local fallback guard for [BatchJobType.REMOVE] (SPEC_DELTA_V2.md §1.1).
 *
 * Per SPEC_DELTA_V2, watermark removal runs exclusively on the paired Desktop GPU Server
 * via `DesktopRemoteBatchRunner`. Low-quality local phone inpainting fallback is disabled;
 * if a REMOVE item ever reaches the local processor path, it fails fast with [AppError.DesktopOffline].
 */
@Singleton
class WatermarkRemoveBatchProcessor @Inject constructor() : BatchImageProcessor {

    override val supportedJobType: BatchJobType = BatchJobType.REMOVE

    override suspend fun process(item: BatchJobItem): AppResult<String> =
        AppResult.Failure(AppError.DesktopOffline(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP))
}
