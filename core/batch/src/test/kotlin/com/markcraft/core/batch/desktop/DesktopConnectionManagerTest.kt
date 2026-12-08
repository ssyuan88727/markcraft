package com.markcraft.core.batch.desktop

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopCredentials
import com.markcraft.core.common.model.DesktopDetectedCandidate
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DesktopConnectionManagerTest {

    @Test
    fun `initial state is UNPAIRED when store is empty, OFFLINE when credentials exist`() {
        val emptyManager = DefaultDesktopConnectionManager(InMemoryCredentialsStore(), FakeDesktopApiClient())
        assertEquals(DesktopConnectionState.UNPAIRED, emptyManager.connectionStatus.value.state)

        val populatedStore = InMemoryCredentialsStore(
            DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("192.168.1.50"), 8765, "tok-1", 100L),
        )
        val pairedManager = DefaultDesktopConnectionManager(populatedStore, FakeDesktopApiClient())
        assertEquals(DesktopConnectionState.OFFLINE, pairedManager.connectionStatus.value.state)
    }

    @Test
    fun `pairWithPayload probes multiple IPs sequentially, persists credentials, and supports unpair`() =
        runTest {
            val store = InMemoryCredentialsStore()
            val api = FakeDesktopApiClient(
                reachableBaseUrls = setOf("http://192.168.1.55:8765"),
                pairToken = "secret-bearer-token",
            )
            val manager = DefaultDesktopConnectionManager(store, api)

            val payload = DesktopPairingPayload(
                serverId = "srv_4060ti_01",
                serverName = "DESKTOP-4060TI",
                ips = listOf("192.168.1.50", "192.168.1.55"),
                port = 8765,
                pairingCode = "482910",
            )

            val res = manager.pairWithPayload(payload, fromBluetooth = false)
            assertTrue(res is AppResult.Success)
            assertEquals(DesktopConnectionState.ONLINE, manager.connectionStatus.value.state)
            assertEquals("192.168.1.55", manager.connectionStatus.value.activeIp)
            assertEquals("secret-bearer-token", store.load()?.accessToken)
            // Reachable IP is promoted to head of lastKnownIps
            assertEquals("192.168.1.55", store.load()?.lastKnownIps?.first())
            assertNotNull(manager.activeEndpoint())

            manager.unpair()
            assertEquals(DesktopConnectionState.UNPAIRED, manager.connectionStatus.value.state)
            assertNull(store.load())
            assertNull(manager.activeEndpoint())
        }

    @Test
    fun `bluetooth handoff returns clear Wi-Fi firewall guidance when no IP is reachable`() = runTest {
        val manager = DefaultDesktopConnectionManager(
            credentialsStore = InMemoryCredentialsStore(),
            apiClient = FakeDesktopApiClient(reachableBaseUrls = emptySet()),
        )

        val payload = DesktopPairingPayload(
            serverId = "srv_4060ti_01",
            serverName = "DESKTOP-4060TI",
            ips = listOf("192.168.1.50"),
            port = 8765,
            pairingCode = "482910",
        )

        val res = manager.pairWithPayload(payload, fromBluetooth = true)
        assertTrue(res is AppResult.Failure)
        val err = (res as AppResult.Failure).error
        assertTrue(err is AppError.DesktopOffline)
        assertEquals(DesktopConstants.MSG_BT_WIFI_UNREACHABLE, err.message)
    }

    @Test
    fun `refreshHealth transitions OFFLINE to ONLINE and back to OFFLINE when unreachable`() = runTest {
        val store = InMemoryCredentialsStore(
            DesktopCredentials("srv_1", "DESKTOP-4060TI", listOf("10.0.0.2", "192.168.1.88"), 8765, "tok", 1L),
        )
        val api = FakeDesktopApiClient(reachableBaseUrls = setOf("http://192.168.1.88:8765"))
        val manager = DefaultDesktopConnectionManager(store, api)

        assertTrue(manager.refreshHealth() is AppResult.Success)
        assertEquals(DesktopConnectionState.ONLINE, manager.connectionStatus.value.state)
        assertEquals("192.168.1.88", manager.connectionStatus.value.activeIp)

        api.reachableBaseUrls = emptySet()
        assertTrue(manager.refreshHealth() is AppResult.Failure)
        assertEquals(DesktopConnectionState.OFFLINE, manager.connectionStatus.value.state)
        assertNull(manager.activeEndpoint())
    }

    @Test
    fun `pairWithPayload rejects expired pairing payload before probing (M-4)`() = runTest {
        val manager = DefaultDesktopConnectionManager(
            credentialsStore = InMemoryCredentialsStore(),
            apiClient = FakeDesktopApiClient(reachableBaseUrls = setOf("http://192.168.1.50:8765")),
            clock = { 2_000_000L * 1_000L },
        )

        val expiredPayload = DesktopPairingPayload(
            serverId = "srv_1",
            serverName = "DESKTOP-4060TI",
            ips = listOf("192.168.1.50"),
            port = 8765,
            pairingCode = "482910",
            expiresAt = 1_500_000L, // expired
        )

        val res = manager.pairWithPayload(expiredPayload)
        assertTrue(res is AppResult.Failure)
        val err = (res as AppResult.Failure).error
        assertTrue(err is AppError.InvalidInput)
        assertEquals(DesktopConstants.MSG_PAIRING_EXPIRED, err.message)
    }

    private class InMemoryCredentialsStore(
        private var current: DesktopCredentials? = null,
    ) : DesktopCredentialsStore {
        override fun load(): DesktopCredentials? = current
        override fun save(credentials: DesktopCredentials) {
            current = credentials
        }

        override fun clear() {
            current = null
        }
    }

    private class FakeDesktopApiClient(
        var reachableBaseUrls: Set<String> = emptySet(),
        private val pairToken: String = "token-123",
    ) : DesktopApiClient {
        override suspend fun checkHealth(baseUrl: String): AppResult<DesktopHealthInfo> =
            if (baseUrl in reachableBaseUrls) {
                AppResult.Success(
                    DesktopHealthInfo(
                        status = "ok",
                        serverId = "srv_4060ti_01",
                        serverName = "DESKTOP-4060TI",
                        gpuName = "NVIDIA GeForce RTX 4060 Ti",
                        vramFreeMb = 14200,
                        queueLength = 0,
                    ),
                )
            } else {
                AppResult.Failure(AppError.NetworkError("timeout"))
            }

        override suspend fun pair(baseUrl: String, pairingCode: String, deviceName: String) =
            AppResult.Success(DesktopPairResponse("srv_4060ti_01", "DESKTOP-4060TI", pairToken))

        override suspend fun detect(endpoint: DesktopActiveEndpoint, imageBytes: ByteArray, fileName: String) =
            AppResult.Success(emptyList<DesktopDetectedCandidate>())

        override suspend fun createJob(
            endpoint: DesktopActiveEndpoint,
            mode: BatchJobType,
            totalItems: Int,
            saveBackupOnServer: Boolean,
            globalConfigJson: String?,
        ) = AppResult.Success(DesktopCreateJobResponse("remote-1", "QUEUED"))

        override suspend fun uploadJobItem(
            endpoint: DesktopActiveEndpoint,
            remoteJobId: String,
            clientItemId: String,
            imageFile: File,
            displayName: String,
            maskPngBytes: ByteArray?,
            itemConfigJson: String?,
        ) = AppResult.Success(Unit)

        override suspend fun startJob(endpoint: DesktopActiveEndpoint, remoteJobId: String) = AppResult.Success(Unit)
        override suspend fun getJobStatus(endpoint: DesktopActiveEndpoint, remoteJobId: String) =
            AppResult.Success(DesktopJobStatusResponse(remoteJobId, "COMPLETED"))

        override suspend fun cancelJob(endpoint: DesktopActiveEndpoint, remoteJobId: String) = AppResult.Success(Unit)
        override suspend fun downloadItemResult(endpoint: DesktopActiveEndpoint, remoteJobId: String, clientItemId: String) =
            AppResult.Success(byteArrayOf(1, 2, 3))
    }
}
