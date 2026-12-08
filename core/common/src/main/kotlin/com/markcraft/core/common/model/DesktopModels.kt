package com.markcraft.core.common.model

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import java.net.URI
import java.net.URLDecoder

/**
 * Runtime connection state machine for the Desktop GPU Server (SPEC_DELTA_V2.md §2.1).
 */
enum class DesktopConnectionState {
    /** No desktop server is currently paired. */
    UNPAIRED,

    /** Actively probing GET /v1/health or reconnecting to the paired desktop server. */
    CHECKING,

    /** Paired and recent GET /v1/health probe succeeded with healthy status. */
    ONLINE,

    /** Paired, but desktop server is currently unreachable (offline, timeout, error, or different LAN). */
    OFFLINE,
}

/**
 * Persisted pairing credentials stored in secure storage on the phone (SPEC_DELTA_V2.md §2.1).
 */
data class DesktopCredentials(
    val serverId: String,
    val serverName: String,
    val lastKnownIps: List<String>,
    val port: Int = DesktopConstants.DEFAULT_PORT,
    val accessToken: String,
    val pairedAt: Long,
)

/**
 * Unified pairing payload exchanged via QR Code, manual input, or Bluetooth RFCOMM (SPEC_DELTA_V2.md §2.2).
 */
data class DesktopPairingPayload(
    val serverId: String,
    val serverName: String,
    val ips: List<String>,
    val port: Int = DesktopConstants.DEFAULT_PORT,
    val pairingCode: String,
    val expiresAt: Long = 0L,
) {
    /** Returns true when [expiresAt] is set (> 0, Unix epoch seconds) and has already passed. */
    fun isExpired(nowEpochSeconds: Long = System.currentTimeMillis() / 1_000L): Boolean =
        expiresAt > 0L && nowEpochSeconds >= expiresAt
}

/**
 * Health telemetry returned by GET /v1/health (SPEC_DELTA_V2.md §3).
 */
data class DesktopHealthInfo(
    val status: String,
    val serverId: String,
    val serverName: String,
    val gpuName: String?,
    val vramFreeMb: Int?,
    val queueLength: Int,
)

/**
 * Snapshot of current Desktop connection status observed by UI and routers.
 */
data class DesktopConnectionStatus(
    val state: DesktopConnectionState = DesktopConnectionState.UNPAIRED,
    val credentials: DesktopCredentials? = null,
    val activeIp: String? = null,
    val health: DesktopHealthInfo? = null,
    val lastErrorMessage: String? = null,
    val disconnectReason: String? = null,
    val consecutiveHeartbeatFailures: Int = 0,
    val isProbing: Boolean = false,
) {
    val isOnline: Boolean
        get() = state == DesktopConnectionState.ONLINE && credentials != null && !activeIp.isNullOrBlank()

    val isChecking: Boolean
        get() = state == DesktopConnectionState.CHECKING || isProbing

    val isDisconnected: Boolean
        get() = state == DesktopConnectionState.UNPAIRED || state == DesktopConnectionState.OFFLINE

    val displayServerName: String?
        get() = health?.serverName?.takeIf { it.isNotBlank() }
            ?: credentials?.serverName?.takeIf { it.isNotBlank() }

    val baseUrl: String?
        get() {
            val ip = activeIp ?: return null
            val port = credentials?.port ?: DesktopConstants.DEFAULT_PORT
            return DesktopNetworkUtils.formatHttpBaseUrl(ip, port)
        }
}

/**
 * Detected watermark candidate returned by POST /v1/detect (normalized 0..1 coordinates).
 */
data class DesktopDetectedCandidate(
    val normLeft: Float,
    val normTop: Float,
    val normRight: Float,
    val normBottom: Float,
    val score: Float,
    val label: String = "TEXT",
)

/**
 * High-level user operations routed by ProcessingRouter (SPEC_DELTA_V2.md §1.1 & §4.1).
 */
enum class ProcessingOperation {
    ADD,
    REMOVE,
    DETECT,
}

/**
 * Selected execution target determined by ProcessingRouter.
 */
enum class ExecutionTarget {
    DESKTOP_REMOTE,
    LOCAL_FALLBACK,
    BLOCKED_OFFLINE,
}

/**
 * Routing decision returned by ProcessingRouter.
 */
data class ProcessingRouteDecision(
    val operation: ProcessingOperation,
    val target: ExecutionTarget,
    val noticeMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * Pure-Kotlin LAN host validation and IPv6-safe URL formatting helpers (L-2).
 */
object DesktopNetworkUtils {

    /**
     * Validates that [rawHost] is a private LAN IPv4/IPv6 address or loopback host
     * (prevents accidentally leaking pairing tokens to public internet hosts).
     */
    fun isAllowedLanHost(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]")
        if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' || it == '?' }) {
            return false
        }
        if (host.equals("localhost", ignoreCase = true)) return true

        // Check IPv4
        val v4Parts = host.split('.')
        if (v4Parts.size == 4 && v4Parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } }) {
            val octets = v4Parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                a == 127
        }

        // Check IPv6 (strip optional zone id like %wlan0)
        if (host.contains(':')) {
            val cleanV6 = host.substringBefore('%').lowercase()
            if (!cleanV6.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }) {
                return false
            }
            return cleanV6 == "::1" ||
                cleanV6.startsWith("fc") ||
                cleanV6.startsWith("fd") ||
                cleanV6.startsWith("fe8") ||
                cleanV6.startsWith("fe9") ||
                cleanV6.startsWith("fea") ||
                cleanV6.startsWith("feb")
        }

        return false
    }

    /**
     * Formats an HTTP base URL safely wrapping IPv6 literals in brackets `[...]`
     * and stripping any interface zone ID (`%wlan0`) so OkHttp parses the URL cleanly (R2-L4).
     */
    fun formatHttpBaseUrl(rawHost: String, port: Int): String {
        val trimmed = rawHost.trim().removePrefix("[").removeSuffix("]")
        val cleanHost = if (trimmed.contains(':')) trimmed.substringBefore('%') else trimmed
        val formattedHost = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost
        return "http://$formattedHost:$port"
    }
}

/**
 * Pure-Kotlin strict parser for Desktop pairing payloads supporting:
 * 1. Unified JSON payload (`{"server_id":...,"server_name":...,"ips":[...],"port":8765,"pairing_code":"482910","expires_at":...}`)
 * 2. Deep-link QR URI (`markcraft://pair?server_id=...&server_name=...&ips=192.168.1.50&port=8765&pairing_code=482910&expires_at=...`)
 */
object DesktopPairingPayloadParser {

    fun parse(rawInput: String): AppResult<DesktopPairingPayload> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return AppResult.Failure(AppError.InvalidInput("配對內容不可為空"))
        }
        return if (trimmed.startsWith("{")) {
            parseJson(trimmed)
        } else if (trimmed.startsWith("${DesktopConstants.PAIR_DEEP_LINK_SCHEME}://", ignoreCase = true)) {
            parseUri(trimmed)
        } else {
            AppResult.Failure(AppError.InvalidInput("無法辨識的配對格式，請貼上 markcraft://pair?... 或桌機配對 JSON"))
        }
    }

    fun parseUri(uriText: String): AppResult<DesktopPairingPayload> {
        val uri = runCatching { URI(uriText.trim()) }.getOrNull()
            ?: return AppResult.Failure(AppError.InvalidInput("配對連結格式錯誤"))

        if (!uri.scheme.equals(DesktopConstants.PAIR_DEEP_LINK_SCHEME, ignoreCase = true) ||
            !uri.host.equals(DesktopConstants.PAIR_DEEP_LINK_HOST, ignoreCase = true)
        ) {
            return AppResult.Failure(AppError.InvalidInput("配對連結必須為 markcraft://pair?... 格式"))
        }

        val queryParams = parseQueryParams(uri.rawQuery.orEmpty())
        val ips = queryParams["ips"]
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
            .ifEmpty {
                listOfNotNull(queryParams["ip"]?.trim()?.takeIf { it.isNotEmpty() })
            }
        val port = queryParams["port"]?.toIntOrNull() ?: DesktopConstants.DEFAULT_PORT
        val pairingCode = queryParams["pairing_code"].orEmpty().trim()
        val serverId = queryParams["server_id"].orEmpty().trim()
        val serverName = queryParams["server_name"].orEmpty().trim().ifEmpty { serverId.ifEmpty { "MarkCraft Desktop" } }
        val expiresAt = queryParams["expires_at"]?.toLongOrNull() ?: 0L

        return validatePayload(
            DesktopPairingPayload(
                serverId = serverId,
                serverName = serverName,
                ips = ips,
                port = port,
                pairingCode = pairingCode,
                expiresAt = expiresAt,
            ),
        )
    }

    /**
     * Strict recursive-descent JSON parser (M-1: replaces regex parsing to reject malformed/truncated JSON).
     */
    fun parseJson(jsonText: String): AppResult<DesktopPairingPayload> {
        val obj = when (val parsed = StrictJsonParser.parseObject(jsonText)) {
            is AppResult.Success -> parsed.data
            is AppResult.Failure -> return parsed
        }

        val serverId = (obj["server_id"] as? String).orEmpty().trim()
        val serverName = (obj["server_name"] as? String).orEmpty().trim()
            .ifEmpty { serverId.ifEmpty { "MarkCraft Desktop" } }
        val pairingCode = (obj["pairing_code"] as? String).orEmpty().trim()
        val port = (obj["port"] as? Number)?.toInt() ?: DesktopConstants.DEFAULT_PORT
        val expiresAt = (obj["expires_at"] as? Number)?.toLong() ?: 0L
        val ipsList = (obj["ips"] as? List<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .orEmpty()
            .ifEmpty {
                listOfNotNull((obj["ip"] as? String)?.trim()?.takeIf { it.isNotEmpty() })
            }

        return validatePayload(
            DesktopPairingPayload(
                serverId = serverId,
                serverName = serverName,
                ips = ipsList,
                port = port,
                pairingCode = pairingCode,
                expiresAt = expiresAt,
            ),
        )
    }

    fun buildManual(
        ip: String,
        port: Int = DesktopConstants.DEFAULT_PORT,
        pairingCode: String,
    ): AppResult<DesktopPairingPayload> {
        val cleanIp = ip.trim()
        return validatePayload(
            DesktopPairingPayload(
                serverId = "",
                serverName = cleanIp.ifEmpty { "MarkCraft Desktop" },
                ips = if (cleanIp.isEmpty()) emptyList() else listOf(cleanIp),
                port = port,
                pairingCode = pairingCode.trim(),
                expiresAt = 0L,
            ),
        )
    }

    private fun validatePayload(payload: DesktopPairingPayload): AppResult<DesktopPairingPayload> {
        if (payload.ips.isEmpty()) {
            return AppResult.Failure(AppError.InvalidInput("缺少桌機區網 IP 位址", field = "ips"))
        }
        val validLanIps = payload.ips.filter { DesktopNetworkUtils.isAllowedLanHost(it) }
        if (validLanIps.isEmpty()) {
            return AppResult.Failure(
                AppError.InvalidInput("僅允許區網私有 IP 位址（如 192.168.x.x / 10.x.x.x / 172.16-31.x.x）", field = "ips"),
            )
        }
        if (payload.port !in 1..65535) {
            return AppResult.Failure(AppError.InvalidInput("連接埠必須介於 1～65535", field = "port"))
        }
        if (payload.pairingCode.isBlank()) {
            return AppResult.Failure(AppError.InvalidInput("缺少配對碼（pairing_code）", field = "pairing_code"))
        }
        return AppResult.Success(payload.copy(ips = validLanIps))
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = linkedMapOf<String, String>()
        rawQuery.split("&").forEach { pair ->
            if (pair.isBlank()) return@forEach
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            map[key] = value
        }
        return map
    }
}

/**
 * Minimal RFC 8259 compliant strict JSON parser for pure-Kotlin `:core:common`.
 */
internal class StrictJsonParser private constructor(private val src: String) {
    private var pos = 0

    companion object {
        fun parseObject(json: String): AppResult<Map<String, Any?>> = try {
            val parser = StrictJsonParser(json)
            parser.skipWhitespace()
            val obj = parser.readObject()
            parser.skipWhitespace()
            if (parser.pos != json.length) {
                AppResult.Failure(AppError.InvalidInput("JSON 格式錯誤：包含多餘尾端字元"))
            } else {
                AppResult.Success(obj)
            }
        } catch (e: IllegalArgumentException) {
            AppResult.Failure(AppError.InvalidInput("配對 JSON 格式錯誤：${e.message}"))
        }
    }

    private fun readObject(): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val result = linkedMapOf<String, Any?>()
        if (peek() == '}') {
            pos++
            return result
        }
        while (true) {
            skipWhitespace()
            val key = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            val value = readValue()
            result[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return result
                }

                else -> throw IllegalArgumentException("位置 $pos 預期 ',' 或 '}'")
            }
        }
    }

    private fun readArray(): List<Any?> {
        expect('[')
        skipWhitespace()
        val list = mutableListOf<Any?>()
        if (peek() == ']') {
            pos++
            return list
        }
        while (true) {
            skipWhitespace()
            list += readValue()
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return list
                }

                else -> throw IllegalArgumentException("位置 $pos 預期 ',' 或 ']'")
            }
        }
    }

    private fun readValue(): Any? = when (val ch = peek()) {
        '{' -> readObject()
        '[' -> readArray()
        '"' -> readString()
        't' -> readLiteral("true", true)
        'f' -> readLiteral("false", false)
        'n' -> readLiteral("null", null)
        '-', in '0'..'9' -> readNumber()
        else -> throw IllegalArgumentException("位置 $pos 出現非預期字元 '$ch'")
    }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (pos < src.length) {
            val ch = src[pos++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (pos >= src.length) throw IllegalArgumentException("字串跳脫未結束")
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) throw IllegalArgumentException("無效 Unicode 跳脫")
                            val hex = src.substring(pos, pos + 4)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }

                        else -> throw IllegalArgumentException("無效跳脫字元 '\\$esc'")
                    }
                }

                else -> {
                    if (ch.code < 0x20) throw IllegalArgumentException("字串包含未跳脫控制字元")
                    sb.append(ch)
                }
            }
        }
        throw IllegalArgumentException("字串缺少結尾引號")
    }

    private fun readNumber(): Number {
        val start = pos
        if (peek() == '-') pos++
        while (pos < src.length && src[pos].isDigit()) pos++
        var isFloat = false
        if (pos < src.length && src[pos] == '.') {
            isFloat = true
            pos++
            while (pos < src.length && src[pos].isDigit()) pos++
        }
        if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
            isFloat = true
            pos++
            if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
            while (pos < src.length && src[pos].isDigit()) pos++
        }
        val raw = src.substring(start, pos)
        return if (isFloat) {
            raw.toDoubleOrNull() ?: throw IllegalArgumentException("無效數值 '$raw'")
        } else {
            raw.toLongOrNull() ?: throw IllegalArgumentException("無效整數 '$raw'")
        }
    }

    private fun <T> readLiteral(literal: String, value: T): T {
        if (!src.startsWith(literal, pos)) {
            throw IllegalArgumentException("位置 $pos 預期 '$literal'")
        }
        pos += literal.length
        return value
    }

    private fun skipWhitespace() {
        while (pos < src.length && src[pos] in charArrayOf(' ', '\t', '\r', '\n')) {
            pos++
        }
    }

    private fun expect(expected: Char) {
        if (pos >= src.length || src[pos] != expected) {
            throw IllegalArgumentException("位置 $pos 預期 '$expected'")
        }
        pos++
    }

    private fun peek(): Char =
        if (pos < src.length) src[pos] else throw IllegalArgumentException("JSON 提早結束")
}
