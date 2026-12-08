package com.markcraft.feature.watermarkadd

import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.WatermarkPreset
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Immutable per-job watermark configuration snapshot captured at batch submission time.
 * Keeps background [WatermarkAddBatchProcessor] decoupled from ViewModel lifecycle.
 */
data class WatermarkAddJobSnapshot(
    val globalPreset: WatermarkPreset,
    val perItemOverrides: Map<Int, WatermarkPreset> = emptyMap(),
    val stripGpsMetadata: Boolean = true,
) {
    fun resolvePresetFor(sequenceIndex: Int): WatermarkPreset =
        perItemOverrides[sequenceIndex] ?: globalPreset
}

/**
 * Thread-safe bounded store retaining at most [MAX_CAPACITY] recent job snapshots
 * to prevent unbounded memory growth across repeated batches (P2-3).
 */
@Singleton
class WatermarkAddJobConfigStore @Inject constructor() {
    private val lock = Any()
    private val snapshots = object : LinkedHashMap<String, WatermarkAddJobSnapshot>(
        MAX_CAPACITY + 1,
        0.75f,
        false,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, WatermarkAddJobSnapshot>?,
        ): Boolean = size > MAX_CAPACITY
    }

    fun register(jobId: String, snapshot: WatermarkAddJobSnapshot) {
        synchronized(lock) {
            snapshots[jobId] = snapshot
        }
    }

    fun getSnapshot(jobId: String): WatermarkAddJobSnapshot? =
        synchronized(lock) { snapshots[jobId] }

    fun clear(jobId: String) {
        synchronized(lock) { snapshots.remove(jobId) }
    }

    fun size(): Int = synchronized(lock) { snapshots.size }

    companion object {
        const val MAX_CAPACITY: Int = BatchConstants.MAX_HISTORY_RECORDS
    }
}
