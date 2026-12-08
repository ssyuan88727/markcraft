"""Round-1 audit remediation tests: R1-M4, R1-C1, R1-C2, R1-H1, R1-H2, R1-H3."""

from __future__ import annotations

import ctypes
import io
import json
import socket
import subprocess
import sys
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

from app.auth import AuthManager, hash_token
from app.config import PAIR_SERVICE_UUID, ServerConfig
from app.main import create_app
from app.services import bluetooth_rfcomm
from app.services.bluetooth_rfcomm import BluetoothRfcommPairingService, _SOCKADDR_BTH
from app.services.gpu_queue import SerialGpuJobQueue
from app.services.hardware import PROVIDER_CPU, PROVIDER_CUDA, HardwareInfo, detect_hardware
from app.services.onnx_engine import OnnxInferenceEngine
from app.services.storage import JobStorageManager


@dataclass
class _FakeInputMeta:
    name: str
    shape: list[Any]


def _make_png(w: int = 40, h: int = 40) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (w, h), (20, 60, 120)).save(buf, format="PNG")
    return buf.getvalue()


def test_r1_m4_import_app_main_has_zero_side_effects(tmp_path: Path) -> None:
    """Importing app.main must not instantiate FastAPI or write data/auth_state.json."""
    server_root = Path(__file__).resolve().parent.parent
    code = (
        "import app.main as m; "
        "assert not hasattr(m, 'app'), 'app.main must not create module-level app on import'; "
        "assert callable(m.create_app)"
    )
    proc = subprocess.run(
        [sys.executable, "-c", code],
        cwd=str(server_root),
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, f"stderr: {proc.stderr}"


def test_r1_c1_bluetooth_rfcomm_bind_and_windows_sdp_lifecycle(monkeypatch: pytest.MonkeyPatch) -> None:
    """Verify Windows SOCKADDR_BTH packing (30 bytes), BT_PORT_ANY/channel fallback (never port 0), and SDP lifecycle."""
    assert ctypes.sizeof(_SOCKADDR_BTH) == 30

    bound_ports: list[int] = []

    class _FakeBtSocket:
        def __init__(self, *args, **kwargs) -> None:
            self._port = None
            self.closed = False

        def bind(self, addr: tuple[str, int]) -> None:
            _host, port = addr
            bound_ports.append(port)
            # Reject BT_PORT_ANY (-1) to verify fallback to explicit channel 1..30
            if port < 0:
                raise OSError("BT_PORT_ANY unsupported")
            self._port = port

        def getsockname(self) -> tuple[str, int]:
            return ("00:00:00:00:00:00", self._port or 1)

        def listen(self, backlog: int) -> None:
            pass

        def settimeout(self, timeout: float) -> None:
            pass

        def accept(self):
            raise TimeoutError()

        def close(self) -> None:
            self.closed = True

    sdp_events: list[tuple[str, Any]] = []

    class _FakeSdpHandle:
        def unregister(self) -> None:
            sdp_events.append(("unregister", PAIR_SERVICE_UUID))

    monkeypatch.setattr(socket, "AF_BLUETOOTH", 32, raising=False)
    monkeypatch.setattr(socket, "BTPROTO_RFCOMM", 3, raising=False)
    monkeypatch.setattr(socket, "BT_PORT_ANY", -1, raising=False)
    monkeypatch.setattr(socket, "socket", _FakeBtSocket)

    payload = {
        "server_id": "srv_bt",
        "server_name": "DESKTOP",
        "ips": ["192.168.1.50"],
        "port": 8765,
        "pairing_code": "123456",
        "expires_at": 1796634600,
    }
    bt = BluetoothRfcommPairingService(payload_provider=lambda: payload)

    def _fake_register(channel: int):
        sdp_events.append(("register", channel))
        return _FakeSdpHandle()

    monkeypatch.setattr(bt, "_register_windows_sdp", _fake_register)

    assert bt.start() is True
    assert bt.is_running is True
    assert bt.bound_channel == 1
    assert 0 not in bound_ports
    assert bound_ports[:2] == [-1, 1]
    assert sdp_events == [("register", 1)]

    bt.stop()
    assert bt.is_running is False
    assert ("unregister", PAIR_SERVICE_UUID) in sdp_events


def test_r1_c2_upload_size_cap_decompression_bomb_and_dynamic_onnx_side_cap(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 1. Upload size cap -> HTTP 413 on /v1/detect and /v1/jobs/{id}/items
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        max_image_upload_bytes=1024,
        max_mask_upload_bytes=512,
        max_onnx_dynamic_side=128,
        inpaint_model_path_override=str(tmp_path / "lama_fp32.onnx"),
    )
    app = create_app(cfg)
    with TestClient(app) as client:
        code = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        token = client.post("/v1/pair", json={"pairing_code": code, "device_name": "Pixel"}).json()["access_token"]
        headers = {"Authorization": f"Bearer {token}"}

        oversized_img = client.post(
            "/v1/detect",
            headers=headers,
            files={"image": ("big.bin", b"x" * 2048, "image/png")},
        )
        assert oversized_img.status_code == 413

        job_id = client.post("/v1/jobs", headers=headers, json={"mode": "REMOVE", "total_items": 1}).json()["job_id"]
        oversized_mask = client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "m1"},
            files={
                "image": ("ok.png", _make_png(20, 20), "image/png"),
                "mask": ("huge_mask.png", b"m" * 1024, "image/png"),
            },
        )
        assert oversized_mask.status_code == 413

        # 2. Pixel bomb / DecompressionBombError -> HTTP 413 on /v1/detect (not 500)
        monkeypatch.setattr("app.services.image_ops.MAX_IMAGE_PIXELS", 100)
        bomb_resp = client.post(
            "/v1/detect",
            headers=headers,
            files={"image": ("bomb.png", _make_png(20, 20), "image/png")},
        )
        assert bomb_resp.status_code == 413

    # 3. Dynamic ONNX inpainting long-edge cap (300x150 crop capped to <= 128 long edge, restored to 150x300)
    cfg.ensure_directories()
    cfg.inpaint_model_path.write_bytes(b"fake-onnx")
    seen_shapes: list[tuple[int, ...]] = []

    class _DynamicSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            self._providers = providers

        def get_providers(self) -> list[str]:
            return list(self._providers)

        def get_inputs(self) -> list[_FakeInputMeta]:
            return [
                _FakeInputMeta(name="image", shape=[1, 3, "H", "W"]),
                _FakeInputMeta(name="mask", shape=[1, 1, "H", "W"]),
            ]

        def run(self, output_names: Any, feed_dict: dict[str, np.ndarray]) -> list[np.ndarray]:
            seen_shapes.append(tuple(feed_dict["image"].shape))
            return [feed_dict["image"].copy()]

    engine = OnnxInferenceEngine(
        config=cfg,
        hardware_info=detect_hardware("cpu"),
        ort_module=types.SimpleNamespace(InferenceSession=_DynamicSession),
    )
    crop_bgr = np.full((150, 300, 3), 120, dtype=np.uint8)
    crop_mask = np.zeros((150, 300), dtype=np.uint8)
    crop_mask[40:80, 100:200] = 255
    restored = engine.run_inpaint(crop_bgr, crop_mask)
    assert restored is not None
    assert restored.shape == (150, 300, 3)
    assert len(seen_shapes) == 1
    assert max(seen_shapes[0][2], seen_shapes[0][3]) <= 128


def test_r1_h1_cancel_race_never_overwrites_cancelled_and_temp_cleanup_preserves_backups(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = [1_700_000_000.0]
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    storage = JobStorageManager(cfg)
    q = SerialGpuJobQueue(
        storage=storage,
        orphan_ttl_seconds=30.0,
        completed_job_retention_seconds=60.0,
        clock=lambda: now[0],
        reaper_interval_seconds=60.0,
    )

    entered_worker = threading.Event()
    release_worker = threading.Event()

    def _blocking_add(src: Path, out: Path, preset, **_kwargs):
        entered_worker.set()
        release_worker.wait(timeout=3.0)
        out.write_bytes(src.read_bytes())
        return out

    monkeypatch.setattr("app.services.gpu_queue.render_text_watermark", _blocking_add)
    q.start()
    try:
        sample = _make_png(32, 32)
        job = q.create_job("ADD", 1, True, None, owner_token_hash="owner_a")
        item = q.add_item(job.job_id, "1", "a.png", sample, None, None, owner_token_hash="owner_a")
        assert item.source_path.exists()

        q.start_job(job.job_id, owner_token_hash="owner_a")
        assert entered_worker.wait(timeout=2.0)

        # Cancel while worker is actively processing item 1
        q.cancel_job(job.job_id, owner_token_hash="owner_a")
        release_worker.set()

        # Wait for worker to finish item 1
        deadline = time.time() + 3.0
        while time.time() < deadline:
            with q._lock:
                if not q._jobs[job.job_id].worker_active:
                    break
            time.sleep(0.02)

        # Worker MUST NOT overwrite CANCELLED back to COMPLETED
        st = q.get_status(job.job_id, owner_token_hash="owner_a")
        assert st.status == "CANCELLED"
        assert st.items[0].status == "CANCELLED"
        # Per-item staging source file was cleaned up promptly
        assert not item.source_path.exists()

        # Verify completed job retention prunes _jobs & uploads dir while preserving backups/
        monkeypatch.setattr(
            "app.services.gpu_queue.render_text_watermark",
            lambda src, out, preset, **_kw: (out.write_bytes(src.read_bytes()), out)[1],
        )
        done_job = q.create_job("ADD", 1, True, None, owner_token_hash="owner_a")
        q.add_item(done_job.job_id, "2", "keep.png", sample, None, None, owner_token_hash="owner_a")
        q.start_job(done_job.job_id, owner_token_hash="owner_a")

        deadline = time.time() + 3.0
        while time.time() < deadline:
            if q.get_status(done_job.job_id, owner_token_hash="owner_a").status == "COMPLETED":
                break
            time.sleep(0.02)

        backup_file = q.get_result_path(done_job.job_id, "2", owner_token_hash="owner_a")
        assert backup_file.exists()

        now[0] += 120.0  # advance past 60s retention
        q.reap_expired_jobs()
        assert done_job.job_id not in q._jobs
        assert not (cfg.uploads_dir / done_job.job_id).exists()
        # Server backup file MUST remain intact
        assert backup_file.exists()
    finally:
        q.stop()


def test_r1_h2_hashed_tokens_per_ip_lockout_and_no_early_code_rotation(tmp_path: Path) -> None:
    now = [1_700_000_000.0]
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        pairing_max_failures=5,
        pairing_global_max_failures=10,
        pairing_lockout_seconds=60,
    )
    auth = AuthManager(cfg, clock=lambda: now[0], ip_provider=lambda: ["192.168.1.50"])

    # 1. Attacker IP fails 5 times -> locked out (429), but another LAN IP is NOT DoS-ed
    for _ in range(4):
        with pytest.raises(Exception) as exc_info:
            auth.verify_and_issue_token("000000", "BadPhone", client_ip="192.168.1.99")
        assert getattr(exc_info.value, "status_code", None) == 401

    with pytest.raises(Exception) as exc_info:
        auth.verify_and_issue_token("000000", "BadPhone", client_ip="192.168.1.99")
    assert getattr(exc_info.value, "status_code", None) == 429

    # Legitimate second IP can still pair with valid code
    valid_code = auth.get_pairing_payload()["pairing_code"]
    issued = auth.verify_and_issue_token(valid_code, "GoodPhone", client_ip="192.168.1.20")
    token = issued["access_token"]
    assert auth.is_valid_token(token) is True

    # Verify auth_state.json stores SHA-256 hash, NEVER plaintext token
    raw_disk = cfg.auth_state_path.read_text(encoding="utf-8")
    assert token not in raw_disk
    assert hash_token(token) in raw_disk

    # 2. Global lockout (10 failures across IPs) -> blocks get_pairing_payload() from minting a new code
    for idx in range(9):
        with pytest.raises(Exception):
            auth.verify_and_issue_token("999999", "Bot", client_ip=f"192.168.1.{100 + idx}")
    with pytest.raises(Exception) as exc_info:
        auth.verify_and_issue_token("999999", "Bot", client_ip="192.168.1.199")
    assert getattr(exc_info.value, "status_code", None) == 429

    with pytest.raises(RuntimeError):
        auth.get_pairing_payload()

    # After 60s lockout expires, pairing payload works again
    now[0] += 61.0
    refreshed = auth.get_pairing_payload()
    assert len(refreshed["pairing_code"]) == 6


def test_r1_h3_path_redaction_and_cross_device_job_isolation(tmp_path: Path) -> None:
    # 1. ONNX fallback_reason must not leak host absolute paths or raw exception strings
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="cuda",
        enable_bluetooth_rfcomm=False,
        inpaint_model_path_override=str(tmp_path / "lama_fp32.onnx"),
    )
    cfg.ensure_directories()
    cfg.inpaint_model_path.write_bytes(b"fake-onnx")

    class _ExplodingSession:
        def __init__(self, model_path: str, providers: list[str]) -> None:
            raise RuntimeError(r"Failed loading C:\secret\host\path\cublas.dll")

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
        ort_module=types.SimpleNamespace(InferenceSession=_ExplodingSession),
    )
    reason = engine.get_runtime_status().fallback_reason or ""
    assert "C:\\secret" not in reason
    assert "cublas.dll" not in reason

    # 2. Cross-device job ownership isolation (Device B cannot access Device A's job)
    app = create_app(ServerConfig(base_dir=tmp_path / "iso", device_override="cpu", enable_bluetooth_rfcomm=False))
    with TestClient(app) as client:
        code_a = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        tok_a = client.post("/v1/pair", json={"pairing_code": code_a, "device_name": "Device-A"}).json()["access_token"]
        code_b = app.state.auth_manager.get_pairing_payload()["pairing_code"]
        tok_b = client.post("/v1/pair", json={"pairing_code": code_b, "device_name": "Device-B"}).json()["access_token"]

        headers_a = {"Authorization": f"Bearer {tok_a}"}
        headers_b = {"Authorization": f"Bearer {tok_b}"}

        job_id = client.post("/v1/jobs", headers=headers_a, json={"mode": "ADD", "total_items": 1}).json()["job_id"]

        assert client.get(f"/v1/jobs/{job_id}", headers=headers_b).status_code == 403
        assert (
            client.post(
                f"/v1/jobs/{job_id}/items",
                headers=headers_b,
                data={"client_item_id": "x1"},
                files={"image": ("x.png", _make_png(), "image/png")},
            ).status_code
            == 403
        )
        assert client.post(f"/v1/jobs/{job_id}/start", headers=headers_b, json={}).status_code == 403
        assert client.post(f"/v1/jobs/{job_id}/cancel", headers=headers_b, json={}).status_code == 403
        assert client.get(f"/v1/jobs/{job_id}/items/x1/result", headers=headers_b).status_code == 403

        # Device A still has full access
        assert client.get(f"/v1/jobs/{job_id}", headers=headers_a).status_code == 200
