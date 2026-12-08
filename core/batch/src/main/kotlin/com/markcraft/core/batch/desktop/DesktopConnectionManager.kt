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
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single Source of Truth for Desktop Server connection state (`UNPAIRED` / `CHECKING` / `ONLINE` / `OFFLINE`)
 * with 3-layer liveness verification:
 * 1. Event-driven immediate downgrade via [reportRequestFailure] (wired to [DesktopRequestFailureBus])
 * 2. Active probe via [refreshHealth] on foreground resume, screen entry, and manual reconnect
 * 3. Foreground periodic heartbeat via [performHeartbeatCheck] with consecutive failure threshold
 */
interface DesktopConnectionManager {
    val connectionStatus: StateFlow<DesktopConnectionStatus>

    suspend fun refreshHealth(): AppResult<DesktopHealthInfo>

    suspend fun performHeartbeatCheck(): AppResult<DesktopHealthInfo> = refreshHealth()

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

    fun reportRequestFailure(error: AppError) {
        markOffline(error.message)
    }
}

@Singleton
class DefaultDesktopConnectionManager internal constructor(
    private val credentialsStore: DesktopCredentialsStore,
    private val apiClient: DesktopApiClient,
    private val failureBus: DesktopRequestFailureBus,
    private val clock: () -> Long,
    private val heartbeatFailureThreshold: Int = DesktopConstants.HEARTBEAT_CONSECUTIVE_FAILURE_THRESHOLD,
) : DesktopConnectionManager {

    @Inject
    constructor(
        credentialsStore: DesktopCredentialsStore,
        apiClient: DesktopApiClient,
        failureBus: DesktopRequestFailureBus,
    ) : this(
        credentialsStore = credentialsStore,
        apiClient = apiClient,
        failureBus = failureBus,
        clock = System::currentTimeMillis,
        heartbeatFailureThreshold = DesktopConstants.HEARTBEAT_CONSECUTIVE_FAILURE_THRESHOLD,
    )

    internal constructor(
        credentialsStore: DesktopCredentialsStore,
        apiClient: DesktopApiClient,
        clock: () -> Long = System::currentTimeMillis,
        heartbeatFailureThreshold: Int = DesktopConstants.HEARTBEAT_CONSECUTIVE_FAILURE_THRESHOLD,
    ) : this(
        credentialsStore = credentialsStore,
        apiClient = apiClient,
        failureBus = DesktopRequestFailureBus(),
        clock = clock,
        heartbeatFailureThreshold = heartbeatFailureThreshold,
    )

    private val mutex = Mutex()

    private val _connectionStatus = MutableStateFlow(initialStatus())
    override val connectionStatus: StateFlow<DesktopConnectionStatus> = _connectionStatus.asStateFlow()

    init {
        failureBus.registerListener { error ->
            reportRequestFailure(error)
        }
    }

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

        _connectionStatus.update {
            it.copy(
                state = DesktopConnectionState.CHECKING,
                isProbing = true,
                lastErrorMessage = null,
            )
        }

        val candidateIps = buildCandidateIps(creds)
        var lastFailure: AppError? = null

        for (ip in candidateIps) {
            val baseUrl = DesktopNetworkUtils.formatHttpBaseUrl(ip, creds.port)
            when (val healthResult = apiClient.checkHealth(baseUrl)) {
                is AppResult.Success -> {
                    val health = healthResult.data
                    if (!health.status.equals("ok", ignoreCase = true)) {
                        lastFailure = AppError.NetworkError("${DesktopConstants.REASON_SERVER_ERROR}（status=${health.status}）")
                        continue
                    }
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
                        disconnectReason = null,
                        consecutiveHeartbeatFailures = 0,
                        isProbing = false,
                    )
                    return AppResult.Success(health)
                }

                is AppResult.Failure -> {
                    lastFailure = healthResult.error
                }
            }
        }

        val shortReason = classifyDisconnectReason(lastFailure)
        _connectionStatus.value = DesktopConnectionStatus(
            state = DesktopConnectionState.OFFLINE,
            credentials = creds,
            activeIp = null,
            health = null,
            lastErrorMessage = DesktopConstants.MSG_WIFI_UNREACHABLE,
            disconnectReason = shortReason,
            consecutiveHeartbeatFailures = 0,
            isProbing = false,
        )
        return AppResult.Failure(AppError.DesktopOffline(DesktopConstants.MSG_WIFI_UNREACHABLE))
    }

    /**
     * Foreground periodic heartbeat probe. Only downgrades `ONLINE -> OFFLINE` once consecutive
     * failures reach [heartbeatFailureThreshold] (default 2) so transient single-packet jitter
     * does not cause false disconnects, while real server stops are caught promptly.
     */
    override suspend fun performHeartbeatCheck(): AppResult<DesktopHealthInfo> = mutex.withLock {
        val current = _connectionStatus.value
        val creds = current.credentials ?: credentialsStore.load()
        if (creds == null) {
            _connectionStatus.value = DesktopConnectionStatus(state = DesktopConnectionState.UNPAIRED)
            return AppResult.Failure(AppError.DesktopOffline("尚未配對桌機 Server"))
        }
        if (current.state != DesktopConnectionState.ONLINE) {
            return AppResult.Failure(AppError.DesktopOffline(current.disconnectReason ?: DesktopConstants.REASON_REFUSED))
        }

        val candidateIps = buildCandidateIps(creds)
        var lastFailure: AppError? = null

        for (ip in candidateIps) {
            val baseUrl = DesktopNetworkUtils.formatHttpBaseUrl(ip, creds.port)
            when (val healthResult = apiClient.checkHealth(baseUrl)) {
                is AppResult.Success -> {
                    val health = healthResult.data
                    if (!health.status.equals("ok", ignoreCase = true)) {
                        lastFailure = AppError.NetworkError("${DesktopConstants.REASON_SERVER_ERROR}（status=${health.status}）")
                        continue
                    }
                    // Verify state was not downgraded by an event-driven failure mid-flight
                    _connectionStatus.value = DesktopConnectionStatus(
                        state = DesktopConnectionState.ONLINE,
                        credentials = creds.copy(
                            serverId = health.serverId.ifBlank { creds.serverId },
                            serverName = health.serverName.ifBlank { creds.serverName },
                            lastKnownIps = (listOf(ip) + creds.lastKnownIps).distinct(),
                        ),
                        activeIp = ip,
                        health = health,
                        lastErrorMessage = null,
                        disconnectReason = null,
                        consecutiveHeartbeatFailures = 0,
                        isProbing = false,
                    )
                    return AppResult.Success(health)
                }

                is AppResult.Failure -> {
                    lastFailure = healthResult.error
                }
            }
        }

        val nextFailures = _connectionStatus.value.consecutiveHeartbeatFailures + 1
        val shortReason = classifyDisconnectReason(lastFailure)
        val threshold = heartbeatFailureThreshold.coerceAtLeast(1)

        if (nextFailures >= threshold) {
            _connectionStatus.value = DesktopConnectionStatus(
                state = DesktopConnectionState.OFFLINE,
                credentials = creds,
                activeIp = null,
                health = null,
                lastErrorMessage = DesktopConstants.MSG_WIFI_UNREACHABLE,
                disconnectReason = shortReason,
                consecutiveHeartbeatFailures = nextFailures,
                isProbing = false,
            )
        } else {
            _connectionStatus.update { st ->
                if (st.state == DesktopConnectionState.ONLINE) {
                    st.copy(consecutiveHeartbeatFailures = nextFailures)
                } else {
                    st
                }
            }
        }
        return AppResult.Failure(AppError.DesktopOffline(shortReason))
    }

    override suspend fun pairWithPayload(
        payload: DesktopPairingPayload,
        fromBluetooth: Boolean,
    ): AppResult<DesktopCredentials> = mutex.withLock {
        if (payload.isExpired(nowEpochSeconds = clock() / 1_000L)) {
            _connectionStatus.update {
                it.copy(
                    isProbing = false,
                    lastErrorMessage = DesktopConstants.MSG_PAIRING_EXPIRED,
                )
            }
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

        _connectionStatus.update {
            it.copy(
                state = DesktopConnectionState.CHECKING,
                isProbing = true,
                lastErrorMessage = null,
                disconnectReason = null,
            )
        }

        var reachableIp: String? = null
        var healthInfo: DesktopHealthInfo? = null
        var lastProbeError: AppError? = null
        for (ip in validIps) {
            val baseUrl = DesktopNetworkUtils.formatHttpBaseUrl(ip, payload.port)
            when (val res = apiClient.checkHealth(baseUrl)) {
                is AppResult.Success -> {
                    if (res.data.status.equals("ok", ignoreCase = true)) {
                        reachableIp = ip
                        healthInfo = res.data
                        break
                    } else {
                        lastProbeError = AppError.NetworkError("${DesktopConstants.REASON_SERVER_ERROR}（status=${res.data.status}）")
                    }
                }

                is AppResult.Failure -> {
                    lastProbeError = res.error
                }
            }
        }

        if (reachableIp == null) {
            val msg = if (fromBluetooth) {
                DesktopConstants.MSG_BT_WIFI_UNREACHABLE
            } else {
                DesktopConstants.MSG_WIFI_UNREACHABLE
            }
            val reason = classifyDisconnectReason(lastProbeError)
            _connectionStatus.update { current ->
                current.copy(
                    state = if (current.credentials == null) DesktopConnectionState.UNPAIRED else DesktopConnectionState.OFFLINE,
                    isProbing = false,
                    lastErrorMessage = msg,
                    disconnectReason = reason,
                )
            }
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
                    disconnectReason = null,
                    consecutiveHeartbeatFailures = 0,
                    isProbing = false,
                )
                AppResult.Success(credentials)
            }

            is AppResult.Failure -> {
                _connectionStatus.update { current ->
                    current.copy(
                        state = if (current.credentials == null) DesktopConnectionState.UNPAIRED else DesktopConnectionState.OFFLINE,
                        isProbing = false,
                        lastErrorMessage = pairResult.error.message,
                        disconnectReason = classifyDisconnectReason(pairResult.error),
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
                current.copy(
                    state = DesktopConnectionState.UNPAIRED,
                    activeIp = null,
                    health = null,
                    disconnectReason = reason ?: current.disconnectReason,
                    consecutiveHeartbeatFailures = 0,
                    isProbing = false,
                )
            } else {
                current.copy(
                    state = DesktopConnectionState.OFFLINE,
                    activeIp = null,
                    health = null,
                    lastErrorMessage = reason ?: current.lastErrorMessage,
                    disconnectReason = reason ?: current.disconnectReason ?: DesktopConstants.REASON_REFUSED,
                    consecutiveHeartbeatFailures = 0,
                    isProbing = false,
                )
            }
        }
    }

    override fun reportRequestFailure(error: AppError) {
        val shortReason = classifyDisconnectReason(error)
        markOffline(shortReason)
    }

    private fun buildCandidateIps(creds: DesktopCredentials): List<String> = buildList {
        _connectionStatus.value.activeIp?.let { add(it) }
        addAll(creds.lastKnownIps)
    }.map { it.trim() }.filter { DesktopNetworkUtils.isAllowedLanHost(it) }.distinct()

    companion object {
        fun classifyDisconnectReason(error: AppError?): String {
            if (error == null) return DesktopConstants.REASON_REFUSED
            if (error is AppError.PermissionDenied) return DesktopConstants.REASON_AUTH_EXPIRED
            if (error is AppError.NotFound) return DesktopConstants.REASON_SERVER_ERROR
            val cause = error.cause
            return when {
                cause is SocketTimeoutException -> DesktopConstants.REASON_TIMEOUT
                cause is ConnectException -> DesktopConstants.REASON_REFUSED
                cause is UnknownHostException || cause is NoRouteToHostException || cause is SocketException ->
                    DesktopConstants.REASON_NETWORK_LOST
                error.message.contains("timeout", ignoreCase = true) ||
                    error.message.contains("逾時") -> DesktopConstants.REASON_TIMEOUT
                error.message.contains("refused", ignoreCase = true) ||
                    error.message.contains("無回應") -> DesktopConstants.REASON_REFUSED
                error.message.contains("HTTP 5") ||
                    error.message.contains("status=") -> DesktopConstants.REASON_SERVER_ERROR
                error is AppError.NetworkError -> DesktopConstants.REASON_NETWORK_LOST
                else -> DesktopConstants.REASON_REFUSED
            }
        }
    }
}
