package com.markcraft.core.media.inpaint

import android.graphics.Bitmap
import android.graphics.Color
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.di.DefaultDispatcher
import com.markcraft.core.common.geometry.ImageSize
import com.markcraft.core.common.geometry.NormalizedRect
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.media.geometry.CoordinateMapper
import com.markcraft.core.media.geometry.PixelRect
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Abstraction for the local on-device inpainting inference engine (implemented in Milestone 5 WBS 5.1).
 *
 * @param cropBitmap RGB/ARGB image patch cropped from the original image.
 * @param maskBitmap Binary mask of the same size (white/non-zero = inpaint target, black = preserve).
 * @return Inpainted patch bitmap (resized back to [cropBitmap] size if the model outputs a fixed size).
 */
interface LocalInpainter {
    suspend fun inpaint(cropBitmap: Bitmap, maskBitmap: Bitmap): AppResult<Bitmap>
}

/**
 * Configuration parameters for the Crop-and-Stitch + Feathering pipeline (SPEC.md 4.2).
 */
data class CropAndStitchConfig(
    val paddingRatio: Float = BatchConstants.DEFAULT_CROP_PADDING_RATIO,
    val minPaddingPx: Int = BatchConstants.MIN_CROP_PADDING_PX,
    val featherRadiusPx: Int = BatchConstants.DEFAULT_FEATHER_RADIUS_PX,
    val roiMergeDistancePx: Int = DEFAULT_ROI_MERGE_DISTANCE_PX,
) {
    val clampedPaddingRatio: Float
        get() = paddingRatio.coerceIn(MIN_PADDING_RATIO, MAX_PADDING_RATIO)

    val clampedFeatherRadiusPx: Int
        get() = featherRadiusPx.coerceIn(MIN_FEATHER_RADIUS_PX, MAX_FEATHER_RADIUS_PX)

    companion object {
        const val MIN_PADDING_RATIO: Float = 0.20f
        const val MAX_PADDING_RATIO: Float = 0.30f
        const val MIN_FEATHER_RADIUS_PX: Int = 4
        const val MAX_FEATHER_RADIUS_PX: Int = 8
        const val DEFAULT_ROI_MERGE_DISTANCE_PX: Int = 24
    }
}

/**
 * Local Crop-and-Stitch + Edge Feathering Alpha Blending engine (SPEC.md 4.2):
 * 1. Groups overlapping or nearby mask regions into disjoint ROIs.
 * 2. Expands each ROI by 20%..30% (default 25%) with >= 32 px minimum background context.
 * 3. Crops patch & binary mask, delegates inference to [LocalInpainter], and resizes back to crop size.
 * 4. Blends only masked pixels + outer feather band (4..8 px, default 6 px) back onto the original;
 *    unmasked pixels outside the feather band remain 100% identical to the original image.
 */
@Singleton
class CropAndStitchEngine @Inject constructor(
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) {

    suspend fun inpaintRegions(
        originalBitmap: Bitmap,
        maskRects: List<NormalizedRect>,
        inpainter: LocalInpainter,
        config: CropAndStitchConfig = CropAndStitchConfig(),
        freehandMaskBitmap: Bitmap? = null,
    ): AppResult<Bitmap> = withContext(defaultDispatcher) {
        if (originalBitmap.isRecycled || originalBitmap.width <= 0 || originalBitmap.height <= 0) {
            return@withContext AppResult.Failure(AppError.InvalidInput("原圖 Bitmap 無效或已釋放"))
        }

        val imageSize = ImageSize(originalBitmap.width, originalBitmap.height)
        val rectMasks = maskRects
            .filter { it.isValid() }
            .map { CoordinateMapper.normalizedToPixel(it, imageSize) }
            .filter { !it.isEmpty }

        // Read freehand mask pixels ONCE (avoiding per-pixel JNI getPixel calls)
        // and keep freehand bounds strictly separate from solid rectangular masks.
        val freehandMaskData = freehandMaskBitmap
            ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            ?.let { extractFreehandMaskData(it, imageSize) }

        val roiCandidates = buildList {
            addAll(rectMasks)
            freehandMaskData?.bounds?.let { add(it) }
        }

        if (roiCandidates.isEmpty()) {
            val copy = originalBitmap.copy(Bitmap.Config.ARGB_8888, true)
                ?: return@withContext AppResult.Failure(AppError.OutOfMemory("無法複製原圖 Bitmap"))
            return@withContext AppResult.Success(copy)
        }

        val groupedRois = groupMaskRois(roiCandidates, config.roiMergeDistancePx)
        val outputBitmap = originalBitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: return@withContext AppResult.Failure(AppError.OutOfMemory("無法建立輸出 Bitmap"))

        try {
            for (roi in groupedRois) {
                val expanded = expandRoi(
                    roi = roi,
                    imageSize = imageSize,
                    paddingRatio = config.clampedPaddingRatio,
                    minPaddingPx = config.minPaddingPx,
                )
                if (expanded.isEmpty) continue

                val roiRectMasks = rectMasks.filter { rectsIntersect(it, roi) }
                val includeFreehand = freehandMaskData != null && rectsIntersect(freehandMaskData.bounds, roi)

                val cropW = expanded.width
                val cropH = expanded.height
                val cropBitmap = Bitmap.createBitmap(
                    outputBitmap,
                    expanded.left,
                    expanded.top,
                    cropW,
                    cropH,
                )
                val binaryMask = buildCropBinaryMask(
                    roi = roi,
                    expandedRoi = expanded,
                    roiRectMasks = roiRectMasks,
                    freehandMaskData = if (includeFreehand) freehandMaskData else null,
                    imageSize = imageSize,
                )
                val maskBitmap = createMaskBitmap(binaryMask, cropW, cropH)

                var inpaintedRaw: Bitmap? = null
                var inpaintedScaled: Bitmap? = null
                try {
                    val result = inpainter.inpaint(cropBitmap, maskBitmap)
                    when (result) {
                        is AppResult.Failure -> {
                            outputBitmap.recycle()
                            return@withContext result
                        }

                        is AppResult.Success -> {
                            inpaintedRaw = result.data
                            inpaintedScaled = if (inpaintedRaw.width != cropW || inpaintedRaw.height != cropH) {
                                Bitmap.createScaledBitmap(inpaintedRaw, cropW, cropH, true)
                            } else {
                                inpaintedRaw
                            }

                            val alphaMap = buildFeatheredAlphaMap(
                                mask = binaryMask,
                                width = cropW,
                                height = cropH,
                                featherRadiusPx = config.clampedFeatherRadiusPx,
                            )

                            blendPatchOntoBitmap(
                                target = outputBitmap,
                                inpaintedPatch = inpaintedScaled,
                                alphaMap = alphaMap,
                                offsetX = expanded.left,
                                offsetY = expanded.top,
                                width = cropW,
                                height = cropH,
                            )
                        }
                    }
                } finally {
                    cropBitmap.recycle()
                    maskBitmap.recycle()
                    if (inpaintedScaled != null && inpaintedScaled !== inpaintedRaw && !inpaintedScaled.isRecycled) {
                        inpaintedScaled.recycle()
                    }
                    if (inpaintedRaw != null && !inpaintedRaw.isRecycled) {
                        inpaintedRaw.recycle()
                    }
                }
            }
            AppResult.Success(outputBitmap)
        } catch (e: OutOfMemoryError) {
            if (!outputBitmap.isRecycled) outputBitmap.recycle()
            AppResult.Failure(AppError.OutOfMemory("局部修補過程記憶體不足", cause = e))
        }
    }

    companion object {

        /**
         * Groups overlapping or nearby [rects] (within [mergeDistancePx]) into disjoint ROIs.
         */
        fun groupMaskRois(
            rects: List<PixelRect>,
            mergeDistancePx: Int = CropAndStitchConfig.DEFAULT_ROI_MERGE_DISTANCE_PX,
        ): List<PixelRect> {
            val active = rects.filter { !it.isEmpty }.toMutableList()
            if (active.size <= 1) return active

            var merged = true
            while (merged) {
                merged = false
                outer@ for (i in 0 until active.size) {
                    for (j in i + 1 until active.size) {
                        if (shouldMerge(active[i], active[j], mergeDistancePx)) {
                            val combined = PixelRect(
                                left = min(active[i].left, active[j].left),
                                top = min(active[i].top, active[j].top),
                                right = max(active[i].right, active[j].right),
                                bottom = max(active[i].bottom, active[j].bottom),
                            )
                            active[i] = combined
                            active.removeAt(j)
                            merged = true
                            break@outer
                        }
                    }
                }
            }
            return active
        }

        private fun shouldMerge(a: PixelRect, b: PixelRect, distancePx: Int): Boolean {
            val horizontalOverlap = a.left - distancePx <= b.right && b.left - distancePx <= a.right
            val verticalOverlap = a.top - distancePx <= b.bottom && b.top - distancePx <= a.bottom
            return horizontalOverlap && verticalOverlap
        }

        /**
         * Expands [roi] by [paddingRatio] (clamped to 20%..30%) with at least [minPaddingPx] context,
         * clamped strictly inside [0, imageSize.width] x [0, imageSize.height].
         */
        fun expandRoi(
            roi: PixelRect,
            imageSize: ImageSize,
            paddingRatio: Float = BatchConstants.DEFAULT_CROP_PADDING_RATIO,
            minPaddingPx: Int = BatchConstants.MIN_CROP_PADDING_PX,
        ): PixelRect {
            val clampedRatio = paddingRatio.coerceIn(
                CropAndStitchConfig.MIN_PADDING_RATIO,
                CropAndStitchConfig.MAX_PADDING_RATIO,
            )
            val padX = max(minPaddingPx, ceil(roi.width * clampedRatio).toInt())
            val padY = max(minPaddingPx, ceil(roi.height * clampedRatio).toInt())

            val left = max(0, roi.left - padX)
            val top = max(0, roi.top - padY)
            val right = min(imageSize.width, roi.right + padX)
            val bottom = min(imageSize.height, roi.bottom + padY)
            return PixelRect(left = left, top = top, right = right, bottom = bottom)
        }

        /**
         * Computes a soft alpha map in [0f, 1f] using exact Euclidean distance transform:
         * - Masked pixels (`mask[i] == true`) -> `1.0f`
         * - Pixels outside mask within `featherRadiusPx` -> smooth linear decay `1 - d / r`
         * - Pixels beyond `featherRadiusPx` -> strictly `0.0f` (100% original pixel preserved)
         */
        fun buildFeatheredAlphaMap(
            mask: BooleanArray,
            width: Int,
            height: Int,
            featherRadiusPx: Int = BatchConstants.DEFAULT_FEATHER_RADIUS_PX,
        ): FloatArray {
            val size = width * height
            require(mask.size == size) { "Mask size ${mask.size} does not match ${width}x$height" }
            val radius = featherRadiusPx.coerceAtLeast(0).toFloat()
            if (radius == 0f) {
                return FloatArray(size) { i -> if (mask[i]) 1f else 0f }
            }

            val inf = 1e20f
            val grid = FloatArray(size) { i -> if (mask[i]) 0f else inf }

            // 1D squared distance transform along columns
            val colInput = FloatArray(height)
            val colOutput = FloatArray(height)
            val v = IntArray(max(width, height))
            val z = FloatArray(max(width, height) + 1)

            for (x in 0 until width) {
                for (y in 0 until height) {
                    colInput[y] = grid[y * width + x]
                }
                distanceTransform1D(colInput, colOutput, height, v, z)
                for (y in 0 until height) {
                    grid[y * width + x] = colOutput[y]
                }
            }

            // 1D squared distance transform along rows
            val rowInput = FloatArray(width)
            val rowOutput = FloatArray(width)
            for (y in 0 until height) {
                val rowOffset = y * width
                System.arraycopy(grid, rowOffset, rowInput, 0, width)
                distanceTransform1D(rowInput, rowOutput, width, v, z)
                for (x in 0 until width) {
                    val dist = sqrt(rowOutput[x])
                    val alpha = when {
                        mask[rowOffset + x] -> 1f
                        dist >= radius -> 0f
                        else -> (1f - dist / radius).coerceIn(0f, 1f)
                    }
                    grid[rowOffset + x] = alpha
                }
            }
            return grid
        }

        /**
         * Felzenszwalb & Huttenlocher O(n) exact 1D squared Euclidean distance transform.
         */
        private fun distanceTransform1D(
            f: FloatArray,
            out: FloatArray,
            n: Int,
            v: IntArray,
            z: FloatArray,
        ) {
            var k = 0
            v[0] = 0
            z[0] = Float.NEGATIVE_INFINITY
            z[1] = Float.POSITIVE_INFINITY

            for (q in 1 until n) {
                var s = ((f[q] + q * q) - (f[v[k]] + v[k] * v[k])) / (2f * (q - v[k]))
                while (s <= z[k]) {
                    k--
                    s = ((f[q] + q * q) - (f[v[k]] + v[k] * v[k])) / (2f * (q - v[k]))
                }
                k++
                v[k] = q
                z[k] = s
                z[k + 1] = Float.POSITIVE_INFINITY
            }

            k = 0
            for (q in 0 until n) {
                while (z[k + 1] < q) {
                    k++
                }
                val diff = q - v[k]
                out[q] = diff * diff + f[v[k]]
            }
        }

        internal fun blendPatchOntoBitmap(
            target: Bitmap,
            inpaintedPatch: Bitmap,
            alphaMap: FloatArray,
            offsetX: Int,
            offsetY: Int,
            width: Int,
            height: Int,
        ) {
            val count = width * height
            val origPixels = IntArray(count)
            val patchPixels = IntArray(count)
            target.getPixels(origPixels, 0, width, offsetX, offsetY, width, height)
            inpaintedPatch.getPixels(patchPixels, 0, width, 0, 0, width, height)

            for (i in 0 until count) {
                val alpha = alphaMap[i]
                if (alpha <= 0f) continue
                if (alpha >= 1f) {
                    val origA = Color.alpha(origPixels[i])
                    origPixels[i] = Color.argb(
                        origA,
                        Color.red(patchPixels[i]),
                        Color.green(patchPixels[i]),
                        Color.blue(patchPixels[i]),
                    )
                } else {
                    val inv = 1f - alpha
                    val orig = origPixels[i]
                    val patch = patchPixels[i]
                    val r = (alpha * Color.red(patch) + inv * Color.red(orig)).roundToInt().coerceIn(0, 255)
                    val g = (alpha * Color.green(patch) + inv * Color.green(orig)).roundToInt().coerceIn(0, 255)
                    val b = (alpha * Color.blue(patch) + inv * Color.blue(orig)).roundToInt().coerceIn(0, 255)
                    origPixels[i] = Color.argb(Color.alpha(orig), r, g, b)
                }
            }

            target.setPixels(origPixels, 0, width, offsetX, offsetY, width, height)
        }

        private data class FreehandMaskData(
            val width: Int,
            val height: Int,
            val pixels: IntArray,
            val bounds: PixelRect,
        )

        private fun rectsIntersect(a: PixelRect, b: PixelRect): Boolean =
            a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

        private fun isMaskPixelSet(argb: Int): Boolean =
            Color.alpha(argb) > 0 &&
                (Color.red(argb) > 127 || Color.green(argb) > 127 || Color.blue(argb) > 127)

        private fun buildCropBinaryMask(
            roi: PixelRect,
            expandedRoi: PixelRect,
            roiRectMasks: List<PixelRect>,
            freehandMaskData: FreehandMaskData?,
            imageSize: ImageSize,
        ): BooleanArray {
            val w = expandedRoi.width
            val h = expandedRoi.height
            val mask = BooleanArray(w * h)

            // 1. Mark only rectangular masks belonging to this ROI
            for (rect in roiRectMasks) {
                val interLeft = max(rect.left, expandedRoi.left) - expandedRoi.left
                val interTop = max(rect.top, expandedRoi.top) - expandedRoi.top
                val interRight = min(rect.right, expandedRoi.right) - expandedRoi.left
                val interBottom = min(rect.bottom, expandedRoi.bottom) - expandedRoi.top
                if (interRight <= interLeft || interBottom <= interTop) continue
                for (y in interTop until interBottom) {
                    val rowOffset = y * w
                    for (x in interLeft until interRight) {
                        mask[rowOffset + x] = true
                    }
                }
            }

            // 2. Mark only painted freehand pixels inside this ROI using the pre-fetched IntArray
            if (freehandMaskData != null) {
                val scaleX = freehandMaskData.width.toFloat() / imageSize.width.toFloat()
                val scaleY = freehandMaskData.height.toFloat() / imageSize.height.toFloat()
                val interLeft = max(roi.left, expandedRoi.left) - expandedRoi.left
                val interTop = max(roi.top, expandedRoi.top) - expandedRoi.top
                val interRight = min(roi.right, expandedRoi.right) - expandedRoi.left
                val interBottom = min(roi.bottom, expandedRoi.bottom) - expandedRoi.top
                val fhW = freehandMaskData.width
                val fhH = freehandMaskData.height
                val fhPixels = freehandMaskData.pixels

                for (y in interTop until interBottom) {
                    val srcY = ((expandedRoi.top + y) * scaleY).toInt().coerceIn(0, fhH - 1)
                    val srcRow = srcY * fhW
                    val rowOffset = y * w
                    for (x in interLeft until interRight) {
                        if (mask[rowOffset + x]) continue
                        val srcX = ((expandedRoi.left + x) * scaleX).toInt().coerceIn(0, fhW - 1)
                        if (isMaskPixelSet(fhPixels[srcRow + srcX])) {
                            mask[rowOffset + x] = true
                        }
                    }
                }
            }
            return mask
        }

        private fun createMaskBitmap(mask: BooleanArray, width: Int, height: Int): Bitmap {
            val pixels = IntArray(width * height) { i ->
                if (mask[i]) Color.WHITE else Color.BLACK
            }
            return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        }

        private fun extractFreehandMaskData(
            maskBitmap: Bitmap,
            imageSize: ImageSize,
        ): FreehandMaskData? {
            val mw = maskBitmap.width
            val mh = maskBitmap.height
            var minX = mw
            var minY = mh
            var maxX = -1
            var maxY = -1
            val pixels = IntArray(mw * mh)
            maskBitmap.getPixels(pixels, 0, mw, 0, 0, mw, mh)
            for (y in 0 until mh) {
                val row = y * mw
                for (x in 0 until mw) {
                    if (isMaskPixelSet(pixels[row + x])) {
                        if (x < minX) minX = x
                        if (y < minY) minY = y
                        if (x > maxX) maxX = x
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (maxX < minX || maxY < minY) return null
            val scaleX = imageSize.width.toFloat() / mw.toFloat()
            val scaleY = imageSize.height.toFloat() / mh.toFloat()
            val bounds = PixelRect(
                left = (minX * scaleX).toInt().coerceIn(0, imageSize.width),
                top = (minY * scaleY).toInt().coerceIn(0, imageSize.height),
                right = ceil((maxX + 1) * scaleX).toInt().coerceIn(0, imageSize.width),
                bottom = ceil((maxY + 1) * scaleY).toInt().coerceIn(0, imageSize.height),
            )
            return FreehandMaskData(
                width = mw,
                height = mh,
                pixels = pixels,
                bounds = bounds,
            )
        }
    }
}
