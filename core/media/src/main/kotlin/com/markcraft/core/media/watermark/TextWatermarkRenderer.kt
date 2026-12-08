package com.markcraft.core.media.watermark

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.di.DefaultDispatcher
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.model.WatermarkFontStyle
import com.markcraft.core.common.model.WatermarkGridPosition
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.model.WatermarkTextAlignment
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Computed typography metrics after 80% max-width clamping (SPEC.md 4.3).
 */
data class WatermarkTypographyMetrics(
    val initialFontSizePx: Float,
    val finalFontSizePx: Float,
    val marginPx: Float,
    val shadowRadiusPx: Float,
    val strokeWidthPx: Float,
    val layoutWidthPx: Int,
    val wasWidthClamped: Boolean,
)

/**
 * Final positioned and boundary-corrected text block geometry in image pixel space.
 */
data class WatermarkPlacement(
    val boxLeft: Float,
    val boxTop: Float,
    val boxWidth: Float,
    val boxHeight: Float,
    val pivotX: Float,
    val pivotY: Float,
    val rotationDegrees: Float,
) {
    /** Axis-aligned bounding box of the rotated text block. */
    fun rotatedAabb(): FloatArray {
        val rad = Math.toRadians(rotationDegrees.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()
        val halfW = (boxWidth * cosA + boxHeight * sinA) / 2f
        val halfH = (boxWidth * sinA + boxHeight * cosA) / 2f
        return floatArrayOf(
            pivotX - halfW,
            pivotY - halfH,
            pivotX + halfW,
            pivotY + halfH,
        )
    }
}

/**
 * Adaptive text watermark rendering engine (SPEC.md 4.3, EC-06):
 * - Short-edge proportional font sizing & margins
 * - 80% max image width anti-overflow clamping (proportional shadow & stroke rescaling)
 * - Multi-line StaticLayout with font style, line spacing multiplier, and alignment
 * - 3x3 grid anchoring with rotated AABB boundary correction
 * - Layered rendering: original -> drop shadow -> round-join stroke -> fill with opacity
 */
@Singleton
class TextWatermarkRenderer @Inject constructor(
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) {

    suspend fun render(
        sourceBitmap: Bitmap,
        preset: WatermarkPreset,
    ): AppResult<Bitmap> = withContext(defaultDispatcher) {
        if (sourceBitmap.isRecycled || sourceBitmap.width <= 0 || sourceBitmap.height <= 0) {
            return@withContext AppResult.Failure(AppError.InvalidInput("原圖 Bitmap 無效或已釋放"))
        }

        val sanitized = WatermarkPresetValidator.sanitize(preset)
        if (sanitized.textContent.isBlank()) {
            return@withContext AppResult.Failure(
                AppError.InvalidInput(message = "浮水印文字內容不可為空白", field = "textContent"),
            )
        }

        val outputBitmap = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: return@withContext AppResult.Failure(AppError.OutOfMemory("無法建立輸出 Bitmap"))

        try {
            val imageSize = ImageSize(outputBitmap.width, outputBitmap.height)
            val typeface = resolveTypeface(sanitized.fontStyle)
            val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
            }

            val metrics = computeTypographyMetrics(
                imageSize = imageSize,
                preset = sanitized,
                measureLineWidth = { line, fontSizePx ->
                    measurePaint.textSize = fontSizePx
                    measurePaint.measureText(line)
                },
            )

            val alignment = resolveAlignment(sanitized.textAlignment)
            val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
                textSize = metrics.finalFontSizePx
            }

            val staticLayout = buildStaticLayout(
                text = sanitized.textContent,
                paint = basePaint,
                widthPx = metrics.layoutWidthPx,
                alignment = alignment,
                lineSpacingMultiplier = sanitized.lineSpacingMultiplier,
            )

            val placement = computePlacement(
                imageSize = imageSize,
                boxWidth = staticLayout.width.toFloat(),
                boxHeight = staticLayout.height.toFloat(),
                marginPx = metrics.marginPx,
                gridPosition = sanitized.gridPosition,
                rotationDegrees = sanitized.rotationDegrees,
            )

            val canvas = Canvas(outputBitmap)
            val layerAlpha = (sanitized.opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                alpha = layerAlpha
            }

            // Draw the entire watermark composite (shadow + optional stroke + single fill pass)
            // into an offscreen alpha layer so overall opacity is applied exactly once without
            // double-blending distortion between shadow and fill.
            val layerSaveCount = canvas.saveLayer(
                0f,
                0f,
                outputBitmap.width.toFloat(),
                outputBitmap.height.toFloat(),
                layerPaint,
            )
            if (placement.rotationDegrees != 0f) {
                canvas.rotate(placement.rotationDegrees, placement.pivotX, placement.pivotY)
            }
            canvas.translate(placement.boxLeft, placement.boxTop)

            val hasShadow = sanitized.shadowEnabled && metrics.shadowRadiusPx > 0f
            val hasStroke = sanitized.strokeEnabled && metrics.strokeWidthPx > 0f
            val shadowOffset = max(1f, metrics.shadowRadiusPx * SHADOW_OFFSET_FACTOR)

            // Layer 2 & 3: Optional outer stroke (carries drop shadow when both stroke & shadow are enabled)
            if (hasStroke) {
                val strokePaint = TextPaint(basePaint).apply {
                    style = Paint.Style.STROKE
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                    strokeWidth = metrics.strokeWidthPx
                    color = sanitized.strokeColorArgb
                    if (hasShadow) {
                        setShadowLayer(
                            metrics.shadowRadiusPx,
                            shadowOffset,
                            shadowOffset,
                            sanitized.shadowColorArgb,
                        )
                    }
                }
                val strokeLayout = buildStaticLayout(
                    text = sanitized.textContent,
                    paint = strokePaint,
                    widthPx = metrics.layoutWidthPx,
                    alignment = alignment,
                    lineSpacingMultiplier = sanitized.lineSpacingMultiplier,
                )
                strokeLayout.draw(canvas)
            }

            // Layer 4: Single primary fill pass (carries drop shadow when stroke is disabled)
            val fillPaint = TextPaint(basePaint).apply {
                style = Paint.Style.FILL
                color = sanitized.textColorArgb
                if (hasShadow && !hasStroke) {
                    setShadowLayer(
                        metrics.shadowRadiusPx,
                        shadowOffset,
                        shadowOffset,
                        sanitized.shadowColorArgb,
                    )
                }
            }
            val fillLayout = buildStaticLayout(
                text = sanitized.textContent,
                paint = fillPaint,
                widthPx = metrics.layoutWidthPx,
                alignment = alignment,
                lineSpacingMultiplier = sanitized.lineSpacingMultiplier,
            )
            fillLayout.draw(canvas)

            canvas.restoreToCount(layerSaveCount)
            AppResult.Success(outputBitmap)
        } catch (e: OutOfMemoryError) {
            if (!outputBitmap.isRecycled) outputBitmap.recycle()
            AppResult.Failure(AppError.OutOfMemory("繪製文字浮水印時記憶體不足", cause = e))
        }
    }

    private fun buildStaticLayout(
        text: String,
        paint: TextPaint,
        widthPx: Int,
        alignment: Layout.Alignment,
        lineSpacingMultiplier: Float,
    ): StaticLayout = StaticLayout.Builder
        .obtain(text, 0, text.length, paint, max(1, widthPx))
        .setAlignment(alignment)
        .setLineSpacing(0f, lineSpacingMultiplier)
        .setIncludePad(false)
        .build()

    companion object {
        private const val SHADOW_OFFSET_FACTOR = 0.35f

        /**
         * Pure typography metric computation with 80% max-width anti-overflow clamping
         * and proportional shadow/stroke rescaling (SPEC.md 4.3 & EC-06).
         */
        fun computeTypographyMetrics(
            imageSize: ImageSize,
            preset: WatermarkPreset,
            measureLineWidth: (line: String, fontSizePx: Float) -> Float,
        ): WatermarkTypographyMetrics {
            val shortEdge = imageSize.shortEdge.toFloat()
            val initialFontSize = max(
                BatchConstants.MIN_READABLE_TEXT_SIZE_PX,
                shortEdge * preset.shortEdgeScaleRatio,
            )
            val marginPx = shortEdge * preset.marginRatio
            val maxAllowedWidth = max(1f, imageSize.width * BatchConstants.TEXT_MAX_WIDTH_RATIO)

            val lines = preset.textContent.split('\n').ifEmpty { listOf(preset.textContent) }
            val initialStrokePadding = if (preset.strokeEnabled) {
                initialFontSize * preset.strokeWidthRatio * 2f
            } else {
                0f
            }
            val measuredMaxLineWidth = lines
                .maxOfOrNull { line -> measureLineWidth(line, initialFontSize) + initialStrokePadding }
                ?.coerceAtLeast(1f)
                ?: 1f

            val wasClamped = measuredMaxLineWidth > maxAllowedWidth
            val finalFontSize = if (wasClamped) {
                max(
                    BatchConstants.MIN_READABLE_TEXT_SIZE_PX,
                    initialFontSize * (maxAllowedWidth / measuredMaxLineWidth),
                )
            } else {
                initialFontSize
            }

            val finalStrokeWidth = if (preset.strokeEnabled) {
                finalFontSize * preset.strokeWidthRatio
            } else {
                0f
            }
            val finalShadowRadius = if (preset.shadowEnabled) {
                finalFontSize * preset.shadowRadiusRatio
            } else {
                0f
            }

            val finalMeasuredWidth = if (wasClamped) {
                lines.maxOfOrNull { line -> measureLineWidth(line, finalFontSize) + finalStrokeWidth * 2f }
                    ?.coerceAtLeast(1f)
                    ?: 1f
            } else {
                measuredMaxLineWidth
            }

            val layoutWidthPx = ceil(min(finalMeasuredWidth, maxAllowedWidth)).toInt().coerceAtLeast(1)

            return WatermarkTypographyMetrics(
                initialFontSizePx = initialFontSize,
                finalFontSizePx = finalFontSize,
                marginPx = marginPx,
                shadowRadiusPx = finalShadowRadius,
                strokeWidthPx = finalStrokeWidth,
                layoutWidthPx = layoutWidthPx,
                wasWidthClamped = wasClamped,
            )
        }

        /**
         * Computes 3x3 grid anchor coordinates and shifts the geometric center inward
         * whenever rotation would push the rotated AABB outside the safe margin bounds.
         */
        fun computePlacement(
            imageSize: ImageSize,
            boxWidth: Float,
            boxHeight: Float,
            marginPx: Float,
            gridPosition: WatermarkGridPosition,
            rotationDegrees: Float,
        ): WatermarkPlacement {
            val w = imageSize.width.toFloat()
            val h = imageSize.height.toFloat()

            val baseLeft = when (gridPosition) {
                WatermarkGridPosition.TOP_LEFT,
                WatermarkGridPosition.MIDDLE_LEFT,
                WatermarkGridPosition.BOTTOM_LEFT,
                -> marginPx

                WatermarkGridPosition.TOP_CENTER,
                WatermarkGridPosition.CENTER,
                WatermarkGridPosition.BOTTOM_CENTER,
                -> (w - boxWidth) / 2f

                WatermarkGridPosition.TOP_RIGHT,
                WatermarkGridPosition.MIDDLE_RIGHT,
                WatermarkGridPosition.BOTTOM_RIGHT,
                -> w - marginPx - boxWidth
            }

            val baseTop = when (gridPosition) {
                WatermarkGridPosition.TOP_LEFT,
                WatermarkGridPosition.TOP_CENTER,
                WatermarkGridPosition.TOP_RIGHT,
                -> marginPx

                WatermarkGridPosition.MIDDLE_LEFT,
                WatermarkGridPosition.CENTER,
                WatermarkGridPosition.MIDDLE_RIGHT,
                -> (h - boxHeight) / 2f

                WatermarkGridPosition.BOTTOM_LEFT,
                WatermarkGridPosition.BOTTOM_CENTER,
                WatermarkGridPosition.BOTTOM_RIGHT,
                -> h - marginPx - boxHeight
            }

            var cx = baseLeft + boxWidth / 2f
            var cy = baseTop + boxHeight / 2f

            val rad = Math.toRadians(rotationDegrees.toDouble())
            val cosA = abs(cos(rad)).toFloat()
            val sinA = abs(sin(rad)).toFloat()
            val rotHalfW = (boxWidth * cosA + boxHeight * sinA) / 2f
            val rotHalfH = (boxWidth * sinA + boxHeight * cosA) / 2f

            val minCx = marginPx + rotHalfW
            val maxCx = w - marginPx - rotHalfW
            cx = if (minCx <= maxCx) {
                cx.coerceIn(minCx, maxCx)
            } else {
                w / 2f
            }

            val minCy = marginPx + rotHalfH
            val maxCy = h - marginPx - rotHalfH
            cy = if (minCy <= maxCy) {
                cy.coerceIn(minCy, maxCy)
            } else {
                h / 2f
            }

            return WatermarkPlacement(
                boxLeft = cx - boxWidth / 2f,
                boxTop = cy - boxHeight / 2f,
                boxWidth = boxWidth,
                boxHeight = boxHeight,
                pivotX = cx,
                pivotY = cy,
                rotationDegrees = rotationDegrees,
            )
        }

        internal fun resolveTypeface(fontStyle: WatermarkFontStyle): Typeface = when (fontStyle) {
            WatermarkFontStyle.SANS_NORMAL -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            WatermarkFontStyle.SANS_BOLD -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            WatermarkFontStyle.SANS_ITALIC -> Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
            WatermarkFontStyle.SERIF_NORMAL -> Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            WatermarkFontStyle.SERIF_BOLD -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
            WatermarkFontStyle.MONOSPACE -> Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }

        internal fun resolveAlignment(alignment: WatermarkTextAlignment): Layout.Alignment =
            when (alignment) {
                WatermarkTextAlignment.LEFT -> Layout.Alignment.ALIGN_NORMAL
                WatermarkTextAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                WatermarkTextAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            }

        internal fun applyOpacity(argb: Int, opacity: Float): Int {
            val baseAlpha = Color.alpha(argb)
            val scaledAlpha = (baseAlpha * opacity.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
            return Color.argb(scaledAlpha, Color.red(argb), Color.green(argb), Color.blue(argb))
        }
    }
}
