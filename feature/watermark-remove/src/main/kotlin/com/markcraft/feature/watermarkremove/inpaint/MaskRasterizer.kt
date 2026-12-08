package com.markcraft.feature.watermarkremove.inpaint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.feature.watermarkremove.FreehandStroke
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Rasterizes resolution-independent normalized [FreehandStroke] paths into a binary mask
 * and computes combined mask coverage area ratio for the 50% warning threshold (SPEC.md 3.1.2).
 */
object MaskRasterizer {

    fun rasterizeFreehandStrokes(
        strokes: List<FreehandStroke>,
        width: Int,
        height: Int,
    ): Bitmap? {
        if (strokes.none { !it.isEraser && it.points.isNotEmpty() } || width <= 0 || height <= 0) {
            return null
        }

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        val shortEdge = min(width, height).toFloat()

        val brushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val eraserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val strokeWidthPx = max(2f, shortEdge * stroke.radiusShortEdgeRatio * 2f)
            val paint = if (stroke.isEraser) eraserPaint else brushPaint
            paint.strokeWidth = strokeWidthPx

            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                paint.style = Paint.Style.FILL
                canvas.drawCircle(p.x * width, p.y * height, strokeWidthPx / 2f, paint)
                paint.style = Paint.Style.STROKE
            } else {
                val path = Path()
                val first = stroke.points[0]
                path.moveTo(first.x * width, first.y * height)
                for (i in 1 until stroke.points.size) {
                    val pt = stroke.points[i]
                    path.lineTo(pt.x * width, pt.y * height)
                }
                canvas.drawPath(path, paint)
            }
        }
        return bitmap
    }

    /**
     * Rasterizes both confirmed [maskRects] and [freehandStrokes] into a binary mask PNG
     * (black background + white mask pixels) for uploading to Desktop API v1 `/v1/jobs/{job_id}/items`.
     */
    fun rasterizeCombinedMaskPngBytes(
        maskRects: List<NormalizedRect>,
        freehandStrokes: List<FreehandStroke>,
        width: Int,
        height: Int,
    ): ByteArray? {
        val validRects = maskRects.filter { it.isValid() }
        val hasBrush = freehandStrokes.any { !it.isEraser && it.points.isNotEmpty() }
        if ((validRects.isEmpty() && !hasBrush) || width <= 0 || height <= 0) return null

        val maskBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var freehandLayer: Bitmap? = null
        return try {
            maskBitmap.eraseColor(Color.BLACK)
            val canvas = Canvas(maskBitmap)
            val rectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.FILL
            }
            for (rect in validRects) {
                canvas.drawRect(
                    rect.left * width,
                    rect.top * height,
                    rect.right * width,
                    rect.bottom * height,
                    rectPaint,
                )
            }
            freehandLayer = rasterizeFreehandStrokes(freehandStrokes, width, height)
            if (freehandLayer != null) {
                canvas.drawBitmap(freehandLayer, 0f, 0f, null)
            }
            val out = ByteArrayOutputStream()
            maskBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        } finally {
            if (freehandLayer != null && !freehandLayer.isRecycled) freehandLayer.recycle()
            if (!maskBitmap.isRecycled) maskBitmap.recycle()
        }
    }

    /**
     * Estimates union area coverage ratio in [0f, 1f] of [maskRects] + [freehandStrokes]
     * using a fast 128x128 raster grid (SPEC.md 3.1.2 & EC-04).
     */
    fun computeMaskAreaRatio(
        maskRects: List<NormalizedRect>,
        freehandStrokes: List<FreehandStroke>,
    ): Float {
        val validRects = maskRects.filter { it.isValid() }
        val hasBrush = freehandStrokes.any { !it.isEraser && it.points.isNotEmpty() }
        if (validRects.isEmpty() && !hasBrush) return 0f

        val gridSize = 128
        val total = gridSize * gridSize
        val occupied = BooleanArray(total)

        for (rect in validRects) {
            val l = (rect.left * gridSize).toInt().coerceIn(0, gridSize)
            val t = (rect.top * gridSize).toInt().coerceIn(0, gridSize)
            val r = (rect.right * gridSize).toInt().coerceIn(l, gridSize)
            val b = (rect.bottom * gridSize).toInt().coerceIn(t, gridSize)
            for (y in t until b) {
                val row = y * gridSize
                for (x in l until r) {
                    occupied[row + x] = true
                }
            }
        }

        if (hasBrush) {
            // Fast analytic circle stamping on the 128x128 grid (works on JVM without Android Canvas)
            for (stroke in freehandStrokes) {
                val radiusCells = max(1f, gridSize * stroke.radiusShortEdgeRatio)
                val radiusSq = radiusCells * radiusCells
                val rCeil = radiusCells.toInt() + 1
                for (pt in stroke.points) {
                    val cx = pt.x * gridSize
                    val cy = pt.y * gridSize
                    val x0 = (cx - rCeil).toInt().coerceIn(0, gridSize - 1)
                    val x1 = (cx + rCeil).toInt().coerceIn(0, gridSize - 1)
                    val y0 = (cy - rCeil).toInt().coerceIn(0, gridSize - 1)
                    val y1 = (cy + rCeil).toInt().coerceIn(0, gridSize - 1)
                    for (y in y0..y1) {
                        val dy = y + 0.5f - cy
                        val row = y * gridSize
                        for (x in x0..x1) {
                            val dx = x + 0.5f - cx
                            if (dx * dx + dy * dy <= radiusSq) {
                                occupied[row + x] = !stroke.isEraser
                            }
                        }
                    }
                }
            }
        }

        var count = 0
        for (cell in occupied) {
            if (cell) count++
        }
        return count.toFloat() / total.toFloat()
    }
}
