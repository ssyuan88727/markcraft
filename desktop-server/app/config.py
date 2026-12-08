"""Centralized configuration and LAN IP discovery for MarkCraft Desktop Server."""

from __future__ import annotations

import ipaddress
import os
import platform
import socket
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path

# Single Source of Truth constants aligned with Android DesktopConstants.kt
API_PREFIX: str = "/v1"
DEFAULT_HOST: str = "0.0.0.0"
DEFAULT_PORT: int = 8765
PAIR_SERVICE_UUID: str = "6f2c7b10-9c2a-4d7f-a8c1-406071000001"
PAIRING_CODE_TTL_SECONDS: int = 300
PAIRING_MAX_FAILURES: int = 5
PAIRING_LOCKOUT_SECONDS: int = 60
BLUETOOTH_MAX_PAYLOAD_BYTES: int = 4096
DEFAULT_ORPHAN_JOB_TTL_SECONDS: float = 1800.0
DEFAULT_COMPLETED_JOB_RETENTION_SECONDS: float = 3600.0
DEFAULT_DETECT_MODEL_FILENAME: str = "watermark_detect.onnx"
DEFAULT_INPAINT_MODEL_FILENAME: str = "big-lama.pt"
MAX_IMAGE_UPLOAD_BYTES: int = 64 * 1024 * 1024  # 64 MB
MAX_MASK_UPLOAD_BYTES: int = 16 * 1024 * 1024   # 16 MB
UPLOAD_READ_CHUNK_BYTES: int = 1024 * 1024      # 1 MB chunked reads
MAX_IMAGE_PIXELS: int = 64_000_000              # 64 MP decompression bomb ceiling
MAX_ONNX_DYNAMIC_SIDE: int = 2048               # Max long-edge for dynamic ONNX inpainting
MAX_BATCH_SIZE: int = 100                       # Max items per batch job (aligned with Android BatchConstants)
PAIRING_GLOBAL_MAX_FAILURES: int = PAIRING_MAX_FAILURES * 3

_VIRTUAL_ADAPTER_KEYWORDS = (
    "virtual",
    "vmware",
    "vbox",
    "virtualbox",
    "hyper-v",
    "vethernet",
    "wsl",
    "docker",
    "loopback",
    "tailscale",
    "zerotier",
    "wireguard",
    "nordlynx",
    "bluetooth",
    "teredo",
    "isatap",
)


def is_usable_lan_ipv4(ip_str: str) -> bool:
    """Return True if ip_str is a usable private LAN IPv4 (excludes loopback and link-local)."""
    try:
        addr = ipaddress.IPv4Address(ip_str.strip())
    except ValueError:
        return False
    if addr.is_loopback or addr.is_link_local or addr.is_multicast or addr.is_unspecified:
        return False
    return addr.is_private


def detect_lan_ipv4_addresses() -> list[str]:
    """
    Auto-detect active local LAN IPv4 addresses on the desktop machine.
    Excludes loopback (127.0.0.1), link-local (169.254.x.x), and virtual/disconnected adapters.
    """
    discovered: list[str] = []

    # 1. Preferred outbound LAN IP via UDP socket connect trick (no packet sent)
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(0.5)
            s.connect(("8.8.8.8", 80))
            primary_ip = s.getsockname()[0]
            if is_usable_lan_ipv4(primary_ip) and primary_ip not in discovered:
                discovered.append(primary_ip)
    except OSError:
        pass

    # 2. Windows ipconfig scan to skip virtual / disconnected adapters
    if platform.system().lower() == "windows":
        try:
            proc = subprocess.run(
                ["ipconfig"],
                capture_output=True,
                timeout=3,
                check=False,
            )
            stdout_text = (proc.stdout or b"").decode("mbcs", errors="replace")
            current_adapter = ""
            for raw_line in stdout_text.splitlines():
                line = raw_line.strip()
                if raw_line and not raw_line.startswith(" ") and raw_line.endswith(":"):
                    current_adapter = line.lower()
                    continue
                if any(kw in current_adapter for kw in _VIRTUAL_ADAPTER_KEYWORDS):
                    continue
                if "ipv4" in line.lower() and ":" in line:
                    candidate = line.split(":", 1)[1].strip().split("(")[0].strip()
                    if is_usable_lan_ipv4(candidate) and candidate not in discovered:
                        discovered.append(candidate)
        except (OSError, subprocess.SubprocessError):
            pass

    # 3. Fallback via hostname resolution
    try:
        _, _, ips = socket.gethostbyname_ex(socket.gethostname())
        for ip in ips:
            if is_usable_lan_ipv4(ip) and ip not in discovered:
                discovered.append(ip)
    except OSError:
        pass

    return discovered


def resolve_app_base_dir() -> Path:
    """
    Resolve persistent application root directory for both source and PyInstaller frozen modes.
    - Frozen (`sys.frozen`): directory containing the executable (`sys.executable`), NOT `_MEIPASS`.
    - Source: `desktop-server/` (parent directory of `app/`).
    """
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent.parent


@dataclass(frozen=True)
class ServerConfig:
    """Runtime settings for MarkCraft Desktop Server."""

    base_dir: Path = field(default_factory=resolve_app_base_dir)
    host: str = field(default_factory=lambda: os.getenv("MARKCRAFT_HOST", DEFAULT_HOST))
    port: int = field(default_factory=lambda: int(os.getenv("MARKCRAFT_PORT", str(DEFAULT_PORT))))
    device_override: str = field(default_factory=lambda: os.getenv("MARKCRAFT_DEVICE", "auto").strip().lower())
    server_name: str = field(
        default_factory=lambda: os.getenv("MARKCRAFT_SERVER_NAME", socket.gethostname() or "MarkCraft-Desktop")
    )
    pairing_ttl_seconds: int = PAIRING_CODE_TTL_SECONDS
    pairing_max_failures: int = PAIRING_MAX_FAILURES
    pairing_lockout_seconds: int = PAIRING_LOCKOUT_SECONDS
    orphan_job_ttl_seconds: float = field(
        default_factory=lambda: float(
            os.getenv("MARKCRAFT_JOB_TTL_SECONDS", str(DEFAULT_ORPHAN_JOB_TTL_SECONDS))
        )
    )
    completed_job_retention_seconds: float = field(
        default_factory=lambda: float(
            os.getenv("MARKCRAFT_JOB_RETENTION_SECONDS", str(DEFAULT_COMPLETED_JOB_RETENTION_SECONDS))
        )
    )
    pairing_global_max_failures: int = PAIRING_GLOBAL_MAX_FAILURES
    max_image_upload_bytes: int = MAX_IMAGE_UPLOAD_BYTES
    max_mask_upload_bytes: int = MAX_MASK_UPLOAD_BYTES
    max_image_pixels: int = MAX_IMAGE_PIXELS
    max_onnx_dynamic_side: int = MAX_ONNX_DYNAMIC_SIDE
    enable_bluetooth_rfcomm: bool = field(
        default_factory=lambda: os.getenv("MARKCRAFT_ENABLE_BLUETOOTH", "true").strip().lower() in ("1", "true", "yes")
    )
    detect_model_path_override: str | None = field(
        default_factory=lambda: os.getenv("MARKCRAFT_DETECT_MODEL_PATH") or None
    )
    inpaint_model_path_override: str | None = field(
        default_factory=lambda: (
            os.getenv("MARKCRAFT_INPAINT_MODEL_PATH")
            or os.getenv("MARKCRAFT_LAMA_MODEL_PATH")
            or None
        )
    )

    @property
    def data_dir(self) -> Path:
        return self.base_dir / "data"

    @property
    def backups_dir(self) -> Path:
        return self.base_dir / "backups"

    @property
    def uploads_dir(self) -> Path:
        return self.data_dir / "uploads"

    @property
    def auth_state_path(self) -> Path:
        return self.data_dir / "auth_state.json"

    @property
    def logs_dir(self) -> Path:
        return self.base_dir / "logs"

    @property
    def models_dir(self) -> Path:
        return self.base_dir / "models"

    @property
    def weights_dir(self) -> Path:
        return self.models_dir / "weights"

    @property
    def detect_model_path(self) -> Path:
        if self.detect_model_path_override:
            return Path(self.detect_model_path_override)
        return self.weights_dir / DEFAULT_DETECT_MODEL_FILENAME

    @property
    def inpaint_model_path(self) -> Path:
        """
        Resolve the LaMa inpainting weight path.
        Priority:
        1. Explicit override (`MARKCRAFT_INPAINT_MODEL_PATH` / `MARKCRAFT_LAMA_MODEL_PATH`)
        2. Primary default: `desktop-server/models/weights/big-lama.pt`
        3. Compatibility fallbacks: `desktop-server/weights/big-lama.pt`, `desktop-server/models/big-lama.pt`
        """
        if self.inpaint_model_path_override:
            return Path(self.inpaint_model_path_override)
        primary = self.weights_dir / DEFAULT_INPAINT_MODEL_FILENAME
        if primary.is_file():
            return primary
        for fallback in (
            self.base_dir / "weights" / DEFAULT_INPAINT_MODEL_FILENAME,
            self.models_dir / DEFAULT_INPAINT_MODEL_FILENAME,
        ):
            if fallback.is_file():
                return fallback
        return primary

    def ensure_directories(self) -> None:
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.backups_dir.mkdir(parents=True, exist_ok=True)
        self.uploads_dir.mkdir(parents=True, exist_ok=True)
        self.weights_dir.mkdir(parents=True, exist_ok=True)
        self.logs_dir.mkdir(parents=True, exist_ok=True)
