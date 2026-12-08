# MarkCraft（v2.1.0 — Android + Desktop Server 雙端協同）

MarkCraft 是一款面向高解析度批次影像處理的雙端協同系統，結合 **Android 手機端 App** 與 **Windows 桌機端高速運算服務（`desktop-server/`）**，採用 **「桌機 PyTorch `big-lama.pt` 加速優先 + 藍牙 RFCOMM 輔助交換連線資訊 + 手機本地上浮水印離線保底」** 架構（對齊 [docs/SPEC_DELTA_V2.md](docs/SPEC_DELTA_V2.md)）。

---

## 1. 專案架構與 v2.1.0 核心亮點

### 1.1 雙端協同分工
- **同 Wi-Fi 區網桌機 Server（`desktop-server/`，主力傳輸與運算通道）**：
  - 採 Python FastAPI `/v1` API，去浮水印預設由 **PyTorch 直接載入 `models/weights/big-lama.pt`** 執行（`auto` 模式自動優先 NVIDIA CUDA `PyTorchCUDA`，無 CUDA 時於 AMD／Intel／純 CPU 裝置平滑降級 `PyTorchCPU`；缺少權重時不崩潰並安全退回 OpenCV Telea 保底）。
  - 具備單一串行佇列（`concurrency = 1`）、孤兒任務 TTL 回收、SHA-256 雜湊 Token 驗證與來源 IP 防暴力鎖定、上傳大小與壓縮炸彈攔截，以及非同步執行緒池卸載（避免偵測／上傳阻塞 `/v1/health`）。
- **藍牙 RFCOMM（僅限配對資訊輔助交換）**：
  - 透過固定 128-bit `PAIR_SERVICE_UUID`（`6f2c7b10-9c2a-4d7f-a8c1-406071000001`）與 Windows `WSASetServiceW` SDP 註冊，僅交換 `<= 4KB` 配對 JSON 後**立即關閉藍牙 Socket**，隨即切回同 Wi-Fi 區網完成 `/v1/pair`；**嚴禁透過藍牙傳送任何圖片或遮罩**。
- **手機本地端（離線上浮水印保底）**：
  - 在飛航模式、未配對或桌機離線／檢驗中時，保留完整本機純文字上浮水印管線（九宮格定位、80% 寬度防爆縮放、單張覆寫與 MediaStore 存檔）。

### 1.2 Android 端桌機連線狀態三重檢驗機制（v2.1.0 新增）
為徹底解決「桌機服務已關閉或斷網，但 App 仍停留在已連線假象」的問題，Android 端以單一狀態機 `DesktopConnectionState`（`UNPAIRED` / `CHECKING` / `ONLINE` / `OFFLINE`）實作三重檢驗：
1. **事件驅動即時降級（最高優先級）**：透過 `DesktopRequestFailureBus` 監聽所有桌機 API 請求，凡遇 `ConnectException`、`SocketTimeoutException`、`IOException`、`5xx` 或 `401/403/404` 異常，**立即**切換為 `OFFLINE` 並顯示簡短原因（如「連線逾時」、「桌機無回應或服務已停止」、「網路中斷」），不等待下一次心跳。
2. **生命週期與畫面進入主動探測**：App 回到前景（`ON_RESUME`）、進入去／上浮水印分頁或開啟連線管理對話框時，立即發起短逾時 `GET /v1/health` 探測（連線 `2.5s`、讀取 `4.0s`，並驗證 `status == "ok"`）。
3. **前景定期心跳與連續失敗門檻**：App 處於前景且 `ONLINE` 時每 `7 秒` 執行背景心跳探測，連續 `2` 次失敗即切換為 `OFFLINE`；退至背景（`ON_STOP`）立即停止心跳避免耗電與誤判。

### 1.3 專案目錄與 9 模組單向 DAG 結構

```text
markcraft/
├── app/                      # Android 進入點、三頁籤導覽、連線狀態列與配對對話框
├── feature/
│   ├── watermark-remove/     # 去浮水印（桌機偵測、習性評分、同視窗全邊界遮罩編輯器）
│   ├── watermark-add/        # 上浮水印（範本管理、單張微調、雙端路由送出）
│   └── batch-progress/       # 批次進度、取消剩餘項目、前後對比與 10 筆歷史紀錄
├── core/
│   ├── common/               # 純 Kotlin Domain Models、SSOT 常數、配對解析與私網驗證
│   ├── ui/                   # Compose 共用元件（BeforeAfterSlider、BatchThumbnailGrid 等）
│   ├── media/                # BitmapLoader、BatchStagingManager、MediaStoreSaver、文字渲染
│   ├── database/             # Room 資料庫與 Schema 匯出
│   └── batch/                # 單佇列鎖、WorkManager 引擎、API v1 Client、連線檢驗與路由
├── desktop-server/           # Windows 桌機端 FastAPI + PyTorch big-lama.pt 運算服務
└── docs/                     # 規格書（SPEC.md、SPEC_DELTA_V2.md）
```

Android 9 模組由根目錄 [build.gradle.kts](build.gradle.kts) 中的 `verifyModuleDependencies` 強制檢查單向無環依賴（禁止循環依賴、禁止 `:feature:*` 橫向依賴、`:core:common` 零 Android 依賴）。

---

## 2. 路由規則與 UI 防呆設計

### 2.1 `ProcessingRouter` 運算分流矩陣

| 功能操作 | 桌機 `ONLINE` | 桌機 `CHECKING` / `OFFLINE` / `UNPAIRED` |
| :--- | :--- | :--- |
| **上浮水印（`ADD`）** | 走桌機 `DesktopRemoteBatchRunner`；若送出前探測離線或未開工即斷線，**自動降級本機** | 自動降級本機 `WatermarkAddBatchProcessor` 並提示「桌機未連線，已改由本機上浮水印」 |
| **去浮水印（`REMOVE`）** | 走桌機 `DesktopRemoteBatchRunner`（PyTorch `big-lama.pt`），上傳前自動校正旋轉 EXIF 與 `mask.png` 1:1 對齊 | **嚴格阻斷送出**並提示「需連線桌機 Server 才能去浮水印」，不退回低畫質本機修補 |
| **浮水印偵測（`DETECT`）** | 呼叫 `POST /v1/detect` 並結合習性學習引擎計分 | 提示需連線桌機 Server，仍可於單張遮罩編輯器手動框選或自由筆刷塗抹 |

### 2.2 連線管理與遮罩編輯 UI 改善（v2.1.0）
- **頂部狀態列與連線管理對話框**：明確顯示「已連線」、「檢驗中」、「已中斷（含原因）」與「未連線」；狀態列離線時可直接點擊「立即重連」，對話框內「立即重連／重新檢驗」與「解除配對」改為全寬 `48.dp` 單行按鈕，杜絕窄螢幕文字直排與圖示重疊。
- **遮罩編輯器（`MaskEditorDialog`）**：改採宿主 `Scaffold` 安全可視邊界內之全邊界覆蓋層（含 `BackHandler`），分離可垂直滾動的工具／筆刷滑桿／候選框區塊與固定底部「完成遮罩編輯」確認列，確保在 Android 系統三鍵導覽列下完全不被遮擋或切字。

---

## 3. 雙端快速啟動、建置與測試指令

### 3.1 桌機端（`desktop-server/`）啟動與驗證
詳見 [desktop-server/README.md](desktop-server/README.md)：
```powershell
cd desktop-server
# 將 big-lama.pt 放至 desktop-server/models/weights/big-lama.pt
$env:MARKCRAFT_DEVICE = "auto"
.\.venv\Scripts\python.exe -m uvicorn app.main:create_app --factory --host 0.0.0.0 --port 8765

# 驗證健康檢查
Invoke-RestMethod http://127.0.0.1:8765/v1/health

# 執行桌機端完整單元與整合測試（33 項）
.\.venv\Scripts\pytest.exe -v
```

### 3.2 Android 端建置與測試（Windows PowerShell）
- **環境需求**：Java 17+、`compileSdk = 35`、`targetSdk = 35`、`minSdk = 26`

```powershell
# 1. 驗證 9 模組單向 DAG 依賴規則
.\gradlew.bat verifyModuleDependencies

# 2. 執行全專案 Android 單元測試（強制重跑）
.\gradlew.bat :core:common:test --rerun testDebugUnitTest --rerun

# 3. 建置 Debug APK
.\gradlew.bat :app:assembleDebug

# 4. 建置未簽章 Release APK（正式上架請另配置簽章金鑰）
.\gradlew.bat :app:assembleRelease

# 5. 安裝 Debug APK 至已連線之實機或模擬器
.\gradlew.bat :app:installDebug
```

- **APK 預期產物路徑**：
  - Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
  - Release APK：`app/build/outputs/apk/release/app-release-unsigned.apk`（若未設定 keystore）
- **自動化測試現況**：
  - Android 端：9 模組 DAG 檢核通過 + 全模組單元測試通過（含連線狀態三重檢驗、`DesktopRequestFailureBus`、`ProcessingRouter` `CHECKING` 防呆）。
  - 桌機端：`desktop-server` **33 項 `pytest` 測試全數通過**。

---

## 4. 規格文件與安全邊界提醒

- **規格文件**：[docs/SPEC_DELTA_V2.md](docs/SPEC_DELTA_V2.md)（v2 雙端協同契約）、[docs/SPEC.md](docs/SPEC.md)（v1 基礎多模組與 EC-01～EC-10 規格）。
- **私有區網明文 HTTP 邊界**：Android 端透過 `DesktopNetworkUtils.isAllowedLanHost` 僅允許私有區網 IPv4／私網 IPv6，避免在公共網路外洩配對碼或 `access_token`；**請勿在不受信任的公共 Wi-Fi 使用桌機連線功能**。
- **憑證與大型權重保護**：手機端 `access_token` 存放於 KeyStore 保護的 `EncryptedSharedPreferences`，桌機端 `data/auth_state.json` 僅存 SHA-256 雜湊摘要；`.pt` / `.onnx` 權重、`.venv/`、`data/`、`backups/` 與 `__pycache__/` 均由 `.gitignore` 排除，不進入 Git 版本庫。
