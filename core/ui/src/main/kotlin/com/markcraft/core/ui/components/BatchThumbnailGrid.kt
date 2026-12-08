package com.markcraft.core.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.markcraft.core.common.constants.BatchConstants

/**
 * Semantic tone for per-item status badges in [BatchThumbnailGrid].
 */
enum class BatchBadgeTone {
    SUCCESS,
    WARNING,
    NEUTRAL,
    INFO,
    ERROR,
}

data class BatchGridBadge(
    val label: String,
    val tone: BatchBadgeTone,
)

/**
 * Pure UI model consumed by [BatchThumbnailGrid].
 * Thumbnails should be downsampled with `maxLongEdgePx = BatchConstants.THUMBNAIL_MAX_LONG_EDGE_PX` (320).
 */
data class BatchGridItem(
    val id: String,
    val displayName: String,
    val thumbnail: ImageBitmap? = null,
    val badge: BatchGridBadge? = null,
    val isSelected: Boolean = true,
    val isSkipped: Boolean = false,
)

data class BatchGridFilterOption(
    val key: String,
    val label: String,
    val count: Int? = null,
)

object BatchThumbnailGridDefaults {
    const val COLUMNS: Int = 3
    const val THUMBNAIL_MAX_LONG_EDGE_PX: Int = BatchConstants.THUMBNAIL_MAX_LONG_EDGE_PX
}

/**
 * Shared 3-column lazy thumbnail grid with optional summary bar and filter chips
 * used across watermark-remove and watermark-add batch review flows (SPEC.md 1.3 & 3.3.2).
 */
@Composable
fun BatchThumbnailGrid(
    items: List<BatchGridItem>,
    onItemClick: (BatchGridItem) -> Unit,
    modifier: Modifier = Modifier,
    summaryText: String? = null,
    filterOptions: List<BatchGridFilterOption> = emptyList(),
    selectedFilterKey: String? = null,
    onSelectFilter: ((String) -> Unit)? = null,
    onRemoveItem: ((BatchGridItem) -> Unit)? = null,
    emptyText: String = "尚未選取任何圖片",
) {
    Column(modifier = modifier.fillMaxSize()) {
        if (!summaryText.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }

        if (filterOptions.isNotEmpty() && onSelectFilter != null) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filterOptions, key = { it.key }) { option ->
                    val label = if (option.count != null) {
                        "${option.label} (${option.count})"
                    } else {
                        option.label
                    }
                    FilterChip(
                        selected = option.key == selectedFilterKey,
                        onClick = { onSelectFilter(option.key) },
                        label = { Text(text = label) },
                    )
                }
            }
        }

        if (items.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(BatchThumbnailGridDefaults.COLUMNS),
                contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { it.id }) { item ->
                    BatchThumbnailTile(
                        item = item,
                        onClick = { onItemClick(item) },
                        onRemove = onRemoveItem?.let { callback -> { callback(item) } },
                    )
                }
            }
        }
    }
}

@Composable
private fun BatchThumbnailTile(
    item: BatchGridItem,
    onClick: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    val borderColor = if (item.isSelected && !item.isSkipped) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .border(width = if (item.isSelected && !item.isSkipped) 2.dp else 1.dp, color = borderColor, shape = RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        if (item.thumbnail != null) {
            Image(
                bitmap = item.thumbnail,
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Filled.Image,
                contentDescription = item.displayName,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(32.dp)
                    .align(Alignment.Center),
            )
        }

        if (item.isSkipped) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f)),
            )
        }

        item.badge?.let { badge ->
            Surface(
                color = badgeColorFor(badge.tone),
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp),
            ) {
                Text(
                    text = badge.label,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }

        if (onRemove != null) {
            IconButton(
                onClick = onRemove,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
                    .size(24.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "移除",
                    tint = Color.White,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Text(
                text = item.displayName,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun badgeColorFor(tone: BatchBadgeTone): Color = when (tone) {
    BatchBadgeTone.SUCCESS -> Color(0xFF2E7D32)
    BatchBadgeTone.WARNING -> Color(0xFFED6C02)
    BatchBadgeTone.NEUTRAL -> Color(0xFF616161)
    BatchBadgeTone.INFO -> Color(0xFF1565C0)
    BatchBadgeTone.ERROR -> Color(0xFFC62828)
}
