package com.markcraft.core.batch.desktop

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.model.DesktopPairingPayload
import com.markcraft.core.common.model.DesktopPairingPayloadParser
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Lightweight descriptor of a bonded Bluetooth device eligible for RFCOMM pairing JSON exchange.
 */
data class PairedBluetoothDevice(
    val name: String,
    val address: String,
)

/**
 * Bluetooth RFCOMM (SPP) auxiliary pairing helper (SPEC_DELTA_V2.md §1.2 & §2.2).
 *
 * SECURITY RED LINE:
 * - Exclusively reads the small pairing JSON payload (`<= 4 KB`) via [DesktopConstants.PAIR_SERVICE_UUID]
 *   and closes the BluetoothSocket immediately in `finally`.
 * - Actively closes the socket on timeout or coroutine cancellation so blocking native `connect()`/`read()`
 *   calls are interrupted immediately (M-1).
 * - MUST NEVER transmit image files, masks, or batch payloads over Bluetooth.
 */
interface BluetoothPairingHelper {
    fun hasBluetoothConnectPermission(): Boolean
    fun isBluetoothEnabled(): Boolean
    fun getBondedDevices(): AppResult<List<PairedBluetoothDevice>>
    suspend fun fetchPairingPayload(deviceAddress: String): AppResult<DesktopPairingPayload>
}

@Singleton
class AndroidBluetoothPairingHelper @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : BluetoothPairingHelper {

    override fun hasBluetoothConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    override fun isBluetoothEnabled(): Boolean {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter?.isEnabled == true
    }

    @SuppressLint("MissingPermission")
    override fun getBondedDevices(): AppResult<List<PairedBluetoothDevice>> {
        if (!hasBluetoothConnectPermission()) {
            return AppResult.Failure(AppError.PermissionDenied("尚未授予藍牙連線權限（BLUETOOTH_CONNECT）"))
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return AppResult.Failure(AppError.NotFound("此裝置不支援藍牙"))
        if (!adapter.isEnabled) {
            return AppResult.Failure(AppError.InvalidInput("請先開啟手機藍牙後再試"))
        }

        val devices = adapter.bondedDevices
            .orEmpty()
            .map { device ->
                PairedBluetoothDevice(
                    name = device.name?.takeIf { it.isNotBlank() } ?: device.address,
                    address = device.address,
                )
            }
            .sortedBy { it.name.lowercase() }

        return AppResult.Success(devices)
    }

    @SuppressLint("MissingPermission")
    override suspend fun fetchPairingPayload(deviceAddress: String): AppResult<DesktopPairingPayload> =
        withContext(ioDispatcher) {
            if (!hasBluetoothConnectPermission()) {
                return@withContext AppResult.Failure(
                    AppError.PermissionDenied("尚未授予藍牙連線權限（BLUETOOTH_CONNECT）"),
                )
            }
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: return@withContext AppResult.Failure(AppError.NotFound("此裝置不支援藍牙"))
            if (!adapter.isEnabled) {
                return@withContext AppResult.Failure(AppError.InvalidInput("請先開啟手機藍牙後再試"))
            }

            val remoteDevice = runCatching { adapter.getRemoteDevice(deviceAddress) }.getOrNull()
                ?: return@withContext AppResult.Failure(AppError.InvalidInput("無效的藍牙裝置位址"))

            val serviceUuid = UUID.fromString(DesktopConstants.PAIR_SERVICE_UUID)
            val socket = try {
                remoteDevice.createRfcommSocketToServiceRecord(serviceUuid)
            } catch (e: IOException) {
                return@withContext AppResult.Failure(
                    AppError.NetworkError("建立藍牙 RFCOMM 通道失敗：${e.message}", cause = e),
                )
            }

            val timedOut = AtomicBoolean(false)
            try {
                coroutineScope {
                    // R2-L4: Launch watchdog on Dispatchers.Default so blocking connect()/read()
                    // on ioDispatcher can NEVER starve the timeout even under a single-thread dispatcher.
                    val watchdog = launch(Dispatchers.Default) {
                        delay(DesktopConstants.BLUETOOTH_READ_TIMEOUT_MS)
                        timedOut.set(true)
                        runCatching { socket.close() }
                    }
                    try {
                        suspendCancellableCoroutine<AppResult<DesktopPairingPayload>> { cont ->
                            cont.invokeOnCancellation {
                                runCatching { socket.close() }
                            }
                            try {
                                socket.connect()
                                val input = socket.inputStream
                                val buffer = ByteArray(1024)
                                val out = ByteArrayOutputStream()
                                var totalBytes = 0
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    totalBytes += read
                                    if (totalBytes > DesktopConstants.BLUETOOTH_MAX_PAYLOAD_BYTES) {
                                        if (cont.isActive) {
                                            cont.resume(
                                                AppResult.Failure(
                                                    AppError.InvalidInput(DesktopConstants.MSG_BT_PAYLOAD_TOO_LARGE),
                                                ),
                                            )
                                        }
                                        return@suspendCancellableCoroutine
                                    }
                                    out.write(buffer, 0, read)
                                    val textSoFar = out.toString(Charsets.UTF_8.name()).trim()
                                    if (textSoFar.startsWith("{") && textSoFar.endsWith("}")) {
                                        // Attempt strict parse to know if full JSON object arrived
                                        if (DesktopPairingPayloadParser.parseJson(textSoFar) is AppResult.Success) {
                                            break
                                        }
                                    }
                                }
                                val rawJson = out.toString(Charsets.UTF_8.name())
                                if (cont.isActive) {
                                    cont.resume(DesktopPairingPayloadParser.parseJson(rawJson))
                                }
                            } catch (e: IOException) {
                                if (cont.isActive) {
                                    val err = if (timedOut.get()) {
                                        AppError.NetworkError("讀取桌機藍牙配對資訊逾時，請確認桌機已開啟 MarkCraft 配對服務")
                                    } else {
                                        AppError.NetworkError("無法透過藍牙連線桌機：${e.message}", cause = e)
                                    }
                                    cont.resume(AppResult.Failure(err))
                                }
                            }
                        }
                    } finally {
                        watchdog.cancel()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                // Immediately release Bluetooth socket after reading JSON payload
                runCatching { socket.close() }
            }
        }
}
