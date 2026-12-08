"""Unit tests for cross-hardware detection and Bluetooth RFCOMM pairing serialization."""

from __future__ import annotations

import json
import pytest

from app.config import BLUETOOTH_MAX_PAYLOAD_BYTES, PAIR_SERVICE_UUID, is_usable_lan_ipv4
from app.services import hardware
from app.services.bluetooth_rfcomm import serialize_pairing_payload


def test_lan_ipv4_filter_excludes_loopback_and_public_ips() -> None:
    assert is_usable_lan_ipv4("192.168.1.50")
    assert is_usable_lan_ipv4("10.0.0.12")
    assert is_usable_lan_ipv4("172.20.10.5")
    assert not is_usable_lan_ipv4("127.0.0.1")
    assert not is_usable_lan_ipv4("169.254.1.10")
    assert not is_usable_lan_ipv4("8.8.8.8")
    assert not is_usable_lan_ipv4("not-an-ip")


def test_hardware_override_cpu_always_selects_cpu() -> None:
    info = hardware.detect_hardware(device_override="cpu")
    assert info.backend == "cpu"
    assert info.gpu_name is None
    assert info.cpu_threads >= 1
    assert "CPU:" in info.device_summary


def test_hardware_auto_priority_cuda_over_directml_over_cpu(monkeypatch: pytest.MonkeyPatch) -> None:
    # 1. CUDA available -> picks cuda
    monkeypatch.setattr(hardware, "_get_ort_providers", lambda: ["CUDAExecutionProvider", "DmlExecutionProvider", "CPUExecutionProvider"])
    monkeypatch.setattr(hardware, "_query_nvidia_cuda_info", lambda: ("NVIDIA GeForce TestGPU", 12000, 16384))
    hw_cuda = hardware.detect_hardware("auto")
    assert hw_cuda.backend == "cuda"
    assert hw_cuda.gpu_name == "NVIDIA GeForce TestGPU"
    assert hw_cuda.vram_free_mb == 12000

    # 2. Only DirectML available -> picks directml
    monkeypatch.setattr(hardware, "_get_ort_providers", lambda: ["DmlExecutionProvider", "CPUExecutionProvider"])
    monkeypatch.setattr(hardware, "_is_torch_cuda_available", lambda: False)
    monkeypatch.setattr(hardware, "_query_windows_gpu_via_cim", lambda: ("AMD Radeon RX 7800 XT", 16384))
    hw_dml = hardware.detect_hardware("auto")
    assert hw_dml.backend == "directml"
    assert hw_dml.gpu_name == "AMD Radeon RX 7800 XT"

    # 3. Only CPU available -> picks cpu
    monkeypatch.setattr(hardware, "_get_ort_providers", lambda: ["CPUExecutionProvider"])
    hw_cpu = hardware.detect_hardware("auto")
    assert hw_cpu.backend == "cpu"
    assert hw_cpu.gpu_name is None


def test_virtual_gpu_filter_excludes_basic_display_adapter() -> None:
    assert hardware._is_virtual_gpu("Microsoft Basic Display Adapter")
    assert hardware._is_virtual_gpu("Microsoft Remote Display Adapter")
    assert hardware._is_virtual_gpu("VMware SVGA 3D")
    assert not hardware._is_virtual_gpu("AMD Radeon RX 7900 XTX")
    assert not hardware._is_virtual_gpu("NVIDIA GeForce RTX 4060 Ti")


def test_bluetooth_payload_serialization_enforces_uuid_and_4kb_cap() -> None:
    assert PAIR_SERVICE_UUID == "6f2c7b10-9c2a-4d7f-a8c1-406071000001"
    payload = {
        "server_id": "srv_test01",
        "server_name": "DESKTOP-TEST",
        "ips": ["192.168.1.50"],
        "port": 8765,
        "pairing_code": "482910",
        "expires_at": 1796634600,
    }
    raw = serialize_pairing_payload(payload)
    assert len(raw) <= BLUETOOTH_MAX_PAYLOAD_BYTES
    assert json.loads(raw.decode("utf-8")) == payload

    oversized = {"server_id": "srv", "blob": "x" * (BLUETOOTH_MAX_PAYLOAD_BYTES + 10)}
    with pytest.raises(ValueError):
        serialize_pairing_payload(oversized)
