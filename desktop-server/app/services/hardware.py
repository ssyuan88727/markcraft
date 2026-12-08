"""Cross-hardware compute backend detector (NVIDIA CUDA -> DirectML -> CPU fallback)."""

from __future__ import annotations

import json
import logging
import os
import platform
import subprocess
import threading
import time
from dataclasses import dataclass
from typing import Literal

logger = logging.getLogger(__name__)

BackendType = Literal["cuda", "directml", "cpu"]

PROVIDER_CUDA = "CUDAExecutionProvider"
PROVIDER_DIRECTML = "DmlExecutionProvider"
PROVIDER_CPU = "CPUExecutionProvider"
PROVIDER_PYTORCH_CUDA = "PyTorchCUDA"
PROVIDER_PYTORCH_CPU = "PyTorchCPU"

_VIRTUAL_GPU_KEYWORDS = (
    "microsoft basic display",
    "microsoft remote display",
    "microsoft hyper-v",
    "vmware",
    "virtualbox",
    "parsec virtual",
    "citrix",
    "rdp",
    "meta virtual",
    "luminoncore",
)

# Short-TTL cache for live CUDA free VRAM refreshes (avoids spawning nvidia-smi on every health poll)
_CUDA_VRAM_CACHE_LOCK = threading.Lock()
_CUDA_VRAM_CACHE: tuple[float, int | None] = (0.0, None)


@dataclass(frozen=True)
class HardwareInfo:
    backend: BackendType
    gpu_name: str | None
    vram_free_mb: int | None
    vram_total_mb: int | None
    cpu_name: str
    cpu_threads: int
    available_providers: tuple[str, ...]
    active_provider: str = PROVIDER_CPU
    fallback_reason: str | None = None

    @property
    def device_summary(self) -> str:
        if self.backend == "cuda":
            vram = f" ({self.vram_free_mb} MB free)" if self.vram_free_mb is not None else ""
            return f"CUDA: {self.gpu_name or 'NVIDIA GPU'}{vram}"
        if self.backend == "directml":
            vram = f" ({self.vram_total_mb} MB VRAM)" if self.vram_total_mb is not None else ""
            return f"DirectML: {self.gpu_name or 'Windows GPU'}{vram}"
        return f"CPU: {self.cpu_name} ({self.cpu_threads} threads)"


def _get_ort_providers() -> list[str]:
    try:
        import onnxruntime as ort  # type: ignore[import-not-found]

        return list(ort.get_available_providers())
    except Exception:
        return []


def _query_nvidia_cuda_info() -> tuple[str | None, int | None, int | None]:
    """Query actual NVIDIA GPU name, free VRAM (MB), and total VRAM (MB)."""
    # 1. Try pynvml (nvidia-ml-py)
    try:
        import pynvml  # type: ignore[import-not-found]

        pynvml.nvmlInit()
        try:
            handle = pynvml.nvmlDeviceGetHandleByIndex(0)
            name = pynvml.nvmlDeviceGetName(handle)
            if isinstance(name, bytes):
                name = name.decode("utf-8", errors="ignore")
            mem = pynvml.nvmlDeviceGetMemoryInfo(handle)
            return str(name), int(mem.free // (1024 * 1024)), int(mem.total // (1024 * 1024))
        finally:
            pynvml.nvmlShutdown()
    except Exception:
        pass

    # 2. Try PyTorch CUDA if installed
    try:
        import torch  # type: ignore[import-not-found]

        if torch.cuda.is_available():
            name = torch.cuda.get_device_name(0)
            free_b, total_b = torch.cuda.mem_get_info(0)
            return str(name), int(free_b // (1024 * 1024)), int(total_b // (1024 * 1024))
    except Exception:
        pass

    # 3. Fallback to nvidia-smi CLI
    try:
        proc = subprocess.run(
            [
                "nvidia-smi",
                "--query-gpu=name,memory.free,memory.total",
                "--format=csv,noheader,nounits",
            ],
            capture_output=True,
            timeout=3,
            check=False,
        )
        stdout_text = (proc.stdout or b"").decode("utf-8", errors="replace").strip()
        if proc.returncode == 0 and stdout_text:
            first_line = stdout_text.splitlines()[0]
            parts = [p.strip() for p in first_line.split(",")]
            if len(parts) >= 3:
                return parts[0], int(float(parts[1])), int(float(parts[2]))
    except (OSError, ValueError, subprocess.SubprocessError):
        pass

    return None, None, None


def query_live_cuda_vram_free_mb(ttl_seconds: float = 4.0) -> int | None:
    """Return live CUDA free VRAM (MB) using a short TTL cache so /v1/health stays fresh and lightweight."""
    global _CUDA_VRAM_CACHE
    now = time.monotonic()
    with _CUDA_VRAM_CACHE_LOCK:
        cached_ts, cached_val = _CUDA_VRAM_CACHE
        if cached_ts > 0.0 and (now - cached_ts) < ttl_seconds:
            return cached_val

    try:
        _, free_mb, _ = _query_nvidia_cuda_info()
    except Exception:
        free_mb = None

    with _CUDA_VRAM_CACHE_LOCK:
        _CUDA_VRAM_CACHE = (now, free_mb)
    return free_mb


def _is_virtual_gpu(name: str) -> bool:
    lower = name.strip().lower()
    return not lower or any(kw in lower for kw in _VIRTUAL_GPU_KEYWORDS)


def _query_windows_64bit_vram_mb() -> dict[str, int]:
    """
    Read 64-bit dedicated VRAM (`HardwareInformation.qwMemorySize`) from Windows display registry keys
    so GPUs with >4 GB VRAM do not overflow Win32_VideoController's 32-bit AdapterRAM field.
    """
    if platform.system().lower() != "windows":
        return {}
    result: dict[str, int] = {}
    try:
        import winreg  # type: ignore[import-not-found]

        class_key_path = r"SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}"
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, class_key_path) as root_key:
            idx = 0
            while True:
                try:
                    sub_name = winreg.EnumKey(root_key, idx)
                    idx += 1
                except OSError:
                    break
                if not sub_name.isdigit():
                    continue
                try:
                    with winreg.OpenKey(root_key, sub_name) as sub_key:
                        desc, _ = winreg.QueryValueEx(sub_key, "DriverDesc")
                        qw_mem, _ = winreg.QueryValueEx(sub_key, "HardwareInformation.qwMemorySize")
                        if isinstance(desc, str) and isinstance(qw_mem, int) and qw_mem > 0:
                            result[desc.strip().lower()] = int(qw_mem // (1024 * 1024))
                except OSError:
                    continue
    except Exception:
        pass
    return result


def _query_windows_gpu_via_cim() -> tuple[str | None, int | None]:
    """Query physical Windows GPU name and 64-bit dedicated total VRAM (MB), excluding virtual adapters."""
    if platform.system().lower() != "windows":
        return None, None
    try:
        cmd = [
            "powershell",
            "-NoProfile",
            "-Command",
            "Get-CimInstance Win32_VideoController | Select-Object Name,AdapterRAM | ConvertTo-Json -Compress",
        ]
        proc = subprocess.run(cmd, capture_output=True, timeout=4, check=False)
        stdout_text = (proc.stdout or b"").decode("utf-8", errors="replace").strip()
        if proc.returncode != 0 or not stdout_text:
            return None, None
        parsed = json.loads(stdout_text)
        controllers = parsed if isinstance(parsed, list) else [parsed]
        reg_vram_map = _query_windows_64bit_vram_mb()

        best_name: str | None = None
        best_vram_mb: int | None = None
        for ctrl in controllers:
            if not isinstance(ctrl, dict):
                continue
            name = str(ctrl.get("Name") or "").strip()
            if _is_virtual_gpu(name):
                continue
            vram_mb = reg_vram_map.get(name.lower())
            if vram_mb is None:
                ram_raw = ctrl.get("AdapterRAM")
                vram_mb = int(int(ram_raw) // (1024 * 1024)) if ram_raw else None
            if best_name is None or (vram_mb or 0) > (best_vram_mb or 0):
                best_name = name
                best_vram_mb = vram_mb
        return best_name, best_vram_mb
    except (OSError, ValueError, subprocess.SubprocessError):
        return None, None


def _detect_cpu_info() -> tuple[str, int]:
    cpu_name = (platform.processor() or platform.machine() or "Generic CPU").strip()
    threads = os.cpu_count() or 1
    return cpu_name, threads


def _is_torch_cuda_available() -> bool:
    try:
        import torch  # type: ignore[import-not-found]

        return bool(torch.cuda.is_available())
    except Exception:
        return False


def backend_to_provider(backend: BackendType) -> str:
    if backend == "cuda":
        return PROVIDER_CUDA
    if backend == "directml":
        return PROVIDER_DIRECTML
    return PROVIDER_CPU


def detect_hardware(device_override: str = "auto") -> HardwareInfo:
    """
    Detect best available acceleration backend at runtime:
    1. NVIDIA CUDA (`CUDAExecutionProvider` / `torch.cuda` + physical NVIDIA GPU)
    2. AMD / Intel / Windows GPU via DirectML (`DmlExecutionProvider` + physical non-virtual GPU;
       `vram_free_mb` is intentionally `None` because DirectML/CIM does not report live free VRAM)
    3. CPU fallback (`CPUExecutionProvider` / OpenCV CPU)

    Honors `device_override` (`auto`, `cuda`, `directml`, `cpu`) from `MARKCRAFT_DEVICE`.
    """
    override = (device_override or "auto").strip().lower()
    if override not in ("auto", "cuda", "directml", "cpu"):
        logger.warning("Unknown MARKCRAFT_DEVICE=%r; defaulting to 'auto'", device_override)
        override = "auto"

    providers = tuple(_get_ort_providers())
    cpu_name, cpu_threads = _detect_cpu_info()
    fallback_reasons: list[str] = []

    if override == "cpu":
        return HardwareInfo(
            backend="cpu",
            gpu_name=None,
            vram_free_mb=None,
            vram_total_mb=None,
            cpu_name=cpu_name,
            cpu_threads=cpu_threads,
            available_providers=providers,
            active_provider=PROVIDER_CPU,
            fallback_reason=None,
        )

    # 1. NVIDIA CUDA
    has_cuda_runtime = (PROVIDER_CUDA in providers) or _is_torch_cuda_available()
    if override == "cuda" or (override == "auto" and has_cuda_runtime):
        try:
            gpu_name, vram_free_mb, vram_total_mb = _query_nvidia_cuda_info()
        except Exception as exc:
            logger.warning("NVIDIA CUDA hardware probe failed: %s", exc)
            gpu_name, vram_free_mb, vram_total_mb = None, None, None

        if has_cuda_runtime and gpu_name is not None:
            return HardwareInfo(
                backend="cuda",
                gpu_name=gpu_name,
                vram_free_mb=vram_free_mb,
                vram_total_mb=vram_total_mb,
                cpu_name=cpu_name,
                cpu_threads=cpu_threads,
                available_providers=providers,
                active_provider=PROVIDER_CUDA,
                fallback_reason=None,
            )

        reason = (
            "CUDA requested or CUDAExecutionProvider present, but no active NVIDIA GPU/runtime was detected"
        )
        logger.warning("%s; falling back", reason)
        fallback_reasons.append(reason)
        if override == "cuda":
            return HardwareInfo(
                backend="cpu",
                gpu_name=None,
                vram_free_mb=None,
                vram_total_mb=None,
                cpu_name=cpu_name,
                cpu_threads=cpu_threads,
                available_providers=providers,
                active_provider=PROVIDER_CPU,
                fallback_reason=reason,
            )

    # 2. AMD / Intel / Windows DirectML
    has_dml_runtime = PROVIDER_DIRECTML in providers
    if override == "directml" or (override == "auto" and has_dml_runtime):
        try:
            gpu_name, vram_total_mb = _query_windows_gpu_via_cim()
        except Exception as exc:
            logger.warning("Windows DirectML GPU probe failed: %s", exc)
            gpu_name, vram_total_mb = None, None

        if has_dml_runtime and gpu_name is not None:
            return HardwareInfo(
                backend="directml",
                gpu_name=gpu_name,
                vram_free_mb=None,  # DirectML/CIM does not expose live free VRAM; never misreport total as free
                vram_total_mb=vram_total_mb,
                cpu_name=cpu_name,
                cpu_threads=cpu_threads,
                available_providers=providers,
                active_provider=PROVIDER_DIRECTML,
                fallback_reason="; ".join(fallback_reasons) if fallback_reasons else None,
            )

        reason = (
            "DirectML requested or DmlExecutionProvider present, but no physical non-virtual GPU/provider was available"
        )
        logger.warning("%s; falling back to CPU", reason)
        fallback_reasons.append(reason)
        if override == "directml":
            return HardwareInfo(
                backend="cpu",
                gpu_name=None,
                vram_free_mb=None,
                vram_total_mb=None,
                cpu_name=cpu_name,
                cpu_threads=cpu_threads,
                available_providers=providers,
                active_provider=PROVIDER_CPU,
                fallback_reason=reason,
            )

    # 3. CPU Fallback
    return HardwareInfo(
        backend="cpu",
        gpu_name=None,
        vram_free_mb=None,
        vram_total_mb=None,
        cpu_name=cpu_name,
        cpu_threads=cpu_threads,
        available_providers=providers,
        active_provider=PROVIDER_CPU,
        fallback_reason="; ".join(fallback_reasons) if fallback_reasons else None,
    )
