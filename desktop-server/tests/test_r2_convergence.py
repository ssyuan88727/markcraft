"""Round-2 convergence tests: R1-M1..M5, R1-L1..L3, and R2-NEW-L1..L3."""

from __future__ import annotations

import io
import socket
import threading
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
from app.services.bluetooth_rfcomm import BluetoothRfcommPairingService
from app.services.hardware import PROVIDER_CPU, PROVIDER_CUDA, PROVIDER_DIRECTML, HardwareInfo, detect_hardware
from app.services.image_ops import inpaint_watermark, render_text_watermark
from app.services.onnx_engine import OnnxInferenceEngine
from app.services.storage import detect_image_extension, sanitize_filename_stem, validate_safe_identifier


@dataclass
class _FakeInputMeta:
    name: str
    shape: list[Any]


def _make_rgba_png(w: int = 48, h: int = 48) -> bytes:
    img = Image.new("RGBA", (w, h), (30, 100, 200, 255))
    # Top-left corner fully transparent
    for y in range(10):
        for x in range(10):
            img.putpixel((x, y), (0, 0, 0, 0))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _make_palette_transparent_png(w: int = 48, h: int = 48) -> bytes:
    img = Image.new("P", (w, h), 1)
    # Palette: index 0 = transparent black, index 1 = solid blue, index 2 = white mark
    palette = [0, 0, 0, 30, 90, 200, 255, 255, 255] + [0] * (768 - 9)
    img.putpalette(palette)
    for y in range(10):
        for x in range(10):
            img.putpixel((x, y), 0)
    for y in range(28, 42):
        for x in range(28, 42):
            img.putpixel((x, y), 2)
    buf = io.BytesIO()
    img.save(buf, format="PNG", transparency=0)
    return buf.getvalue()


def _make_webp(w: int = 48, h: int = 48) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (w, h), (100, 140, 80)).save(buf, format="WEBP", quality=90)
    return buf.getvalue()


def test_r1_m5_detect_does_not_block_health_and_infer_lock_serializes(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    app = create_app(cfg)

    entered_detect = threading.Event()
    release_detect = threading.Event()

    def _slow_detect(raw_bytes, engine=None, max_pixels=None):
        entered_detect.set()
        release_detect.wait(timeout=3.0)
        return []

    monkeypatch.setattr("app.routers.v1.detect_watermark_candidates", _slow_detect)

    with TestClient(app) as client:
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        detect_status: list[int] = []

        def _call_detect():
            r = client.post(
                "/v1/detect",
                headers=headers,
                files={"image": ("s.png", _make_rgba_png(), "image/png")},
            )
            detect_status.append(r.status_code)

        t = threading.Thread(target=_call_detect, daemon=True)
        t.start()
        assert entered_detect.wait(timeout=2.0)

        # /v1/health must respond immediately while /v1/detect is running in threadpool
        t0 = time.monotonic()
        h_resp = client.get("/v1/health")
        elapsed = time.monotonic() - t0
        assert h_resp.status_code == 200
        assert elapsed < 0.8

        release_detect.set()
        t.join(timeout=3.0)
        assert detect_status == [200]

    # Verify OnnxInferenceEngine._infer_lock serializes concurrent run_detect() and run_inpaint()
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        inpaint_model_path_override=str(tmp_path / "lama_fp32.onnx"),
    )
    cfg.ensure_directories()
    cfg.detect_model_path.write_bytes(b"det")
    cfg.inpaint_model_path.write_bytes(b"inp")

    active = 0
    max_active = 0
    guard = threading.Lock()

    class _ConcurrentCheckSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            self._is_detect = Path(model_path).name == cfg.detect_model_path.name
            self._providers = providers

        def get_providers(self) -> list[str]:
            return list(self._providers)

        def get_inputs(self) -> list[_FakeInputMeta]:
            if self._is_detect:
                return [_FakeInputMeta(name="images", shape=[1, 3, 32, 32])]
            return [
                _FakeInputMeta(name="image", shape=[1, 3, "H", "W"]),
                _FakeInputMeta(name="mask", shape=[1, 1, "H", "W"]),
            ]

        def run(self, output_names: Any, feed_dict: dict[str, np.ndarray]) -> list[np.ndarray]:
            nonlocal active, max_active
            with guard:
                active += 1
                max_active = max(max_active, active)
            time.sleep(0.08)
            with guard:
                active -= 1
            if self._is_detect:
                return [np.zeros((0, 6), dtype=np.float32)]
            return [feed_dict["image"].copy()]

    engine = OnnxInferenceEngine(
        config=cfg,
        hardware_info=detect_hardware("cpu"),
        ort_module=types.SimpleNamespace(InferenceSession=_ConcurrentCheckSession),
    )

    rgb = np.zeros((32, 32, 3), dtype=np.uint8)
    mask = np.zeros((32, 32), dtype=np.uint8)
    t1 = threading.Thread(target=lambda: engine.run_detect(rgb))
    t2 = threading.Thread(target=lambda: engine.run_inpaint(rgb, mask))
    t1.start()
    t2.start()
    t1.join(timeout=3.0)
    t2.join(timeout=3.0)
    assert max_active == 1


def test_r1_m3_format_sniffing_palette_transparency_and_preset_validation(tmp_path: Path) -> None:
    # 1. Magic byte sniffing ignores missing/wrong extensions
    png_bytes = _make_rgba_png()
    webp_bytes = _make_webp()
    assert detect_image_extension(png_bytes, fallback_filename="upload_without_ext") == ".png"
    assert detect_image_extension(webp_bytes, fallback_filename="blob.jpg") == ".webp"

    # 2. Palette-transparent PNG (mode == "P" + info["transparency"]) preserves alpha channel after inpaint
    src_p = tmp_path / "palette.png"
    src_p.write_bytes(_make_palette_transparent_png())
    mask_p = tmp_path / "mask.png"
    mask_arr = np.zeros((48, 48), dtype=np.uint8)
    mask_arr[28:42, 28:42] = 255
    Image.fromarray(mask_arr).save(mask_p, format="PNG")
    out_p = tmp_path / "palette_clean.png"

    inpaint_watermark(src_p, mask_p, out_p)
    with Image.open(out_p) as cleaned:
        assert cleaned.mode == "RGBA"
        # Top-left pixel must remain fully transparent (alpha == 0)
        assert cleaned.getpixel((2, 2))[3] == 0
        # Non-transparent background pixel stays opaque
        assert cleaned.getpixel((20, 20))[3] == 255

    # 3. WatermarkPreset font styles (SERIF_BOLD, MONOSPACE) + shadow_radius_ratio render cleanly
    wm_out = tmp_path / "styled_wm.png"
    render_text_watermark(
        src_p,
        wm_out,
        {
            "text_content": "MarkCraft Serif",
            "font_style": "SERIF_BOLD",
            "shadow_enabled": True,
            "shadow_radius_ratio": 0.08,
            "text_alignment": "LEFT",
        },
    )
    assert wm_out.exists()

    # 4. Schema validation rejects invalid text_alignment in global_config & item_config
    cfg = ServerConfig(base_dir=tmp_path / "api", device_override="cpu", enable_bluetooth_rfcomm=False)
    app = create_app(cfg)
    with TestClient(app) as client:
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        bad_global = client.post(
            "/v1/jobs",
            headers=headers,
            json={"mode": "ADD", "total_items": 1, "global_config": {"text_alignment": "justify"}},
        )
        assert bad_global.status_code == 422

        job_id = client.post("/v1/jobs", headers=headers, json={"mode": "ADD", "total_items": 1}).json()["job_id"]
        bad_item_cfg = client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "1", "item_config": '{"text_alignment": "diagonal"}'},
            files={"image": ("noext", png_bytes, "application/octet-stream")},
        )
        assert bad_item_cfg.status_code == 400


def test_r1_m2_windows_reserved_names_item_cap_and_empty_start_rejected(tmp_path: Path) -> None:
    # 1. Windows reserved names rejected in validate_safe_identifier & neutralized in sanitize_filename_stem
    for reserved in ("CON", "PRN", "AUX", "NUL", "COM1", "com9", "LPT1", "NUL.png", "con.txt"):
        with pytest.raises(ValueError):
            validate_safe_identifier(reserved, "client_item_id")
        assert sanitize_filename_stem(reserved, fallback="safe") == "safe"

    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    app = create_app(cfg)
    with TestClient(app) as client:
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        job_id = client.post("/v1/jobs", headers=headers, json={"mode": "ADD", "total_items": 1}).json()["job_id"]

        # 2. Starting an empty 0-item job returns HTTP 400
        empty_start = client.post(f"/v1/jobs/{job_id}/start", headers=headers, json={})
        assert empty_start.status_code == 400

        # 3. Reserved device name as client_item_id returns HTTP 400
        bad_name = client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "CON"},
            files={"image": ("a.png", _make_rgba_png(), "image/png")},
        )
        assert bad_name.status_code == 400

        # 4. Upload 1st item succeeds, 2nd item exceeds total_items=1 -> HTTP 409 (Fail-Fast)
        ok_up = client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "item1"},
            files={"image": ("noext_png", _make_rgba_png(), "application/octet-stream")},
        )
        assert ok_up.status_code == 200

        over_cap = client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "item2"},
            files={"image": ("extra.png", _make_rgba_png(), "image/png")},
        )
        assert over_cap.status_code == 409


def test_r1_m1_r1_l1_r2_new_l1_independent_fallback_directml_vram_labels_and_sdp_error(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 1. DirectML reports vram_free_mb=None (never misreports total VRAM as free)
    monkeypatch.setattr(hardware, "_get_ort_providers", lambda: [PROVIDER_DIRECTML, PROVIDER_CPU])
    monkeypatch.setattr(hardware, "_is_torch_cuda_available", lambda: False)
    monkeypatch.setattr(hardware, "_query_windows_gpu_via_cim", lambda: ("AMD Radeon RX 7800 XT", 16384))
    hw_dml = detect_hardware("auto")
    assert hw_dml.backend == "directml"
    assert hw_dml.vram_free_mb is None
    assert hw_dml.vram_total_mb == 16384

    # 2. Independent dual-model fallback: detect fails CUDA -> CPU, while inpaint remains on CUDA
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="auto",
        enable_bluetooth_rfcomm=False,
        inpaint_model_path_override=str(tmp_path / "lama_fp32.onnx"),
    )
    cfg.ensure_directories()
    cfg.detect_model_path.write_bytes(b"det")
    cfg.inpaint_model_path.write_bytes(b"inp")

    runtime_fail_once = [True]

    class _IndependentSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            self._is_detect = Path(model_path).name == cfg.detect_model_path.name
            self._provider = providers[0]
            if self._is_detect and self._provider == PROVIDER_CUDA:
                raise RuntimeError("detect op unsupported on CUDA")

        def get_providers(self) -> list[str]:
            return [self._provider]

        def get_inputs(self) -> list[_FakeInputMeta]:
            if self._is_detect:
                return [_FakeInputMeta(name="images", shape=[1, 3, 64, 64])]
            return [
                _FakeInputMeta(name="image", shape=[1, 3, "H", "W"]),
                _FakeInputMeta(name="mask", shape=[1, 1, "H", "W"]),
            ]

        def run(self, output_names: Any, feed_dict: dict[str, np.ndarray]) -> list[np.ndarray]:
            if self._is_detect:
                # 6-column boxes with class IDs 0=TEXT, 1=GRAPHIC_EDGE, 2=HYBRID
                return [
                    np.array(
                        [
                            [0.1, 0.1, 0.3, 0.3, 0.90, 0],
                            [0.4, 0.4, 0.6, 0.6, 0.85, 1],
                            [0.7, 0.7, 0.9, 0.9, 0.80, 2],
                        ],
                        dtype=np.float32,
                    )
                ]
            # Simulate runtime CUDA failure once -> engine downgrades inpaint to CPU and retries
            if self._provider == PROVIDER_CUDA and runtime_fail_once[0]:
                runtime_fail_once[0] = False
                raise RuntimeError("CUDA runtime kernel error")
            return [feed_dict["image"].copy()]

    hw_cuda = HardwareInfo(
        backend="cuda",
        gpu_name="NVIDIA GeForce RTX 4060 Ti",
        vram_free_mb=12000,
        vram_total_mb=16384,
        cpu_name="TestCPU",
        cpu_threads=8,
        available_providers=(PROVIDER_CUDA, PROVIDER_CPU),
        active_provider=PROVIDER_CUDA,
    )
    engine = OnnxInferenceEngine(
        config=cfg,
        hardware_info=hw_cuda,
        ort_module=types.SimpleNamespace(InferenceSession=_IndependentSession),
    )
    assert engine.detect_provider == PROVIDER_CPU
    assert engine.inpaint_provider == PROVIDER_CUDA
    assert engine.get_runtime_status().active_provider == PROVIDER_CUDA

    # R1-L1: detect class label mapping
    cands = engine.run_detect(np.zeros((64, 64, 3), dtype=np.uint8))
    assert cands is not None
    assert [c.label for c in cands] == ["TEXT", "GRAPHIC_EDGE", "HYBRID"]

    # Runtime session.run() GPU failure auto-downgrades inpaint to CPU and succeeds
    restored = engine.run_inpaint(np.zeros((32, 32, 3), dtype=np.uint8), np.zeros((32, 32), dtype=np.uint8))
    assert restored is not None
    assert engine.inpaint_provider == PROVIDER_CPU

    # 3. R2-NEW-L1: Windows SDP registration failure records bt.last_error
    class _OkBtSocket:
        def __init__(self, *a, **kw) -> None:
            pass

        def bind(self, addr) -> None:
            pass

        def getsockname(self):
            return ("00:00:00:00:00:00", 5)

        def listen(self, backlog: int) -> None:
            pass

        def settimeout(self, t: float) -> None:
            pass

        def accept(self):
            raise TimeoutError()

        def close(self) -> None:
            pass

    monkeypatch.setattr(socket, "AF_BLUETOOTH", 32, raising=False)
    monkeypatch.setattr(socket, "BTPROTO_RFCOMM", 3, raising=False)
    monkeypatch.setattr(socket, "BT_PORT_ANY", -1, raising=False)
    monkeypatch.setattr(socket, "socket", _OkBtSocket)

    bt = BluetoothRfcommPairingService(payload_provider=lambda: {})
    monkeypatch.setattr(bt, "_register_windows_sdp", lambda ch: (_ for _ in ()).throw(OSError("SDP denied")))
    assert bt.start() is True
    assert bt.last_error is not None and "SDP" in bt.last_error
    bt.stop()
