package com.markcraft.core.media.util

import android.system.ErrnoException
import android.system.OsConstants

/**
 * Single Source of Truth (SSOT) for detecting out-of-space (ENOSPC) errors across
 * :core:media I/O operations by traversing the full [Throwable.cause] chain.
 */
internal fun Throwable.isDiskFullError(): Boolean {
    val visited = hashSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if (current is ErrnoException && current.errno == OsConstants.ENOSPC) {
            return true
        }
        val msg = current.message?.lowercase().orEmpty()
        if (msg.contains("enospc") || msg.contains("no space left") || msg.contains("disk full")) {
            return true
        }
        current = current.cause
    }
    return false
}
