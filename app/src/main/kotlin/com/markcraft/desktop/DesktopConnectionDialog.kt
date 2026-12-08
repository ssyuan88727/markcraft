package com.markcraft.desktop

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.markcraft.core.common.model.DesktopConnectionState
import com.markcraft.core.common.model.DesktopConnectionStatus

/**
 * Compact persistent top status bar displaying Desktop Server connection status & name,
 * tapping opens [DesktopConnectionDialog] (SPEC_DELTA_V2.md §2.1).
 */
@Composable
fun DesktopConnectionStatusBar(
    status: DesktopConnectionStatus,
    onClick: () -> Unit,
    onReconnectClick: () -> Unit = onClick,
    modifier: Modifier = Modifier,
) {
    val containerColor = when (status.state) {
        DesktopConnectionState.ONLINE -> MaterialTheme.colorScheme.primaryContainer
        DesktopConnectionState.CHECKING -> MaterialTheme.colorScheme.secondaryContainer
        DesktopConnectionState.OFFLINE -> MaterialTheme.colorScheme.errorContainer
        DesktopConnectionState.UNPAIRED -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when (status.state) {
        DesktopConnectionState.ONLINE -> MaterialTheme.colorScheme.onPrimaryContainer
        DesktopConnectionState.CHECKING -> MaterialTheme.colorScheme.onSecondaryContainer
        DesktopConnectionState.OFFLINE -> MaterialTheme.colorScheme.onErrorContainer
        DesktopConnectionState.UNPAIRED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val icon = when (status.state) {
        DesktopConnectionState.ONLINE -> Icons.Filled.CheckCircle
        DesktopConnectionState.CHECKING -> Icons.Filled.Refresh
        DesktopConnectionState.OFFLINE -> Icons.Filled.CloudOff
        DesktopConnectionState.UNPAIRED -> Icons.Filled.Computer
    }
    val title = when (status.state) {
        DesktopConnectionState.ONLINE -> {
            val gpu = status.health?.gpuName?.let { " · $it" }.orEmpty()
            "已連線：${status.displayServerName ?: status.activeIp}$gpu"
        }

        DesktopConnectionState.CHECKING -> {
            "檢驗中：正在確認桌機連線…"
        }

        DesktopConnectionState.OFFLINE -> {
            val reason = status.disconnectReason?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
            "已中斷：${status.displayServerName ?: "已配對桌機"}$reason"
        }

        DesktopConnectionState.UNPAIRED -> {
            "未連線：尚未配對桌機 Server（點此連線）"
        }
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (status.isChecking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
            } else if (status.state == DesktopConnectionState.OFFLINE) {
                Text(
                    text = "立即重連",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .clickable(onClick = onReconnectClick)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            } else {
                Text(
                    text = "管理",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/**
 * Desktop Server pairing & connection management dialog supporting:
 * - Current status, GPU telemetry, Test Connection, and Unpair
 * - Manual IP / Port / Pairing Code entry
 * - QR Code URI (`markcraft://pair?...`) or JSON payload paste & parse
 * - Bluetooth RFCOMM auxiliary pairing (`BLUETOOTH_CONNECT` runtime permission on Android 12+)
 */
@Composable
fun DesktopConnectionDialog(
    state: DesktopConnectionUiState,
    onDismiss: () -> Unit,
    onTestConnection: () -> Unit,
    onUnpair: () -> Unit,
    onManualIpChanged: (String) -> Unit,
    onManualPortChanged: (String) -> Unit,
    onManualPairingCodeChanged: (String) -> Unit,
    onPairManually: () -> Unit,
    onQrPayloadChanged: (String) -> Unit,
    onPairFromQr: () -> Unit,
    hasBluetoothPermission: () -> Boolean,
    onLoadBondedDevices: () -> Unit,
    onSelectBluetoothDevice: (com.markcraft.core.batch.desktop.PairedBluetoothDevice) -> Unit,
) {
    val btPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grantedMap ->
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            grantedMap[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else {
            true
        }
        if (granted) {
            onLoadBondedDevices()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = "桌機加速 Server 連線管理") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val status = state.connectionStatus
                Text(
                    text = when (status.state) {
                        DesktopConnectionState.ONLINE ->
                            "狀態：已連線（${status.displayServerName} @ ${status.activeIp}:${status.credentials?.port}）"
                        DesktopConnectionState.CHECKING ->
                            "狀態：檢驗中（正在探測 ${status.displayServerName ?: "桌機 Server"}…）"
                        DesktopConnectionState.OFFLINE -> {
                            val reason = status.disconnectReason?.takeIf { it.isNotBlank() }?.let { " · 原因：$it" }.orEmpty()
                            "狀態：已中斷（${status.displayServerName}$reason）"
                        }
                        DesktopConnectionState.UNPAIRED ->
                            "狀態：未連線／尚未配對（上浮水印可於本機離線執行；去浮水印與偵測需連線桌機）"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )

                status.health?.let { h ->
                    val vramText = h.vramFreeMb?.let { " · 可用 VRAM ${it} MB" }.orEmpty()
                    Text(
                        text = "GPU：${h.gpuName ?: "未知"}$vramText · 佇列：${h.queueLength}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (status.credentials != null) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onTestConnection,
                            enabled = !state.isActionBusy && !state.isBluetoothBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (status.isChecking) "檢驗中…" else "立即重連／重新檢驗",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = onUnpair,
                            enabled = !state.isActionBusy && !state.isBluetoothBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "解除配對",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                state.feedbackMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                state.errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                HorizontalDivider()

                // Section 1: Bluetooth RFCOMM auxiliary pairing
                Text(
                    text = "1. 藍牙輔助取得連線資訊（僅交換配對 JSON，不傳圖）",
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedButton(
                    onClick = {
                        if (hasBluetoothPermission()) {
                            onLoadBondedDevices()
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            btPermissionLauncher.launch(
                                arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                            )
                        } else {
                            onLoadBondedDevices()
                        }
                    },
                    enabled = !state.isBluetoothBusy && !state.isActionBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (state.isBluetoothBusy) "藍牙配對中…" else "從已配對藍牙裝置取得桌機資訊")
                }

                if (state.bondedDevices.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        state.bondedDevices.forEach { device ->
                            OutlinedButton(
                                onClick = { onSelectBluetoothDevice(device) },
                                enabled = !state.isBluetoothBusy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "${device.name} (${device.address})",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()

                // Section 2: QR Code URI or JSON paste
                Text(
                    text = "2. QR Code 連結或 JSON 配對",
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedTextField(
                    value = state.qrPayloadInput,
                    onValueChange = onQrPayloadChanged,
                    label = { Text("貼上 markcraft://pair?... 或 JSON") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = onPairFromQr,
                    enabled = state.qrPayloadInput.isNotBlank() && !state.isActionBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("解析並配對")
                }

                HorizontalDivider()

                // Section 3: Manual IP + Port + Pairing Code
                Text(
                    text = "3. 手動輸入區網 IP 與配對碼",
                    style = MaterialTheme.typography.titleSmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.manualIp,
                        onValueChange = onManualIpChanged,
                        label = { Text("桌機 IP") },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                    )
                    OutlinedTextField(
                        value = state.manualPort,
                        onValueChange = onManualPortChanged,
                        label = { Text("埠號") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = state.manualPairingCode,
                    onValueChange = onManualPairingCodeChanged,
                    label = { Text("配對碼（6 位數）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = onPairManually,
                    enabled = state.manualIp.isNotBlank() && state.manualPairingCode.isNotBlank() && !state.isActionBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("手動配對並連線")
                }
                Spacer(modifier = Modifier.height(4.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("關閉")
            }
        },
    )
}
