package com.markcraft.core.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Shared interactive before/after comparison slider (SPEC.md 1.3 & 3.3.3).
 *
 * - Clips the left ("before") image on an outer unscaled container so the split edge always
 *   stays aligned with the divider line under any zoom (1x..[maxZoomScale]) or pan.
 * - Routes gestures cleanly: single-finger drags starting inside the divider handle hit zone
 *   move the slider; drags outside the hit zone pan when zoomed in; two-finger gestures
 *   always perform synchronized pinch-to-zoom and pan.
 * - Double-tap resets zoom and pan to default (1x, zero offset).
 */
@Composable
fun BeforeAfterSlider(
    beforeImage: ImageBitmap,
    afterImage: ImageBitmap,
    sliderFraction: Float,
    onSliderFractionChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    maxZoomScale: Float = 4f,
    beforeLabel: String = "原圖",
    afterLabel: String = "處理後",
) {
    val clampedFraction = sliderFraction.coerceIn(0f, 1f)
    val latestFraction by rememberUpdatedState(clampedFraction)
    val latestOnSliderChange by rememberUpdatedState(onSliderFractionChange)
    val handleHitSlopPx = with(LocalDensity.current) { 28.dp.toPx() }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .background(Color.Black)
            .pointerInput(maxZoomScale, handleHitSlopPx) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    val widthPx = size.width.toFloat().coerceAtLeast(1f)
                    val dividerX = widthPx * latestFraction
                    var draggingSlider = abs(firstDown.position.x - dividerX) <= handleHitSlopPx

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }

                        if (pressed.size >= 2) {
                            // Multi-touch always yields to synchronized pinch-to-zoom & pan
                            draggingSlider = false
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val newScale = (zoomScale * zoomChange).coerceIn(1f, maxZoomScale)
                            if (newScale <= 1f) {
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            } else {
                                val maxPanX = (size.width * (newScale - 1f)) / 2f
                                val maxPanY = (size.height * (newScale - 1f)) / 2f
                                zoomScale = newScale
                                panOffset = Offset(
                                    x = (panOffset.x + panChange.x).coerceIn(-maxPanX, maxPanX),
                                    y = (panOffset.y + panChange.y).coerceIn(-maxPanY, maxPanY),
                                )
                            }
                            pressed.forEach { it.consume() }
                        } else if (pressed.size == 1) {
                            val pointer = pressed[0]
                            if (draggingSlider) {
                                val updated = (pointer.position.x / widthPx).coerceIn(0f, 1f)
                                latestOnSliderChange(updated)
                                pointer.consume()
                            } else if (zoomScale > 1f) {
                                val panChange = event.calculatePan()
                                if (panChange != Offset.Zero) {
                                    val maxPanX = (size.width * (zoomScale - 1f)) / 2f
                                    val maxPanY = (size.height * (zoomScale - 1f)) / 2f
                                    panOffset = Offset(
                                        x = (panOffset.x + panChange.x).coerceIn(-maxPanX, maxPanX),
                                        y = (panOffset.y + panChange.y).coerceIn(-maxPanY, maxPanY),
                                    )
                                    pointer.consume()
                                }
                            }
                        }
                    } while (pressed.isNotEmpty())
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        zoomScale = 1f
                        panOffset = Offset.Zero
                    },
                )
            },
    ) {
        val sharedImageModifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                transformOrigin = TransformOrigin.Center
                scaleX = zoomScale
                scaleY = zoomScale
                translationX = panOffset.x
                translationY = panOffset.y
            }

        // Right layer: After image (full frame)
        Image(
            bitmap = afterImage,
            contentDescription = afterLabel,
            contentScale = ContentScale.Fit,
            modifier = sharedImageModifier,
        )

        // Left layer: Outer unscaled Box clips strictly at screen-space divider before zoom/pan
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithClipLeft(clampedFraction),
        ) {
            Image(
                bitmap = beforeImage,
                contentDescription = beforeLabel,
                contentScale = ContentScale.Fit,
                modifier = sharedImageModifier,
            )
        }

        // Visual-only divider line & circular handle (gestures routed by outer container)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val lineX = size.width * clampedFraction
            val centerY = size.height / 2f
            drawLine(
                color = Color.White,
                start = Offset(lineX, 0f),
                end = Offset(lineX, size.height),
                strokeWidth = 3.dp.toPx(),
            )
            drawCircle(
                color = Color.White,
                radius = 18.dp.toPx(),
                center = Offset(lineX, centerY),
            )
            drawCircle(
                color = Color(0xFF1F2937),
                radius = 14.dp.toPx(),
                center = Offset(lineX, centerY),
            )
        }

        // Corner labels
        SliderCornerLabel(
            text = beforeLabel,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp),
        )
        SliderCornerLabel(
            text = afterLabel,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(12.dp),
        )
    }
}

private fun Modifier.drawWithClipLeft(fraction: Float): Modifier =
    drawWithContent {
        clipRect(right = size.width * fraction) {
            this@drawWithContent.drawContent()
        }
    }

@Composable
private fun SliderCornerLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color.Black.copy(alpha = 0.6f),
        shape = RoundedCornerShape(6.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
