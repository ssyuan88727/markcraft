package com.markcraft.core.media.geometry

import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.geometry.NormalizedPoint
import com.markcraft.core.common.geometry.NormalizedRect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Point in Compose Canvas / Screen pixel space.
 */
data class ScreenPoint(
    val x: Float,
    val y: Float,
)

/**
 * Axis-aligned rectangle in Screen pixel space.
 */
data class ScreenRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = max(0f, right - left)
    val height: Float get() = max(0f, bottom - top)
}

/**
 * Point in upright original image pixel space [0, W] x [0, H].
 */
data class PixelPoint(
    val x: Float,
    val y: Float,
)

/**
 * Axis-aligned integer bounding box in upright original image pixel space [0, W] x [0, H].
 */
data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = max(0, right - left)
    val height: Int get() = max(0, bottom - top)
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

/**
 * Describes the Compose viewport dimensions and interactive zoom/pan transform
 * applied on top of `ContentScale.Fit` letterboxing.
 */
data class ViewportTransform(
    val viewportWidth: Float,
    val viewportHeight: Float,
    val zoomScale: Float = 1f,
    val panOffsetX: Float = 0f,
    val panOffsetY: Float = 0f,
) {
    init {
        require(viewportWidth > 0f) { "viewportWidth must be positive" }
        require(viewportHeight > 0f) { "viewportHeight must be positive" }
        require(zoomScale > 0f) { "zoomScale must be positive" }
    }
}

/**
 * Unified three-space coordinate converter (SPEC.md 4.1):
 *   Screen Space <-> Normalized Space [0, 1] <-> Original Image Pixel Space [0, W] x [0, H].
 *
 * Single Source of Truth for touch editing, mask rendering, detection mapping, and full-res output.
 */
class CoordinateMapper(
    val imageSize: ImageSize,
    val viewport: ViewportTransform,
) {
    /** Base `ContentScale.Fit` rectangle inside the viewport before user zoom/pan. */
    val baseFitRect: ScreenRect = computeFitRect(
        viewportWidth = viewport.viewportWidth,
        viewportHeight = viewport.viewportHeight,
        imageSize = imageSize,
    )

    /** Effective displayed image rectangle in Screen Space after zoom (around viewport center) & pan. */
    val displayedRect: ScreenRect = run {
        val pivotX = viewport.viewportWidth / 2f
        val pivotY = viewport.viewportHeight / 2f
        fun transformX(x: Float): Float = (x - pivotX) * viewport.zoomScale + pivotX + viewport.panOffsetX
        fun transformY(y: Float): Float = (y - pivotY) * viewport.zoomScale + pivotY + viewport.panOffsetY
        ScreenRect(
            left = transformX(baseFitRect.left),
            top = transformY(baseFitRect.top),
            right = transformX(baseFitRect.right),
            bottom = transformY(baseFitRect.bottom),
        )
    }

    // --- Screen <-> Normalized ---

    fun screenToNormalized(point: ScreenPoint, clamp: Boolean = true): NormalizedPoint {
        val u = if (displayedRect.width > 0f) (point.x - displayedRect.left) / displayedRect.width else 0f
        val v = if (displayedRect.height > 0f) (point.y - displayedRect.top) / displayedRect.height else 0f
        val raw = NormalizedPoint(u, v)
        return if (clamp) raw.clamped() else raw
    }

    fun normalizedToScreen(point: NormalizedPoint): ScreenPoint = ScreenPoint(
        x = displayedRect.left + point.x * displayedRect.width,
        y = displayedRect.top + point.y * displayedRect.height,
    )

    fun screenToNormalized(rect: ScreenRect, clamp: Boolean = true): NormalizedRect {
        val topLeft = screenToNormalized(ScreenPoint(rect.left, rect.top), clamp = clamp)
        val bottomRight = screenToNormalized(ScreenPoint(rect.right, rect.bottom), clamp = clamp)
        val raw = NormalizedRect(
            left = min(topLeft.x, bottomRight.x),
            top = min(topLeft.y, bottomRight.y),
            right = max(topLeft.x, bottomRight.x),
            bottom = max(topLeft.y, bottomRight.y),
        )
        return if (clamp) raw.clamped() else raw
    }

    fun normalizedToScreen(rect: NormalizedRect): ScreenRect {
        val topLeft = normalizedToScreen(NormalizedPoint(rect.left, rect.top))
        val bottomRight = normalizedToScreen(NormalizedPoint(rect.right, rect.bottom))
        return ScreenRect(
            left = topLeft.x,
            top = topLeft.y,
            right = bottomRight.x,
            bottom = bottomRight.y,
        )
    }

    // --- Normalized <-> Original Image Pixel ---

    fun normalizedToPixel(point: NormalizedPoint): PixelPoint =
        normalizedToPixel(point, imageSize)

    fun pixelToNormalized(point: PixelPoint, clamp: Boolean = true): NormalizedPoint =
        pixelToNormalized(point, imageSize, clamp)

    fun normalizedToPixel(rect: NormalizedRect): PixelRect =
        normalizedToPixel(rect, imageSize)

    fun pixelToNormalized(rect: PixelRect, clamp: Boolean = true): NormalizedRect =
        pixelToNormalized(rect, imageSize, clamp)

    // --- Screen <-> Original Image Pixel ---

    fun screenToPixel(point: ScreenPoint, clamp: Boolean = true): PixelPoint =
        normalizedToPixel(screenToNormalized(point, clamp = clamp))

    fun pixelToScreen(point: PixelPoint): ScreenPoint =
        normalizedToScreen(pixelToNormalized(point, clamp = false))

    fun screenToPixel(rect: ScreenRect, clamp: Boolean = true): PixelRect =
        normalizedToPixel(screenToNormalized(rect, clamp = clamp))

    fun pixelToScreen(rect: PixelRect): ScreenRect =
        normalizedToScreen(pixelToNormalized(rect, clamp = false))

    companion object {
        fun computeFitRect(
            viewportWidth: Float,
            viewportHeight: Float,
            imageSize: ImageSize,
        ): ScreenRect {
            val scale = min(
                viewportWidth / imageSize.width.toFloat(),
                viewportHeight / imageSize.height.toFloat(),
            )
            val drawnW = imageSize.width * scale
            val drawnH = imageSize.height * scale
            val offsetX = (viewportWidth - drawnW) / 2f
            val offsetY = (viewportHeight - drawnH) / 2f
            return ScreenRect(
                left = offsetX,
                top = offsetY,
                right = offsetX + drawnW,
                bottom = offsetY + drawnH,
            )
        }

        fun normalizedToPixel(point: NormalizedPoint, imageSize: ImageSize): PixelPoint = PixelPoint(
            x = point.x * imageSize.width.toFloat(),
            y = point.y * imageSize.height.toFloat(),
        )

        fun pixelToNormalized(
            point: PixelPoint,
            imageSize: ImageSize,
            clamp: Boolean = true,
        ): NormalizedPoint {
            val raw = NormalizedPoint(
                x = point.x / imageSize.width.toFloat(),
                y = point.y / imageSize.height.toFloat(),
            )
            return if (clamp) raw.clamped() else raw
        }

        fun normalizedToPixel(rect: NormalizedRect, imageSize: ImageSize): PixelRect {
            val clamped = rect.clamped()
            val left = floor(clamped.left * imageSize.width).toInt().coerceIn(0, imageSize.width)
            val top = floor(clamped.top * imageSize.height).toInt().coerceIn(0, imageSize.height)
            val right = ceil(clamped.right * imageSize.width).toInt().coerceIn(left, imageSize.width)
            val bottom = ceil(clamped.bottom * imageSize.height).toInt().coerceIn(top, imageSize.height)
            return PixelRect(left = left, top = top, right = right, bottom = bottom)
        }

        fun pixelToNormalized(
            rect: PixelRect,
            imageSize: ImageSize,
            clamp: Boolean = true,
        ): NormalizedRect {
            val raw = NormalizedRect(
                left = rect.left.toFloat() / imageSize.width.toFloat(),
                top = rect.top.toFloat() / imageSize.height.toFloat(),
                right = rect.right.toFloat() / imageSize.width.toFloat(),
                bottom = rect.bottom.toFloat() / imageSize.height.toFloat(),
            )
            return if (clamp) raw.clamped() else raw
        }
    }
}
