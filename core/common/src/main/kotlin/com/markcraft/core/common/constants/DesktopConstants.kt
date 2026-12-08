package com.markcraft.core.common.constants

/**
 * Single Source of Truth (SSOT) for Desktop Server API v1, Bluetooth RFCOMM pairing,
 * and hybrid execution routing constants (SPEC_DELTA_V2.md §1-§4).
 */
object DesktopConstants {
    /** Default HTTP port exposed by the MarkCraft Desktop Server on local Wi-Fi LAN. */
    const val DEFAULT_PORT: Int = 8765

    /** Default API prefix for all Desktop Server v1 endpoints. */
    const val API_PREFIX: String = "/v1"

    /** Connect timeout (ms) for probing GET /v1/health on a candidate LAN IP. */
    const val HEALTH_CONNECT_TIMEOUT_MS: Long = 2_500L

    /** Read timeout (ms) for probing GET /v1/health on a candidate LAN IP. */
    const val HEALTH_READ_TIMEOUT_MS: Long = 4_000L

    /** Legacy alias kept for compatibility. */
    const val HEALTH_CHECK_TIMEOUT_MS: Long = HEALTH_READ_TIMEOUT_MS

    /** Foreground periodic heartbeat interval (ms) while ONLINE. */
    const val HEARTBEAT_INTERVAL_MS: Long = 7_000L

    /** Consecutive foreground heartbeat failures required before downgrading ONLINE -> OFFLINE. */
    const val HEARTBEAT_CONSECUTIVE_FAILURE_THRESHOLD: Int = 2

    /** Concise disconnect reasons displayed in the status badge and connection dialog. */
    const val REASON_TIMEOUT: String = "連線逾時"
    const val REASON_REFUSED: String = "桌機無回應或服務已停止"
    const val REASON_NETWORK_LOST: String = "網路中斷"
    const val REASON_SERVER_ERROR: String = "桌機服務回應異常"
    const val REASON_AUTH_EXPIRED: String = "存取權杖無效，請重新配對"

    /** Socket connect timeout (ms) for standard Desktop API calls. */
    const val CONNECT_TIMEOUT_MS: Long = 5_000L

    /** Socket read timeout (ms) for image detection / result download calls. */
    const val READ_TIMEOUT_MS: Long = 60_000L

    /** Socket write timeout (ms) for high-resolution image/mask uploads. */
    const val WRITE_TIMEOUT_MS: Long = 60_000L

    /** Polling interval (ms) when observing remote Desktop batch job progress. */
    const val JOB_POLL_INTERVAL_MS: Long = 1_000L

    /** Maximum consecutive transient network retries during remote job polling (M-4). */
    const val JOB_POLL_MAX_CONSECUTIVE_RETRIES: Int = 3

    /**
     * Fixed 128-bit RFCOMM (SPP) Service UUID used EXCLUSIVELY to exchange
     * the Desktop pairing JSON payload over Bluetooth (never for images/masks).
     */
    const val PAIR_SERVICE_UUID: String = "6f2c7b10-9c2a-4d7f-a8c1-406071000001"

    /** Timeout (ms) for reading the JSON pairing payload from a Bluetooth RFCOMM socket. */
    const val BLUETOOTH_READ_TIMEOUT_MS: Long = 10_000L

    /** Maximum byte length allowed for a Bluetooth pairing JSON payload (strict non-image cap). */
    const val BLUETOOTH_MAX_PAYLOAD_BYTES: Int = 4_096

    /** Deep-link URI scheme & host for QR code pairing payloads (e.g., markcraft://pair?... ). */
    const val PAIR_DEEP_LINK_SCHEME: String = "markcraft"
    const val PAIR_DEEP_LINK_HOST: String = "pair"

    /** User-facing notice when Watermark Add automatically degrades to local phone rendering. */
    const val MSG_LOCAL_ADD_FALLBACK: String = "桌機未連線，已改由本機上浮水印"

    /** User-facing error when Watermark Remove is attempted without an ONLINE desktop server. */
    const val MSG_REMOVE_REQUIRES_DESKTOP: String = "需連線桌機 Server 才能去浮水印"

    /** User-facing notice when single-image trial preview is requested (H-1: no local inpainting). */
    const val MSG_TRIAL_PREVIEW_REQUIRES_DESKTOP: String =
        "去浮水印全面改由桌機 RTX GPU 處理，請直接送出至桌機批次佇列檢視高畫質成品"

    /** User-facing notice when Watermark Detect is attempted without an ONLINE desktop server. */
    const val MSG_DETECT_REQUIRES_DESKTOP: String =
        "需連線桌機 Server 才能自動偵測浮水印，您仍可在編輯器手動框選或塗抹遮罩"

    /** User-facing error when pairing payload expires_at has passed (M-4). */
    const val MSG_PAIRING_EXPIRED: String = "配對資訊已過期，請在桌機重新產生配對碼"

    /** User-facing error when Bluetooth pairing payload exceeds 4KB safety cap (M-1). */
    const val MSG_BT_PAYLOAD_TOO_LARGE: String = "藍牙配對資料超過大小上限（4KB），已拒絕讀取"

    /** User-facing guidance when Bluetooth JSON exchange succeeded but Wi-Fi LAN is unreachable. */
    const val MSG_BT_WIFI_UNREACHABLE: String =
        "已透過藍牙取得桌機資訊，但無法透過 Wi-Fi 連通桌機。請檢查手機與桌機是否連上同一 Wi-Fi 網段、路由器 AP 隔離或 Windows 防火牆設定（連接埠 $DEFAULT_PORT）。"

    /** User-facing guidance when Wi-Fi health probe fails during manual / QR pairing. */
    const val MSG_WIFI_UNREACHABLE: String =
        "無法連上桌機 Server，請確認桌機服務已啟動、與手機在同一 Wi-Fi 網段且未遭防火牆阻擋。"
}
