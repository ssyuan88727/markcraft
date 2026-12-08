"""API v1 Pydantic schemas 100% aligned with the sealed Android DesktopApiClient.kt contract."""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field, field_validator

# Canonical unified status enum shared across Job & Item responses:
# - PENDING    : created/queued, waiting to be processed
# - PROCESSING : currently being processed by the serial worker
# - COMPLETED  : finished (when some items failed, partial failure is expressed via
#                status="COMPLETED" + completed_count > 0 + failed_count > 0 + items[].status="FAILED",
#                which Android DesktopRemoteBatchRunner maps to BatchJobStatus.COMPLETED_WITH_ERRORS)
# - SKIPPED    : skipped item
# - FAILED     : all items failed, fatal error, or orphan TTL expired before completion
# - CANCELLED  : cancelled by user
CanonicalStatus = Literal["PENDING", "PROCESSING", "COMPLETED", "SKIPPED", "FAILED", "CANCELLED"]


class HealthResponse(BaseModel):
    status: str = "ok"
    server_id: str
    server_name: str
    gpu_name: str | None = None
    vram_free_mb: int | None = None
    queue_length: int = 0
    # Supplemental hardware & ONNX runtime telemetry (safely ignored by Android if unused)
    backend: Literal["cuda", "directml", "cpu"] = "cpu"
    active_provider: str = "CPUExecutionProvider"
    device_summary: str = ""
    fallback_reason: str | None = None
    model_loaded: bool = False


class PairRequest(BaseModel):
    """Aligned with Android DesktopApiClient.pair() which sends pairing_code + device_name."""

    pairing_code: str = Field(..., min_length=1)
    device_name: str = Field(default="Android Phone")
    device_id: str | None = Field(default=None)


class PairResponse(BaseModel):
    server_id: str
    server_name: str
    access_token: str


class DetectedCandidate(BaseModel):
    norm_left: float = Field(..., ge=0.0, le=1.0)
    norm_top: float = Field(..., ge=0.0, le=1.0)
    norm_right: float = Field(..., ge=0.0, le=1.0)
    norm_bottom: float = Field(..., ge=0.0, le=1.0)
    score: float = Field(..., ge=0.0, le=1.0)
    label: str = "TEXT"


class DetectResponse(BaseModel):
    candidates: list[DetectedCandidate] = Field(default_factory=list)


_VALID_TEXT_ALIGNMENTS = frozenset({"left", "center", "right"})


def validate_watermark_config(cfg: dict[str, Any] | None) -> dict[str, Any] | None:
    """Validate optional WatermarkPreset fields shared by global_config and item_config."""
    if cfg is None:
        return None
    if not isinstance(cfg, dict):
        raise ValueError("watermark config 必須為 JSON 物件")

    if "text_alignment" in cfg and cfg["text_alignment"] is not None:
        align = str(cfg["text_alignment"]).strip().lower()
        if align not in _VALID_TEXT_ALIGNMENTS:
            raise ValueError("text_alignment 僅允許 left、center 或 right")

    if "opacity" in cfg and cfg["opacity"] is not None:
        val = float(cfg["opacity"])
        if not (0.0 <= val <= 1.0):
            raise ValueError("opacity 必須介於 0.0 與 1.0 之間")

    if "short_edge_scale_ratio" in cfg and cfg["short_edge_scale_ratio"] is not None:
        val = float(cfg["short_edge_scale_ratio"])
        if not (0.0 < val <= 0.5):
            raise ValueError("short_edge_scale_ratio 必須介於 0.0（不含）與 0.5 之間")

    if "margin_ratio" in cfg and cfg["margin_ratio"] is not None:
        val = float(cfg["margin_ratio"])
        if not (0.0 <= val <= 0.4):
            raise ValueError("margin_ratio 必須介於 0.0 與 0.4 之間")

    if "shadow_radius_ratio" in cfg and cfg["shadow_radius_ratio"] is not None:
        val = float(cfg["shadow_radius_ratio"])
        if not (0.0 <= val <= 1.0):
            raise ValueError("shadow_radius_ratio 必須介於 0.0 與 1.0 之間")

    return cfg


class CreateJobRequest(BaseModel):
    mode: Literal["ADD", "REMOVE"]
    total_items: int = Field(..., ge=1, le=100)
    save_backup_on_server: bool = True
    global_config: dict[str, Any] | None = None

    @field_validator("global_config")
    @classmethod
    def _check_global_config(cls, v: dict[str, Any] | None) -> dict[str, Any] | None:
        return validate_watermark_config(v)


class CreateJobResponse(BaseModel):
    job_id: str
    status: CanonicalStatus = "PENDING"
    backup_dir: str | None = None


class UploadItemResponse(BaseModel):
    ok: bool = True
    client_item_id: str


class JobActionResponse(BaseModel):
    ok: bool = True
    job_id: str
    status: CanonicalStatus


class RemoteItemStatus(BaseModel):
    client_item_id: str
    status: CanonicalStatus
    error_message: str | None = None


class JobStatusResponse(BaseModel):
    job_id: str
    status: CanonicalStatus
    backup_dir: str | None = None
    completed_count: int = 0
    failed_count: int = 0
    total_count: int = 0
    items: list[RemoteItemStatus] = Field(default_factory=list)
