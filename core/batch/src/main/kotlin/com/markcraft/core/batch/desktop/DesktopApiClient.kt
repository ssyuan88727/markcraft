package com.markcraft.core.batch.desktop

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.di.IoDispatcher
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.DesktopDetectedCandidate
import com.markcraft.core.common.model.DesktopHealthInfo
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Active authenticated endpoint for Desktop API v1 calls.
 */
data class DesktopActiveEndpoint(
    val baseUrl: String,
    val accessToken: String,
)

data class DesktopPairResponse(
    val serverId: String,
    val serverName: String,
    val accessToken: String,
)

data class DesktopCreateJobResponse(
    val jobId: String,
    val status: String,
    val backupDir: String? = null,
)

data class DesktopRemoteItemStatus(
    val clientItemId: String,
    val status: String, // PENDING, PROCESSING, COMPLETED, SKIPPED, FAILED, CANCELLED
    val errorMessage: String? = null,
)

data class DesktopJobStatusResponse(
    val jobId: String,
    val status: String, // QUEUED, RUNNING, COMPLETED, PARTIAL_SUCCESS, FAILED, CANCELLED, INTERRUPTED
    val backupDir: String? = null,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val totalCount: Int = 0,
    val items: List<DesktopRemoteItemStatus> = emptyList(),
)

/**
 * HTTP API v1 client for MarkCraft Desktop GPU Server (SPEC_DELTA_V2.md §3).
 * All endpoints except `/v1/health` and `/v1/pair` automatically attach
 * `Authorization: Bearer <access_token>`.
 */
interface DesktopApiClient {
    suspend fun checkHealth(baseUrl: String): AppResult<DesktopHealthInfo>

    suspend fun pair(
        baseUrl: String,
        pairingCode: String,
        deviceName: String,
    ): AppResult<DesktopPairResponse>

    suspend fun detect(
        endpoint: DesktopActiveEndpoint,
        imageBytes: ByteArray,
        fileName: String = "detect.jpg",
    ): AppResult<List<DesktopDetectedCandidate>>

    suspend fun createJob(
        endpoint: DesktopActiveEndpoint,
        mode: BatchJobType,
        totalItems: Int,
        saveBackupOnServer: Boolean = true,
        globalConfigJson: String? = null,
    ): AppResult<DesktopCreateJobResponse>

    suspend fun uploadJobItem(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
        imageFile: File,
        displayName: String,
        maskPngBytes: ByteArray? = null,
        itemConfigJson: String? = null,
    ): AppResult<Unit>

    suspend fun startJob(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
    ): AppResult<Unit>

    suspend fun getJobStatus(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
    ): AppResult<DesktopJobStatusResponse>

    suspend fun cancelJob(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
    ): AppResult<Unit>

    suspend fun downloadItemResult(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
    ): AppResult<ByteArray>

    /**
     * Streams the result binary directly to [consumer] without buffering the entire file in Heap (H-4).
     */
    suspend fun <T> downloadItemResultStream(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
        consumer: suspend (mimeType: String?, stream: InputStream) -> AppResult<T>,
    ): AppResult<T> = when (val bytesResult = downloadItemResult(endpoint, remoteJobId, clientItemId)) {
        is AppResult.Success -> consumer(null, ByteArrayInputStream(bytesResult.data))
        is AppResult.Failure -> bytesResult
    }
}

@Singleton
class OkHttpDesktopApiClient @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val failureBus: DesktopRequestFailureBus,
) : DesktopApiClient {

    constructor(ioDispatcher: CoroutineDispatcher) : this(
        ioDispatcher = ioDispatcher,
        failureBus = DesktopRequestFailureBus(),
    )

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(DesktopConstants.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DesktopConstants.READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(DesktopConstants.WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val healthClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(DesktopConstants.HEALTH_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DesktopConstants.HEALTH_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(DesktopConstants.HEALTH_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun checkHealth(baseUrl: String): AppResult<DesktopHealthInfo> =
        withContext(ioDispatcher) {
            val request = Request.Builder()
                .url("${baseUrl.trimEnd('/')}${DesktopConstants.API_PREFIX}/health")
                .get()
                .build()

            when (
                val result = executeJson(healthClient, request, notifyOnFailure = false) { json ->
                    DesktopHealthInfo(
                        status = json.optString("status", "ok"),
                        serverId = json.optString("server_id", ""),
                        serverName = json.optString("server_name", "MarkCraft Desktop"),
                        gpuName = json.optString("gpu_name").takeIf { it.isNotBlank() },
                        vramFreeMb = if (json.has("vram_free_mb") && !json.isNull("vram_free_mb")) {
                            json.optInt("vram_free_mb")
                        } else {
                            null
                        },
                        queueLength = json.optInt("queue_length", 0),
                    )
                }
            ) {
                is AppResult.Success -> {
                    if (!result.data.status.equals("ok", ignoreCase = true)) {
                        AppResult.Failure(
                            AppError.NetworkError("${DesktopConstants.REASON_SERVER_ERROR}（status=${result.data.status}）"),
                        )
                    } else {
                        result
                    }
                }

                is AppResult.Failure -> result
            }
        }

    override suspend fun pair(
        baseUrl: String,
        pairingCode: String,
        deviceName: String,
    ): AppResult<DesktopPairResponse> = withContext(ioDispatcher) {
        val bodyJson = JSONObject()
            .put("pairing_code", pairingCode)
            .put("device_name", deviceName)
            .toString()

        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}${DesktopConstants.API_PREFIX}/pair")
            .post(bodyJson.toRequestBody(MEDIA_TYPE_JSON))
            .build()

        executeJson(baseClient, request, notifyOnFailure = false) { json ->
            val token = json.optString("access_token")
            require(token.isNotBlank()) { "桌機未回傳 access_token" }
            DesktopPairResponse(
                serverId = json.optString("server_id", ""),
                serverName = json.optString("server_name", "MarkCraft Desktop"),
                accessToken = token,
            )
        }
    }

    override suspend fun detect(
        endpoint: DesktopActiveEndpoint,
        imageBytes: ByteArray,
        fileName: String,
    ): AppResult<List<DesktopDetectedCandidate>> = withContext(ioDispatcher) {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                name = "image",
                filename = fileName,
                body = imageBytes.toRequestBody(MEDIA_TYPE_JPEG),
            )
            .build()

        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/detect",
        )
            .post(multipart)
            .build()

        executeJson(baseClient, request) { json ->
            val arr = json.optJSONArray("candidates") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val left = obj.optDouble("norm_left", obj.optDouble("left", -1.0)).toFloat()
                    val top = obj.optDouble("norm_top", obj.optDouble("top", -1.0)).toFloat()
                    val right = obj.optDouble("norm_right", obj.optDouble("right", -1.0)).toFloat()
                    val bottom = obj.optDouble("norm_bottom", obj.optDouble("bottom", -1.0)).toFloat()
                    val score = obj.optDouble("score", obj.optDouble("confidence", 0.5)).toFloat()
                    val label = obj.optString("label", obj.optString("type", "TEXT"))
                    if (right > left && bottom > top) {
                        add(
                            DesktopDetectedCandidate(
                                normLeft = left.coerceIn(0f, 1f),
                                normTop = top.coerceIn(0f, 1f),
                                normRight = right.coerceIn(0f, 1f),
                                normBottom = bottom.coerceIn(0f, 1f),
                                score = score.coerceIn(0f, 1f),
                                label = label,
                            ),
                        )
                    }
                }
            }
        }
    }

    override suspend fun createJob(
        endpoint: DesktopActiveEndpoint,
        mode: BatchJobType,
        totalItems: Int,
        saveBackupOnServer: Boolean,
        globalConfigJson: String?,
    ): AppResult<DesktopCreateJobResponse> = withContext(ioDispatcher) {
        val body = JSONObject()
            .put("mode", mode.name)
            .put("total_items", totalItems)
            .put("save_backup_on_server", saveBackupOnServer)
        if (!globalConfigJson.isNullOrBlank()) {
            body.put("global_config", JSONObject(globalConfigJson))
        }

        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs",
        )
            .post(body.toString().toRequestBody(MEDIA_TYPE_JSON))
            .build()

        executeJson(baseClient, request) { json ->
            val jobId = json.optString("job_id")
            require(jobId.isNotBlank()) { "桌機未回傳 job_id" }
            DesktopCreateJobResponse(
                jobId = jobId,
                status = json.optString("status", "QUEUED"),
                backupDir = json.optString("backup_dir").takeIf { it.isNotBlank() },
            )
        }
    }

    override suspend fun uploadJobItem(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
        imageFile: File,
        displayName: String,
        maskPngBytes: ByteArray?,
        itemConfigJson: String?,
    ): AppResult<Unit> = withContext(ioDispatcher) {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("client_item_id", clientItemId)
            .addFormDataPart(
                name = "image",
                filename = displayName,
                body = imageFile.asRequestBody(MEDIA_TYPE_OCTET_STREAM),
            )

        if (maskPngBytes != null && maskPngBytes.isNotEmpty()) {
            builder.addFormDataPart(
                name = "mask",
                filename = "${clientItemId}_mask.png",
                body = maskPngBytes.toRequestBody(MEDIA_TYPE_PNG),
            )
        }
        if (!itemConfigJson.isNullOrBlank()) {
            builder.addFormDataPart("item_config", itemConfigJson)
        }

        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs/$remoteJobId/items",
        )
            .post(builder.build())
            .build()

        executeUnit(baseClient, request)
    }

    override suspend fun startJob(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
    ): AppResult<Unit> = withContext(ioDispatcher) {
        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs/$remoteJobId/start",
        )
            .post("{}".toRequestBody(MEDIA_TYPE_JSON))
            .build()

        executeUnit(baseClient, request)
    }

    override suspend fun getJobStatus(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
    ): AppResult<DesktopJobStatusResponse> = withContext(ioDispatcher) {
        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs/$remoteJobId",
        )
            .get()
            .build()

        executeJson(baseClient, request) { json ->
            val itemsArr = json.optJSONArray("items") ?: JSONArray()
            val items = buildList {
                for (i in 0 until itemsArr.length()) {
                    val obj = itemsArr.optJSONObject(i) ?: continue
                    add(
                        DesktopRemoteItemStatus(
                            clientItemId = obj.optString("client_item_id"),
                            status = obj.optString("status", "PENDING").uppercase(),
                            errorMessage = obj.optString("error_message").takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
            DesktopJobStatusResponse(
                jobId = json.optString("job_id", remoteJobId),
                status = json.optString("status", "RUNNING").uppercase(),
                backupDir = json.optString("backup_dir").takeIf { it.isNotBlank() },
                completedCount = json.optInt("completed_count", items.count { it.status == "COMPLETED" }),
                failedCount = json.optInt("failed_count", items.count { it.status == "FAILED" }),
                totalCount = json.optInt("total_count", items.size),
                items = items,
            )
        }
    }

    override suspend fun cancelJob(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
    ): AppResult<Unit> = withContext(ioDispatcher) {
        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs/$remoteJobId/cancel",
        )
            .post("{}".toRequestBody(MEDIA_TYPE_JSON))
            .build()

        executeUnit(baseClient, request)
    }

    override suspend fun downloadItemResult(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
    ): AppResult<ByteArray> = withContext(ioDispatcher) {
        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs/$remoteJobId/items/$clientItemId/result",
        )
            .get()
            .build()

        try {
            baseClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val error = mapHttpError(response.code, response.body?.string())
                    notifyIfConnectivityFailure(error, notifyOnFailure = true)
                    return@withContext AppResult.Failure(error)
                }
                val bytes = response.body?.bytes()
                if (bytes == null || bytes.isEmpty()) {
                    return@withContext AppResult.Failure(AppError.IoError("桌機回傳空的成品資料"))
                }
                AppResult.Success(bytes)
            }
        } catch (e: IOException) {
            val error = mapIoError(e)
            notifyIfConnectivityFailure(error, notifyOnFailure = true)
            AppResult.Failure(error)
        }
    }

    override suspend fun <T> downloadItemResultStream(
        endpoint: DesktopActiveEndpoint,
        remoteJobId: String,
        clientItemId: String,
        consumer: suspend (mimeType: String?, stream: InputStream) -> AppResult<T>,
    ): AppResult<T> = withContext(ioDispatcher) {
        val request = authenticatedRequestBuilder(
            endpoint = endpoint,
            path = "/jobs/$remoteJobId/items/$clientItemId/result",
        )
            .get()
            .build()

        try {
            baseClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val error = mapHttpError(response.code, response.body?.string())
                    notifyIfConnectivityFailure(error, notifyOnFailure = true)
                    return@withContext AppResult.Failure(error)
                }
                val body = response.body
                    ?: return@withContext AppResult.Failure(AppError.IoError("桌機回傳空的成品串流"))
                val mimeType = response.header("Content-Type")?.substringBefore(';')?.trim()
                consumer(mimeType, body.byteStream())
            }
        } catch (e: IOException) {
            val error = mapIoError(e)
            notifyIfConnectivityFailure(error, notifyOnFailure = true)
            AppResult.Failure(error)
        }
    }

    private fun authenticatedRequestBuilder(
        endpoint: DesktopActiveEndpoint,
        path: String,
    ): Request.Builder = Request.Builder()
        .url("${endpoint.baseUrl.trimEnd('/')}${DesktopConstants.API_PREFIX}$path")
        .header("Authorization", "Bearer ${endpoint.accessToken}")

    private inline fun <T> executeJson(
        client: OkHttpClient,
        request: Request,
        notifyOnFailure: Boolean = true,
        parser: (JSONObject) -> T,
    ): AppResult<T> = try {
        client.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val error = mapHttpError(response.code, rawBody)
                notifyIfConnectivityFailure(error, notifyOnFailure)
                return AppResult.Failure(error)
            }
            val json = if (rawBody.isBlank()) JSONObject() else JSONObject(rawBody)
            AppResult.Success(parser(json))
        }
    } catch (e: IOException) {
        val error = mapIoError(e)
        notifyIfConnectivityFailure(error, notifyOnFailure)
        AppResult.Failure(error)
    } catch (e: Throwable) {
        AppResult.Failure(AppError.InvalidInput("解析桌機回應失敗：${e.message}"))
    }

    private fun executeUnit(
        client: OkHttpClient,
        request: Request,
        notifyOnFailure: Boolean = true,
    ): AppResult<Unit> = try {
        client.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val error = mapHttpError(response.code, rawBody)
                notifyIfConnectivityFailure(error, notifyOnFailure)
                return AppResult.Failure(error)
            }
            AppResult.Success(Unit)
        }
    } catch (e: IOException) {
        val error = mapIoError(e)
        notifyIfConnectivityFailure(error, notifyOnFailure)
        AppResult.Failure(error)
    }

    private fun notifyIfConnectivityFailure(error: AppError, notifyOnFailure: Boolean) {
        if (!notifyOnFailure) return
        if (error is AppError.NetworkError ||
            error is AppError.DesktopOffline ||
            error is AppError.PermissionDenied ||
            error is AppError.NotFound
        ) {
            failureBus.emitFailure(error)
        }
    }

    private fun mapIoError(e: IOException): AppError.NetworkError {
        val shortReason = when (e) {
            is SocketTimeoutException -> DesktopConstants.REASON_TIMEOUT
            is ConnectException -> DesktopConstants.REASON_REFUSED
            is UnknownHostException,
            is NoRouteToHostException,
            is SocketException,
            -> DesktopConstants.REASON_NETWORK_LOST
            else -> DesktopConstants.REASON_NETWORK_LOST
        }
        return AppError.NetworkError(shortReason, cause = e)
    }

    private fun mapHttpError(code: Int, rawBody: String?): AppError {
        val serverMessage = runCatching {
            rawBody?.takeIf { it.trim().startsWith("{") }?.let {
                JSONObject(it).optString("detail").ifBlank { JSONObject(it).optString("message") }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }

        return when (code) {
            401, 403 -> AppError.PermissionDenied(serverMessage ?: "${DesktopConstants.REASON_AUTH_EXPIRED}（HTTP $code）")
            404 -> AppError.NotFound(serverMessage ?: "找不到對應的桌機資源（HTTP 404）")
            429 -> AppError.PermissionDenied(serverMessage ?: "配對碼錯誤次數過多，請稍後再試（HTTP 429）")
            in 500..599 -> AppError.NetworkError(serverMessage ?: "${DesktopConstants.REASON_SERVER_ERROR}（HTTP $code）")
            else -> AppError.NetworkError(serverMessage ?: "${DesktopConstants.REASON_SERVER_ERROR}（HTTP $code）")
        }
    }

    companion object {
        private val MEDIA_TYPE_JSON = "application/json; charset=utf-8".toMediaType()
        private val MEDIA_TYPE_JPEG = "image/jpeg".toMediaType()
        private val MEDIA_TYPE_PNG = "image/png".toMediaType()
        private val MEDIA_TYPE_OCTET_STREAM = "application/octet-stream".toMediaType()
    }
}
