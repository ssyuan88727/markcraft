package com.markcraft.core.common.geometry

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Resolution-independent point in normalized image space [0f, 1f] x [0f, 1f].
 */
data class NormalizedPoint(
    val x: Float,
    val y: Float,
) {
    fun clamped(): NormalizedPoint = NormalizedPoint(
        x = x.coerceIn(0f, 1f),
        y = y.coerceIn(0f, 1f),
    )

    fun isValid(): Boolean = x in 0f..1f && y in 0f..1f
}

/**
 * Resolution-independent axis-aligned bounding box in normalized space [0f, 1f].
 */
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = max(0f, right - left)
    val height: Float get() = max(0f, bottom - top)
    val centerX: Float get() = left + width / 2f
    val centerY: Float get() = top + height / 2f
    val area: Float get() = width * height
    val aspectRatio: Float get() = if (height > 0f) width / height else 0f

    fun isValid(): Boolean =
        left in 0f..1f &&
            top in 0f..1f &&
            right in 0f..1f &&
            bottom in 0f..1f &&
            right > left &&
            bottom > top

    fun clamped(): NormalizedRect {
        val cLeft = min(left, right).coerceIn(0f, 1f)
        val cRight = max(left, right).coerceIn(0f, 1f)
        val cTop = min(top, bottom).coerceIn(0f, 1f)
        val cBottom = max(top, bottom).coerceIn(0f, 1f)
        return NormalizedRect(left = cLeft, top = cTop, right = cRight, bottom = cBottom)
    }

    /**
     * Computes Intersection-over-Union (IoU) with [other] in [0f, 1f].
     */
    fun iou(other: NormalizedRect): Float {
        val interLeft = max(left, other.left)
        val interTop = max(top, other.top)
        val interRight = min(right, other.right)
        val interBottom = min(bottom, other.bottom)
        val interArea = max(0f, interRight - interLeft) * max(0f, interBottom - interTop)
        if (interArea <= 0f) return 0f
        val unionArea = area + other.area - interArea
        return if (unionArea > 0f) interArea / unionArea else 0f
    }

    companion object {
        fun fromCenter(
            centerX: Float,
            centerY: Float,
            width: Float,
            height: Float,
        ): NormalizedRect {
            val halfW = max(0f, width) / 2f
            val halfH = max(0f, height) / 2f
            return NormalizedRect(
                left = centerX - halfW,
                top = centerY - halfH,
                right = centerX + halfW,
                bottom = centerY + halfH,
            ).clamped()
        }
    }
}

/**
 * Pixel dimensions of an upright (EXIF-corrected) image.
 */
data class ImageSize(
    val width: Int,
    val height: Int,
) {
    init {
        require(width > 0) { "Image width must be positive, was $width" }
        require(height > 0) { "Image height must be positive, was $height" }
    }

    val shortEdge: Int get() = min(width, height)
    val longEdge: Int get() = max(width, height)
    val aspectRatio: Float get() = width.toFloat() / height.toFloat()
}

/**
 * Aspect ratio classification buckets used by habit rule indexing.
 */
enum class AspectRatioBucket {
    WIDE_BANNER,
    SQUARE_LOGO,
    TALL_STRIP;

    companion object {
        private const val WIDE_THRESHOLD = 1.8f
        private const val TALL_THRESHOLD = 0.55f

        fun fromAspectRatio(aspectRatio: Float): AspectRatioBucket = when {
            aspectRatio >= WIDE_THRESHOLD -> WIDE_BANNER
            aspectRatio <= TALL_THRESHOLD -> TALL_STRIP
            else -> SQUARE_LOGO
        }

        fun fromRect(rect: NormalizedRect): AspectRatioBucket =
            fromAspectRatio(rect.aspectRatio)
    }
}

/**
 * Spatial bucketing helper mapping normalized center coordinates to a discrete grid key
 * (e.g., "R4_C4" for the bottom-right cell of a 5x5 grid).
 */
object PositionBucket {
    const val DEFAULT_GRID_SIZE: Int = 5

    fun fromNormalizedCenter(
        centerX: Float,
        centerY: Float,
        gridRows: Int = DEFAULT_GRID_SIZE,
        gridCols: Int = DEFAULT_GRID_SIZE,
    ): String {
        require(gridRows > 0 && gridCols > 0) { "Grid dimensions must be positive" }
        val clampedX = centerX.coerceIn(0f, 1f)
        val clampedY = centerY.coerceIn(0f, 1f)
        val row = floor(clampedY * gridRows).toInt().coerceIn(0, gridRows - 1)
        val col = floor(clampedX * gridCols).toInt().coerceIn(0, gridCols - 1)
        return "R${row}_C${col}"
    }
}
