package com.markcraft.feature.watermarkadd

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.markcraft.core.common.model.WatermarkFontStyle
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.model.WatermarkTextAlignment
import com.markcraft.core.ui.components.WatermarkGridPositionSelector
import kotlin.math.roundToInt

private val SWATCH_COLORS: List<Int> = listOf(
    0xFFFFFFFF.toInt(),
    0xFF000000.toInt(),
    0xFFFFD54F.toInt(),
    0xFFEF5350.toInt(),
    0xFF4FC3F7.toInt(),
)

/**
 * Reusable parameter editor panel shared by Global Config and Single-Item Custom Override.
 * All bounds strictly reference [WatermarkPresetValidator] (SSOT).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WatermarkPresetEditorPanel(
    config: WatermarkPreset,
    onChange: ((WatermarkPreset) -> WatermarkPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = config.textContent,
            onValueChange = { raw ->
                val clipped = raw.take(WatermarkPresetValidator.MAX_TEXT_LENGTH)
                onChange { it.copy(textContent = clipped) }
            },
            label = { Text("浮水印文字（支援多行，上限 ${WatermarkPresetValidator.MAX_TEXT_LENGTH} 字）") },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )

        Text(text = "九宮格定位", style = MaterialTheme.typography.labelLarge)
        WatermarkGridPositionSelector(
            selectedPosition = config.gridPosition,
            onSelectPosition = { pos ->
                onChange {
                    it.copy(
                        gridPosition = pos,
                        textAlignment = pos.suggestedTextAlignment(),
                    )
                }
            },
        )

        Text(text = "字型樣式", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WatermarkFontStyle.entries.forEach { style ->
                FilterChip(
                    selected = config.fontStyle == style,
                    onClick = { onChange { it.copy(fontStyle = style) } },
                    label = { Text(fontStyleLabel(style)) },
                )
            }
        }

        Text(text = "多行對齊", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WatermarkTextAlignment.entries.forEach { align ->
                FilterChip(
                    selected = config.textAlignment == align,
                    onClick = { onChange { it.copy(textAlignment = align) } },
                    label = { Text(alignmentLabel(align)) },
                )
            }
        }

        Text(text = "文字顏色", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SWATCH_COLORS.forEach { argb ->
                val selected = config.textColorArgb == argb
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color(argb))
                        .border(
                            width = if (selected) 3.dp else 1.dp,
                            color = if (selected) MaterialTheme.colorScheme.primary else Color.Gray,
                            shape = CircleShape,
                        )
                        .clickable { onChange { it.copy(textColorArgb = argb) } },
                )
            }
        }

        LabeledSlider(
            label = "透明度：${(config.opacity * 100).roundToInt()}%",
            value = config.opacity,
            valueRange = WatermarkPresetValidator.MIN_OPACITY..WatermarkPresetValidator.MAX_OPACITY,
            onValueChange = { v -> onChange { it.copy(opacity = v) } },
        )

        LabeledSlider(
            label = "字體短邊比例：${"%.1f".format(config.shortEdgeScaleRatio * 100)}%",
            value = config.shortEdgeScaleRatio,
            valueRange = WatermarkPresetValidator.MIN_SHORT_EDGE_SCALE_RATIO..WatermarkPresetValidator.MAX_SHORT_EDGE_SCALE_RATIO,
            onValueChange = { v -> onChange { it.copy(shortEdgeScaleRatio = v) } },
        )

        LabeledSlider(
            label = "邊距比例：${"%.1f".format(config.marginRatio * 100)}%",
            value = config.marginRatio,
            valueRange = WatermarkPresetValidator.MIN_MARGIN_RATIO..WatermarkPresetValidator.MAX_MARGIN_RATIO,
            onValueChange = { v -> onChange { it.copy(marginRatio = v) } },
        )

        LabeledSlider(
            label = "行距倍率：${"%.2f".format(config.lineSpacingMultiplier)}x",
            value = config.lineSpacingMultiplier,
            valueRange = WatermarkPresetValidator.MIN_LINE_SPACING_MULTIPLIER..WatermarkPresetValidator.MAX_LINE_SPACING_MULTIPLIER,
            onValueChange = { v -> onChange { it.copy(lineSpacingMultiplier = v) } },
        )

        LabeledSlider(
            label = "旋轉角度：${config.rotationDegrees.roundToInt()}°",
            value = config.rotationDegrees,
            valueRange = WatermarkPresetValidator.MIN_ROTATION_DEGREES..WatermarkPresetValidator.MAX_ROTATION_DEGREES,
            onValueChange = { v -> onChange { it.copy(rotationDegrees = v) } },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(-45f, 0f, 45f).forEach { snap ->
                FilterChip(
                    selected = config.rotationDegrees.roundToInt() == snap.toInt(),
                    onClick = { onChange { it.copy(rotationDegrees = snap) } },
                    label = { Text("${snap.toInt()}°") },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "微陰影（防隱形）", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = config.shadowEnabled,
                onCheckedChange = { enabled -> onChange { it.copy(shadowEnabled = enabled) } },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "外框描邊", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = config.strokeEnabled,
                onCheckedChange = { enabled -> onChange { it.copy(strokeEnabled = enabled) } },
            )
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = label, style = MaterialTheme.typography.labelMedium)
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun fontStyleLabel(style: WatermarkFontStyle): String = when (style) {
    WatermarkFontStyle.SANS_NORMAL -> "無襯線"
    WatermarkFontStyle.SANS_BOLD -> "無襯線粗體"
    WatermarkFontStyle.SANS_ITALIC -> "無襯線斜體"
    WatermarkFontStyle.SERIF_NORMAL -> "襯線"
    WatermarkFontStyle.SERIF_BOLD -> "襯線粗體"
    WatermarkFontStyle.MONOSPACE -> "等寬"
}

private fun alignmentLabel(alignment: WatermarkTextAlignment): String = when (alignment) {
    WatermarkTextAlignment.LEFT -> "靠左"
    WatermarkTextAlignment.CENTER -> "置中"
    WatermarkTextAlignment.RIGHT -> "靠右"
}
