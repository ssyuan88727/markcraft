package com.markcraft.core.batch.desktop

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.DesktopCredentials
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.model.ExecutionTarget
import com.markcraft.core.common.model.ProcessingOperation
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessingRouterTest {

    @Test
    fun `ONLINE state routes ADD, REMOVE, and DETECT to DESKTOP_REMOTE`() {
        val manager = StubConnectionManager(
            DesktopConnectionStatus(
                state = DesktopConnectionState.ONLINE,
                credentials = DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("192.168.1.50"), 8765, "tok", 1L),
                activeIp = "192.168.1.50",
            ),
        )
        val router = ProcessingRouter(manager)

        val addDecision = router.route(ProcessingOperation.ADD)
        assertEquals(ExecutionTarget.DESKTOP_REMOTE, addDecision.target)
        assertNull(addDecision.noticeMessage)

        val removeDecision = router.route(ProcessingOperation.REMOVE)
        assertEquals(ExecutionTarget.DESKTOP_REMOTE, removeDecision.target)
        assertNull(removeDecision.errorMessage)

        val detectDecision = router.route(ProcessingOperation.DETECT)
        assertEquals(ExecutionTarget.DESKTOP_REMOTE, detectDecision.target)
        assertNull(detectDecision.errorMessage)
    }

    @Test
    fun `OFFLINE state degrades ADD to LOCAL_FALLBACK and blocks REMOVE and DETECT`() {
        val manager = StubConnectionManager(
            DesktopConnectionStatus(
                state = DesktopConnectionState.OFFLINE,
                credentials = DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("192.168.1.50"), 8765, "tok", 1L),
            ),
        )
        val router = ProcessingRouter(manager)

        val addDecision = router.route(ProcessingOperation.ADD)
        assertEquals(ExecutionTarget.LOCAL_FALLBACK, addDecision.target)
        assertEquals(DesktopConstants.MSG_LOCAL_ADD_FALLBACK, addDecision.noticeMessage)

        val removeDecision = router.route(ProcessingOperation.REMOVE)
        assertEquals(ExecutionTarget.BLOCKED_OFFLINE, removeDecision.target)
        assertEquals(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP, removeDecision.errorMessage)

        val detectDecision = router.route(ProcessingOperation.DETECT)
        assertEquals(ExecutionTarget.BLOCKED_OFFLINE, detectDecision.target)
        assertEquals(DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP, detectDecision.noticeMessage)
    }

    @Test
    fun `UNPAIRED state degrades ADD to LOCAL_FALLBACK and blocks REMOVE and DETECT`() {
        val manager = StubConnectionManager(DesktopConnectionStatus(state = DesktopConnectionState.UNPAIRED))
        val router = ProcessingRouter(manager)

        val addDecision = router.route(ProcessingOperation.ADD)
        assertEquals(ExecutionTarget.LOCAL_FALLBACK, addDecision.target)
        assertEquals(DesktopConstants.MSG_LOCAL_ADD_FALLBACK, addDecision.noticeMessage)

        val removeDecision = router.route(ProcessingOperation.REMOVE)
        assertEquals(ExecutionTarget.BLOCKED_OFFLINE, removeDecision.target)
        assertEquals(DesktopConstants.MSG_REMOVE_REQUIRES_DESKTOP, removeDecision.errorMessage)

        val detectDecision = router.route(ProcessingOperation.DETECT)
        assertEquals(ExecutionTarget.BLOCKED_OFFLINE, detectDecision.target)
        assertEquals(DesktopConstants.MSG_DETECT_REQUIRES_DESKTOP, detectDecision.noticeMessage)
    }

    @Test
    fun `CHECKING state does not allow desktop-only ops and degrades ADD locally`() {
        val manager = StubConnectionManager(
            DesktopConnectionStatus(
                state = DesktopConnectionState.CHECKING,
                credentials = DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("192.168.1.50"), 8765, "tok", 1L),
                isProbing = true,
            ),
        )
        val router = ProcessingRouter(manager)

        assertEquals(ExecutionTarget.LOCAL_FALLBACK, router.route(ProcessingOperation.ADD).target)
        assertEquals(ExecutionTarget.BLOCKED_OFFLINE, router.route(ProcessingOperation.REMOVE).target)
        assertEquals(ExecutionTarget.BLOCKED_OFFLINE, router.route(ProcessingOperation.DETECT).target)
    }

    private class StubConnectionManager(
        initial: DesktopConnectionStatus,
    ) : DesktopConnectionManager {
        override val connectionStatus: StateFlow<DesktopConnectionStatus> = MutableStateFlow(initial)
        override suspend fun refreshHealth(): AppResult<DesktopHealthInfo> = AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairWithPayload(payload: DesktopPairingPayload, fromBluetooth: Boolean): AppResult<DesktopCredentials> =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairWithRawInput(rawInput: String): AppResult<DesktopCredentials> =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun pairManually(ip: String, port: Int, pairingCode: String): AppResult<DesktopCredentials> =
            AppResult.Failure(AppError.DesktopOffline("stub"))
        override suspend fun unpair() = Unit
        override fun activeEndpoint(): DesktopActiveEndpoint? = null
        override fun markOffline(reason: String?) = Unit
    }
}
