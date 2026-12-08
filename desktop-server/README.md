# MarkCraft Desktop Server

Windows 桌機端高速運算服務（FastAPI `/v1` + PyTorch `big-lama.pt` 去浮水印 + Windows 藍牙 RFCOMM SDP 輔助配對）。

---

## 1. 環境安裝

建議使用 Python 3.10～3.13 建立獨立虛擬環境（`desktop-server/.venv`）：

```powershell
cd desktop-server
python -m venv .venv
.\.venv\Scripts\Activate.ps1
```

依桌機硬體選擇對應相依清單（三選一，勿混裝不同 `onnxruntime*` 套件）：

- **NVIDIA CUDA 桌機（推薦，例如 RTX 4060 Ti）**：
  ```powershell
  pip install torch --index-url https://download.pytorch.org/whl/cu124
  pip install -r requirements-cuda.txt
  ```
- **AMD / Intel / 純 CPU 桌機（PyTorch CPU 推論 `big-lama.pt`）**：
  ```powershell
  pip install -r requirements-cpu.txt
  ```
- **AMD / Intel Windows GPU（ONNX 偵測走 DirectML，去浮水印走 PyTorch CPU）**：
  ```powershell
  pip install -r requirements-directml.txt
  ```
- 僅安裝核心伺服器與測試相依（無 AI 推論套件，自動走 OpenCV 保底）：
  ```powershell
  pip install -r requirements-base.txt
  ```

---

## 2. 模型權重放置路徑

- **去浮水印主模型（PyTorch TorchScript `big-lama.pt`）**：
  - 預設路徑：`desktop-server/models/weights/big-lama.pt`
  - 相容 fallback 路徑：`desktop-server/weights/big-lama.pt`、`desktop-server/models/big-lama.pt`
  - 可透過環境變數 `MARKCRAFT_INPAINT_MODEL_PATH`（或 `MARKCRAFT_LAMA_MODEL_PATH`）覆寫路徑。
  - 若權重檔不存在，伺服器仍可穩定啟動，`/v1/health` 會回報 `model_loaded: false` 與脫敏 `fallback_reason`，去浮水印自動退回內建 OpenCV Telea 保底。
- **浮水印偵測模型（選用 ONNX）**：
  - 預設路徑：`desktop-server/models/weights/watermark_detect.onnx`（無權重時自動走內建 Canny 邊緣偵測）。
- `.pt`、`.pth`、`.onnx`、`models/weights/`、`.venv/`、`data/`、`backups/`、`logs/`、`build/`、`dist/` 與 `__pycache__/` 均已加入 `.gitignore`，不會被提交進 Git。

---

## 3. 啟動服務：桌面 GUI（推薦）與 CLI 模式

### 3.1 桌面 GUI 控制介面（含系統匣與每日日誌）

```powershell
cd desktop-server
.\.venv\Scripts\python.exe desktop_gui.py
```

亦可使用模組方式啟動並搭配命令列參數：

```powershell
# 啟動 GUI 並自動啟動 Server
.\.venv\Scripts\python.exe desktop_gui.py --autostart

# 開機背景常駐推薦：啟動後自動啟動 Server 並直接隱藏至系統匣
.\.venv\Scripts\python.exe desktop_gui.py --autostart --minimized

# 覆寫監聽位址、埠號或推論裝置
.\.venv\Scripts\python.exe -m app.gui --autostart --host 0.0.0.0 --port 8765 --device auto
```

- **GUI 功能**：
  - 提供「啟動 Server（Start）」與「關閉 Server（Stop）」按鈕，透過 `uvicorn.Server.should_exit = True` 優雅關閉背景執行緒，完整釋放埠號與模型記憶體。
  - 即時顯示 Server 狀態（`Stopped` / `Starting...` / `Running` / `Stopping...` / `Error`）、監聽位址、區域網路 IP、推論後端（`backend` / `active_provider`）與 `model_loaded` 狀態。
  - 內嵌唯讀即時 Log 視窗，附「清除畫面」與「開啟 Log 資料夾」按鈕。
- **系統匣（System Tray）操作**：
  - 點擊視窗 **最小化** 或右上角 **關閉（X）** 按鈕時，視窗會隱藏至 Windows 右下角系統匣通知區域（不佔用工作列），背景 FastAPI Server 持續服務不中斷。
  - **左鍵雙擊系統匣圖示**：恢復並置頂顯示主視窗。
  - **右鍵選單**：提供「顯示主視窗」、「啟動 / 關閉 Server」、「開啟日誌資料夾」、「完全結束程式（先優雅停止 Server 再退出）」。
  - 系統匣圖示右下角狀態燈號會隨狀態切換：綠燈（Running）、灰燈（Stopped）、黃燈（Starting/Stopping）、紅燈（Error）。

### 3.2 Headless CLI 啟動（原指令完整保留）

```powershell
cd desktop-server
$env:MARKCRAFT_DEVICE = "auto"
.\.venv\Scripts\python.exe -m uvicorn app.main:create_app --factory --host 0.0.0.0 --port 8765
```

- **`MARKCRAFT_DEVICE` 行為**：
  - `auto`（預設）：優先偵測 `torch.cuda.is_available()` 載入 `PyTorchCUDA`；若為 AMD／Intel／無 CUDA 環境則自動平滑降級至 `PyTorchCPU`，絕不報錯中斷。
  - `cuda`：強制優先 CUDA，若初始化或執行期發生錯誤（如缺少 DLL 或 OOM）自動降級 `PyTorchCPU` 並記錄脫敏 `fallback_reason`。
  - `directml`：ONNX 偵測走 DirectML，PyTorch `big-lama.pt` 使用 `PyTorchCPU`。
  - `cpu`：全程使用 CPU 推論（`PyTorchCPU` / `CPUExecutionProvider`）。
- 區域網聯調請確認 Windows 防火牆放行 TCP Port `8765`，並與手機連接至同一 Wi-Fi 網段。

---

## 4. 每日獨立日誌（Daily Log Rotation）

- 存放路徑：`desktop-server/logs/server_YYYY-MM-DD.log`（UTF-8 編碼；PyInstaller 打包執行時位於 `.exe` 同層的 `logs/` 資料夾）。
- 採用 Python 標準庫 `logging.handlers.TimedRotatingFileHandler` 跨午夜自動切換至當天日期檔案（預設保留最近 30 天）。
- 統一整合 `uvicorn.access`、`uvicorn.error`、FastAPI 應用日誌、模型權重載入／降級原因，以及主執行緒與背景執行緒的未捕捉例外（`sys.excepthook` / `threading.excepthook`）。

---

## 5. PyInstaller 無黑框打包與 Windows 開機自啟

### 5.1 使用 PyInstaller 打包為無黑框 `.exe`（`--onedir --noconsole`）

```powershell
cd desktop-server
.\.venv\Scripts\pip.exe install pyinstaller

# 方式一（推薦）：使用內建 .spec 設定檔
.\.venv\Scripts\pyinstaller.exe --noconfirm .\markcraft_desktop_server.spec

# 方式二：直接執行 PyInstaller 指令
.\.venv\Scripts\pyinstaller.exe --noconfirm --onedir --noconsole --name markcraft-desktop-server `
  --hidden-import pystray._win32 `
  --hidden-import uvicorn.logging `
  --hidden-import uvicorn.loops.auto `
  --hidden-import uvicorn.protocols.http.auto `
  --hidden-import uvicorn.protocols.websockets.auto `
  --hidden-import uvicorn.lifespan.on `
  --collect-submodules app `
  --collect-submodules pystray `
  desktop_gui.py
```

- 打包產出位於 `desktop-server/dist/markcraft-desktop-server/markcraft-desktop-server.exe`。
- 程式在打包模式（`sys.frozen`）下會自動以 `.exe` 所在目錄為根目錄（而非 `_MEIPASS` 暫存目錄），請將模型權重放置於：
  - `dist/markcraft-desktop-server/models/weights/big-lama.pt`
- 日誌、配對狀態與備份會自動建立於 `.exe` 同層的 `logs/`、`data/`、`backups/` 資料夾。

### 5.2 設定 Windows 開機自動啟動

- **方式 A（啟動資料夾捷徑，最簡單）**：
  1. 按 `Win + R` 輸入 `shell:startup` 開啟啟動資料夾。
  2. 為 `markcraft-desktop-server.exe` 建立捷徑並貼入該資料夾。
  3. 右鍵捷徑 →「內容」→ 在「目標（Target）」尾端加上 `--autostart --minimized`，例如：
     `"D:\Porjects\markcraft\desktop-server\dist\markcraft-desktop-server\markcraft-desktop-server.exe" --autostart --minimized`
- **方式 B（工作排程器 Task Scheduler）**：
  1. 開啟「工作排程器」→ 建立工作 → 觸發程序選擇「登入時」。
  2. 動作選擇「啟動程式」，程式指向 `markcraft-desktop-server.exe`（或 `.venv\Scripts\pythonw.exe`），引數填入 `--autostart --minimized`（若用 `pythonw.exe` 則填 `desktop_gui.py --autostart --minimized` 並設定「開始位置」為 `desktop-server` 目錄）。

---

## 6. `GET /v1/health` 驗證範例

```powershell
Invoke-RestMethod http://127.0.0.1:8765/v1/health | ConvertTo-Json
```

範例回應（於無 CUDA 筆電成功載入 `big-lama.pt`）：

```json
{
  "status": "ok",
  "server_id": "srv_08b493da10",
  "server_name": "LAPTOP-GLPTN9BH",
  "gpu_name": null,
  "vram_free_mb": null,
  "queue_length": 0,
  "backend": "cpu",
  "active_provider": "PyTorchCPU",
  "device_summary": "CPU: AMD64 Family 26 Model 36 Stepping 0, AuthenticAMD (24 threads)",
  "fallback_reason": null,
  "model_loaded": true
}
```

- **CUDA 載入成功**：`backend: "cuda"`、`active_provider: "PyTorchCUDA"`、`model_loaded: true`、`fallback_reason: null`、`gpu_name` 與即時 `vram_free_mb`。
- **CPU 載入成功**：`backend: "cpu"`、`active_provider: "PyTorchCPU"`、`model_loaded: true`、`gpu_name: null`、`vram_free_mb: null`。
- **缺少權重或載入失敗**：`backend: "cpu"`、`active_provider: "CPUExecutionProvider"`、`model_loaded: false`、`fallback_reason: "Inpaint weights (big-lama.pt) not found; using built-in OpenCV CPU fallback"`。

---

## 7. 執行單元與整合測試

```powershell
cd desktop-server
.\.venv\Scripts\pytest.exe -v
```
- 涵蓋 API v1 契約、SHA-256 Token 與 IP 鎖定、藍牙 RFCOMM／Windows SDP、壓縮炸彈與上傳大小上限、串行佇列競態與 TTL 回收、PyTorch `big-lama.pt` 載入與降級，以及桌面 GUI／系統匣／每日輪替日誌／PyInstaller 路徑解析等共 **38 項**測試。
