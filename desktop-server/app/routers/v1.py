"""MarkCraft Desktop Server API v1 endpoints 100% aligned with Android DesktopApiClient.kt."""

from __future__ import annotations

import json
import logging
from typing import Any

from fastapi import APIRouter, Depends, File, Form, HTTPException, Request, UploadFile, status
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse

from app.auth import AuthManager, require_bearer_token
from app.config import (
    API_PREFIX,
    MAX_IMAGE_PIXELS,
    MAX_IMAGE_UPLOAD_BYTES,
    MAX_MASK_UPLOAD_BYTES,
    UPLOAD_READ_CHUNK_BYTES,
    ServerConfig,
)
from app.schemas.v1 import (
    CreateJobRequest,
    CreateJobResponse,
    DetectResponse,
    HealthResponse,
    JobActionResponse,
    JobStatusResponse,
    PairRequest,
    PairResponse,
    UploadItemResponse,
    validate_watermark_config,
)
from app.services.gpu_queue import SerialGpuJobQueue
from app.services.hardware import HardwareInfo
from app.services.image_ops import ImageLimitError, detect_watermark_candidates
from app.services.onnx_engine import OnnxInferenceEngine
from app.services.storage import guess_mime_from_path, validate_safe_identifier

logger = logging.getLogger(__name__)

router = APIRouter(prefix=API_PREFIX, tags=["v1"])


def _require_safe_id(value: str, field_name: str) -> str:
    try:
        return validate_safe_identifier(value, field_name)
    except ValueError as exc:
        logger.warning("Rejected unsafe identifier for %s: %s", field_name, exc)
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail=f"非法的 {field_name} 參數格式",
        ) from exc


async def _read_upload_limited(upload: UploadFile, max_bytes: int, label: str) -> bytes:
    """Read an uploaded file in bounded chunks, aborting with HTTP 413 if it exceeds `max_bytes`."""
    buf = bytearray()
    while True:
        chunk = await upload.read(UPLOAD_READ_CHUNK_BYTES)
        if not chunk:
            break
        buf.extend(chunk)
        if len(buf) > max_bytes:
            raise HTTPException(
                status_code=status.HTTP_413_CONTENT_TOO_LARGE,
                detail=f"上傳{label}檔案大小超出上限（最大 {max_bytes // (1024 * 1024)} MB）",
            )
    return bytes(buf)


@router.get("/health", response_model=HealthResponse)
def get_health(request: Request) -> HealthResponse:
    auth: AuthManager = request.app.state.auth_manager
    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    engine: OnnxInferenceEngine | None = getattr(request.app.state, "inference_engine", None)
    if engine is not None:
        rt = engine.get_runtime_status()
        return HealthResponse(
            status="ok",
            server_id=auth.server_id,
            server_name=auth.server_name,
            gpu_name=rt.gpu_name,
            vram_free_mb=rt.vram_free_mb,
            queue_length=gpu_queue.queue_length,
            backend=rt.backend,
            active_provider=rt.active_provider,
            device_summary=rt.device_summary,
            fallback_reason=rt.fallback_reason,
            model_loaded=rt.model_loaded,
        )

    hw: HardwareInfo = request.app.state.hardware_info
    return HealthResponse(
        status="ok",
        server_id=auth.server_id,
        server_name=auth.server_name,
        gpu_name=hw.gpu_name if hw.backend != "cpu" else None,
        vram_free_mb=hw.vram_free_mb if hw.backend == "cuda" else None,
        queue_length=gpu_queue.queue_length,
        backend=hw.backend,
        active_provider=hw.active_provider,
        device_summary=hw.device_summary,
        fallback_reason=hw.fallback_reason,
        model_loaded=False,
    )


@router.post("/pair", response_model=PairResponse)
def post_pair(body: PairRequest, request: Request) -> PairResponse:
    auth: AuthManager = request.app.state.auth_manager
    client_ip = request.client.host if request.client and request.client.host else "unknown"
    issued = auth.verify_and_issue_token(
        pairing_code=body.pairing_code,
        device_name=body.device_name,
        device_id=body.device_id,
        client_ip=client_ip,
    )
    return PairResponse(**issued)


@router.post("/detect", response_model=DetectResponse)
async def post_detect(
    request: Request,
    image: UploadFile = File(...),
    _token_hash: str = Depends(require_bearer_token),
) -> DetectResponse:
    cfg: ServerConfig | None = getattr(request.app.state, "config", None)
    max_img_bytes = cfg.max_image_upload_bytes if cfg is not None else MAX_IMAGE_UPLOAD_BYTES
    max_pixels = cfg.max_image_pixels if cfg is not None else MAX_IMAGE_PIXELS
    raw_bytes = await _read_upload_limited(image, max_img_bytes, "圖片")
    if not raw_bytes:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="上傳圖片不可為空")
    engine: OnnxInferenceEngine | None = getattr(request.app.state, "inference_engine", None)
    try:
        candidates = await run_in_threadpool(
            detect_watermark_candidates,
            raw_bytes,
            engine,
            max_pixels,
        )
    except ImageLimitError as exc:
        logger.warning("Detect image rejected by pixel limit: %s", exc)
        raise HTTPException(status_code=status.HTTP_413_CONTENT_TOO_LARGE, detail="圖片像素超出系統上限") from exc
    except ValueError as exc:
        logger.warning("Detect image invalid: %s", exc)
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="無法解碼待偵測圖片") from exc
    return DetectResponse(candidates=candidates)


@router.post("/jobs", response_model=CreateJobResponse)
def post_create_job(
    body: CreateJobRequest,
    request: Request,
    token_hash: str = Depends(require_bearer_token),
) -> CreateJobResponse:
    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    job = gpu_queue.create_job(
        mode=body.mode,
        total_items=body.total_items,
        save_backup_on_server=body.save_backup_on_server,
        global_config=body.global_config,
        owner_token_hash=token_hash,
    )
    return CreateJobResponse(
        job_id=job.job_id,
        status=job.status,
        backup_dir=job.backup_dir,
    )


@router.post("/jobs/{job_id}/items", response_model=UploadItemResponse)
async def post_upload_job_item(
    job_id: str,
    request: Request,
    client_item_id: str = Form(...),
    image: UploadFile = File(...),
    mask: UploadFile | None = File(default=None),
    item_config: str | None = Form(default=None),
    token_hash: str = Depends(require_bearer_token),
) -> UploadItemResponse:
    safe_job_id = _require_safe_id(job_id, "job_id")
    safe_item_id = _require_safe_id(client_item_id, "client_item_id")

    parsed_item_config: dict[str, Any] | None = None
    if item_config and item_config.strip():
        try:
            loaded = json.loads(item_config)
            parsed_item_config = validate_watermark_config(loaded)
        except ValueError as exc:
            logger.warning("Invalid item_config JSON/values: %s", exc)
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="item_config 格式或參數無效",
            ) from exc

    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    # Fail-fast before reading potentially large image/mask upload streams
    try:
        gpu_queue.assert_can_add_item(safe_job_id, safe_item_id, owner_token_hash=token_hash)
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="找不到指定任務") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="無權存取此任務") from exc
    except ValueError as exc:
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail=str(exc)) from exc

    cfg: ServerConfig | None = getattr(request.app.state, "config", None)
    max_img_bytes = cfg.max_image_upload_bytes if cfg is not None else MAX_IMAGE_UPLOAD_BYTES
    max_mask_bytes = cfg.max_mask_upload_bytes if cfg is not None else MAX_MASK_UPLOAD_BYTES

    image_bytes = await _read_upload_limited(image, max_img_bytes, "圖片")
    if not image_bytes:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="上傳圖片不可為空")

    mask_bytes = await _read_upload_limited(mask, max_mask_bytes, "遮罩") if mask is not None else None

    try:
        await run_in_threadpool(
            gpu_queue.add_item,
            safe_job_id,
            safe_item_id,
            image.filename or f"{safe_item_id}.jpg",
            image_bytes,
            mask_bytes,
            parsed_item_config,
            token_hash,
        )
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="找不到指定任務") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="無權存取此任務") from exc
    except ValueError as exc:
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail=str(exc)) from exc

    return UploadItemResponse(ok=True, client_item_id=safe_item_id)


@router.post("/jobs/{job_id}/start", response_model=JobActionResponse)
def post_start_job(
    job_id: str,
    request: Request,
    token_hash: str = Depends(require_bearer_token),
) -> JobActionResponse:
    safe_job_id = _require_safe_id(job_id, "job_id")
    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    try:
        job = gpu_queue.start_job(safe_job_id, owner_token_hash=token_hash)
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="找不到指定任務") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="無權存取此任務") from exc
    except ValueError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc
    return JobActionResponse(ok=True, job_id=job.job_id, status=job.status)  # type: ignore[arg-type]


@router.get("/jobs/{job_id}", response_model=JobStatusResponse)
def get_job_status(
    job_id: str,
    request: Request,
    token_hash: str = Depends(require_bearer_token),
) -> JobStatusResponse:
    safe_job_id = _require_safe_id(job_id, "job_id")
    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    try:
        return gpu_queue.get_status(safe_job_id, owner_token_hash=token_hash)
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="找不到指定任務") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="無權存取此任務") from exc


@router.post("/jobs/{job_id}/cancel", response_model=JobActionResponse)
def post_cancel_job(
    job_id: str,
    request: Request,
    token_hash: str = Depends(require_bearer_token),
) -> JobActionResponse:
    safe_job_id = _require_safe_id(job_id, "job_id")
    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    try:
        job = gpu_queue.cancel_job(safe_job_id, owner_token_hash=token_hash)
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="找不到指定任務") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="無權存取此任務") from exc
    return JobActionResponse(ok=True, job_id=job.job_id, status=job.status)  # type: ignore[arg-type]


@router.get("/jobs/{job_id}/items/{client_item_id}/result")
def get_item_result(
    job_id: str,
    client_item_id: str,
    request: Request,
    token_hash: str = Depends(require_bearer_token),
) -> FileResponse:
    safe_job_id = _require_safe_id(job_id, "job_id")
    safe_item_id = _require_safe_id(client_item_id, "client_item_id")
    gpu_queue: SerialGpuJobQueue = request.app.state.gpu_queue
    try:
        result_path = gpu_queue.get_result_path(safe_job_id, safe_item_id, owner_token_hash=token_hash)
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="找不到指定任務") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="無權存取此任務") from exc
    except FileNotFoundError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="任務結果尚未就緒或不存在") from exc

    media_type = guess_mime_from_path(result_path)
    return FileResponse(path=result_path, media_type=media_type, filename=result_path.name)
