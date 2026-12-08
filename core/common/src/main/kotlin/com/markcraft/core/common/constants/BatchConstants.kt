package com.markcraft.core.common.constants

/**
 * Single Source of Truth (SSOT) for global batch, media, and watermark constants.
 * Must be referenced by UI, Pickers, Workers, and Repositories without hardcoding.
 */
object BatchConstants {
    /** Maximum number of images allowed in a single batch selection/execution. */
    const val MAX_BATCH_SIZE: Int = 100

    /** Maximum number of finished batch job history records retained in Room. */
    const val MAX_HISTORY_RECORDS: Int = 10

    /** Maximum long-edge resolution (px) for batch thumbnail grids (SPEC.md 5.1). */
    const val THUMBNAIL_MAX_LONG_EDGE_PX: Int = 320

    /** Maximum long-edge resolution (px) for Stage 1 watermark detection input (SPEC.md 3.1.1). */
    const val DETECTION_MAX_LONG_EDGE_PX: Int = 1024

    /** Maximum input side length (px) for local inpainting model inference (SPEC.md 4.2 B). */
    const val INPAINT_MODEL_INPUT_SIZE_PX: Int = 512

    /** Maximum long-edge resolution (px) for editor & comparison previews (SPEC.md 5.1). */
    const val PREVIEW_MAX_LONG_EDGE_PX: Int = 1920

    /** Consecutive DiskFull (ENOSPC) failures before aborting remaining batch items (EC-07). */
    const val CONSECUTIVE_DISK_FULL_LIMIT: Int = 2

    /** Minimum interval (ms) between foreground progress notification updates. */
    const val NOTIFICATION_THROTTLE_MS: Long = 500L

    /** Notification channel ID for foreground batch progress notifications. */
    const val BATCH_NOTIFICATION_CHANNEL_ID: String = "markcraft_batch_progress"

    /** Deep link URI scheme and host targeting the Batch Progress tab. */
    const val DEEP_LINK_SCHEME: String = "markcraft"
    const val DEEP_LINK_BATCH_PROGRESS_HOST: String = "batch-progress"
    const val DEEP_LINK_BATCH_PROGRESS_URI: String = "$DEEP_LINK_SCHEME://$DEEP_LINK_BATCH_PROGRESS_HOST"

    /** WorkManager tag prefix for tracking per-job active workers. */
    const val BATCH_WORK_TAG_PREFIX: String = "markcraft_batch_job_"

    fun batchWorkTag(jobId: String): String = "$BATCH_WORK_TAG_PREFIX$jobId"

    /** Subdirectory name under app cacheDir for staging selected source images. */
    const val BATCH_STAGING_DIR_NAME: String = "batch_staging"

    /** Output filename suffix for watermark removal results. */
    const val WATERMARK_REMOVE_SUFFIX: String = "_clean"

    /** Output filename suffix for watermark addition results. */
    const val WATERMARK_ADD_SUFFIX: String = "_wm"

    /** Non-blocking warning threshold when selected mask area exceeds 50% of image area. */
    const val MASK_AREA_WARNING_THRESHOLD: Float = 0.50f

    /** Maximum character count allowed for text watermark content. */
    const val MAX_WATERMARK_TEXT_LENGTH: Int = 120

    /** Maximum allowed text block width relative to image width before auto-shrinking. */
    const val TEXT_MAX_WIDTH_RATIO: Float = 0.80f

    /** Minimum readable font size floor in pixels. */
    const val MIN_READABLE_TEXT_SIZE_PX: Float = 8f

    /** Default ROI crop padding expansion ratio (range 0.20..0.30). */
    const val DEFAULT_CROP_PADDING_RATIO: Float = 0.25f

    /** Minimum ROI crop padding in pixels for tiny watermarks. */
    const val MIN_CROP_PADDING_PX: Int = 32

    /** Default alpha blending feather radius in pixels (range 4..8). */
    const val DEFAULT_FEATHER_RADIUS_PX: Int = 6
}
