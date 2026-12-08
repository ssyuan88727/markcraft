package com.markcraft.desktop

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.markcraft.core.batch.BatchQueueFacade
import com.markcraft.core.batch.desktop.BluetoothPairingHelper
import com.markcraft.core.batch.desktop.DesktopConnectionManager
import com.markcraft.core.batch.desktop.PairedBluetoothDevice
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus
import com.markcraft.core.common.result.AppResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DesktopConnectionUiState(
    val connectionStatus: DesktopConnectionStatus = DesktopConnectionStatus(),
    val showDialog: Boolean = false,
    val manualIp: String = "",
    val manualPort: String = DesktopConstants.DEFAULT_PORT.toString(),
    val manualPairingCode: String = "",
    val qrPayloadInput: String = "",
    val bondedDevices: List<PairedBluetoothDevice> = emptyList(),
    val isBluetoothBusy: Boolean = false,
    val isActionBusy: Boolean = false,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class DesktopConnectionViewModel @Inject constructor(
    private val connectionManager: DesktopConnectionManager,
    private val bluetoothPairingHelper: BluetoothPairingHelper,
    private val batchQueueFacade: BatchQueueFacade,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DesktopConnectionUiState())
    val uiState: StateFlow<DesktopConnectionUiState> = _uiState.asStateFlow()

    private var heartbeatJob: Job? = null
    private var isForeground: Boolean = false

    init {
        viewModelScope.launch {
            connectionManager.connectionStatus.collect { status ->
                _uiState.update { it.copy(connectionStatus = status) }
            }
        }
        // Automatically probe saved desktop credentials on startup if already paired
        if (connectionManager.connectionStatus.value.credentials != null) {
            onTestConnection()
        }
    }

    /**
     * Called when the app enters the foreground (ON_RESUME / ON_START):
     * 1. Immediately runs a fresh GET /v1/health probe if paired.
     * 2. Starts periodic foreground heartbeat while ONLINE (7s interval, 2 consecutive failures -> OFFLINE).
     */
    fun onAppForeground() {
        isForeground = true
        if (connectionManager.connectionStatus.value.credentials != null) {
            viewModelScope.launch {
                connectionManager.refreshHealth()
            }
        }
        startForegroundHeartbeatLoop()
    }

    /**
     * Called when the app moves to background (ON_STOP):
     * Stops periodic heartbeat polling to save battery and avoid background false disconnects.
     */
    fun onAppBackground() {
        isForeground = false
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    /**
     * Called when navigating into a desktop-dependent tab (Watermark Remove / Watermark Add).
     * Proactively verifies liveness if paired.
     */
    fun onDesktopScreenEntered() {
        val current = connectionManager.connectionStatus.value
        if (current.credentials == null || current.isChecking) return
        viewModelScope.launch {
            if (current.state == DesktopConnectionState.ONLINE) {
                connectionManager.performHeartbeatCheck()
            } else {
                connectionManager.refreshHealth()
            }
        }
    }

    private fun startForegroundHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = viewModelScope.launch {
            while (isActive && isForeground) {
                delay(DesktopConstants.HEARTBEAT_INTERVAL_MS)
                val status = connectionManager.connectionStatus.value
                if (status.credentials != null && status.state == DesktopConnectionState.ONLINE) {
                    connectionManager.performHeartbeatCheck()
                }
            }
        }
    }

    fun onOpenDialog() {
        _uiState.update { it.copy(showDialog = true, feedbackMessage = null, errorMessage = null) }
        if (connectionManager.connectionStatus.value.credentials != null) {
            onTestConnection()
        }
    }

    fun onDismissDialog() {
        _uiState.update { it.copy(showDialog = false) }
    }

    fun onManualIpChanged(value: String) {
        _uiState.update { it.copy(manualIp = value, errorMessage = null) }
    }

    fun onManualPortChanged(value: String) {
        _uiState.update { it.copy(manualPort = value, errorMessage = null) }
    }

    fun onManualPairingCodeChanged(value: String) {
        _uiState.update { it.copy(manualPairingCode = value, errorMessage = null) }
    }

    fun onQrPayloadInputChanged(value: String) {
        _uiState.update { it.copy(qrPayloadInput = value, errorMessage = null) }
    }

    fun onTestConnection() {
        viewModelScope.launch {
            _uiState.update { it.copy(isActionBusy = true, feedbackMessage = null, errorMessage = null) }
            when (val res = connectionManager.refreshHealth()) {
                is AppResult.Success -> {
                    val gpu = res.data.gpuName?.let { " ($it)" }.orEmpty()
                    _uiState.update {
                        it.copy(
                            isActionBusy = false,
                            feedbackMessage = "已連上桌機 ${res.data.serverName}$gpu",
                        )
                    }
                }

                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isActionBusy = false,
                            errorMessage = res.error.message,
                        )
                    }
                }
            }
        }
    }

    fun onPairManually() {
        val current = _uiState.value
        val port = current.manualPort.trim().toIntOrNull() ?: DesktopConstants.DEFAULT_PORT
        viewModelScope.launch {
            _uiState.update { it.copy(isActionBusy = true, feedbackMessage = null, errorMessage = null) }
            when (val res = connectionManager.pairManually(current.manualIp, port, current.manualPairingCode)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isActionBusy = false,
                            manualPairingCode = "",
                            feedbackMessage = "配對成功：${res.data.serverName}",
                        )
                    }
                }

                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isActionBusy = false,
                            errorMessage = res.error.message,
                        )
                    }
                }
            }
        }
    }

    fun onPairFromQrOrJson() {
        val raw = _uiState.value.qrPayloadInput
        viewModelScope.launch {
            _uiState.update { it.copy(isActionBusy = true, feedbackMessage = null, errorMessage = null) }
            when (val res = connectionManager.pairWithRawInput(raw)) {
                is AppResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isActionBusy = false,
                            qrPayloadInput = "",
                            feedbackMessage = "配對成功：${res.data.serverName}",
                        )
                    }
                }

                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isActionBusy = false,
                            errorMessage = res.error.message,
                        )
                    }
                }
            }
        }
    }

    fun hasBluetoothPermission(): Boolean = bluetoothPairingHelper.hasBluetoothConnectPermission()

    fun onLoadBondedBluetoothDevices() {
        when (val res = bluetoothPairingHelper.getBondedDevices()) {
            is AppResult.Success -> {
                _uiState.update {
                    it.copy(
                        bondedDevices = res.data,
                        errorMessage = if (res.data.isEmpty()) "尚未在系統藍牙設定中配對任何桌機裝置" else null,
                    )
                }
            }

            is AppResult.Failure -> {
                _uiState.update { it.copy(errorMessage = res.error.message) }
            }
        }
    }

    fun onPairViaBluetoothDevice(device: PairedBluetoothDevice) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBluetoothBusy = true,
                    feedbackMessage = "正透過藍牙向「${device.name}」讀取連線資訊…",
                    errorMessage = null,
                )
            }
            when (val payloadResult = bluetoothPairingHelper.fetchPairingPayload(device.address)) {
                is AppResult.Failure -> {
                    _uiState.update {
                        it.copy(
                            isBluetoothBusy = false,
                            feedbackMessage = null,
                            errorMessage = payloadResult.error.message,
                        )
                    }
                }

                is AppResult.Success -> {
                    // Bluetooth socket is already closed; now hand off to Wi-Fi LAN for /v1/health & /v1/pair
                    _uiState.update {
                        it.copy(feedbackMessage = "已透過藍牙取得連線資訊，正透過 Wi-Fi 驗證配對…")
                    }
                    when (val pairResult = connectionManager.pairWithPayload(payloadResult.data, fromBluetooth = true)) {
                        is AppResult.Success -> {
                            _uiState.update {
                                it.copy(
                                    isBluetoothBusy = false,
                                    feedbackMessage = "藍牙輔助配對成功：${pairResult.data.serverName}",
                                )
                            }
                        }

                        is AppResult.Failure -> {
                            _uiState.update {
                                it.copy(
                                    isBluetoothBusy = false,
                                    feedbackMessage = null,
                                    errorMessage = pairResult.error.message,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun onHandlePairDeepLink(uriString: String) {
        _uiState.update {
            it.copy(
                showDialog = true,
                qrPayloadInput = uriString,
                feedbackMessage = "已接收配對連結，正在驗證連線…",
                errorMessage = null,
            )
        }
        onPairFromQrOrJson()
    }

    fun onUnpair() {
        viewModelScope.launch {
            // M-4: Cancel any active batch job before clearing credentials so remote jobs don't linger
            if (batchQueueFacade.isQueueBusy.value) {
                batchQueueFacade.cancelActiveJob()
            }
            connectionManager.unpair()
            _uiState.update {
                it.copy(
                    feedbackMessage = "已解除桌機配對",
                    errorMessage = null,
                )
            }
        }
    }
}
