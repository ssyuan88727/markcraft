# MarkCraft Desktop Server

Windows 桌機端高速運算服務（FastAPI v1 + PyTorch `big-lama.pt` 去浮水印 + 藍牙 RFCOMM 輔助配對）。

## 1. 模型權重放置位置

- **去浮水印主模型（PyTorch TorchScript）**：
  - 預設路徑：`desktop-server/models/weights/big-lama.pt`
  - 相容 fallback 路徑：`desktop-server/weights/big-lama.pt`、`desktop-server/models/big-lama.pt`
  - 可透過環境變數 `MARKCRAFT_INPAINT_MODEL_PATH`（或 `MARKCRAFT_LAMA_MODEL_PATH`）覆寫路徑。
  - 若權重檔不存在，伺服器仍可正常啟動，`/v1/health` 會回報 `model_loaded: false` 與明確的 `fallback_reason`，去浮水印自動退回內建 OpenCV Telea 保底。
- **浮水印偵測模型（選用 ONNX）**：
  - 預設路徑：`desktop-server/models/weights/watermark_detect.onnx`（無權重時自動走內建 Canny 邊緣偵測）。
- `.pt` / `.pth` / `.onnx` 與 `models/weights/` 皆已由 `.gitignore` 排除，不會提交進 Git。

## 2. 安裝相依套件

- **NVIDIA CUDA 桌機（推薦，如 RTX 4060 Ti）**：
  ```powershell
  pip install torch --index-url https://download.pytorch.org/whl/cu124
  pip install -r requirements-cuda.txt
  ```
- **AMD / Intel / 純 CPU 桌機**：
  ```powershell
  pip install -r requirements-cpu.txt
  # 或若需 DirectML 加速 ONNX 偵測：
  pip install -r requirements-directml.txt
  ```

## 3. 啟動與環境變數

```powershell
# 啟動服務（預設監聽 0.0.0.0:8765）
python -m app.main
```

- `MARKCRAFT_DEVICE`：`auto`（預設，優先 CUDA，無 CUDA 自動降級 CPU）、`cuda`、`directml`、`cpu`
- `MARKCRAFT_PORT`：預設 `8765`
- `MARKCRAFT_INPAINT_MODEL_PATH`：自訂 `big-lama.pt` 路徑

## 4. `/v1/health` 狀態欄位

- 成功載入 `big-lama.pt`（CUDA）：`backend: "cuda"`、`active_provider: "PyTorchCUDA"`、`model_loaded: true`、`fallback_reason: null`
- 成功載入 `big-lama.pt`（CPU）：`backend: "cpu"`、`active_provider: "PyTorchCPU"`、`model_loaded: true`、`gpu_name: null`、`vram_free_mb: null`
- 未放置權重或載入失敗：`backend: "cpu"`、`model_loaded: false`、`fallback_reason: "Inpaint weights (big-lama.pt) not found; ..."`
