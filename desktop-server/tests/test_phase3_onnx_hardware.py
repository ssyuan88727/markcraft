"""Phase 3 tests: ONNX multi-hardware probing/fallback, mock ONNX inference, and /v1/health telemetry."""

from __future__ import annotations

import io
import time
import types
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import numpy as np
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.config import ServerConfig
from app.main import create_app
from app.services import hardware
from app.services.hardware import (
    PROVIDER_CPU,
    PROVIDER_CUDA,
    PROVIDER_DIRECTML,
    HardwareInfo,
    detect_hardware,
)
from app.services.image_ops import inpaint_watermark
from app.services.onnx_engine import OnnxInferenceEngine


@dataclass
class _FakeInputMeta:
    name: str
    shape: list[Any]


def _make_exif_rotated_jpeg(width: int = 120, height: int = 80, orientation: int = 6) -> bytes:
    """Create a JPEG with EXIF orientation tag (6 = 90 deg CW -> upright 80x120)."""
    arr = np.zeros((height, width, 3), dtype=np.uint8)
    arr[:, : width // 2] = (30, 80, 200)
    arr[:, width // 2 :] = (200, 180, 40)
    img = Image.fromarray(arr)
    exif = img.getexif()
    exif[0x0112] = orientation
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=95, exif=exif.tobytes())
    return buf.getvalue()


def _make_mask_png(width: int, height: int, box: tuple[int, int, int, int]) -> bytes:
    arr = np.zeros((height, width), dtype=np.uint8)
    x0, y0, x1, y1 = box
    arr[y0:y1, x0:x1] = 255
    buf = io.BytesIO()
    Image.fromarray(arr).save(buf, format="PNG")
    return buf.getvalue()


def test_hardware_and_onnx_provider_probing_and_cpu_fallback(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 1. Forced CUDA without physical NVIDIA GPU -> safely falls back to CPU with reason
    monkeypatch.setattr(hardware, "_get_ort_providers", lambda: [PROVIDER_CPU])
    monkeypatch.setattr(hardware, "_is_torch_cuda_available", lambda: False)
    monkeypatch.setattr(hardware, "_query_nvidia_cuda_info", lambda: (None, None, None))
    hw_forced_cuda = detect_hardware("cuda")
    assert hw_forced_cuda.backend == "cpu"
    assert hw_forced_cuda.active_provider == PROVIDER_CPU
    assert hw_forced_cuda.gpu_name is None
    assert hw_forced_cuda.vram_free_mb is None
    assert hw_forced_cuda.fallback_reason is not None

    # 2. Forced DirectML without non-virtual GPU -> safely falls back to CPU with reason
    monkeypatch.setattr(hardware, "_query_windows_gpu_via_cim", lambda: (None, None))
    hw_forced_dml = detect_hardware("directml")
    assert hw_forced_dml.backend == "cpu"
    assert hw_forced_dml.active_provider == PROVIDER_CPU
    assert hw_forced_dml.gpu_name is None
    assert hw_forced_dml.vram_free_mb is None
    assert hw_forced_dml.fallback_reason is not None

    # 3. Auto mode where CUDA init throws DLL/OOM error and DirectML throws error -> falls back to CPU
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="auto",
        enable_bluetooth_rfcomm=False,
        inpaint_model_path_override=str(tmp_path / "lama_fp32.onnx"),
    )
    cfg.ensure_directories()
    cfg.inpaint_model_path.write_bytes(b"fake-onnx-weights")

    attempted_providers: list[str] = []

    class _FallbackSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            provider = providers[0]
            attempted_providers.append(provider)
            if provider == PROVIDER_CUDA:
                raise RuntimeError("cublas64_12.dll missing")
            if provider == PROVIDER_DIRECTML:
                raise RuntimeError("DirectML device creation failed")
            self._providers = [PROVIDER_CPU]

        def get_providers(self) -> list[str]:
            return list(self._providers)

    fake_ort = types.SimpleNamespace(InferenceSession=_FallbackSession)
    hw_cuda = HardwareInfo(
        backend="cuda",
        gpu_name="NVIDIA GeForce RTX 4060 Ti",
        vram_free_mb=14000,
        vram_total_mb=16384,
        cpu_name="TestCPU",
        cpu_threads=8,
        available_providers=(PROVIDER_CUDA, PROVIDER_DIRECTML, PROVIDER_CPU),
        active_provider=PROVIDER_CUDA,
    )

    engine = OnnxInferenceEngine(config=cfg, hardware_info=hw_cuda, ort_module=fake_ort)
    rt = engine.get_runtime_status()

    assert attempted_providers == [PROVIDER_CUDA, PROVIDER_DIRECTML, PROVIDER_CPU]
    assert rt.backend == "cpu"
    assert rt.active_provider == PROVIDER_CPU
    assert rt.gpu_name is None
    assert rt.vram_free_mb is None
    assert rt.model_loaded is True
    assert rt.fallback_reason is not None
    assert "CPU:" in rt.device_summary

    # 4. Silent ONNX Runtime downgrade (requested CUDA, session actually bound to CPU)
    class _SilentDowngradeSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            self._providers = [PROVIDER_CPU]

        def get_providers(self) -> list[str]:
            return list(self._providers)

    engine_silent = OnnxInferenceEngine(
        config=cfg,
        hardware_info=hw_cuda,
        ort_module=types.SimpleNamespace(InferenceSession=_SilentDowngradeSession),
    )
    rt_silent = engine_silent.get_runtime_status()
    assert rt_silent.backend == "cpu"
    assert rt_silent.active_provider == PROVIDER_CPU
    assert rt_silent.gpu_name is None
    assert rt_silent.vram_free_mb is None
    assert rt_silent.fallback_reason is not None
    assert "silently downgraded" in rt_silent.fallback_reason


def test_missing_weights_and_mock_onnx_session_inference_preserves_exif_and_format(tmp_path: Path) -> None:
    # 1. Missing weights -> engine initializes cleanly without error and model_loaded is False
    cfg_no_weights = ServerConfig(base_dir=tmp_path / "no_weights", device_override="cpu", enable_bluetooth_rfcomm=False)
    cfg_no_weights.ensure_directories()
    hw_cpu = detect_hardware("cpu")
    engine_empty = OnnxInferenceEngine(config=cfg_no_weights, hardware_info=hw_cpu)
    assert engine_empty.model_loaded is False
    assert engine_empty.get_runtime_status().model_loaded is False

    # 2. Fake ONNX inpaint + detect sessions verifying tensor shapes, EXIF transpose, and untouched pixels
    cfg = ServerConfig(
        base_dir=tmp_path / "with_weights",
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        inpaint_model_path_override=str(tmp_path / "with_weights" / "lama_fp32.onnx"),
    )
    cfg.ensure_directories()
    cfg.inpaint_model_path.write_bytes(b"fake-lama-onnx")
    cfg.detect_model_path.write_bytes(b"fake-detect-onnx")

    recorded_inpaint_shapes: list[tuple[tuple[int, ...], tuple[int, ...]]] = []
    recorded_detect_shapes: list[tuple[int, ...]] = []

    class _MockSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            self._is_detect = Path(model_path).name == cfg.detect_model_path.name
            self._providers = list(providers)

        def get_providers(self) -> list[str]:
            return list(self._providers)

        def get_inputs(self) -> list[_FakeInputMeta]:
            if self._is_detect:
                return [_FakeInputMeta(name="images", shape=[1, 3, 256, 256])]
            return [
                _FakeInputMeta(name="image", shape=[1, 3, "H", "W"]),
                _FakeInputMeta(name="mask", shape=[1, 1, "H", "W"]),
            ]

        def run(self, output_names: Any, feed_dict: dict[str, np.ndarray]) -> list[np.ndarray]:
            if self._is_detect:
                tensor = feed_dict["images"]
                recorded_detect_shapes.append(tuple(tensor.shape))
                # Return normalized [N, 5] box: x1, y1, x2, y2, score
                return [np.array([[0.70, 0.80, 0.95, 0.95, 0.91]], dtype=np.float32)]

            img_t = feed_dict["image"]
            mask_t = feed_dict["mask"]
            recorded_inpaint_shapes.append((tuple(img_t.shape), tuple(mask_t.shape)))
            # Paint masked region solid green [0, 1, 0] in NCHW [0..1]
            out = img_t.copy()
            out[:, 0, :, :] = np.where(mask_t[:, 0] > 0.5, 0.0, out[:, 0, :, :])
            out[:, 1, :, :] = np.where(mask_t[:, 0] > 0.5, 1.0, out[:, 1, :, :])
            out[:, 2, :, :] = np.where(mask_t[:, 0] > 0.5, 0.0, out[:, 2, :, :])
            return [out]

    engine = OnnxInferenceEngine(
        config=cfg,
        hardware_info=hw_cpu,
        ort_module=types.SimpleNamespace(InferenceSession=_MockSession),
    )
    assert engine.has_inpaint_model is True
    assert engine.has_detect_model is True
    assert engine.model_loaded is True

    # EXIF-rotated JPEG (120x80 stored -> 80x120 upright)
    src_path = tmp_path / "rotated.jpg"
    src_path.write_bytes(_make_exif_rotated_jpeg(120, 80, orientation=6))
    mask_path = tmp_path / "mask.png"
    mask_path.write_bytes(_make_mask_png(80, 120, box=(25, 45, 50, 70)))
    out_path = tmp_path / "out.jpg"

    inpaint_watermark(src_path, mask_path, out_path, engine=engine)

    # Verify ONNX inpaint was invoked with NCHW float32 padded to multiple of 8
    assert len(recorded_inpaint_shapes) == 1
    img_shape, mask_shape = recorded_inpaint_shapes[0]
    assert img_shape[0] == 1 and img_shape[1] == 3
    assert mask_shape == (1, 1, img_shape[2], img_shape[3])
    assert img_shape[2] % 8 == 0 and img_shape[3] % 8 == 0

    with Image.open(out_path) as out_img:
        assert out_img.format == "JPEG"
        assert out_img.size == (80, 120)
        out_arr = np.array(out_img.convert("RGB"))
        # Inside mask should be strongly green from our mock ONNX model
        center_px = out_arr[55, 35]
        assert int(center_px[1]) > 200 and int(center_px[0]) < 40
        # Top-left corner far outside mask remains untouched blue-ish (30, 80, 200)
        corner_px = out_arr[2, 2]
        assert int(corner_px[2]) > 170 and int(corner_px[0]) < 60

    # Verify ONNX detect via FastAPI /v1/detect
    app = create_app(cfg)
    app.state.inference_engine = engine
    with TestClient(app) as client:
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        det_resp = client.post(
            "/v1/detect",
            headers={"Authorization": f"Bearer {token}"},
            files={"image": ("rotated.jpg", _make_exif_rotated_jpeg(), "image/jpeg")},
        )
        assert det_resp.status_code == 200
        cands = det_resp.json()["candidates"]
        assert len(cands) == 1
        assert cands[0]["label"] == "HYBRID"
        assert cands[0]["score"] == pytest.approx(0.91, abs=1e-3)
        assert recorded_detect_shapes == [(1, 3, 256, 256)]


def test_health_endpoint_reports_android_and_provider_fields_and_queue_length(tmp_path: Path) -> None:
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="cpu",
        server_name="MarkCraft-Phase3-Test",
        enable_bluetooth_rfcomm=False,
    )
    app = create_app(cfg)

    with TestClient(app) as client:
        # Initial /v1/health check
        health = client.get("/v1/health")
        assert health.status_code == 200
        body = health.json()

        # Android sealed contract fields
        assert body["status"] == "ok"
        assert isinstance(body["server_id"], str) and body["server_id"]
        assert body["server_name"] == "MarkCraft-Phase3-Test"
        assert body["gpu_name"] is None
        assert body["vram_free_mb"] is None
        assert body["queue_length"] == 0

        # Phase 3/4 runtime telemetry fields (missing big-lama.pt reports clear fallback_reason & model_loaded=False)
        assert body["backend"] == "cpu"
        assert body["active_provider"] == PROVIDER_CPU
        assert "CPU:" in body["device_summary"]
        assert body["fallback_reason"] is not None
        assert "big-lama.pt" in body["fallback_reason"]
        assert body["model_loaded"] is False

        # Pair and create a pending job -> queue_length must reflect pending job
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        # Unstarted job is NOT counted in lightweight queue_length (R1-L2)
        job_id = client.post(
            "/v1/jobs",
            headers=headers,
            json={"mode": "ADD", "total_items": 1, "save_backup_on_server": False},
        ).json()["job_id"]
        assert client.get("/v1/health").json()["queue_length"] == 0

        # Upload item and mark started in queue -> queue_length reflects started job
        client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "q1"},
            files={"image": ("a.jpg", _make_exif_rotated_jpeg(32, 32, orientation=1), "image/jpeg")},
        )
        with app.state.gpu_queue._lock:
            app.state.gpu_queue._jobs[job_id].started = True
        assert client.get("/v1/health").json()["queue_length"] == 1

        # Cancel job -> queue_length returns to 0
        cancel_resp = client.post(f"/v1/jobs/{job_id}/cancel", headers=headers)
        assert cancel_resp.status_code == 200
        assert client.get("/v1/health").json()["queue_length"] == 0


def test_single_item_onnx_failure_does_not_wedge_serial_queue(tmp_path: Path) -> None:
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    app = create_app(cfg)

    call_count = 0

    class _FlakyEngine:
        has_inpaint_model = True
        has_detect_model = False

        def run_inpaint(self, crop_bgr: np.ndarray, crop_mask: np.ndarray) -> np.ndarray:
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                raise RuntimeError("Simulated ONNX OOM on item 1")
            return crop_bgr.copy()

        def get_runtime_status(self) -> Any:
            return app.state.inference_engine.get_runtime_status()

        def close(self) -> None:
            pass

    app.state.gpu_queue._inference_engine = _FlakyEngine()  # type: ignore[assignment]

    with TestClient(app) as client:
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        job_id = client.post(
            "/v1/jobs",
            headers=headers,
            json={"mode": "REMOVE", "total_items": 2, "save_backup_on_server": False},
        ).json()["job_id"]

        img_bytes = _make_exif_rotated_jpeg(64, 64, orientation=1)
        mask_bytes = _make_mask_png(64, 64, box=(10, 10, 30, 30))

        for cid in ("item_1", "item_2"):
            up = client.post(
                f"/v1/jobs/{job_id}/items",
                headers=headers,
                data={"client_item_id": cid},
                files={
                    "image": (f"{cid}.jpg", img_bytes, "image/jpeg"),
                    "mask": ("mask.png", mask_bytes, "image/png"),
                },
            )
            assert up.status_code == 200

        assert client.post(f"/v1/jobs/{job_id}/start", headers=headers).status_code == 200

        deadline = time.time() + 5.0
        status_body: dict[str, Any] = {}
        while time.time() < deadline:
            status_body = client.get(f"/v1/jobs/{job_id}", headers=headers).json()
            if status_body["status"] in ("COMPLETED", "FAILED", "CANCELLED"):
                break
            time.sleep(0.05)

        assert status_body["status"] == "COMPLETED"
        assert status_body["completed_count"] == 1
        assert status_body["failed_count"] == 1
        item_map = {item["client_item_id"]: item for item in status_body["items"]}
        assert item_map["item_1"]["status"] == "FAILED"
        assert item_map["item_1"]["error_message"] == "影像處理失敗，請檢視桌機伺服器日誌"
        assert "OOM" not in (item_map["item_1"]["error_message"] or "")
        assert item_map["item_2"]["status"] == "COMPLETED"
