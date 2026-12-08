package com.markcraft.core.batch.desktop

import com.markcraft.core.common.result.AppError
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lightweight synchronous event bus decoupling [OkHttpDesktopApiClient] from [DesktopConnectionManager]
 * (avoids Hilt circular dependency) so any failed API request immediately downgrades Desktop status
 * to `OFFLINE` (`DISCONNECTED`) without waiting for the next heartbeat tick.
 */
@Singleton
class DesktopRequestFailureBus @Inject constructor() {
    private val listeners = CopyOnWriteArrayList<(AppError) -> Unit>()

    fun registerListener(listener: (AppError) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun emitFailure(error: AppError) {
        listeners.forEach { listener ->
            runCatching { listener(error) }
        }
    }
}
