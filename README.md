# MarkCraft Android（v2）

MarkCraft 是一款面向高解析度批次影像處理的 Android 應用程式，採用 **「RTX 4060 Ti 桌機加速優先 + 藍牙 RFCOMM 輔助交換連線資訊 + 手機本地僅保留上浮水印離線保底」** 的雙端協同架構（對齊 [docs/SPEC_DELTA_V2.md](docs/SPEC_DELTA_V2.md)）。

---

## 1. 專案簡介與 v2 架構定位

### 1.1 雙端協同分工
- **同 Wi-Fi 區網桌機 Server（主力傳輸與 GPU 運算通道）**：透過桌機 FastAPI `/v1` 介面承擔配對驗證、浮水印偵測、原圖與遮罩上傳、RTX 4060 Ti CUDA 高畫質批次修補／渲染、桌機端備份與成品串流下載。
- **藍牙 RFCOMM（僅限配對資訊輔助交換）**：當配對或區網 IP 變動時，透過固定 128-bit `PAIR_SERVICE_UUID`（`6f2c7b10-9c2a-4d7f-a8c1-406071000001`）讀取桌機回傳之配對 JSON（上限 4KB）後**立即關閉藍牙 Socket**，隨即切回同 Wi-Fi 區網完成 `/v1/pair`；**嚴禁透過藍牙傳送任何圖片檔案或遮罩資料**。
- **手機本地端（離線上浮水印保底）**：在飛航模式、未配對或桌機離線／逾時時，保留完整的本機純文字上浮水印管線（含九宮格定位、80% 寬度防爆縮放、單張參數覆寫與 MediaStore 相簿存檔）。

### 1.2 9 模組結構與單向 DAG 依賴規範
專案共劃分為 9 個 Gradle 模組，由根目錄 [build.gradle.kts](build.gradle.kts) 中的 `verifyModuleDependencies` 強制檢查單向無環依賴（禁止循環依賴、禁止 `:feature:*` 互相依賴、`:core:common` 維持純 Kotlin 零 Android 依賴）：

```text
:app
 ├── :feature:watermark-remove ──▶ :core:common, :core:ui, :core:media, :core:database, :core:batch
 ├── :feature:watermark-add    ──▶ :core:common, :core:ui, :core:media, :core:database, :core:batch
 └── :feature:batch-progress   ──▶ :core:common, :core:ui, :core:batch
                                                             ├── :core:media    ──▶ :core:common
                                                             └── :core:database ──▶ :core:common
                                    :core:ui ──▶ :core:common
```

- **`:core:common`**：純 Kotlin Domain Models、SSOT 常數（`BatchConstants`、`DesktopConstants`）、`AppResult` / `AppError`、嚴格 JSON / URI 配對解析器與區網 IP／IPv6 驗證工具。
- **`:core:ui`**：Compose 共用視覺元件（`BeforeAfterSlider`、`BatchThumbnailGrid`、九宮格與確認對話框）。
- **`:core:media`**：安全降採樣與 EXIF 轉正載入（`BitmapLoader`）、暫存管理（`BatchStagingManager`）、串流式 `MediaStoreSaver`（保留格式／EXIF 與 GPS 清除）及文字浮水印渲染引擎（`TextWatermarkRenderer`）。
- **`:core:database`**：Room 資料庫（範本、習性規則、批次任務與 10 筆歷史自動修剪）與 Schema 匯出（`core/database/schemas/`）。
- **`:core:batch`**：單佇列互斥鎖（`SingleQueueLockManager`）、WorkManager 前景服務引擎（`BatchExecutionEngine`）、桌機憑證加密儲存（`EncryptedDesktopCredentialsStore`）、藍牙 RFCOMM 輔助器（`BluetoothPairingHelper`）、API v1 客戶端（`DesktopApiClient`）、`ProcessingRouter` 與遠端執行器（`DesktopRemoteBatchRunner`）。
- **`:feature:watermark-add`**：文字上浮水印編輯器、範本管理、單張獨立微調與雙端路由送出。
- **`:feature:watermark-remove`**：桌機浮水印偵測、習性學習（`reject_count` 防污染邊界）、單張混合遮罩編輯器（多矩形＋筆刷／橡皮擦）與桌機批次送出。
- **`:feature:batch-progress`**：即時任務進度、取消剩餘項目、前後對比檢視與最近 10 筆歷史紀錄。
- **`:app`**：三頁籤導覽、Deep Link（`markcraft://batch-progress`、`markcraft://pair`）與頂部桌機連線狀態列／配對管理對話框。

---

## 2. 核心功能與路由規則

### 2.1 `ProcessingRouter` 運算分流矩陣

| 功能操作 | 桌機 `ONLINE` | 桌機 `OFFLINE` / `UNPAIRED` |
| :--- | :--- | :--- |
| **上浮水印（`ADD`）** | 走桌機 `DesktopRemoteBatchRunner`（高解析度渲染、桌機留備份、手機串流下載入相簿）；若送出前探測離線或尚未開始處理即遇連線失敗，**自動降級本機** | 自動降級本機 `WatermarkAddBatchProcessor`，UI 明確提示「桌機未連線，已改由本機上浮水印」，完整支援九宮格、自訂排版與單張 `customConfig` 覆寫 |
| **去浮水印（`REMOVE`）** | 走桌機 `DesktopRemoteBatchRunner`（RTX GPU 推論），上傳前自動校正旋轉 EXIF 方向以與 `mask.png` 1:1 對齊 | **嚴格阻斷批次送出**並提示「需連線桌機 Server 才能去浮水印」，不退回低畫質本機修補，亦不透過藍牙傳圖 |
| **浮水印偵測（`DETECT`）** | 呼叫 `POST /v1/detect` 取得候選框並結合習性學習引擎計分 | 提示需連線桌機 Server，但仍允許於單張編輯器中手動框選或筆刷塗抹遮罩 |

### 2.2 桌機配對與連線狀態機
- **執行期狀態機**：`UNPAIRED`（未配對）↔ `ONLINE`（`GET /v1/health` 探測成功）↔ `OFFLINE`（離線／逾時／HTTP 401·403 驗證失效）。
- **三種配對入口**（點擊 App 頂部桌機狀態列開啟管理對話框）：
  1. **藍牙輔助取得連線資訊**：請求 `BLUETOOTH_CONNECT` 權限（Android 12+）→ 選取已配對桌機藍牙裝置 → 透過 `PAIR_SERVICE_UUID` 讀取配對 JSON 後立即關閉藍牙 Socket → 依序探測 `ips` 之 `/v1/health` 並呼叫 `/v1/pair`；若藍牙成功但 Wi-Fi 無法連通，明確引導檢查同 Wi-Fi 網段、AP 隔離或 Windows 防火牆（預設埠號 `8765`）。
  2. **QR Code / Deep Link（`markcraft://pair?...`）或配對 JSON 貼上**：支援系統攔截 `markcraft://pair?...` 自動開啟對話框並檢核 `expires_at` 時效性。
  3. **手動輸入區網 IP、埠號與 6 位數配對碼**。

### 2.3 單佇列互斥、狀態機與檔案處理摘要
- **單佇列互斥（`SingleQueueLockManager`）**：無論桌機遠端或手機本地上浮水印，同一時間僅允許 1 筆活動批次任務；WorkManager 採 `APPEND_OR_REPLACE` 避免連續送出競態，並具備 500ms 通知節流與啟動期殭屍任務恢復（`BatchStartupRecovery`）。
- **統一任務狀態機**：`QUEUED`、`RUNNING`、`CANCELLING`、`COMPLETED_ALL`、`COMPLETED_WITH_ERRORS`（含部分成功與遠端異常收斂）、`CANCELLED`、`INTERRUPTED`；磁碟持久化 `BatchJobManifestStore` 防止 Process Death 後誤印預設浮水印，重啟時亦納入 `PROCESSING` 狀態子項目並清理孤兒 Manifest／遠端任務。
- **串流存檔、格式與 EXIF**：桌機成品以 8KB 串流直接寫入 `MediaStore`（`Pictures/MarkCraft/`，後綴 `_wm` / `_clean` 與同名遞增序號），依回應 MIME 保留 PNG／WebP／JPEG 避免二次有損壓縮與大圖 OOM，保留非敏感 EXIF 並預設清除 GPS 座標；待成品落盤完成後始刪除手機端待上傳暫存檔。

---

## 3. 開發環境、建置與測試指令

### 3.1 環境需求
- **JDK**：Java 17+（本機驗證環境為 Java 21 LTS，專案目標編譯等級 Java 17）
- **Android SDK**：`compileSdk = 35`、`targetSdk = 35`、`minSdk = 26`
- **Gradle Wrapper**：專案根目錄已附帶 `gradlew` / `gradlew.bat` 與 `gradle/wrapper/`

### 3.2 常用指令（Windows PowerShell）

```powershell
# 1. 驗證 9 模組單向 DAG 依賴規則
.\gradlew.bat verifyModuleDependencies

# 2. 執行全專案單元測試（純 JVM + 各 Android 模組 Robolectric / MockWebServer，強制重跑）
.\gradlew.bat :core:common:test --rerun testDebugUnitTest --rerun

# 3. 組裝 Debug APK
.\gradlew.bat :app:assembleDebug

# 4. 安裝 Debug APK 至已連線之實機或模擬器
.\gradlew.bat :app:installDebug
```

- **Debug APK 輸出路徑**：`app/build/outputs/apk/debug/app-debug.apk`
- **自動化測試現況**：22 個測試套件、共 **109 項單元測試全數通過**（涵蓋 `ProcessingRouter`、`DesktopApiClient`、`DesktopConnectionManager`、`DesktopRemoteBatchRunner`、`BatchExecutionEngine`、`BatchStartupRecovery`、`MarkCraftDatabase`、`BitmapLoader`、`TextWatermarkRenderer`、`CropAndStitchEngine` 及各 Feature ViewModel）。

---

## 4. 相關規格與安全提醒

### 4.1 規格文件
- [docs/SPEC_DELTA_V2.md](docs/SPEC_DELTA_V2.md)：v2.0 雙端協同架構、藍牙輔助配對、桌機 API v1 契約與路由規格（現行最高準則）。
- [docs/SPEC.md](docs/SPEC.md)：v1.1.0 基礎多模組、資料庫、媒體引擎與批次邊界條件（EC-01～EC-10）規格。

### 4.2 安全與使用邊界提醒
- **私有區網明文 HTTP 邊界**：為支援同 Wi-Fi 私有區網連線（`http://<LAN_IP>:8765`），[app/src/main/AndroidManifest.xml](app/src/main/AndroidManifest.xml) 啟用 `android:usesCleartextTraffic="true"`；應用層透過 `DesktopNetworkUtils.isAllowedLanHost` 嚴格限制僅接受私有區網 IPv4（`10/8`、`172.16/12`、`192.168/16`、`169.254/16`、`127/8`）與私網／Link-Local IPv6，避免在公共網路外洩配對碼或 `access_token`。**請勿在不受信任的公共 Wi-Fi 使用桌機連線功能**。
- **憑證與權杖保護**：`access_token` 僅存放於 Android KeyStore 保護之 `EncryptedSharedPreferences`（`EncryptedDesktopCredentialsStore`），金鑰或檔案損毀時會清空並重置為 `UNPAIRED`，絕不靜默降級明文儲存；配對碼具時效性（`expires_at`），過期將拒絕配對。
- **最小權限原則**：藍牙僅宣告 `BLUETOOTH_CONNECT`（Android 12+）與 `BLUETOOTH`（`maxSdkVersion="30"`），不宣告 `BLUETOOTH_SCAN` 與位置權限；選圖採用免儲存權限之系統 Photo Picker，相簿輸出使用 MediaStore API。
