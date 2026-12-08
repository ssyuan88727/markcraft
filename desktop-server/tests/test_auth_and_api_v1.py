"""End-to-end API v1 contract, auth lockout, and batch worker tests."""

from __future__ import annotations

import io
import json
import time
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw

from app.config import ServerConfig
from app.main import create_app


def _make_png_bytes(width: int = 160, height: int = 120, color: tuple[int, int, int] = (40, 80, 140)) -> bytes:
    img = Image.new("RGB", (width, height), color)
    draw = ImageDraw.Draw(img)
    # Draw bright corner mark for detect testing
    draw.rectangle((width - 36, height - 22, width - 6, height - 6), fill=(255, 255, 255))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _make_mask_png_bytes(width: int = 160, height: int = 120) -> bytes:
    mask = Image.new("L", (width, height), 0)
    draw = ImageDraw.Draw(mask)
    draw.rectangle((width - 36, height - 22, width - 6, height - 6), fill=255)
    buf = io.BytesIO()
    mask.save(buf, format="PNG")
    return buf.getvalue()


def _wait_for_job_terminal(client: TestClient, headers: dict[str, str], job_id: str, timeout: float = 5.0) -> dict:
    deadline = time.time() + timeout
    while time.time() < deadline:
        resp = client.get(f"/v1/jobs/{job_id}", headers=headers)
        assert resp.status_code == 200
        data = resp.json()
        if data["status"] in ("COMPLETED", "PARTIAL_SUCCESS", "FAILED", "CANCELLED", "INTERRUPTED"):
            return data
        time.sleep(0.05)
    raise AssertionError(f"Job {job_id} did not finish within {timeout}s")


@pytest.fixture()
def test_client(tmp_path: Path):
    cfg = ServerConfig(
        base_dir=tmp_path,
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        server_name="TEST-DESKTOP",
    )
    app = create_app(cfg)
    with TestClient(app) as client:
        yield client, app


def test_health_and_pairing_lockout_and_bearer_auth(test_client) -> None:
    client, app = test_client

    # 1. GET /v1/health works without auth and matches Android schema
    health = client.get("/v1/health")
    assert health.status_code == 200
    h = health.json()
    assert h["status"] == "ok"
    assert h["server_name"] == "TEST-DESKTOP"
    assert h["backend"] == "cpu"
    assert "queue_length" in h

    # 2. Protected endpoint without Bearer token returns 401
    unauth = client.post("/v1/jobs", json={"mode": "ADD", "total_items": 1})
    assert unauth.status_code == 401

    # 3. 5 consecutive wrong pairing codes trigger 429 lockout & invalidate code
    for attempt in range(4):
        bad = client.post("/v1/pair", json={"pairing_code": "000000", "device_name": "Pixel"})
        assert bad.status_code == 401, f"attempt {attempt} expected 401"

    locked = client.post("/v1/pair", json={"pairing_code": "000000", "device_name": "Pixel"})
    assert locked.status_code == 429

    # 4. Reset lockout & rotate code, verify valid pair issues persistent token
    app.state.auth_manager._lockout_until = 0.0
    session = app.state.auth_manager.rotate_pairing_code(ttl_seconds=300)
    assert len(str(session.expires_at)) == 10  # 10-digit Unix seconds

    ok_pair = client.post(
        "/v1/pair",
        json={"pairing_code": session.pairing_code, "device_name": "Pixel 9"},
    )
    assert ok_pair.status_code == 200
    pair_data = ok_pair.json()
    assert pair_data["access_token"].startswith("mc_")
    assert pair_data["server_id"] == h["server_id"]


def test_detect_and_add_and_remove_job_lifecycles(test_client) -> None:
    client, app = test_client
    payload = app.state.auth_manager.get_pairing_payload()
    token = client.post(
        "/v1/pair",
        json={"pairing_code": payload["pairing_code"], "device_name": "TestPhone"},
    ).json()["access_token"]
    headers = {"Authorization": f"Bearer {token}"}

    png_bytes = _make_png_bytes()
    mask_bytes = _make_mask_png_bytes()

    # 1. /v1/detect
    detect_resp = client.post(
        "/v1/detect",
        headers=headers,
        files={"image": ("sample.png", png_bytes, "image/png")},
    )
    assert detect_resp.status_code == 200
    candidates = detect_resp.json()["candidates"]
    assert isinstance(candidates, list)
    assert len(candidates) >= 1
    assert 0.0 <= candidates[0]["norm_left"] < candidates[0]["norm_right"] <= 1.0

    # 2. ADD job (with per-item item_config & PNG format preservation + backup dir)
    add_job = client.post(
        "/v1/jobs",
        headers=headers,
        json={
            "mode": "ADD",
            "total_items": 1,
            "save_backup_on_server": True,
            "global_config": {"text_content": "Global Mark", "grid_position": "BOTTOM_RIGHT"},
        },
    ).json()
    add_job_id = add_job["job_id"]
    assert add_job["backup_dir"] is not None

    up_resp = client.post(
        f"/v1/jobs/{add_job_id}/items",
        headers=headers,
        data={
            "client_item_id": "101",
            "item_config": json.dumps({"text_content": "Custom Override", "grid_position": "TOP_LEFT"}),
        },
        files={"image": ("photo.png", png_bytes, "image/png")},
    )
    assert up_resp.status_code == 200
    assert client.post(f"/v1/jobs/{add_job_id}/start", headers=headers, json={}).status_code == 200

    add_done = _wait_for_job_terminal(client, headers, add_job_id)
    assert add_done["status"] == "COMPLETED"
    assert add_done["completed_count"] == 1
    assert add_done["items"][0]["client_item_id"] == "101"

    dl_add = client.get(f"/v1/jobs/{add_job_id}/items/101/result", headers=headers)
    assert dl_add.status_code == 200
    assert dl_add.headers["content-type"].startswith("image/png")

    # 3. REMOVE job (image + mask PNG, verify untouched top-left pixel is 100% preserved)
    rm_job_id = client.post(
        "/v1/jobs",
        headers=headers,
        json={"mode": "REMOVE", "total_items": 2, "save_backup_on_server": True},
    ).json()["job_id"]

    # Item 1: valid image + mask
    assert (
        client.post(
            f"/v1/jobs/{rm_job_id}/items",
            headers=headers,
            data={"client_item_id": "201"},
            files={
                "image": ("clean_me.png", png_bytes, "image/png"),
                "mask": ("201_mask.png", mask_bytes, "image/png"),
            },
        ).status_code
        == 200
    )
    # Item 2: corrupt bytes -> single-item failure yields PARTIAL_SUCCESS without aborting Item 1
    assert (
        client.post(
            f"/v1/jobs/{rm_job_id}/items",
            headers=headers,
            data={"client_item_id": "202"},
            files={
                "image": ("corrupt.png", b"not-a-valid-image", "image/png"),
                "mask": ("202_mask.png", mask_bytes, "image/png"),
            },
        ).status_code
        == 200
    )

    assert client.post(f"/v1/jobs/{rm_job_id}/start", headers=headers, json={}).status_code == 200
    rm_done = _wait_for_job_terminal(client, headers, rm_job_id)
    # Canonical status enum: partial failure is expressed as COMPLETED + completed_count=1 + failed_count=1
    assert rm_done["status"] == "COMPLETED"
    assert rm_done["completed_count"] == 1
    assert rm_done["failed_count"] == 1
    item_statuses = {i["client_item_id"]: i["status"] for i in rm_done["items"]}
    assert item_statuses == {"201": "COMPLETED", "202": "FAILED"}

    dl_rm = client.get(f"/v1/jobs/{rm_job_id}/items/201/result", headers=headers)
    assert dl_rm.status_code == 200
    out_img = np.array(Image.open(io.BytesIO(dl_rm.content)).convert("RGB"))
    # Top-left pixel (5, 5) outside mask must remain exact (40, 80, 140)
    assert tuple(int(v) for v in out_img[5, 5]) == (40, 80, 140)


def test_cancel_job_marks_pending_items_cancelled(test_client) -> None:
    client, app = test_client
    payload = app.state.auth_manager.get_pairing_payload()
    token = client.post(
        "/v1/pair",
        json={"pairing_code": payload["pairing_code"], "device_name": "CancelPhone"},
    ).json()["access_token"]
    headers = {"Authorization": f"Bearer {token}"}

    job_id = client.post(
        "/v1/jobs",
        headers=headers,
        json={"mode": "ADD", "total_items": 1},
    ).json()["job_id"]
    client.post(
        f"/v1/jobs/{job_id}/items",
        headers=headers,
        data={"client_item_id": "301"},
        files={"image": ("a.png", _make_png_bytes(), "image/png")},
    )

    cancel_resp = client.post(f"/v1/jobs/{job_id}/cancel", headers=headers, json={})
    assert cancel_resp.status_code == 200
    assert cancel_resp.json()["status"] == "CANCELLED"

    status_resp = client.get(f"/v1/jobs/{job_id}", headers=headers).json()
    assert status_resp["status"] == "CANCELLED"
    assert status_resp["items"][0]["status"] == "CANCELLED"
