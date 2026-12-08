# Android 本地端智慧浮水印處理 APP 系統與功能規格書

- **文件版本**：v1.1.0
- **文件狀態**：已修訂（待最終審閱確認）
- **目標平台**：Android（建議 `minSdk = 26` / Android 8.0+，`targetSdk = 35`）
- **架構模式**：Multi-Module + Clean Architecture（精簡分層）+ MVVM + StateFlow + Jetpack Compose (Material 3)
- **運算模式**：100% 本地端推論與影像處理（On-Device Only，零雲端依賴）

---

## 1. 系統架構與多模組依賴設計

### 1.1 模組依賴拓撲圖（嚴禁循環依賴）

系統採嚴格單向依賴（Directed Acyclic Graph, DAG），`:feature:*` 之間禁止互相依賴，所有跨功能共用能力與狀態流一律下沉至 `:core:*`。

```text
                       ┌──────────────────────┐
                       │         :app         │
                       │ (DI / Nav / Service) │
                       └──────────┬───────────┘
         ┌────────────────────────┼────────────────────────┐
         ▼                        ▼                        ▼
┌─────────────────┐      ┌─────────────────┐      ┌─────────────────────┐
│ :feature:       │      │ :feature:       │      │ :feature:           │
│ watermark-remove│      │ watermark-add   │      │ batch-progress      │
└────────┬────────┘      └────────┬────────┘      └──────────┬──────────┘
         │                        │                          │
         ├────────────┬───────────┼──────────────┬───────────┤
         ▼            ▼           ▼              ▼           ▼
   ┌──────────┐ ┌───────────┐ ┌────────────┐ ┌───────────┐
   │ :core:ui │ │:core:media│ │:core:batch │ │:core:     │
   └────┬─────┘ └─────┬─────┘ └─────┬──────┘ │ database  │
        │             │             │        └─────┬─────┘
        │             │             ├──────────────┤
        ▼             ▼             ▼              ▼
   ┌─────────────────────────────────────────────────────┐
   │                    :core:common                     │
   │     (Domain Models / Result / Constants / Math)     │
   └─────────────────────────────────────────────────────┘
```

> **依賴約束說明**：
> - `:core:batch` 可依賴 `:core:common`、`:core:media`（透過抽象 `BatchImageProcessor` 介面注入實作，避免反向依賴 `:feature:*`）與 `:core:database`（用於持久化批次紀錄、歷史留存與啟動殭屍任務復原）。
> - `:app` 負責透過依賴注入（Hilt / Koin）將 `:feature:watermark-remove` 與 `:feature:watermark-add` 的處理器綁定至 `:core:batch` 的執行管線，並於 `Application.onCreate()` 觸發啟動期殭屍任務清理。

### 1.2 模組職責表

| 模組名稱 | 核心職責 | 允許依賴 | 禁止事項 |
| :--- | :--- | :--- | :--- |
| `:app` | 應用程式進入點、`MainActivity`、BottomNavigation（去浮水印 / 上浮水印 / 任務進度）、Deep Link 路由、全域 DI 模組組裝、Foreground Service 註冊、通知頻道初始化與啟動期殭屍任務檢查。 | 所有 `:feature:*` 與 `:core:*` | 禁止撰寫影像演算法、資料庫查詢或複雜 UI 狀態邏輯。 |
| `:core:common` | 純 Kotlin 模組。定義跨模組共用 Domain Model（如 `NormalizedRect`、`WatermarkPreset`、`BatchTaskStatus`）、集中常數（含 `MAX_BATCH_SIZE = 100`）、`AppResult<T>` 錯誤封裝、時間與幾何數學工具。 | 無（僅 Kotlin stdlib / Coroutines） | 禁止依賴 Android Framework（`android.*`）與 Compose。 |
| `:core:ui` | 共用 Compose 元件庫與 Material 3 Theme：左右拉桿對比元件（`BeforeAfterSlider`）、批次網格與統計篩選列（`BatchThumbnailGrid`）、九宮格選擇器、參數滑桿、通用 Loading/Dialog/Snackbar。 | `:core:common` | 禁止包含 Room、MediaStore 或特定業務 UseCase。 |
| `:core:media` | 影像與檔案引擎：來源圖片暫存管理（`cacheDir/batch_staging/`）、Bitmap 安全降採樣與載入、三態座標轉換器、Crop-and-Stitch 裁切/推論介面/羽化貼回、文字浮水印 Canvas 繪製引擎、EXIF 讀取/方向還原/GPS 清理、MediaStore 安全寫入。 | `:core:common` | 禁止持有 UI 狀態或直接操作資料庫。 |
| `:core:database` | Room Database 實作：Entities、DAOs、TypeConverters、Database Migrations；提供 `HabitRepository`、`PresetRepository` 與 `BatchHistoryRepository` 實作。 | `:core:common` | 禁止包含影像處理或 UI 元件。 |
| `:core:batch` | 批次佇列狀態機、單佇列互斥鎖（`SingleQueueLockManager`）、WorkManager Worker + Foreground Service 執行器（含通知節流與 `onTimeout` 處理）、單張容錯排程、進度 `StateFlow` 廣播、取消協調器與歷史紀錄維護。 | `:core:common`, `:core:media`, `:core:database` | 禁止直接依賴 `:feature:*` 的具體畫面或 ViewModel。 |
| `:feature:watermark-remove` | 去浮水印主流程 UI、多矩形框與自由筆刷 Canvas 互動編輯器、雙階段偵測協調器（Stage 1 ML Kit + 視覺特徵 + NMS、Stage 2 習性評分 UseCase）、內建量化模型資產管理與本地修補推論封裝、習性重置入口。 | `:core:common`, `:core:ui`, `:core:media`, `:core:database`, `:core:batch` | 禁止重複實作座標轉換、羽化貼回、MediaStore 寫入或對比拉桿；禁止硬編碼批次上限。 |
| `:feature:watermark-add` | 純文字上浮水印編輯器 UI、九宮格與排版/樣式控制面板、範本（Preset）管理 CRUD、單張參數覆寫（Per-Item Override）、自適應預覽與批次套用送出。 | `:core:common`, `:core:ui`, `:core:media`, `:core:database`, `:core:batch` | 禁止重複定義 Preset 驗證規則、自寫檔案輸出邏輯或硬編碼批次上限。 |
| `:feature:batch-progress` | 「任務進度」頁籤 UI：顯示進行中任務進度條、剩餘張數、取消剩餘任務按鈕、逐張任務狀態清單、最近 10 筆已結束歷史紀錄與手動清除按鈕、單張結果點擊檢視（呼叫 `:core:ui` 對比元件）。 | `:core:common`, `:core:ui`, `:core:batch` | 禁止直接操作 WorkManager 底層 API，僅消費 `:core:batch` 暴露之狀態與指令介面。 |

### 1.3 DRY 原則落實檢核點（Code Review Checklist）

1. **影像與檔案能力單一化**：所有 `BitmapFactory.Options` 解碼、`ExifInterface` 讀寫、`ContentResolver` / `MediaStore` 寫入、來源暫存（`batch_staging`）、座標轉換（Screen ↔ Image Pixel ↔ Normalized $[0, 1]$）皆僅存在於 `:core:media`。
2. **共用 UI 契約化**：
   - `BeforeAfterSlider` 接收統一的 `beforeImage`、`afterImage` 與 `sliderFraction` 狀態，供「去浮水印單張預覽」、「上浮水印預覽」與「任務進度結果檢視」三處共用。
   - `BatchThumbnailGrid` 接收 `List<BatchGridItem>`、統計摘要與 `FilterChip` 策略，去浮水印與上浮水印共用同一套懶加載縮圖網格。
3. **單一事實來源（SSOT）**：
   - 全域業務常數（如 `BatchConstants.MAX_BATCH_SIZE = 100`、`MAX_HISTORY_RECORDS = 10`）集中定義於 `:core:common`，嚴禁在 UI、Picker 或 Worker 中重複硬編碼。
   - `WatermarkPreset` 定義於 `:core:common`，其欄位預設值（含字型樣式、行距倍率、多行對齊）、邊界值常數與驗證規則由 `WatermarkPresetValidator` 統一控管；UI 表單、Room Mapper 與 `:core:media` 繪製引擎皆消費同一份模型。
4. **習性學習集中管理**：習性特徵提取、權重計算、頻率門檻判定、`reject_count` 累加與資料庫寫入集中封裝於 `HabitLearningEngine`（Domain Service / UseCase），Canvas 手勢與 ViewModel 僅發送標準化事件 DTO。

---

## 2. 資料模型與本地儲存規格

### 2.1 Room 資料庫實體設計（`:core:database`）

#### A. 去浮水印習性規則表：`watermark_habit_rules`

用於記錄使用者在不同相對位置、比例與特徵上確認或刪除浮水印的行為統計。

| 欄位名稱 | 型別 | 約束 / 預設值 | 說明 |
| :--- | :--- | :--- | :--- |
| `rule_id` | `Long` | PK, AutoGenerate | 規則唯一識別碼 |
| `position_bucket` | `String` | NOT NULL, Index | 九宮格或 $5 \times 5$ 空間分桶鍵（例如 `"R4_C4"` 代表右下角） |
| `aspect_ratio_bucket` | `String` | NOT NULL | 長寬比區間（如 `WIDE_BANNER`, `SQUARE_LOGO`, `TALL_STRIP`） |
| `feature_type` | `String` | NOT NULL | 特徵類型（`TEXT`, `GRAPHIC_EDGE`, `HYBRID`） |
| `norm_center_x` | `Float` | NOT NULL | 移動平均（EMA）歸一化中心點 $x \in [0, 1]$ |
| `norm_center_y` | `Float` | NOT NULL | 移動平均（EMA）歸一化中心點 $y \in [0, 1]$ |
| `norm_width` | `Float` | NOT NULL | 移動平均歸一化寬度 $w \in (0, 1]$ |
| `norm_height` | `Float` | NOT NULL | 移動平均歸一化高度 $h \in (0, 1]$ |
| `confirm_count` | `Int` | NOT NULL, Default `0` | 累計確認/手動新增次數（$\ge 3$ 始晉升為高權重規則） |
| `reject_count` | `Int` | NOT NULL, Default `0` | 累計於單張放大編輯器中被明確刪除/移除的次數 |
| `last_triggered_at` | `Long` | NOT NULL | 最後一次觸發確認、否決或更新之 Epoch 毫秒時間戳 |
| `created_at` | `Long` | NOT NULL | 建立時間戳 |

- **複合唯一索引**：`UNIQUE(position_bucket, aspect_ratio_bucket, feature_type)`，避免重複規則膨脹。

#### B. 純文字上浮水印範本表：`watermark_presets`

| 欄位名稱 | 型別 | 約束 / 預設值 | 說明 |
| :--- | :--- | :--- | :--- |
| `preset_id` | `Long` | PK, AutoGenerate | 範本唯一識別碼 |
| `name` | `String` | NOT NULL | 範本名稱（如「攝影作品右下簽名」） |
| `text_content` | `String` | NOT NULL | 浮水印文字內容（支援多行 `\n`） |
| `font_style` | `String` | NOT NULL, Default `"SANS_NORMAL"` | 字型樣式列舉（`SANS_NORMAL`, `SANS_BOLD`, `SANS_ITALIC`, `SERIF_NORMAL`, `SERIF_BOLD`, `MONOSPACE`） |
| `line_spacing_multiplier` | `Float` | NOT NULL, Default `1.2f` | 多行文字行距倍率 $[0.8, 2.5]$ |
| `text_alignment` | `String` | NOT NULL, Default `"LEFT"` | 多行文字對齊方式列舉（`LEFT`, `CENTER`, `RIGHT`） |
| `text_color_argb` | `Int` | NOT NULL | 文字顏色（ARGB 32-bit Int） |
| `opacity` | `Float` | NOT NULL, Default `0.75f` | 整體透明度 $[0.05, 1.0]$ |
| `grid_position` | `String` | NOT NULL, Default `"BOTTOM_RIGHT"` | 九宮格位置列舉（`TOP_LEFT` ~ `BOTTOM_RIGHT`） |
| `short_edge_scale_ratio` | `Float` | NOT NULL, Default `0.045f` | 字體大小佔圖片短邊比例 $[0.015, 0.15]$ |
| `margin_ratio` | `Float` | NOT NULL, Default `0.03f` | 邊距佔圖片短邊比例 $[0.0, 0.20]$ |
| `rotation_degrees` | `Float` | NOT NULL, Default `0f` | 旋轉角度 $[-180^\circ, 180^\circ]$ |
| `shadow_enabled` | `Boolean` | NOT NULL, Default `true` | 是否啟用微陰影（防隱形，預設開啟） |
| `shadow_color_argb` | `Int` | NOT NULL | 陰影顏色（預設半透明黑 `0x80000000`） |
| `shadow_radius_ratio` | `Float` | NOT NULL, Default `0.08f` | 陰影模糊半徑（相對於實際字級比例） |
| `stroke_enabled` | `Boolean` | NOT NULL, Default `false` | 是否啟用外框描邊 |
| `stroke_color_argb` | `Int` | NOT NULL | 描邊顏色（預設深灰/黑 `0xCC000000`） |
| `stroke_width_ratio` | `Float` | NOT NULL, Default `0.06f` | 描邊寬度（相對於實際字級比例） |
| `is_default` | `Boolean` | NOT NULL, Default `false` | 是否為預設啟動範本 |
| `updated_at` | `Long` | NOT NULL | 最後修改時間戳 |

#### C. 批次任務紀錄表：`batch_jobs` 與 `batch_job_items`

用於持久化進度頁籤狀態、保留最近 10 筆已結束歷史紀錄，以及 App 重啟時進行殭屍任務復原。

- **`batch_jobs`**：
  - `job_id (UUID, PK)`, `job_type (REMOVE | ADD)`, `status (QUEUED | RUNNING | CANCELLING | COMPLETED_ALL | COMPLETED_WITH_ERRORS | CANCELLED | INTERRUPTED)`, `total_count`, `completed_count`, `failed_count`, `created_at`, `finished_at (nullable)`。
  - **歷史保留規則**：每當新批次結束時，自動修剪（Prune）超出最近 **10 筆**（`MAX_HISTORY_RECORDS = 10`）之已結束紀錄（依 `finished_at DESC` 保留，並級聯刪除對應 `batch_job_items`）。
- **`batch_job_items`**：
  - `item_id (PK)`, `job_id (FK, ON DELETE CASCADE)`, `source_uri`, `staging_path (nullable)`, `output_uri (nullable)`, `display_name`, `status (WAITING | PROCESSING | COMPLETED | FAILED | CANCELLED | INTERRUPTED)`, `error_code`, `error_message`, `sequence_index`。

### 2.2 習性評分演算法規格（防污染、頻率門檻與時間衰減）

對於第一階段（Stage 1）產出的每個候選框 $c$，第二階段計算其綜合信心分數 $S_{\text{final}}(c) \in [0, 1]$：

1. **規則匹配度（Spatial Similarity）**：
   將候選框 $c$ 映射至對應的分桶鍵，若資料庫存在對應規則 $r$，計算候選框歸一化中心與規則移動平均中心的距離相似度：
   $$S_{\text{spatial}}(c, r) = \max\left(0, 1 - \frac{\sqrt{(x_c - x_r)^2 + (y_c - y_r)^2}}{d_{\max}}\right)$$
   其中容許距離常數 $d_{\max} = 0.25$。

2. **頻率晉升門檻（Frequency Gate）**：
   為防止單次偶發操作污染模型，定義晉升係數 $G(n)$（其中 $n = r.\text{confirm\_count}$）：
   $$G(n) = \begin{cases} 0.0, & \text{if } n < 3 \text{（僅作觀察樣本，不加成）} \\ \min\left(1.0, 0.5 + 0.1 \times (n - 3)\right), & \text{if } n \ge 3 \text{（晉升為高權重規則）} \end{cases}$$

3. **時間衰減（Time Decay）與否決降權（Rejection Penalty）**：
   設距離上次觸發天數為 $\Delta t$（半衰期預設 $T_{1/2} = 30$ 天），累計否決次數為 $k = r.\text{reject\_count}$：
   $$D(\Delta t) = 2^{-\frac{\Delta t}{30}}$$
   $$P_{\text{reject}}(n, k) = \frac{n + 1}{n + 1 + 2k}$$

4. **綜合評分計算**：
   設第一階段偵測基礎信心度為 $S_{\text{base}}(c) \in [0, 1]$，習性加成權重上限 $W_{\text{habit}} = 0.45$：
   $$S_{\text{habit}}(c, r) = G(n) \cdot D(\Delta t) \cdot P_{\text{reject}}(n, k) \cdot S_{\text{spatial}}(c, r)$$
   $$S_{\text{final}}(c) = \text{clamp}\Big(S_{\text{base}}(c) \cdot (1 - 0.3 \cdot \mathbb{I}_{k \ge 3 \land k > n}) + W_{\text{habit}} \cdot S_{\text{habit}}(c, r),\ 0.0,\ 1.0\Big)$$
   - 若某規則長期被刪除（$k \ge 3$ 且 $k > n$），該區域的基礎分數將受到 $30\%$ 壓抑降權，避免反覆誤報。
   - 預設自動勾選門檻：$S_{\text{final}}(c) \ge 0.65$ 標記為「高信心度（自動選取）」；$0.40 \le S_{\text{final}}(c) < 0.65$ 標記為「低信心度（待確認）」；$< 0.40$ 忽略。

5. **EMA 座標更新與 `reject_count` 觸發規則**：
   - **確認更新**：當使用者確認執行且包含對應區塊時，以學習率 $\alpha = 0.2$ 更新規則座標：
     $$x_r^{\text{new}} = (1 - \alpha) x_r^{\text{old}} + \alpha x_c$$
     並將 `confirm_count += 1`、`last_triggered_at = now()`。
   - **否決更新（嚴格限定觸發來源）**：**僅當使用者於「單張放大編輯器」中明確點擊刪除/移除系統生成的候選框時**，才將對應規則之 `reject_count += 1` 並更新 `last_triggered_at = now()`。在批次網格總覽中切換圖片的勾選/略過狀態，屬於批次挑圖行為，**不得**計入 `reject_count`，避免污染習性評分。

### 2.3 批次任務狀態機（`:core:batch`）

#### A. 整體批次任務狀態（`BatchJobState`）

```text
  [IDLE] ──(enqueueBatch)──► [QUEUED] ──(Worker 取得單佇列鎖)──► [RUNNING]
                                                                    │
         ┌────────────────────────┬───────────────────────┬─────────┴──────────┐
         ▼                        ▼                       ▼                    ▼
 (使用者點擊取消)          (系統 onTimeout /       (全部處理完畢，        (全部處理完畢，
         │                 重啟偵測殘留)             失敗數 = 0)           存在失敗張數)
         ▼                        ▼                       ▼                    ▼
   [CANCELLING]            [INTERRUPTED]          [COMPLETED_ALL]    [COMPLETED_WITH_ERRORS]
         │
 (當前張收尾完成)
         ▼
    [CANCELLED]
```

> **殭屍任務自動清理規則**：App 每次啟動時（`Application.onCreate`），`:core:batch` 檢查資料庫中是否仍有狀態為 `RUNNING`、`QUEUED` 或 `CANCELLING` 且無對應存活 Worker 的殘留任務；若有，立即將該任務與其所有 `WAITING` / `PROCESSING` 子項目更新為 `INTERRUPTED`，並強制釋放 `SingleQueueLockManager` 全域互斥鎖，徹底防止系統強殺導致的永久死鎖。

#### B. 單張圖片狀態（`BatchItemStatus`）

- `WAITING`：已入隊，等待排程處理。
- `PROCESSING`：正在執行載入、推論/繪製、寫入流程（同一時刻僅 1 張處於此狀態以控制記憶體峰值）。
- `COMPLETED`：已成功寫入 MediaStore，記錄 `output_uri`。
- `FAILED`：發生不可恢復錯誤（如檔案損毀、解碼失敗、權限拒絕、磁碟空間不足），記錄 `error_code` 與可讀 `error_message`，佇列自動跳過並處理下一張。
- `CANCELLED`：因使用者觸發「取消剩餘任務」，所有尚未開始的 `WAITING` 項目轉為此狀態；已轉為 `COMPLETED` 之項目與輸出檔案維持不變。
- `INTERRUPTED`：因 Android 15 前景服務逾時（`Service.onTimeout`）或 App 遭系統強制終止重啟所中斷之未完成項目；已完成檔案同樣保留不刪除。

---

## 3. 功能模組詳細規格

### 3.1 去浮水印功能（`:feature:watermark-remove`）

#### 3.1.1 雙階段混合偵測流程
1. **第一階段：輕量候選框生成（Stage 1）**
   - 將原圖降採樣至長邊 $\le 1024\text{ px}$ 作為偵測輸入，降低耗時與記憶體佔用。
   - **偵測器抽象介面**：定義 `WatermarkCandidateDetector` 介面，保留未來擴充或替換深度學習偵測模型之彈性。
   - **預設落地實作**：
     - **文字特徵通道**：優先採用 **Google ML Kit On-device Text Recognition**（本地端執行、免網路、有效控制 APK 體積與開發複雜度），提取文字外接矩形（Bounding Boxes），並依據文字位於邊角（四周 $25\%$ 區域）或常見浮水印比例給予較高基礎分數。
     - **視覺與邊緣特徵通道**：搭配簡潔的邊角/半透明視覺特徵提取（局部高頻邊緣密度與對比異常連通區域），濾除面積過小（$< 0.1\%$）或過大（$> 35\%$）的雜訊，涵蓋純圖形 Logo 浮水印。
     - **候選框融合**：兩通道結果經 NMS（Non-Maximum Suppression，IoU 門檻 $0.4$）合併為初始候選框清單。
2. **第二階段：習性評分與分級（Stage 2）**
   - 將候選框送入 `HabitLearningEngine` 計算 $S_{\text{final}}$，分類為「高信心度（自動選取）」、「低信心度（待確認）」與「未偵測到」。
   - 若圖片無任何自動選取框，但資料庫存在 `confirm_count >= 5` 的高穩定規則，可於單張編輯器提供「依常用位置顯示建議框」之虛線提示（預設不強制勾選，由使用者一鍵確認）。

#### 3.1.2 互動式區塊調整工具
- **同時支援兩種遮罩工具（Hybrid Masking）**：
  - **多矩形框（Multi-Rect）**：支援新增多個矩形框、拖曳四角控制點縮放、拖曳中心移動、點擊刪除鈕移除單一框。
  - **自由塗抹筆刷（Freehand Brush）**：提供筆刷大小滑桿（相對於圖片短邊之比例）與橡皮擦模式，以向量路徑（Path）儲存於歸一化座標系，縮放畫布時不失真。
  - 矩形框與筆刷路徑於推論前合併為單一張二值化遮罩（Binary Mask）。
- **否決事件綁定**：僅在「單張放大編輯器」中點擊刪除系統候選框時，發送 `CandidateRejectedEvent` 至 `HabitLearningEngine` 累加 `reject_count` 與更新 `last_triggered_at`。
- **大面積遮罩防呆提示**：
  - 即時計算所有選取區域（矩形聯集 + 筆刷塗抹）佔原圖總像素面積之比例 $R_{\text{mask}}$。
  - 當 $R_{\text{mask}} > 50\%$ 時，於畫面頂部顯示非阻斷式輕量提示條（Banner/Snackbar）：*「選取修復範圍超過圖片面積 50%，局部修補可能影響周圍畫質，建議縮小範圍。」*，但**不禁止**使用者執行。
- **習性資料重置**：
  - 於設定頁（或去浮水印頁右上角選單）提供「重置智慧偵測習性」按鈕，點擊後彈出二次確認對話框，確認後清空 `watermark_habit_rules` 資料表。

### 3.2 純文字上浮水印功能（`:feature:watermark-add`）

#### 3.2.1 參數控制、排版細節與即時預覽
- **九宮格定位**：提供 $3 \times 3$ 網格選擇器（左上、中上、右上、左中、正中、右中、左下、中下、右下）。
- **文字內容與排版參數**：
  - 文字內容（支援多行 `\n` 輸入、字數上限建議 120 字元）。
  - **字型樣式（Font Style）**：提供無襯線常規/粗體/斜體、襯線常規/粗體、等寬字型等選項。
  - **行距倍率（Line Spacing Multiplier）**：可於 $0.8\times \sim 2.5\times$ 之間微調（預設 $1.2\times$）。
  - **多行對齊（Text Alignment）**：支援靠左（`LEFT`）、置中（`CENTER`）、靠右（`RIGHT`），預設可依九宮格欄位自動建議並允許使用者自由覆寫。
- **視覺樣式與定位參數**：
  - 文字顏色（預設色票 + 自訂 HEX / HSV 選色器）。
  - 透明度（$5\% \sim 100\%$，預設 $75\%$）。
  - 字體大小（以短邊比例 $1.5\% \sim 15\%$ 調整，預設 $4.5\%$）。
  - 邊距（以短邊比例 $0\% \sim 20\%$ 調整，預設 $3\%$）。
  - 旋轉角度（$-180^\circ \sim +180^\circ$，提供 $0^\circ / \pm 45^\circ$ 快速吸附點）。
- **防隱形視覺保護**：
  - **微陰影（Drop Shadow）**：預設**開啟**，確保淺色文字在白色或高光背景上仍具可讀性。
  - **外框描邊（Stroke）**：預設關閉，使用者可自由開關並選擇描邊色與粗細比例；支援「陰影 + 描邊」同時啟用。

#### 3.2.2 單張微調參數覆寫（Per-Item Override）
- 上浮水印批次清單中的每個項目（`WatermarkAddBatchItem`）皆維護獨立欄位 `customConfig: WatermarkPreset?`：
  - **預設行為**：`customConfig = null`，表示該圖片「跟隨全局參數（Global Config）」，修改全局設定時自動即時反映於該張圖片。
  - **獨立覆寫**：當使用者點擊網格縮圖進入「單張放大微調頁」並修改任意參數（如位置、字級、透明度、文字內容或排版）後，系統將該組設定寫入該項目的 `customConfig`。
  - **隔離保護**：後續在主編輯頁調整全局參數或切換全域範本時，**絕不覆蓋**已設定 `customConfig != null` 的項目（縮圖網格上顯示「已獨立微調」徽章）。
  - **一鍵還原**：單張微調頁與縮圖長按選單提供「重設為跟隨全局」按鈕，點擊後將 `customConfig` 重置為 `null`。

#### 3.2.3 範本管理（Presets CRUD）
- 支援檢視範本清單（水平 Chip 列表或 BottomSheet 管理頁）、新增範本、覆寫編輯現有範本、套用範本、刪除範本（含刪除確認）；完整保存文字內容、字型樣式、行距、多行對齊、顏色、透明度、陰影/描邊、九宮格位置、短邊縮放比例、邊距與旋轉角度。
- App 首次安裝啟動時，自動預置 2～3 組內建範例範本（如「簡約白字微陰影（右下）」、「置中防盜斜紋」）供快速上手。

### 3.3 批次處理、網格總覽與對比預覽

#### 3.3.1 批次選圖、容量常數與來源暫存（Staging）
- 「去浮水印」與「上浮水印」入口獨立，各自透過系統 Photo Picker（`PickMultipleVisualMedia`）選取圖片。
- **集中常數管理**：單次批次上限嚴格引用 `:core:common` 中定義之 `BatchConstants.MAX_BATCH_SIZE = 100`（最佳體驗區間 50～100 張），Photo Picker 的 `maxItems` 與業務層驗證皆共用此常數，嚴禁散落硬編碼。
- **來源圖片暫存（Staging）**：選圖進入批次/編輯流程時，透過 `:core:media` 將來源圖片安全複製/快取至 App 私有快取目錄 `cacheDir/batch_staging/<session_id>/`（或於系統允許時同時取得持久化 URI 權限），確保在長時間背景執行或 App 遭系統回收重啟後，不會因 Photo Picker 暫時性 `content://` URI 權限失效而讀取失敗。批次任務結束（`COMPLETED_*`、`CANCELLED`、`INTERRUPTED`）或使用者放棄編輯離開時，自動清理對應暫存目錄。

#### 3.3.2 批次確認階段（網格總覽、統計摘要與單張微調）
- **網格總覽（`BatchThumbnailGrid`）**：
  - 採用 3 欄式懶加載縮圖網格，每張縮圖右上角顯示狀態徽章：
    - **去浮水印模式**：`高信心度（綠）`、`低信心度（黃）`、`未偵測到（預設略過/不修補，灰）`、`已手動微調（藍）`。
    - **上浮水印模式**：即時顯示套用目前參數（或獨立 `customConfig`）後的預覽縮圖，已覆寫項目顯示 `已獨立微調（藍）` 徽章。
- **去浮水印專屬統計摘要與一鍵送出**：
  - 網格總覽頂部常駐顯示即時統計摘要列：**「待修補 $X$ 張 ｜ 未偵測略過 $Y$ 張 ｜ 低信心度 $Z$ 張」**。
  - 搭配快速篩選 Chip（「全部」、「低信心度」、「未偵測到」、「待修補」），方便使用者快速點擊未偵測或低信心度圖片放大補框或調整。
  - **預設略過與免繁瑣確認**：未偵測到任何浮水印區塊的圖片預設標記為「略過/不修補」；點擊「開始批次修補（$X$ 張）」時，直接將具備有效遮罩的 $X$ 張圖片送入背景佇列，**不彈出逐批繁瑣確認框**（若 $X = 0$ 則停用送出按鈕並提示需至少框選一張）。
- **單張放大微調**：
  - 點擊網格任一縮圖進入全螢幕微調頁，調整遮罩（去浮水印）或建立/修改 `customConfig`（上浮水印），返回後即時更新縮圖、狀態徽章與頂部統計數字。

#### 3.3.3 左右拉桿前後對比（`BeforeAfterSlider`）
- 適用場景：單張去浮水印即時試修預覽、上浮水印預覽、以及任務完成後於「任務進度」頁點擊檢視成果。
- 互動行為：
  - 中央垂直分割線與圓形左右箭頭把手，支援手指水平拖曳平滑裁切（`ClipRect`）顯示原圖（左）與處理後圖片（右）。
  - 支援雙指縮放（Pinch-to-Zoom，最高 $4\times$）與平移，兩張圖片同步變換矩陣以利檢視修補邊緣與文字銳利度。

### 3.4 任務進度頁籤與非阻塞背景執行（`:feature:batch-progress` & `:core:batch`）

1. **非阻塞背景執行、通知節流與 Deep Link**：
   - 使用者點擊「開始批次處理」後，透過 WorkManager（搭配 `setForeground()` 啟動 `ForegroundInfo` 進度通知）於背景執行，使用者可自由切換其他頁籤或將 APP 退至背景。
   - **通知更新節流（Throttling）**：前景服務通知進度條更新採節流策略（**每 $500\text{ ms}$ 最多更新一次**，且於「任務開始」、「最後一張完成」、「取消/中斷」等終態事件強制立即刷新），避免高頻更新導致 Binder 壅塞或觸發 Android 系統通知限流。
   - **Deep Link 跳轉**：系統通知設定 `PendingIntent` Deep Link，點擊通知後直接開啟 APP 並切換至「任務進度」頁籤。
2. **全域單佇列防搶佔鎖定（Single-Queue Lock）**：
   - `:core:batch` 維護全域原子鎖定狀態 `isQueueBusy: StateFlow<Boolean>`。
   - 若目前已有批次任務處於 `QUEUED` 或 `RUNNING` 狀態，使用者在「去浮水印」或「上浮水印」頁面再次點擊「開始批次處理」時，阻斷送出並彈出對話框：*「目前已有批次任務正在背景執行中，請等待當前佇列完成或至任務進度頁取消後再試。」*（提供「前往任務進度」快捷按鈕）。
3. **任務進度頁籤 UI 與歷史紀錄管理**：
   - **進行中任務卡**：顯示任務類型（去浮水印 / 上浮水印）、總體進度條（如 `34 / 80 張`）、已耗時、以及「取消剩餘任務」按鈕。
   - **取消行為**：點擊「取消剩餘任務」後，當前正在處理的那一張完成或安全中止後即停止佇列；**所有已標記 `COMPLETED` 的輸出檔案完整保留**，剩餘 `WAITING` 項目轉為 `CANCELLED`，並清理對應暫存檔。
   - **逐張狀態清單**：使用 `LazyColumn` 列出所有圖片縮圖、檔名、狀態標籤（`等待中`、`處理中`、`已完成`、`失敗`、`已取消`、`已中斷`）。
     - `已完成` 項目點擊可開啟 `BeforeAfterSlider` 檢視原圖與輸出圖對比。
     - `失敗` 項目直接顯示具體原因，任務結束後支援切換「僅顯示失敗項目」篩選清單。
   - **歷史紀錄留存與手動清理**：
     - 頁籤下方（或切換區塊）顯示**最近 10 筆已結束批次紀錄**（含完成、含錯誤完成、已取消、已中斷），點擊可展開檢視該批逐張結果與失敗清單。
     - 頁籤頂部操作列提供手動 **「清除已結束紀錄」** 按鈕（需二次確認），僅刪除已結束之歷史紀錄，**絕不影響或中斷正在執行中的任務**。

---

## 4. 核心演算法與影像管線規格（`:core:media`）

### 4.1 三態座標轉換引擎（Coordinate Mapper）

為確保螢幕觸控、模型推論與高解析度原圖輸出完全對齊，系統嚴格定義三種座標空間並由 `CoordinateMapper` 統一轉換：
1. **螢幕檢視座標（Screen Space）**：Compose Canvas 像素座標，受圖片 `ContentScale.Fit` 留白（Letterbox）與手勢縮放/平移矩陣影響。
2. **歸一化相對座標（Normalized Space）**：$(u, v) \in [0, 1] \times [0, 1]$，與解析度無關，用於跨降採樣圖與原圖傳遞、以及存入習性資料庫。
3. **原圖像素座標（Original Image Space）**：$(x, y) \in [0, W_{\text{orig}}] \times [0, H_{\text{orig}}]$，已套用 EXIF 方向校正後的正向像素座標。

### 4.2 局部裁切修補管線（Crop-and-Stitch + 羽化融合）與模型部署

#### A. 本地模型資產部署與解包
- 將量化後的輕量局部修補模型（如 FP16 / INT8 量化之 LaMa-Lite 或 MI-GAN ONNX/TFLite）內建於 `:feature:watermark-remove` 的 `src/main/assets/models/` 目錄中。
- 首次初始化推論引擎前，檢查 `context.filesDir/models/<model_version>/` 是否已存在有效模型檔（可搭配版本號或檔案大小檢核）；若不存在則自 `assets` 串流複製解包至 `filesDir`，再將實體檔案路徑交由 Native 推論引擎（ONNX Runtime / TFLite）載入，避免記憶體內整包複製造成的額外 Heap 開銷。

#### B. Crop-and-Stitch 與羽化貼回演算法
針對每張待去浮水印的原圖 $I_{\text{orig}}$（尺寸 $W \times H$）與合併後的遮罩區域：

1. **連通分群（ROI Grouping）**：
   將距離過近或重疊的多個遮罩框合併為一個或多個獨立 ROI（Region of Interest）外接矩形 $B_i = (x_1, y_1, x_2, y_2)$，避免重複推論。
2. **背景參考邊界外擴（Padding Expansion）**：
   針對每個 $B_i$（寬度 $w_b = x_2 - x_1$，高度 $h_b = y_2 - y_1$），外擴比例 $p \in [0.20, 0.30]$（預設 $p = 0.25$），並裁切於圖片邊界內：
   $$x_1' = \max\left(0,\ \lfloor x_1 - p \cdot w_b \rfloor\right), \quad x_2' = \min\left(W,\ \lceil x_2 + p \cdot w_b \rceil\right)$$
   $$y_1' = \max\left(0,\ \lfloor y_1 - p \cdot h_b \rfloor\right), \quad y_2' = \min\left(H,\ \lceil y_2 + p \cdot h_b \rceil\right)$$
   > **最小上下文保障**：若 $w_b$ 或 $h_b$ 極小（例如細小日期戳記），強制外擴至少 $32\text{ px}$，確保模型獲得足夠的背景紋理上下文。
3. **模型推論（Local Inpainting）**：
   - 從 $I_{\text{orig}}$ 裁切 ROI 區域 $I_{\text{crop}}$ 與對應二值遮罩 $M_{\text{crop}}$。
   - 依本地修補模型典型輸入尺寸（如 $512 \times 512$）縮放輸入並執行推論，取得修補結果 $\hat{I}_{\text{crop}}$ 後雙線性/雙立方插值還原回 $I_{\text{crop}}$ 原始像素尺寸。
4. **邊緣羽化貼回（Alpha Blending Feathering）**：
   - 嚴格僅覆蓋遮罩區域及其外緣 $r_{\text{feather}} \in [4, 8]\text{ px}$（預設 $6\text{ px}$）之過渡帶，**未選取區域 100% 保留原圖像素**。
   - 對二值遮罩 $M_{\text{crop}}$ 執行半徑 $r_{\text{feather}}$ 的高斯模糊或距離變換（Distance Transform），生成軟遮罩權重圖 $\alpha(x, y) \in [0, 1]$（遮罩內部為 $1$，遮罩外緣 $r_{\text{feather}}$ 像素內平滑衰減至 $0$）。
   - 逐像素融合貼回原圖對應位置：
     $$I_{\text{out}}(x, y) = \alpha(x, y) \cdot \hat{I}_{\text{crop}}(x, y) + \big(1 - \alpha(x, y)\big) \cdot I_{\text{orig}}(x, y)$$

### 4.3 純文字浮水印自適應縮放、排版與防爆演算法（`TextWatermarkRenderer`）

給定原圖尺寸 $(W, H)$、短邊 $L_{\text{short}} = \min(W, H)$、範本參數（短邊比例 $s$、邊距比例 $m$、旋轉角度 $\theta$、字型樣式 `fontStyle`、行距倍率 `lineSpacingMultiplier`、多行對齊 `textAlignment`）：

1. **初始字級與邊距計算**：
   $$F_{\text{init}} = L_{\text{short}} \times s$$
   $$M_{\text{px}} = L_{\text{short}} \times m$$
2. **字型設定與多行量測**：
   - 依據 `fontStyle` 設定對應 `Typeface`（如 `Typeface.SANS_SERIF` / `SERIF` / `MONOSPACE` 與 `BOLD` / `ITALIC` 組合）。
   - 將文字依 `\n` 拆分為多行，使用 `TextPaint`（字級 $F_{\text{init}}$，含描邊寬度補償）逐行量測寬度，取最大行寬作為文字區塊初始寬度 $W_{\text{text}}$。
3. **最大寬度防爆機制（80% Width Clamping）**：
   - 定義允許最大寬度 $W_{\max} = 0.80 \times W$。
   - 計算最終字級 $F_{\text{final}}$：
     $$F_{\text{final}} = \begin{cases} F_{\text{init}}, & \text{if } W_{\text{text}} \le W_{\max} \\ F_{\text{init}} \times \dfrac{W_{\max}}{W_{\text{text}}}, & \text{if } W_{\text{text}} > W_{\max} \end{cases}$$
   - 若觸發縮小，陰影半徑與描邊寬度同步依 $F_{\text{final}}$ 等比例重算，確保視覺比例一致。
4. **多行排版（`StaticLayout`）**：
   - 以最終寬度 $W_{\text{layout}} = \min(W_{\text{text}}', W_{\max})$ 建構 `StaticLayout.Builder`：
     - 套用 `setAlignment(...)` 對應 `textAlignment`（`ALIGN_NORMAL` 靠左、`ALIGN_CENTER` 置中、`ALIGN_OPPOSITE` 靠右）。
     - 套用 `setLineSpacing(0f, lineSpacingMultiplier)` 精準控制多行行距。
5. **九宮格錨點與旋轉邊界修正**：
   - 依據九宮格位置（左/中/右 $\times$ 上/中/下）與邊距 $M_{\text{px}}$ 計算 `StaticLayout` 區塊外框的定位錨點。
   - 當 $\theta \neq 0^\circ$ 時，以文字區塊幾何中心為旋轉軸心，並計算旋轉後外接包圍盒（AABB）是否超出安全邊界，必要時向圖片中心內縮偏移量，避免旋轉導致文字被截斷。
6. **分層繪製順序**：
   1. 繪製原圖（保留原解析度）。
   2. 若 `shadow_enabled = true`：套用 `setShadowLayer` 繪製微陰影層。
   3. 若 `stroke_enabled = true`：以 `Paint.Style.STROKE` + `Paint.Join.ROUND` 繪製外框描邊（避免銳角破圖）。
   4. 以 `Paint.Style.FILL` 繪製主文字層，並套用整體 `opacity`。

### 4.4 EXIF 處理與 MediaStore 安全輸出管線

1. **原圖解碼與方向校正**：
   - 讀取 `ExifInterface.TAG_ORIENTATION`，於載入 Bitmap 時透過矩陣旋轉為正向像素（Up-right）以利偵測、UI 顯示與文字繪製。
   - 寫出新檔時，將新檔之 `TAG_ORIENTATION` 明確寫為 `ORIENTATION_NORMAL (1)`（因像素已正向烘焙），避免相簿二次旋轉導致圖片歪斜；同時保留非敏感拍攝資訊（如拍攝時間 `TAG_DATETIME_ORIGINAL`、相機型號等）。
2. **隱私中繼資料清理**：
   - 預設**清除**所有 GPS 相關 EXIF 標籤（`TAG_GPS_LATITUDE`, `TAG_GPS_LONGITUDE`, `TAG_GPS_ALTITUDE`, `TAG_GPS_TIMESTAMP` 等）。
   - 於設定頁提供開關：「輸出時移除 GPS 位置資訊（預設開啟）」。
3. **原格式與解析度保留**：
   - 偵測原圖 MIME Type（`image/jpeg`, `image/png`, `image/webp`），輸出沿用相同格式（JPEG 預設高品質 `quality = 95`，PNG 為無損，WebP 依原圖設定；若遇 HEIC/AVIF 等特殊格式則安全降級為 `image/jpeg`）。
   - 輸出尺寸嚴格等於校正方向後的原圖解析度，不降採樣。
4. **MediaStore 寫入與防覆蓋命名規則**：
   - 寫入目標路徑：`Environment.DIRECTORY_PICTURES + "/<AppName>"`（透過 `MediaStore.Images.Media.RELATIVE_PATH` + `IS_PENDING = 1` 原子寫入，完成後置 `0`）。
   - 命名規則：
     - 去浮水印：`<原檔名>_clean.<副檔名>`
     - 上浮水印：`<原檔名>_wm.<副檔名>`
   - **同名防覆蓋**：寫入前查詢目標目錄，若同名檔案已存在，自動遞增序號：`<原檔名>_clean_1.<副檔名>`、`<原檔名>_clean_2.<副檔名>`……，絕對不覆蓋原圖或既有輸出檔。

---

## 5. 非功能需求與邊界條件清單

### 5.1 效能、記憶體安全與快取管理

| 面向 | 量化指標與防護策略 |
| :--- | :--- |
| **批次處理記憶體峰值** | 批次任務採 **嚴格串行處理（Concurrency = 1）**，同一時間記憶體中最多僅存在 1 張原尺寸 `Bitmap` 與 1 張 ROI Crop `Bitmap`。單張處理寫入完成後立即呼叫 `bitmap.recycle()`（或解除引用供 GC 回收）。 |
| **超大圖片防護** | 偵測與 UI 預覽一律使用 `inSampleSize` 降採樣（縮圖網格 $\le 320\text{ px}$、編輯器預覽 $\le 1920\text{ px}$）。批次輸出若遇極端高解析度圖片（如 $> 50\text{ MP}$），偵測可用 Heap 空間；若低於安全閾值，觸發可預期錯誤回報並跳過，避免 OOM Crash。 |
| **模型部署與生命週期** | 內建於 `assets/models/` 之量化模型首次解包至 `filesDir/models/` 後常駐磁碟避免重複解包；推論 `Interpreter` Session 採單例懶加載，整個批次期間複用，批次結束或閒置 60 秒後釋放 Native Heap。 |
| **推論硬體加速與降級** | 優先嘗試 NNAPI / GPU Delegate 加速，若裝置不支援或初始化異常，自動靜默降級至多執行緒 CPU（XNNPACK / 4 Threads），確保全機型相容。 |
| **暫存空間管理** | `cacheDir/batch_staging/` 於批次結束、取消或放棄編輯時立即刪除對應暫存目錄；App 啟動進行殭屍任務清理時，同步清除已無對應進行中任務之孤兒暫存資料夾，避免佔用裝置空間。 |

### 5.2 系統背景、權限與 Android 14/15 合規規範

- **Android 13+ 權限相容**：
  - 選圖優先採用免權限的系統 Photo Picker；寫入 `Pictures/<AppName>/` 使用 MediaStore API（Android 10+ 無需 `WRITE_EXTERNAL_STORAGE`）。
  - Android 13+ 執行批次前引導請求 `POST_NOTIFICATIONS` 權限以顯示 Foreground Service 進度通知（若使用者拒絕通知權限，任務仍須能正常執行，不可閃退）。
- **Android 14/15 前景服務（`mediaProcessing`）與逾時處理**：
  - 於 `AndroidManifest.xml` 明確宣告 `foregroundServiceType="mediaProcessing"`（API 35+，API 34 對應相容宣告 `dataSync`），並於通知層套用 $500\text{ ms}$ 節流與 Deep Link 跳轉至「任務進度」頁籤。
  - **強制實作 `Service.onTimeout(startId, fgsType)` 回呼**：當觸發 Android 15 `mediaProcessing` 執行時長上限（系統預設 6 小時配額）前收到逾時通知時，立即：
    1. 取消剩餘未處理的 Coroutine 迴圈。
    2. 將尚未完成的項目與該批次任務狀態更新為 `INTERRUPTED`。
    3. 保留所有已標記 `COMPLETED` 之輸出檔案，並清理剩餘暫存檔。
    4. 釋放 `SingleQueueLockManager` 全域互斥鎖、更新終態通知，並於系統限時內呼叫 `stopSelf()` 安全退出，避免觸發 `RemoteServiceException` 崩潰。

### 5.3 邊界條件與異常處理矩陣

| 編號 | 邊界場景 | 預期系統行為 |
| :--- | :--- | :--- |
| **EC-01** | **批次中含損毀檔案或無法解碼圖片** | 單張捕獲 `IOException` / `DecodeException`，標記該張為 `FAILED`（原因：「圖片檔案損毀或格式不支援」），**跳過並繼續**處理下一張，不中斷整批佇列。 |
| **EC-02** | **背景任務執行中，使用者再次點擊開始批次** | 檢查 `SingleQueueLockManager.isQueueBusy`，阻斷新任務建立並彈出提示對話框，引導使用者等待或前往「任務進度」頁。 |
| **EC-03** | **批次執行中點擊「取消剩餘任務」** | 標記佇列狀態為 `CANCELLING`，透過 Coroutine `Job.cancel()` 與 WorkManager `cancelWorkById()` 終止後續排程；已完成檔案保留於相簿，未執行項目狀態改為 `CANCELLED`，並清理暫存檔。 |
| **EC-04** | **塗抹/框選遮罩超過原圖面積 50%** | 即時顯示頂部輕量提醒（畫質可能受影響），不鎖死確認按鈕，使用者仍可強制執行。 |
| **EC-05** | **圖片未偵測到任何浮水印區塊** | 網格總覽預設標記為「未偵測到（預設略過/不修補）」，頂部摘要明確呈現「待修補 / 未偵測略過 / 低信心度」張數並支援一鍵篩選；使用者點擊送出時直接僅對有有效遮罩的圖片執行修補，**不彈出繁瑣確認框**。 |
| **EC-06** | **長字串多行浮水印 + 極窄直圖（如長截圖）** | 觸發 80% 最大寬度防爆機制，依最寬行等比例縮小字級並同步縮放行距、陰影與描邊；若字級縮至系統最小可讀底線（如 $8\text{ px}$），仍保證不超出畫布邊界且不引發崩潰。 |
| **EC-07** | **儲存空間不足（Disk Full）** | MediaStore 寫入拋出 `ENOSPC` / `IOException`，自動刪除 `IS_PENDING = 1` 的殘留空檔，標記失敗原因為「裝置儲存空間不足」，並於連續 2 張空間不足時主動終止剩餘任務以避免無效重試。 |
| **EC-08** | **App 在背景被系統殺死（Process Death）** | App 重啟時自動掃描資料庫，將殘留之 `RUNNING` / `QUEUED` 殭屍任務轉為 `INTERRUPTED`、釋放全域單佇列鎖並清理孤兒暫存檔；進度頁籤正確呈現中斷前已完成的輸出紀錄。 |
| **EC-09** | **Android 15 `mediaProcessing` 服務逾時** | 透過 `Service.onTimeout` 安全中止未處理項目、標記 `INTERRUPTED`、保留已完成檔案、釋放全域鎖並呼叫 `stopSelf()`。 |
| **EC-10** | **背景執行期間系統撤銷 Photo Picker 臨時 URI 權限** | 因選圖進入流程時已將來源檔暫存於 `cacheDir/batch_staging/`，背景 Worker 優先讀取暫存路徑，不受外部 URI 權限失效影響。 |

---

## 6. 建議的開發階段與工作項目拆解（WBS）

為降低多模組整合風險並確保 DRY 原則從第一天落實，劃分為 **6 個開發階段（Milestones）**：

### Milestone 1：專案骨架、多模組依賴與基礎設施
- **WBS 1.1**：建立 Gradle 多模組專案結構（`:app`, `:core:*`, `:feature:*`）與 Version Catalog（`libs.versions.toml`），配置模組依賴檢查規則。
- **WBS 1.2**：實作 `:core:common`（共用 Domain Models、`BatchConstants.MAX_BATCH_SIZE = 100`、`AppResult`、`WatermarkPreset` 含排版欄位及其驗證器、幾何座標結構）。
- **WBS 1.3**：實作 `:core:database`（Room Database、Entities、DAOs、預置預設範本 Callback、歷史紀錄 10 筆自動修剪與 Unit Tests）。
- **WBS 1.4**：搭建 `:app` 底部三頁籤導覽骨架、Deep Link 路由與 DI 容器設定。

### Milestone 2：共用影像與檔案引擎（`:core:media`）
- **WBS 2.1**：實作 `BatchStagingManager`（`cacheDir/batch_staging/` 暫存與自動清理）、`BitmapLoader`（安全降採樣、EXIF 方向校正）與 `CoordinateMapper`（Screen ↔ Normalized ↔ Image Pixel + Unit Tests）。
- **WBS 2.2**：實作 `MediaStoreSaver`（`Pictures/<AppName>/` 寫入、`_clean`/`_wm` 後綴、同名自動加序號、EXIF 保留與 GPS 清除）。
- **WBS 2.3**：實作 `CropAndStitchEngine`（ROI 分群、20%～30% 外擴裁切、4～8 px 羽化 Alpha Blending 貼回 + 像素還原精確度測試）。
- **WBS 2.4**：實作 `TextWatermarkRenderer`（九宮格定位、短邊縮放、80% 最大寬度防爆、字型/行距/多行對齊 `StaticLayout`、旋轉邊界修正、微陰影與外框描邊）。

### Milestone 3：共用 UI 元件庫（`:core:ui`）與批次核心引擎（`:core:batch`）
- **WBS 3.1**：實作 `:core:ui` 核心共用元件：`BeforeAfterSlider`（含雙指縮放同步）、`BatchThumbnailGrid`（含統計摘要列、狀態徽章與篩選列）、九宮格選擇器與通用對話框。
- **WBS 3.2**：實作 `:core:batch`：`SingleQueueLockManager`、批次狀態機（含 `INTERRUPTED`）、啟動期殭屍任務清理、`BatchProcessingWorker`（WorkManager + Foreground Service + 500ms 通知節流 + `Service.onTimeout`）、單張容錯跳過與取消機制。
- **WBS 3.3**：實作 `:feature:batch-progress` 任務進度頁籤 UI（含最近 10 筆歷史紀錄與手動清除已結束紀錄按鈕），串接 `:core:batch` 狀態流完成端到端佇列與取消測試。

### Milestone 4：純文字上浮水印功能（`:feature:watermark-add`）
- **WBS 4.1**：實作上浮水印編輯器 UI（即時預覽、九宮格、字型/行距/多行對齊、透明度/短邊比例/邊距/旋轉/陰影/描邊控制項）。
- **WBS 4.2**：串接 Room 實作範本（Presets）新增、編輯、套用與刪除流程。
- **WBS 4.3**：整合 Photo Picker（引用 `MAX_BATCH_SIZE`）、來源暫存、批次網格總覽、單張參數覆寫（`customConfig` 與「重設為跟隨全局」）及 `BatchProcessingWorker` 正式串接。

### Milestone 5：智慧去浮水印功能（`:feature:watermark-remove`）
- **WBS 5.1**：實作量化修補模型資產打包（`assets/models/`）與解包至 `filesDir` 機制，整合本地推論引擎並對接 `CropAndStitchEngine`。
- **WBS 5.2**：實作 Stage 1 `WatermarkCandidateDetector`（Google ML Kit On-device Text Recognition + 邊角/半透明視覺特徵 + NMS）與 Stage 2 `HabitLearningEngine`（頻率門檻 $\ge 3$、時間衰減、限定單張編輯器刪除才累加 `reject_count`、EMA 更新與重置習性）。
- **WBS 5.3**：實作混合遮罩編輯器（多矩形框增刪縮放 + 自由塗抹筆刷/橡皮擦 + 超過 50% 面積提醒）。
- **WBS 5.4**：整合批次偵測、網格統計摘要（「待修補 / 未偵測略過 / 低信心度」）、未偵測預設略過、單張放大微調、左右拉桿預覽對比與免繁瑣確認一鍵批次送出。

### Milestone 6：效能壓測、邊界驗收與上線整備
- **WBS 6.1**：執行 100 張高解析度混合格式圖片（含橫圖、直圖、長截圖、損毀假檔）壓力測試，利用 Android Studio Profiler 驗證無 OOM、無 Native Memory Leak 且暫存目錄正確回收。
- **WBS 6.2**：驗證所有邊界條件（EC-01 ~ EC-10）：單佇列防搶佔、中途取消、背景切換、Process Death 殭屍清理、Android 15 `onTimeout` 模擬與通知節流/Deep Link。
- **WBS 6.3**：DRY 與模組依賴最終靜態檢查，確認無跨模組循環依賴、無硬編碼常數與重複邏輯。