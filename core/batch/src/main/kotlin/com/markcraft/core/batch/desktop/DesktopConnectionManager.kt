package com.markcraft.core.batch.desktop

import android.os.Build
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.model.DesktopCredentials
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.model.DesktopNetworkUtils
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.model.DesktopPairingPayloadParser
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages persisted Desktop pairing credentials and runtime [DesktopConnectionState]
 * (`UNPAIRED` / `ONLINE` / `OFFLINE`) with sequential multi-IP health probing (SPEC_DELTA_V2.md §2).
 */
interface DesktopConnectionManager {
    val connectionStatus: StateFlow<DesktopConnectionStatus>

    suspend fun refreshHealth(): AppResult<DesktopHealthInfo>

    suspend fun pairWithPayload(
        payload: DesktopPairingPayload,
        fromBluetooth: Boolean = false,
    ): AppResult<DesktopCredentials>

    suspend fun pairWithRawInput(rawInput: String): AppResult<DesktopCredentials>

    suspend fun pairManually(
        ip: String,
        port: Int = DesktopConstants.DEFAULT_PORT,
        pairingCode: String,
    ): AppResult<DesktopCredentials>

    suspend fun unpair()

    fun activeEndpoint(): DesktopActiveEndpoint?

    fun markOffline(reason: String? = null)
}

@Singleton
class DefaultDesktopConnectionManager internal constructor(
    private val credentialsStore: DesktopCredentialsStore,
    private val apiClient: DesktopApiClient,
    private val clock: () -> Long,
) : DesktopConnectionManager {

    @Inject
    constructor(
        credentialsStore: DesktopCredentialsStore,
        apiClient: DesktopApiClient,
    ) : this(
        credentialsStore = credentialsStore,
        apiClient = apiClient,
        clock = System::currentTimeMillis,
    )

    private val mutex = Mutex()

    private val _connectionStatus = MutableStateFlow(initialStatus())
    override val connectionStatus: StateFlow<DesktopConnectionStatus> = _connectionStatus.asStateFlow()

    private fun initialStatus(): DesktopConnectionStatus {
        val creds = credentialsStore.load()
        return if (creds == null) {
            DesktopConnectionStatus(state = DesktopConnectionState.UNPAIRED)
        } else {
            DesktopConnectionStatus(
                state = DesktopConnectionState.OFFLINE,
                credentials = creds,
            )
        }
    }

    override suspend fun refreshHealth(): AppResult<DesktopHealthInfo> = mutex.withLock {
        val creds = _connectionStatus.value.credentials ?: credentialsStore.load()
        if (creds == null) {
            _connectionStatus.value = DesktopConnectionStatus(state = DesktopConnectionState.UNPAIRED)
            return AppResult.Failure(AppError.DesktopOffline("尚未配對桌機 Server"))
        }

        _connectionStatus.update { it.copy(isProbing = true, lastErrorMessage = null) }

        val candidateIps = buildList {
            _connectionStatus.value.activeIp?.let { add(it) }
            addAll(creds.lastKnownIps)
        }.map { it.trim() }.filter { DesktopNetworkUtils.isAllowedLanHost(it) }.distinct()

        for (ip in candidateIps) {
            val baseUrl = DesktopNetworkUtils.formatHttpBaseUrl(ip, creds.port)
            when (val healthResult = apiClient.checkHealth(baseUrl)) {
                is AppResult.Success -> {
                    val health = healthResult.data
                    val updatedCreds = creds.copy(
                        serverId = health.serverId.ifBlank { creds.serverId },
                        serverName = health.serverName.ifBlank { creds.serverName },
                        lastKnownIps = (listOf(ip) + creds.lastKnownIps).distinct(),
                    )
                    credentialsStore.save(updatedCreds)
                    _connectionStatus.value = DesktopConnectionStatus(
                        state = DesktopConnectionState.ONLINE,
                        credentials = updatedCreds,
                        activeIp = ip,
                        health = health,
                        lastErrorMessage = null,
                        isProbing = false,
                    )
                    return AppResult.Success(health)
                }

                is AppResult.Failure -> continue
            }
        }

        _connectionStatus.value = DesktopConnectionStatus(
            state = DesktopConnectionState.OFFLINE,
            credentials = creds,
            activeIp = null,
            health = null,
            lastErrorMessage = DesktopConstants.MSG_WIFI_UNREACHABLE,
            isProbing = false,
        )
        return AppResult.Failure(AppError.DesktopOffline(DesktopConstants.MSG_WIFI_UNREACHABLE))
    }

    override suspend fun pairWithPayload(
        payload: DesktopPairingPayload,
        fromBluetooth: Boolean,
    ): AppResult<DesktopCredentials> = mutex.withLock {
        // M-4: Reject expired pairing payload before probing network
        if (payload.isExpired(nowEpochSeconds = clock() / 1_000L)) {
            _connectionStatus.update { it.copy(isProbing = false, lastErrorMessage = DesktopConstants.MSG_PAIRING_EXPIRED) }
            return AppResult.Failure(AppError.InvalidInput(DesktopConstants.MSG_PAIRING_EXPIRED, field = "expires_at"))
        }

        val validIps = payload.ips
            .map { it.trim() }
            .filter { DesktopNetworkUtils.isAllowedLanHost(it) }
            .distinct()
        if (validIps.isEmpty()) {
            return AppResult.Failure(AppError.InvalidInput("缺少有效的桌機區網 IP 位址", field = "ips"))
        }
        if (payload.pairingCode.isBlank()) {
            return AppResult.Failure(AppError.InvalidInput("缺少配對碼", field = "pairing_code"))
        }

        _connectionStatus.update { it.copy(isProbing = true, lastErrorMessage = null) }

        var reachableIp: String? = null
        var healthInfo: DesktopHealthInfo? = null
        for (ip in validIps) {
            val baseUrl = DesktopNetworkUtils.formatHttpBaseUrl(ip, payload.port)
            val res = apiClient.checkHealth(baseUrl)
            if (res is AppResult.Success) {
                reachableIp = ip
                healthInfo = res.data
                break
            }
        }

        if (reachableIp == null) {
            val msg = if (fromBluetooth) {
                DesktopConstants.MSG_BT_WIFI_UNREACHABLE
            } else {
                DesktopConstants.MSG_WIFI_UNREACHABLE
            }
            _connectionStatus.update { it.copy(isProbing = false, lastErrorMessage = msg) }
            return AppResult.Failure(AppError.DesktopOffline(msg))
        }

        val baseUrl = DesktopNetworkUtils.formatHttpBaseUrl(reachableIp, payload.port)
        val deviceName = runCatching { "${Build.MANUFACTURER} ${Build.MODEL}".trim() }
            .getOrDefault("Android Phone")
            .ifBlank { "Android Phone" }

        when (val pairResult = apiClient.pair(baseUrl, payload.pairingCode, deviceName)) {
            is AppResult.Success -> {
                val resp = pairResult.data
                val orderedIps = (listOf(reachableIp) + validIps).distinct()
                val credentials = DesktopCredentials(
                    serverId = resp.serverId.ifBlank { payload.serverId.ifBlank { healthInfo?.serverId.orEmpty() } }
                        .ifBlank { "desktop-$reachableIp" },
                    serverName = resp.serverName.ifBlank { payload.serverName.ifBlank { healthInfo?.serverName.orEmpty() } }
                        .ifBlank { reachableIp },
                    lastKnownIps = orderedIps,
                    port = payload.port,
                    accessToken = resp.accessToken,
                    pairedAt = clock(),
                )
                credentialsStore.save(credentials)
                _connectionStatus.value = DesktopConnectionStatus(
                    state = DesktopConnectionState.ONLINE,
                    credentials = credentials,
                    activeIp = reachableIp,
                    health = healthInfo,
                    lastErrorMessage = null,
                    isProbing = false,
                )
                AppResult.Success(credentials)
            }

            is AppResult.Failure -> {
                _connectionStatus.update {
                    it.copy(
                        isProbing = false,
                        lastErrorMessage = pairResult.error.message,
                    )
                }
                pairResult
            }
        }
    }

    override suspend fun pairWithRawInput(rawInput: String): AppResult<DesktopCredentials> =
        when (val parsed = DesktopPairingPayloadParser.parse(rawInput)) {
            is AppResult.Success -> pairWithPayload(parsed.data, fromBluetooth = false)
            is AppResult.Failure -> parsed
        }

    override suspend fun pairManually(
        ip: String,
        port: Int,
        pairingCode: String,
    ): AppResult<DesktopCredentials> =
        when (val parsed = DesktopPairingPayloadParser.buildManual(ip, port, pairingCode)) {
            is AppResult.Success -> pairWithPayload(parsed.data, fromBluetooth = false)
            is AppResult.Failure -> parsed
        }

    override suspend fun unpair() {
        mutex.withLock {
            credentialsStore.clear()
            _connectionStatus.value = DesktopConnectionStatus(state = DesktopConnectionState.UNPAIRED)
        }
    }

    override fun activeEndpoint(): DesktopActiveEndpoint? {
        val status = _connectionStatus.value
        if (!status.isOnline) return null
        val baseUrl = status.baseUrl ?: return null
        val token = status.credentials?.accessToken ?: return null
        return DesktopActiveEndpoint(baseUrl = baseUrl, accessToken = token)
    }

    override fun markOffline(reason: String?) {
        _connectionStatus.update { current ->
            if (current.credentials == null) {
                current.copy(state = DesktopConnectionState.UNPAIRED, activeIp = null, health = null)
            } else {
                current.copy(
                    state = DesktopConnectionState.OFFLINE,
                    activeIp = null,
                    health = null,
                    lastErrorMessage = reason ?: current.lastErrorMessage,
                    isProbing = false,
                )
            }
        }
    }
}
