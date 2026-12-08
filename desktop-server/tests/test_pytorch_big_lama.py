"""Tests for PyTorch big-lama.pt inpainting engine, device fallback, and /v1/health telemetry."""

from __future__ import annotations

import io
import time
import types
from contextlib import nullcontext
from pathlib import Path
from typing import Any

import numpy as np
from fastapi.testclient import TestClient
from PIL import Image

from app.config import DEFAULT_INPAINT_MODEL_FILENAME, ServerConfig
from app.main import create_app
from app.services.hardware import (
    PROVIDER_CPU,
    PROVIDER_PYTORCH_CPU,
    PROVIDER_PYTORCH_CUDA,
    HardwareInfo,
    detect_hardware,
)
from app.services.image_ops import inpaint_watermark
from app.services.onnx_engine import InferenceEngine


class _FakeTensor:
    """Minimal tensor double implementing the PyTorch methods used by `_execute_lama_torch`."""

    def __init__(self, arr: np.ndarray, device: str = "cpu") -> None:
        self._arr = np.asarray(arr, dtype=np.float32)
        self.device = device

    @property
    def shape(self) -> tuple[int, ...]:
        return self._arr.shape

    def to(self, device: str) -> "_FakeTensor":
        return _FakeTensor(self._arr.copy(), device=str(device))

    def detach(self) -> "_FakeTensor":
        return self

    def float(self) -> "_FakeTensor":
        return self

    def cpu(self) -> "_FakeTensor":
        return _FakeTensor(self._arr.copy(), device="cpu")

    def numpy(self) -> np.ndarray:
        return self._arr.copy()


def _make_fake_torch(
    *,
    cuda_available: bool = False,
    fail_cuda_load: bool = False,
    fail_cuda_run_once: bool = False,
    use_torch_load_fallback: bool = False,
) -> tuple[Any, dict[str, Any]]:
    state: dict[str, Any] = {
        "jit_loads": [],
        "torch_loads": [],
        "eval_called": 0,
        "no_grad_entered": 0,
        "run_shapes": [],
        "run_devices": [],
        "cuda_fail_triggered": False,
    }

    class _NoGradCtx:
        def __enter__(self):
            state["no_grad_entered"] += 1
            return self

        def __exit__(self, *args):
            return False

    class _FakeLaMaModule:
        def __init__(self, device: str) -> None:
            self.device = device

        def eval(self) -> "_FakeLaMaModule":
            state["eval_called"] += 1
            return self

        def to(self, device: str) -> "_FakeLaMaModule":
            self.device = str(device)
            return self

        def __call__(self, img_t: _FakeTensor, mask_t: _FakeTensor) -> _FakeTensor:
            state["run_shapes"].append((img_t.shape, mask_t.shape))
            state["run_devices"].append(img_t.device)
            if fail_cuda_run_once and img_t.device == "cuda" and not state["cuda_fail_triggered"]:
                state["cuda_fail_triggered"] = True
                raise RuntimeError("CUDA out of memory during big-lama forward pass")
            # Paint masked pixels bright green [0, 1, 0] in NCHW [0..1]
            out = img_t.numpy().copy()
            m = mask_t.numpy()[:, 0] > 0.5
            out[:, 0, :, :] = np.where(m, 0.0, out[:, 0, :, :])
            out[:, 1, :, :] = np.where(m, 1.0, out[:, 1, :, :])
            out[:, 2, :, :] = np.where(m, 0.0, out[:, 2, :, :])
            return _FakeTensor(out, device=img_t.device)

    def _jit_load(path: str, map_location: str = "cpu") -> _FakeLaMaModule:
        state["jit_loads"].append((path, map_location))
        if use_torch_load_fallback:
            raise RuntimeError("Not a TorchScript archive")
        if fail_cuda_load and map_location == "cuda":
            raise RuntimeError(r"CUDA init error in C:\secret\cuda_driver.dll")
        return _FakeLaMaModule(map_location)

    def _torch_load(path: str, map_location: str = "cpu", weights_only: bool = False) -> _FakeLaMaModule:
        state["torch_loads"].append((path, map_location))
        if fail_cuda_load and map_location == "cuda":
            raise RuntimeError("CUDA load failed")
        return _FakeLaMaModule(map_location)

    fake_torch = types.SimpleNamespace(
        cuda=types.SimpleNamespace(
            is_available=lambda: cuda_available,
            empty_cache=lambda: None,
        ),
        jit=types.SimpleNamespace(load=_jit_load),
        load=_torch_load,
        from_numpy=lambda arr: _FakeTensor(arr, device="cpu"),
        no_grad=lambda: _NoGradCtx(),
        amp=types.SimpleNamespace(autocast=lambda **kw: nullcontext()),
        float16="float16",
    )
    return fake_torch, state


def test_big_lama_default_and_fallback_weight_path_resolution(tmp_path: Path) -> None:
    assert DEFAULT_INPAINT_MODEL_FILENAME == "big-lama.pt"

    # 1. Default path is models/weights/big-lama.pt
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    assert cfg.inpaint_model_path == tmp_path / "models" / "weights" / "big-lama.pt"

    # 2. Compatibility fallback path: desktop-server/weights/big-lama.pt
    fallback_weights = tmp_path / "weights" / "big-lama.pt"
    fallback_weights.parent.mkdir(parents=True, exist_ok=True)
    fallback_weights.write_bytes(b"pt-fallback")
    assert cfg.inpaint_model_path == fallback_weights

    # 3. Primary path takes precedence once placed in models/weights/big-lama.pt
    primary_weights = tmp_path / "models" / "weights" / "big-lama.pt"
    primary_weights.parent.mkdir(parents=True, exist_ok=True)
    primary_weights.write_bytes(b"pt-primary")
    assert cfg.inpaint_model_path == primary_weights

    # 4. Explicit override takes highest precedence
    custom = tmp_path / "custom_lama.pt"
    cfg_override = ServerConfig(
        base_dir=tmp_path,
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        inpaint_model_path_override=str(custom),
    )
    assert cfg_override.inpaint_model_path == custom


def test_pytorch_big_lama_cuda_load_inference_and_health_status(tmp_path: Path) -> None:
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="auto",
        enable_bluetooth_rfcomm=False,
        max_onnx_dynamic_side=128,
    )
    cfg.ensure_directories()
    cfg.inpaint_model_path.write_bytes(b"fake-torchscript-big-lama")

    fake_torch, state = _make_fake_torch(cuda_available=True)
    hw_cuda = HardwareInfo(
        backend="cuda",
        gpu_name="NVIDIA GeForce RTX 4060 Ti",
        vram_free_mb=13500,
        vram_total_mb=16384,
        cpu_name="TestCPU",
        cpu_threads=8,
        available_providers=(),
        active_provider=PROVIDER_PYTORCH_CUDA,
    )

    engine = InferenceEngine(config=cfg, hardware_info=hw_cuda, torch_module=fake_torch)
    rt = engine.get_runtime_status()
    assert rt.model_loaded is True
    assert rt.backend == "cuda"
    assert rt.active_provider == PROVIDER_PYTORCH_CUDA
    assert rt.gpu_name == "NVIDIA GeForce RTX 4060 Ti"
    assert rt.fallback_reason is None
    assert state["eval_called"] == 1
    assert state["jit_loads"][0][1] == "cuda"

    # Run inpaint via image_ops with EXIF-rotated JPEG (110x74 -> upright 74x110, non-multiple of 8)
    src = tmp_path / "exif_rot.jpg"
    raw_arr = np.full((74, 110, 3), (30, 80, 200), dtype=np.uint8)
    img = Image.fromarray(raw_arr)
    exif = img.getexif()
    exif[0x0112] = 6
    img.save(src, format="JPEG", quality=95, exif=exif.tobytes())

    mask = tmp_path / "mask.png"
    m_arr = np.zeros((110, 74), dtype=np.uint8)
    m_arr[40:65, 25:50] = 255
    Image.fromarray(m_arr).save(mask, format="PNG")

    out = tmp_path / "cleaned.jpg"
    inpaint_watermark(src, mask, out, engine=engine)

    assert state["no_grad_entered"] == 1
    assert state["run_devices"] == ["cuda"]
    img_shape, mask_shape = state["run_shapes"][0]
    assert img_shape[0] == 1 and img_shape[1] == 3
    assert img_shape[2] % 8 == 0 and img_shape[3] % 8 == 0
    assert mask_shape == (1, 1, img_shape[2], img_shape[3])

    with Image.open(out) as res:
        assert res.format == "JPEG"
        assert res.size == (74, 110)
        res_arr = np.array(res.convert("RGB"))
        # Inside mask painted green by fake big-lama
        assert int(res_arr[52, 37, 1]) > 200
        # Outside mask untouched blue-ish
        assert int(res_arr[3, 3, 2]) > 170


def test_pytorch_big_lama_cpu_fallback_and_runtime_cuda_downgrade(tmp_path: Path) -> None:
    cfg = ServerConfig(base_dir=tmp_path, device_override="auto", enable_bluetooth_rfcomm=False)
    cfg.ensure_directories()
    cfg.inpaint_model_path.write_bytes(b"fake-big-lama")

    # 1. Non-CUDA host (AMD/Intel/CPU) -> cleanly loads big-lama.pt on CPU without error
    fake_torch_cpu, state_cpu = _make_fake_torch(cuda_available=False, use_torch_load_fallback=True)
    engine_cpu = InferenceEngine(config=cfg, hardware_info=detect_hardware("cpu"), torch_module=fake_torch_cpu)
    rt_cpu = engine_cpu.get_runtime_status()
    assert rt_cpu.model_loaded is True
    assert rt_cpu.backend == "cpu"
    assert rt_cpu.active_provider == PROVIDER_PYTORCH_CPU
    assert rt_cpu.gpu_name is None
    assert rt_cpu.vram_free_mb is None
    assert rt_cpu.fallback_reason is None
    assert len(state_cpu["torch_loads"]) == 1

    # 2. CUDA load fails -> sanitized fallback_reason (no host paths) & falls back to PyTorchCPU
    fake_torch_fail, _ = _make_fake_torch(cuda_available=True, fail_cuda_load=True)
    engine_fb = InferenceEngine(config=cfg, hardware_info=detect_hardware("cpu"), torch_module=fake_torch_fail)
    rt_fb = engine_fb.get_runtime_status()
    assert rt_fb.model_loaded is True
    assert rt_fb.backend == "cpu"
    assert rt_fb.active_provider == PROVIDER_PYTORCH_CPU
    assert rt_fb.fallback_reason is not None
    assert "C:\\secret" not in rt_fb.fallback_reason

    # 3. Runtime CUDA forward failure -> auto-downgrades to PyTorchCPU and retries cleanly
    fake_torch_oom, state_oom = _make_fake_torch(cuda_available=True, fail_cuda_run_once=True)
    engine_oom = InferenceEngine(config=cfg, hardware_info=detect_hardware("cpu"), torch_module=fake_torch_oom)
    assert engine_oom.inpaint_provider == PROVIDER_PYTORCH_CUDA

    crop = np.full((40, 40, 3), 100, dtype=np.uint8)
    crop_mask = np.zeros((40, 40), dtype=np.uint8)
    crop_mask[10:20, 10:20] = 255
    restored = engine_oom.run_inpaint(crop, crop_mask)
    assert restored is not None
    assert restored.shape == (40, 40, 3)
    assert state_oom["run_devices"] == ["cuda", "cpu"]
    assert engine_oom.inpaint_provider == PROVIDER_PYTORCH_CPU


def test_missing_big_lama_health_and_end_to_end_remove_job_fallback(tmp_path: Path) -> None:
    cfg = ServerConfig(base_dir=tmp_path, device_override="auto", enable_bluetooth_rfcomm=False)
    app = create_app(cfg)

    with TestClient(app) as client:
        h = client.get("/v1/health").json()
        assert h["status"] == "ok"
        assert h["model_loaded"] is False
        assert h["active_provider"] == PROVIDER_CPU
        assert h["fallback_reason"] is not None
        assert "big-lama.pt" in h["fallback_reason"]
        assert str(tmp_path) not in h["fallback_reason"]

        # End-to-end REMOVE batch job still completes cleanly via OpenCV fallback
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        job_id = client.post(
            "/v1/jobs",
            headers=headers,
            json={"mode": "REMOVE", "total_items": 1, "save_backup_on_server": False},
        ).json()["job_id"]

        img_buf = io.BytesIO()
        Image.new("RGB", (64, 64), (50, 90, 150)).save(img_buf, format="PNG")
        mask_buf = io.BytesIO()
        m = np.zeros((64, 64), dtype=np.uint8)
        m[20:40, 20:40] = 255
        Image.fromarray(m).save(mask_buf, format="PNG")

        assert (
            client.post(
                f"/v1/jobs/{job_id}/items",
                headers=headers,
                data={"client_item_id": "rm1"},
                files={
                    "image": ("sample.png", img_buf.getvalue(), "image/png"),
                    "mask": ("mask.png", mask_buf.getvalue(), "image/png"),
                },
            ).status_code
            == 200
        )
        assert client.post(f"/v1/jobs/{job_id}/start", headers=headers, json={}).status_code == 200

        deadline = time.time() + 5.0
        st: dict[str, Any] = {}
        while time.time() < deadline:
            st = client.get(f"/v1/jobs/{job_id}", headers=headers).json()
            if st["status"] in ("COMPLETED", "FAILED", "CANCELLED"):
                break
            time.sleep(0.05)

        assert st["status"] == "COMPLETED"
        assert st["completed_count"] == 1
