package com.markcraft.core.batch

import com.markcraft.core.common.constants.BatchConstants
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Throttles foreground notification updates to at most once every
 * [BatchConstants.NOTIFICATION_THROTTLE_MS] (500 ms), while allowing forced updates
 * for start, final item, and terminal events (SPEC.md 3.4).
 */
class NotificationThrottler(
    private val intervalMs: Long = BatchConstants.NOTIFICATION_THROTTLE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var lastEmittedAt: Long = Long.MIN_VALUE

    @Synchronized
    fun shouldEmit(force: Boolean = false): Boolean {
        val now = clock()
        if (force || lastEmittedAt == Long.MIN_VALUE || (now - lastEmittedAt) >= intervalMs) {
            lastEmittedAt = now
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        lastEmittedAt = Long.MIN_VALUE
    }
}

/**
 * Tracks user-initiated batch cancellation requests so the worker and execution engine
 * can unambiguously distinguish user cancel (CANCELLED) from Android 15 FGS timeout or
 * system interruption (INTERRUPTED).
 */
@Singleton
class BatchCancellationRegistry @Inject constructor() {
    private val cancelledJobIds = ConcurrentHashMap.newKeySet<String>()

    fun requestCancel(jobId: String) {
        cancelledJobIds += jobId
    }

    fun isCancelRequested(jobId: String): Boolean = jobId in cancelledJobIds

    fun clear(jobId: String) {
        cancelledJobIds -= jobId
    }
}
