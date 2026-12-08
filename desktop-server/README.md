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
- `.pt`、`.pth`、`.onnx`、`models/weights/`、`.venv/`、`data/`、`backups/` 與 `__pycache__/` 均已加入 `.gitignore`，不會被提交進 Git。

---

## 3. 啟動服務與裝置選擇（`MARKCRAFT_DEVICE`）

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

## 4. `GET /v1/health` 驗證範例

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

## 5. 執行單元與整合測試

```powershell
cd desktop-server
.\.venv\Scripts\pytest.exe -v
```
- 涵蓋 API v1 契約、SHA-256 Token 與 IP 鎖定、藍牙 RFCOMM／Windows SDP、壓縮炸彈與上傳大小上限、串行佇列競態與 TTL 回收、PyTorch `big-lama.pt` 載入與降級等共 **33 項**測試。
