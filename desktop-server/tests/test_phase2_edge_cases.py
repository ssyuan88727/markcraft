"""Phase 2 edge-case tests: EXIF transpose, Bluetooth 4KB & degradation, serial queue + TTL reaper, re-pairing & path traversal."""

from __future__ import annotations

import io
import json
import socket
import threading
import time
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw

from app.auth import hash_token
from app.config import BLUETOOTH_MAX_PAYLOAD_BYTES, ServerConfig
from app.main import create_app
from app.services.bluetooth_rfcomm import BluetoothRfcommPairingService, serialize_pairing_payload
from app.services.gpu_queue import SerialGpuJobQueue
from app.services.image_ops import inpaint_watermark, render_text_watermark
from app.services.storage import JobStorageManager, validate_safe_identifier


def _make_exif_rotated_90_jpeg(raw_w: int = 200, raw_h: int = 100) -> bytes:
    """
    Create a JPEG with raw pixel dimensions (200x100) and EXIF Orientation=6 (Rotate 90 CW).
    After `ImageOps.exif_transpose()`, upright dimensions become (100x200).
    Top-left quadrant in raw pixels maps to top-right in upright view.
    """
    img = Image.new("RGB", (raw_w, raw_h), (30, 120, 200))
    draw = ImageDraw.Draw(img)
    # Bright mark on bottom-right of raw image -> bottom-left after 90 CW rotation
    draw.rectangle((raw_w - 30, raw_h - 30, raw_w - 5, raw_h - 5), fill=(255, 255, 255))

    exif = img.getexif()
    exif[274] = 6  # Orientation = Rotate 90 CW
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=98, exif=exif)
    return buf.getvalue()


def test_exif_orientation_transposed_for_add_and_remove_preserving_untouched_pixels(tmp_path: Path) -> None:
    src_path = tmp_path / "rotated_90.jpg"
    src_path.write_bytes(_make_exif_rotated_90_jpeg(200, 100))

    # 1. ADD watermark -> output must be upright (100x200)
    add_out = tmp_path / "rotated_90_wm.jpg"
    render_text_watermark(src_path, add_out, {"text_content": "EXIF OK", "grid_position": "BOTTOM_RIGHT"})
    with Image.open(add_out) as out_img:
        assert out_img.size == (100, 200)

    # 2. REMOVE watermark -> output must be upright (100x200) and non-masked pixel preserved
    mask_path = tmp_path / "mask.png"
    mask = Image.new("L", (100, 200), 0)
    ImageDraw.Draw(mask).rectangle((5, 165, 30, 195), fill=255)  # mask only bottom-left
    mask.save(mask_path, format="PNG")

    rm_out = tmp_path / "rotated_90_clean.png"
    inpaint_watermark(src_path, mask_path, rm_out)
    with Image.open(rm_out) as clean_img:
        assert clean_img.size == (100, 200)
        arr = np.array(clean_img.convert("RGB"))
        # Top-right pixel (90, 10) is far outside mask; must stay close to (30, 120, 200)
        r, g, b = (int(v) for v in arr[10, 90])
        assert abs(r - 30) <= 4 and abs(g - 120) <= 4 and abs(b - 200) <= 4


def test_bluetooth_exact_4096_boundary_and_graceful_degradation(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Exact 4096-byte UTF-8 JSON boundary
    base_payload = {
        "server_id": "srv_bt01",
        "server_name": "",
        "ips": ["192.168.1.50"],
        "port": 8765,
        "pairing_code": "482910",
        "expires_at": 1796634600,
    }
    base_len = len(serialize_pairing_payload(base_payload))
    pad_exact = BLUETOOTH_MAX_PAYLOAD_BYTES - base_len
    exact_payload = {**base_payload, "server_name": "a" * pad_exact}
    encoded = serialize_pairing_payload(exact_payload)
    assert len(encoded) == BLUETOOTH_MAX_PAYLOAD_BYTES

    over_payload = {**base_payload, "server_name": "a" * (pad_exact + 1)}
    with pytest.raises(ValueError):
        serialize_pairing_payload(over_payload)

    # Simulate Bluetooth socket error -> service degrades gracefully and HTTP /v1/health still works
    def _boom_socket(*args, **kwargs):
        raise PermissionError("Bluetooth adapter access denied")

    monkeypatch.setattr(socket, "AF_BLUETOOTH", 32, raising=False)
    monkeypatch.setattr(socket, "BTPROTO_RFCOMM", 3, raising=False)
    monkeypatch.setattr(socket, "socket", _boom_socket)

    bt = BluetoothRfcommPairingService(payload_provider=lambda: base_payload)
    assert bt.start() is False
    assert bt.is_running is False
    assert bt.last_error is not None

    monkeypatch.undo()
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=True)
    app = create_app(cfg)
    with TestClient(app) as client:
        assert client.get("/v1/health").status_code == 200


def test_serial_queue_concurrency_is_1_and_orphan_ttl_reaps_cleanly(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = [1_700_000_000.0]
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    storage = JobStorageManager(cfg)
    q = SerialGpuJobQueue(
        storage=storage,
        orphan_ttl_seconds=10.0,
        clock=lambda: now[0],
        reaper_interval_seconds=60.0,
    )

    # 1. Verify concurrency = 1 across 2 jobs
    active_workers = 0
    max_observed_concurrency = 0
    guard = threading.Lock()

    def slow_add(src: Path, out: Path, preset, **_kwargs):
        nonlocal active_workers, max_observed_concurrency
        with guard:
            active_workers += 1
            max_observed_concurrency = max(max_observed_concurrency, active_workers)
        time.sleep(0.08)
        out.write_bytes(src.read_bytes())
        with guard:
            active_workers -= 1
        return out

    monkeypatch.setattr("app.services.gpu_queue.render_text_watermark", slow_add)
    q.start()
    try:
        png_buf = io.BytesIO()
        Image.new("RGB", (32, 32), (10, 20, 30)).save(png_buf, format="PNG")
        sample = png_buf.getvalue()

        j1 = q.create_job("ADD", 1, True, None)
        j2 = q.create_job("ADD", 1, True, None)
        q.add_item(j1.job_id, "1", "a.png", sample, None, None)
        q.add_item(j2.job_id, "2", "b.png", sample, None, None)
        q.start_job(j1.job_id)
        q.start_job(j2.job_id)

        deadline = time.time() + 5.0
        while time.time() < deadline:
            if q.get_status(j1.job_id).status == "COMPLETED" and q.get_status(j2.job_id).status == "COMPLETED":
                break
            time.sleep(0.02)

        assert max_observed_concurrency == 1
        assert q.get_status(j1.job_id).status == "COMPLETED"
        assert q.get_status(j2.job_id).status == "COMPLETED"

        # 2. Orphan job (uploaded, never started) -> not counted in lightweight queue_length (R1-L2), reaped after TTL
        orphan = q.create_job("ADD", 1, True, None)
        q.add_item(orphan.job_id, "99", "orphan.png", sample, None, None)
        upload_dir = storage.job_upload_dir(orphan.job_id)
        assert upload_dir.exists()
        assert q.queue_length == 0

        now[0] += 15.0  # advance past 10s TTL
        reaped = q.reap_expired_jobs()
        assert orphan.job_id in reaped
        assert q.get_status(orphan.job_id).status == "FAILED"
        assert q.get_status(orphan.job_id).items[0].status == "FAILED"
        assert not upload_dir.exists()
        assert q.queue_length == 0
    finally:
        q.stop()


def test_repairing_rotates_token_and_path_traversal_is_rejected(tmp_path: Path) -> None:
    cfg = ServerConfig(base_dir=tmp_path, device_override="cpu", enable_bluetooth_rfcomm=False)
    app = create_app(cfg)

    with TestClient(app) as client:
        # Pair using ONLY pairing_code + device_name (Android contract)
        p1 = app.state.auth_manager.get_pairing_payload()
        assert len(str(p1["expires_at"])) == 10
        r1 = client.post("/v1/pair", json={"pairing_code": p1["pairing_code"], "device_name": "Pixel 9"})
        assert r1.status_code == 200
        tok1 = r1.json()["access_token"]

        # Re-pair same device -> old token revoked, new token persisted cleanly
        p2 = app.state.auth_manager.get_pairing_payload()
        r2 = client.post("/v1/pair", json={"pairing_code": p2["pairing_code"], "device_name": "Pixel 9"})
        assert r2.status_code == 200
        tok2 = r2.json()["access_token"]
        assert tok2 != tok1

        assert client.post("/v1/jobs", headers={"Authorization": f"Bearer {tok1}"}, json={"mode": "ADD", "total_items": 1}).status_code == 401
        ok_job = client.post("/v1/jobs", headers={"Authorization": f"Bearer {tok2}"}, json={"mode": "ADD", "total_items": 1})
        assert ok_job.status_code == 200
        job_id = ok_job.json()["job_id"]

        # Verify persisted auth_state.json stores ONLY SHA-256 hash of tok2 (never plaintext)
        persisted = json.loads(cfg.auth_state_path.read_text(encoding="utf-8"))
        assert tok2 not in persisted["tokens"]
        assert tok1 not in persisted["tokens"]
        assert hash_token(tok2) in persisted["tokens"]
        assert hash_token(tok1) not in persisted["tokens"]

        # Path traversal rejection on client_item_id and job_id
        headers = {"Authorization": f"Bearer {tok2}"}
        bad_item = client.post(
            f"/v1/jobs/{job_id}/items",
            headers=headers,
            data={"client_item_id": "../evil"},
            files={"image": ("x.png", b"123", "image/png")},
        )
        assert bad_item.status_code == 400

        bad_job = client.get("/v1/jobs/..bad_id", headers=headers)
        assert bad_job.status_code == 400

        for malicious in ("../etc/passwd", "..\\win", "a/b", "a\\b", ".hidden", "C:drive", ""):
            with pytest.raises(ValueError):
                validate_safe_identifier(malicious, "client_item_id")
