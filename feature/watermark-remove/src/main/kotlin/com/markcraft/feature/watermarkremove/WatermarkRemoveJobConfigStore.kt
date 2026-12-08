package com.markcraft.feature.watermarkremove

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.geometry.NormalizedRect
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-item mask specification captured at batch submission time.
 */
data class WatermarkRemoveMaskSpec(
    val maskRects: List<NormalizedRect>,
    val freehandStrokes: List<FreehandStroke> = emptyList(),
) {
    val hasMask: Boolean
        get() = maskRects.any { it.isValid() } ||
            freehandStrokes.any { !it.isEraser && it.points.isNotEmpty() }
}

data class WatermarkRemoveJobSnapshot(
    val perItemMasks: Map<Int, WatermarkRemoveMaskSpec>,
    val stripGpsMetadata: Boolean = true,
) {
    fun resolveMaskFor(sequenceIndex: Int): WatermarkRemoveMaskSpec? =
        perItemMasks[sequenceIndex]
}

/**
 * Thread-safe bounded store retaining at most [MAX_CAPACITY] recent job mask snapshots
 * to prevent unbounded memory growth across repeated batches (P2-3).
 */
@Singleton
class WatermarkRemoveJobConfigStore @Inject constructor() {
    private val lock = Any()
    private val snapshots = object : LinkedHashMap<String, WatermarkRemoveJobSnapshot>(
        MAX_CAPACITY + 1,
        0.75f,
        false,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, WatermarkRemoveJobSnapshot>?,
        ): Boolean = size > MAX_CAPACITY
    }

    fun register(jobId: String, snapshot: WatermarkRemoveJobSnapshot) {
        synchronized(lock) {
            snapshots[jobId] = snapshot
        }
    }

    fun getSnapshot(jobId: String): WatermarkRemoveJobSnapshot? =
        synchronized(lock) { snapshots[jobId] }

    fun clear(jobId: String) {
        synchronized(lock) { snapshots.remove(jobId) }
    }

    fun size(): Int = synchronized(lock) { snapshots.size }

    companion object {
        const val MAX_CAPACITY: Int = BatchConstants.MAX_HISTORY_RECORDS
    }
}
