"""
Single-worker serial GPU/CPU batch job queue (Concurrency = 1) with:
- Strict separation of cancellation vs. TTL reaping flags (zero status overwrite races)
- Lightweight `queue_length` counting only started PENDING/PROCESSING jobs (zero sync disk I/O)
- Safe per-item staging upload cleanup (preserving partial completed results until retention expires)
- Per-job Bearer token ownership isolation, item count caps, empty-start guard, and sanitized errors
"""

from __future__ import annotations

import logging
import queue
import threading
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING, Any, Callable

from app.config import (
    DEFAULT_COMPLETED_JOB_RETENTION_SECONDS,
    DEFAULT_ORPHAN_JOB_TTL_SECONDS,
    MAX_BATCH_SIZE,
    MAX_IMAGE_PIXELS,
)
from app.schemas.v1 import JobStatusResponse, RemoteItemStatus
from app.services.image_ops import ImageLimitError, inpaint_watermark, render_text_watermark
from app.services.storage import JobStorageManager, validate_safe_identifier

if TYPE_CHECKING:
    from app.services.onnx_engine import OnnxInferenceEngine

logger = logging.getLogger(__name__)


def _sanitize_item_error(exc: Exception) -> str:
    """Convert internal exception into a safe public message without leaking host file paths."""
    if isinstance(exc, ImageLimitError):
        return "圖片像素或檔案大小超出系統上限"
    if isinstance(exc, ValueError):
        msg = str(exc).strip()
        if msg and "/" not in msg and "\\" not in msg and ":" not in msg:
            return msg
        return "影像格式或參數無效"
    return "影像處理失敗，請檢視桌機伺服器日誌"


@dataclass
class JobItemRecord:
    client_item_id: str
    display_name: str
    source_path: Path
    mask_path: Path | None = None
    item_config: dict[str, Any] | None = None
    status: str = "PENDING"  # PENDING | PROCESSING | COMPLETED | SKIPPED | FAILED | CANCELLED
    output_path: Path | None = None
    error_message: str | None = None


@dataclass
class JobRecord:
    job_id: str
    mode: str  # "ADD" | "REMOVE"
    total_items: int
    save_backup_on_server: bool
    global_config: dict[str, Any] | None
    output_dir: Path
    backup_dir: str | None
    created_at: float
    updated_at: float
    owner_token_hash: str = ""
    status: str = "PENDING"  # PENDING | PROCESSING | COMPLETED | SKIPPED | FAILED | CANCELLED
    started: bool = False
    cancel_requested: bool = False
    expired_reaped: bool = False
    worker_active: bool = False
    terminal_at: float | None = None
    items: dict[str, JobItemRecord] = field(default_factory=dict)
    item_order: list[str] = field(default_factory=list)


class SerialGpuJobQueue:
    """Thread-safe serial job queue (concurrency = 1) with race-free cancellation, TTL reaping, and cleanup."""

    def __init__(
        self,
        storage: JobStorageManager,
        orphan_ttl_seconds: float = DEFAULT_ORPHAN_JOB_TTL_SECONDS,
        clock: Callable[[], float] = time.time,
        reaper_interval_seconds: float = 30.0,
        inference_engine: OnnxInferenceEngine | None = None,
        completed_job_retention_seconds: float = DEFAULT_COMPLETED_JOB_RETENTION_SECONDS,
        max_image_pixels: int = MAX_IMAGE_PIXELS,
    ) -> None:
        self._storage = storage
        self._inference_engine = inference_engine
        self._orphan_ttl_seconds = max(0.01, float(orphan_ttl_seconds))
        self._completed_job_retention_seconds = max(0.01, float(completed_job_retention_seconds))
        self._max_image_pixels = int(max_image_pixels)
        self._clock = clock
        self._reaper_interval_seconds = max(0.05, float(reaper_interval_seconds))
        self._lock = threading.RLock()
        self._jobs: dict[str, JobRecord] = {}
        self._queue: queue.Queue[str | None] = queue.Queue()
        self._stop_event = threading.Event()
        self._worker_thread: threading.Thread | None = None
        self._reaper_thread: threading.Thread | None = None

    def start(self) -> None:
        self._stop_event.clear()
        if self._worker_thread is None or not self._worker_thread.is_alive():
            self._worker_thread = threading.Thread(
                target=self._worker_loop,
                name="markcraft-gpu-worker",
                daemon=True,
            )
            self._worker_thread.start()
        if self._reaper_thread is None or not self._reaper_thread.is_alive():
            self._reaper_thread = threading.Thread(
                target=self._reaper_loop,
                name="markcraft-job-ttl-reaper",
                daemon=True,
            )
            self._reaper_thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        self._queue.put(None)
        if self._worker_thread is not None:
            self._worker_thread.join(timeout=3.0)
            self._worker_thread = None
        if self._reaper_thread is not None:
            self._reaper_thread.join(timeout=2.0)
            self._reaper_thread = None

    @staticmethod
    def _assert_owner(job: JobRecord, owner_token_hash: str | None) -> None:
        if owner_token_hash is not None and job.owner_token_hash and job.owner_token_hash != owner_token_hash:
            raise PermissionError("無權存取其他裝置建立之任務")

    @property
    def queue_length(self) -> int:
        """
        Lightweight in-memory count of started jobs waiting or actively processing (R1-L2).
        Never triggers synchronous disk deletion during /v1/health polls.
        """
        with self._lock:
            return sum(
                1
                for j in self._jobs.values()
                if j.started and j.status in ("PENDING", "PROCESSING")
            )

    def reap_expired_jobs(self) -> list[str]:
        """
        1. Reclaim orphan (never-started) or stalled (non-terminal beyond TTL) jobs.
           - If a job already has completed items and `save_backup_on_server=False`, only delete
             staging input files so completed results remain downloadable until retention expires.
           - Never delete directories while `worker_active` is True.
        2. Evict terminal jobs past `completed_job_retention_seconds` from memory and clean up
           their `data/uploads/<job_id>/` staging directories (preserving `backups/` untouched).
        """
        now = self._clock()
        reaped_ids: list[str] = []
        full_upload_dirs_to_clean: list[str] = []
        inputs_only_to_clean: list[tuple[Path | None, Path | None]] = []
        evicted_ids: list[str] = []

        with self._lock:
            for job in list(self._jobs.values()):
                if job.status in ("PENDING", "PROCESSING"):
                    if (now - job.updated_at) < self._orphan_ttl_seconds:
                        continue
                    reason = (
                        "任務逾時未啟動，已由系統自動回收"
                        if not job.started
                        else "任務執行逾時，已由系統自動回收"
                    )
                    job.expired_reaped = True
                    for cid in job.item_order:
                        item = job.items[cid]
                        if item.status in ("PENDING", "PROCESSING"):
                            item.status = "FAILED"
                            item.error_message = reason

                    completed = sum(1 for i in job.items.values() if i.status == "COMPLETED")
                    job.status = "COMPLETED" if completed > 0 else "FAILED"
                    job.updated_at = now
                    job.terminal_at = now
                    reaped_ids.append(job.job_id)

                    if not job.worker_active:
                        if completed > 0 and not job.save_backup_on_server:
                            # Preserve uploads/<job_id>/results/ for completed items; clean inputs only
                            for item in job.items.values():
                                inputs_only_to_clean.append((item.source_path, item.mask_path))
                        else:
                            full_upload_dirs_to_clean.append(job.job_id)
                else:
                    if (
                        not job.worker_active
                        and job.terminal_at is not None
                        and (now - job.terminal_at) >= self._completed_job_retention_seconds
                    ):
                        evicted_ids.append(job.job_id)
                        full_upload_dirs_to_clean.append(job.job_id)

            for eid in evicted_ids:
                self._jobs.pop(eid, None)

        for jid in reaped_ids:
            logger.warning("Reaped expired/orphan job %s (TTL=%ss)", jid, self._orphan_ttl_seconds)
        for src_p, mask_p in inputs_only_to_clean:
            self._storage.cleanup_item_inputs(src_p, mask_p)
        for jid in full_upload_dirs_to_clean:
            self._storage.cleanup_upload_dir(jid)

        return reaped_ids

    def create_job(
        self,
        mode: str,
        total_items: int,
        save_backup_on_server: bool,
        global_config: dict[str, Any] | None,
        owner_token_hash: str = "",
    ) -> JobRecord:
        self.reap_expired_jobs()
        now = self._clock()
        job_id = f"job_{uuid.uuid4().hex[:12]}"
        output_dir, backup_dir = self._storage.create_backup_dir(job_id, save_backup_on_server)
        record = JobRecord(
            job_id=job_id,
            mode=mode,
            total_items=total_items,
            save_backup_on_server=save_backup_on_server,
            global_config=global_config,
            output_dir=output_dir,
            backup_dir=backup_dir,
            created_at=now,
            updated_at=now,
            owner_token_hash=owner_token_hash,
            status="PENDING",
        )
        with self._lock:
            self._jobs[job_id] = record
        return record

    def assert_can_add_item(
        self,
        job_id: str,
        client_item_id: str,
        owner_token_hash: str | None = None,
    ) -> None:
        """Fail-fast check before reading large upload streams."""
        safe_job_id = validate_safe_identifier(job_id, "job_id")
        safe_item_id = validate_safe_identifier(client_item_id, "client_item_id")
        with self._lock:
            job = self._jobs.get(safe_job_id)
            if job is None:
                raise KeyError(f"Job not found: {safe_job_id}")
            self._assert_owner(job, owner_token_hash)
            if (
                job.started
                or job.cancel_requested
                or job.expired_reaped
                or job.status in ("COMPLETED", "FAILED", "CANCELLED")
            ):
                raise ValueError("任務已開始或已結束，無法再上傳新項目")
            max_allowed = min(MAX_BATCH_SIZE, max(1, job.total_items))
            if safe_item_id not in job.items and len(job.items) >= max_allowed:
                raise ValueError("已達此批次任務張數上限")

    def add_item(
        self,
        job_id: str,
        client_item_id: str,
        display_name: str,
        image_bytes: bytes,
        mask_bytes: bytes | None,
        item_config: dict[str, Any] | None,
        owner_token_hash: str | None = None,
    ) -> JobItemRecord:
        safe_job_id = validate_safe_identifier(job_id, "job_id")
        safe_item_id = validate_safe_identifier(client_item_id, "client_item_id")
        self.assert_can_add_item(safe_job_id, safe_item_id, owner_token_hash=owner_token_hash)

        src_path = self._storage.save_uploaded_file(safe_job_id, safe_item_id, display_name, image_bytes)
        mask_path = (
            self._storage.save_uploaded_mask(safe_job_id, safe_item_id, mask_bytes)
            if mask_bytes
            else None
        )
        item = JobItemRecord(
            client_item_id=safe_item_id,
            display_name=display_name or src_path.name,
            source_path=src_path,
            mask_path=mask_path,
            item_config=item_config,
        )
        with self._lock:
            job = self._jobs.get(safe_job_id)
            if job is None:
                self._storage.cleanup_item_inputs(src_path, mask_path)
                raise KeyError(f"Job not found: {safe_job_id}")
            max_allowed = min(MAX_BATCH_SIZE, max(1, job.total_items))
            if (
                job.started
                or job.cancel_requested
                or job.expired_reaped
                or job.status in ("COMPLETED", "FAILED", "CANCELLED")
                or (safe_item_id not in job.items and len(job.items) >= max_allowed)
            ):
                self._storage.cleanup_item_inputs(src_path, mask_path)
                raise ValueError("任務狀態不允許或已達張數上限")
            if safe_item_id not in job.items:
                job.item_order.append(safe_item_id)
            job.items[safe_item_id] = item
            job.updated_at = self._clock()
        return item

    def start_job(self, job_id: str, owner_token_hash: str | None = None) -> JobRecord:
        safe_job_id = validate_safe_identifier(job_id, "job_id")
        self.reap_expired_jobs()
        with self._lock:
            job = self._jobs.get(safe_job_id)
            if job is None:
                raise KeyError(f"Job not found: {safe_job_id}")
            self._assert_owner(job, owner_token_hash)
            if job.cancel_requested or job.expired_reaped or job.status in ("CANCELLED", "FAILED", "COMPLETED"):
                return job
            if not job.started:
                if len(job.item_order) == 0:
                    raise ValueError("任務尚未上傳任何圖片，無法啟動")
                job.started = True
                job.status = "PENDING"
                job.updated_at = self._clock()
                self._queue.put(safe_job_id)
            return job

    def cancel_job(self, job_id: str, owner_token_hash: str | None = None) -> JobRecord:
        safe_job_id = validate_safe_identifier(job_id, "job_id")
        inputs_to_clean: list[tuple[Path | None, Path | None]] = []
        with self._lock:
            job = self._jobs.get(safe_job_id)
            if job is None:
                raise KeyError(f"Job not found: {safe_job_id}")
            self._assert_owner(job, owner_token_hash)
            if job.expired_reaped or job.status in ("COMPLETED", "FAILED", "CANCELLED"):
                return job
            job.cancel_requested = True
            for item_id in job.item_order:
                item = job.items[item_id]
                if item.status == "PENDING":
                    item.status = "CANCELLED"
                    inputs_to_clean.append((item.source_path, item.mask_path))
            if job.status in ("PENDING", "PROCESSING"):
                job.status = "CANCELLED"
            now = self._clock()
            job.updated_at = now
            job.terminal_at = now

        for src_p, mask_p in inputs_to_clean:
            self._storage.cleanup_item_inputs(src_p, mask_p)
        return job

    def get_status(self, job_id: str, owner_token_hash: str | None = None) -> JobStatusResponse:
        safe_job_id = validate_safe_identifier(job_id, "job_id")
        self.reap_expired_jobs()
        with self._lock:
            job = self._jobs.get(safe_job_id)
            if job is None:
                raise KeyError(f"Job not found: {safe_job_id}")
            self._assert_owner(job, owner_token_hash)
            items_resp = [
                RemoteItemStatus(
                    client_item_id=job.items[cid].client_item_id,
                    status=job.items[cid].status,  # type: ignore[arg-type]
                    error_message=job.items[cid].error_message,
                )
                for cid in job.item_order
            ]
            completed_count = sum(1 for i in items_resp if i.status == "COMPLETED")
            failed_count = sum(1 for i in items_resp if i.status == "FAILED")
            return JobStatusResponse(
                job_id=job.job_id,
                status=job.status,  # type: ignore[arg-type]
                backup_dir=job.backup_dir,
                completed_count=completed_count,
                failed_count=failed_count,
                total_count=max(job.total_items, len(items_resp)),
                items=items_resp,
            )

    def get_result_path(
        self,
        job_id: str,
        client_item_id: str,
        owner_token_hash: str | None = None,
    ) -> Path:
        safe_job_id = validate_safe_identifier(job_id, "job_id")
        safe_item_id = validate_safe_identifier(client_item_id, "client_item_id")
        with self._lock:
            job = self._jobs.get(safe_job_id)
            if job is None:
                raise KeyError(f"Job not found: {safe_job_id}")
            self._assert_owner(job, owner_token_hash)
            item = job.items.get(safe_item_id)
            if item is None or item.status != "COMPLETED" or item.output_path is None:
                raise FileNotFoundError("任務結果尚未就緒或不存在")
            if not item.output_path.exists():
                raise FileNotFoundError("任務結果檔案不存在")
            return item.output_path

    def _reaper_loop(self) -> None:
        while not self._stop_event.wait(self._reaper_interval_seconds):
            try:
                self.reap_expired_jobs()
            except Exception as exc:
                logger.warning("Job TTL reaper error: %s", exc)

    def _worker_loop(self) -> None:
        while not self._stop_event.is_set():
            job_id = self._queue.get()
            if job_id is None:
                self._queue.task_done()
                break
            try:
                self._process_job(job_id)
            except Exception as exc:
                logger.exception("Unhandled error while processing job %s: %s", job_id, exc)
                with self._lock:
                    job = self._jobs.get(job_id)
                    if job is not None and not job.cancel_requested and not job.expired_reaped:
                        if job.status not in ("CANCELLED", "COMPLETED"):
                            now = self._clock()
                            job.status = "FAILED"
                            job.updated_at = now
                            job.terminal_at = now
            finally:
                self._queue.task_done()

    def _process_job(self, job_id: str) -> None:
        with self._lock:
            job = self._jobs.get(job_id)
            if job is None:
                return
            if job.expired_reaped or job.status == "FAILED":
                return
            if job.cancel_requested or job.status == "CANCELLED":
                for cid in job.item_order:
                    if job.items[cid].status == "PENDING":
                        job.items[cid].status = "CANCELLED"
                job.status = "CANCELLED"
                now = self._clock()
                job.updated_at = now
                job.terminal_at = now
                return
            job.worker_active = True
            job.status = "PROCESSING"
            job.updated_at = self._clock()
            item_ids = list(job.item_order)

        remaining_inputs_to_clean: list[tuple[Path | None, Path | None]] = []
        cleanup_full_upload_dir = False
        try:
            for cid in item_ids:
                with self._lock:
                    if self._stop_event.is_set():
                        if not job.cancel_requested and not job.expired_reaped:
                            now = self._clock()
                            job.status = "FAILED"
                            job.updated_at = now
                            job.terminal_at = now
                        return
                    if job.expired_reaped:
                        completed_so_far = sum(1 for i in job.items.values() if i.status == "COMPLETED")
                        if completed_so_far > 0 and not job.save_backup_on_server:
                            for rem_id in item_ids:
                                remaining_inputs_to_clean.append(
                                    (job.items[rem_id].source_path, job.items[rem_id].mask_path)
                                )
                        else:
                            cleanup_full_upload_dir = True
                        return
                    if job.cancel_requested:
                        for rem_id in item_ids:
                            rem = job.items[rem_id]
                            if rem.status == "PENDING":
                                rem.status = "CANCELLED"
                                remaining_inputs_to_clean.append((rem.source_path, rem.mask_path))
                        now = self._clock()
                        job.status = "CANCELLED"
                        job.updated_at = now
                        job.terminal_at = now
                        return
                    item = job.items[cid]
                    if item.status != "PENDING":
                        continue
                    item.status = "PROCESSING"
                    job.updated_at = self._clock()
                    mode = job.mode
                    effective_config = item.item_config or job.global_config
                    output_dir = job.output_dir
                    src_path = item.source_path
                    mask_path = item.mask_path
                    display_name = item.display_name

                out_path: Path | None = None
                try:
                    out_path = self._storage.resolve_output_path(
                        output_dir=output_dir,
                        original_display_name=display_name,
                        mode=mode,
                        preferred_ext=src_path.suffix or ".jpg",
                    )
                    if mode == "ADD":
                        render_text_watermark(
                            src_path,
                            out_path,
                            effective_config,
                            max_pixels=self._max_image_pixels,
                        )
                    else:
                        inpaint_watermark(
                            src_path,
                            mask_path,
                            out_path,
                            engine=self._inference_engine,
                            max_pixels=self._max_image_pixels,
                        )

                    discard_output = False
                    with self._lock:
                        if job.cancel_requested:
                            item.status = "CANCELLED"
                            discard_output = True  # Always discard cancelled in-flight output (R2-NEW-L2)
                            for rem_id in item_ids:
                                rem = job.items[rem_id]
                                if rem.status == "PENDING":
                                    rem.status = "CANCELLED"
                                    remaining_inputs_to_clean.append((rem.source_path, rem.mask_path))
                        elif job.expired_reaped or job.status != "PROCESSING" or item.status != "PROCESSING":
                            discard_output = True
                            completed_so_far = sum(1 for i in job.items.values() if i.status == "COMPLETED")
                            if job.expired_reaped:
                                if completed_so_far > 0 and not job.save_backup_on_server:
                                    for rem_id in item_ids:
                                        remaining_inputs_to_clean.append(
                                            (job.items[rem_id].source_path, job.items[rem_id].mask_path)
                                        )
                                else:
                                    cleanup_full_upload_dir = True
                        else:
                            item.output_path = out_path
                            item.status = "COMPLETED"
                            job.updated_at = self._clock()

                    if discard_output and out_path is not None:
                        try:
                            out_path.unlink(missing_ok=True)
                        except OSError:
                            pass
                except Exception as exc:
                    logger.warning("Job %s item %s failed: %s", job_id, cid, exc)
                    sanitized = _sanitize_item_error(exc)
                    with self._lock:
                        if not job.cancel_requested and not job.expired_reaped:
                            item.status = "FAILED"
                            item.error_message = sanitized
                            job.updated_at = self._clock()
                finally:
                    self._storage.cleanup_item_inputs(src_path, mask_path)

            with self._lock:
                if job.expired_reaped:
                    completed_so_far = sum(1 for i in job.items.values() if i.status == "COMPLETED")
                    if completed_so_far > 0 and not job.save_backup_on_server:
                        for rem_id in item_ids:
                            remaining_inputs_to_clean.append(
                                (job.items[rem_id].source_path, job.items[rem_id].mask_path)
                            )
                    else:
                        cleanup_full_upload_dir = True
                    return
                if job.cancel_requested:
                    for cid in job.item_order:
                        rem = job.items[cid]
                        if rem.status == "PENDING":
                            rem.status = "CANCELLED"
                            remaining_inputs_to_clean.append((rem.source_path, rem.mask_path))
                    now = self._clock()
                    job.status = "CANCELLED"
                    job.updated_at = now
                    job.terminal_at = now
                    return

                completed = sum(1 for i in job.items.values() if i.status == "COMPLETED")
                failed = sum(1 for i in job.items.values() if i.status == "FAILED")
                if completed > 0 or failed == 0:
                    job.status = "COMPLETED"
                else:
                    job.status = "FAILED"
                now = self._clock()
                job.updated_at = now
                job.terminal_at = now
        finally:
            with self._lock:
                job.worker_active = False
            for src_p, mask_p in remaining_inputs_to_clean:
                self._storage.cleanup_item_inputs(src_p, mask_p)
            if cleanup_full_upload_dir:
                self._storage.cleanup_upload_dir(job_id)
