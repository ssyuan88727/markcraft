package com.markcraft.core.batch.desktop

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.ExecutionTarget
import com.markcraft.core.common.model.ProcessingOperation
import com.markcraft.core.common.model.ProcessingRouteDecision
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central hybrid execution router (SPEC_DELTA_V2.md §1.1 & §4.1).
 *
 * Routing matrix:
 * - [ProcessingOperation.ADD]:
 *   - [DesktopConnectionState.ONLINE] -> [ExecutionTarget.DESKTOP_REMOTE]
 *   - [DesktopConnectionState.UNPAIRED] / [DesktopConnectionState.OFFLINE] ->
 *     [ExecutionTarget.LOCAL_FALLBACK] with notice [DesktopConstants.MSG_LOCAL_ADD_FALLBACK]
 * - [ProcessingOperation.REMOVE]:
 *   - [DesktopConnectionState.ONLINE] -> [ExecutionTarget.DESKTOP_REMOTE]
 *   - [DesktopConnectionState.UNPAIRED] / [DesktopConnectionState.OFFLINE] ->
 *     [ExecutionTarget.BLOCKED_OFFLINE] with error [DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP]
 * - [ProcessingOperation.DETECT]:
 *   - [DesktopConnectionState.ONLINE] -> [ExecutionTarget.DESKTOP_REMOTE]
 *   - [DesktopConnectionState.UNPAIRED] / [DesktopConnectionState.OFFLINE] ->
 *     [ExecutionTarget.BLOCKED_OFFLINE] with notice [DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP]
 */
@Singleton
class ProcessingRouter @Inject constructor(
    private val connectionManager: DesktopConnectionManager,
) {
    val connectionStatus: StateFlow<DesktopConnectionStatus> = connectionManager.connectionStatus

    fun route(operation: ProcessingOperation): ProcessingRouteDecision =
        routeForState(operation, connectionManager.connectionStatus.value.state)

    fun routeForState(
        operation: ProcessingOperation,
        state: DesktopConnectionState,
    ): ProcessingRouteDecision = when (operation) {
        ProcessingOperation.ADD -> when (state) {
            DesktopConnectionState.ONLINE -> ProcessingRouteDecision(
                operation = operation,
                target = ExecutionTarget.DESKTOP_REMOTE,
            )

            DesktopConnectionState.UNPAIRED,
            DesktopConnectionState.CHECKING,
            DesktopConnectionState.OFFLINE,
            -> ProcessingRouteDecision(
                operation = operation,
                target = ExecutionTarget.LOCAL_FALLBACK,
                noticeMessage = DesktopConstants.MSG_LOCAL_ADD_FALLBACK,
            )
        }

        ProcessingOperation.REMOVE -> when (state) {
            DesktopConnectionState.ONLINE -> ProcessingRouteDecision(
                operation = operation,
                target = ExecutionTarget.DESKTOP_REMOTE,
            )

            DesktopConnectionState.UNPAIRED,
            DesktopConnectionState.CHECKING,
            DesktopConnectionState.OFFLINE,
            -> ProcessingRouteDecision(
                operation = operation,
                target = ExecutionTarget.BLOCKED_OFFLINE,
                errorMessage = DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP,
            )
        }

        ProcessingOperation.DETECT -> when (state) {
            DesktopConnectionState.ONLINE -> ProcessingRouteDecision(
                operation = operation,
                target = ExecutionTarget.DESKTOP_REMOTE,
            )

            DesktopConnectionState.UNPAIRED,
            DesktopConnectionState.CHECKING,
            DesktopConnectionState.OFFLINE,
            -> ProcessingRouteDecision(
                operation = operation,
                target = ExecutionTarget.BLOCKED_OFFLINE,
                noticeMessage = DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP,
                errorMessage = DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP,
            )
        }
    }
}
