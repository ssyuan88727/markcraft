"""
Hybrid PyTorch (`big-lama.pt`) + ONNX Runtime multi-hardware inference engine for MarkCraft Desktop Server.

Design guarantees:
- Watermark removal (`inpaint`) defaults to PyTorch (`torch`) loading `models/weights/big-lama.pt`
  via `torch.jit.load` (with `torch.load` fallback), `.eval()`, and `torch.no_grad()`.
  Automatically selects CUDA GPU when available and degrades cleanly to CPU on non-CUDA
  (AMD/Intel/CPU-only) machines without crashing.
- Legacy `.onnx` inpaint overrides and ONNX `detect` (`watermark_detect.onnx`) remain supported.
- Independent per-model provider resolution (`detect` vs `inpaint`) and dedicated `_infer_lock`
  coordinating `run_detect()`, `run_inpaint()`, and `close()`.
- Runtime GPU failure auto-downgrades the failing model to CPU and retries once.
- Explicit tensor cleanup in `finally` blocks + dynamic long-edge cap (`max_onnx_dynamic_side`).
"""

from __future__ import annotations

import logging
import threading
from contextlib import nullcontext
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import cv2
import numpy as np

from app.config import ServerConfig
from app.schemas.v1 import DetectedCandidate
from app.services.hardware import (
    PROVIDER_CPU,
    PROVIDER_CUDA,
    PROVIDER_DIRECTML,
    PROVIDER_PYTORCH_CPU,
    PROVIDER_PYTORCH_CUDA,
    BackendType,
    HardwareInfo,
    query_live_cuda_vram_free_mb,
)

logger = logging.getLogger(__name__)

_DETECT_CLASS_MAP: dict[int, str] = {
    0: "TEXT",
    1: "GRAPHIC_EDGE",
    2: "HYBRID",
}


@dataclass(frozen=True)
class EngineRuntimeStatus:
    """Live runtime telemetry exposed by `GET /v1/health`."""

    backend: BackendType
    active_provider: str
    gpu_name: str | None
    vram_free_mb: int | None
    device_summary: str
    fallback_reason: str | None
    model_loaded: bool


def _import_onnxruntime() -> Any | None:
    try:
        import onnxruntime as ort  # type: ignore[import-not-found]

        return ort
    except Exception:
        return None


def _import_torch() -> Any | None:
    try:
        import torch  # type: ignore[import-not-found]

        return torch
    except Exception as exc:
        logger.warning("Failed to import PyTorch (torch): %s", exc)
        return None


def _provider_to_backend(provider: str) -> BackendType:
    if provider in (PROVIDER_CUDA, PROVIDER_PYTORCH_CUDA):
        return "cuda"
    if provider == PROVIDER_DIRECTML:
        return "directml"
    return "cpu"


def _provider_rank(provider: str) -> int:
    if provider in (PROVIDER_CUDA, PROVIDER_PYTORCH_CUDA):
        return 3
    if provider == PROVIDER_DIRECTML:
        return 2
    return 1


def _resolve_static_hw(shape: Any) -> tuple[int, int] | None:
    """Return (height, width) if an NCHW ONNX input shape has fixed positive integer H and W."""
    if not isinstance(shape, (list, tuple)) or len(shape) != 4:
        return None
    h, w = shape[2], shape[3]
    if isinstance(h, int) and isinstance(w, int) and h > 0 and w > 0:
        return h, w
    return None


def _map_detect_label(raw_row: np.ndarray) -> str:
    if len(raw_row) >= 6:
        try:
            cls_idx = int(round(float(raw_row[5])))
            return _DETECT_CLASS_MAP.get(cls_idx, "HYBRID")
        except (ValueError, TypeError):
            return "HYBRID"
    return "HYBRID"


class OnnxInferenceEngine:
    """Manages PyTorch `big-lama.pt` inpainting and optional ONNX detection with safe fallback."""

    def __init__(
        self,
        config: ServerConfig,
        hardware_info: HardwareInfo,
        ort_module: Any | None = None,
        torch_module: Any | None = None,
    ) -> None:
        self._config = config
        self._hardware_info = hardware_info
        self._ort = ort_module if ort_module is not None else _import_onnxruntime()
        self._torch = torch_module if torch_module is not None else _import_torch()
        self._lock = threading.RLock()
        self._infer_lock = threading.RLock()

        self._detect_session: Any | None = None
        self._inpaint_session: Any | None = None
        self._inpaint_kind: str | None = None  # "pytorch" | "onnx" | None
        self._inpaint_torch_device: str = "cpu"

        # Per-model independent provider & fallback tracking
        self._detect_provider: str | None = None
        self._inpaint_provider: str | None = None
        self._detect_fallback: str | None = None
        self._inpaint_fallback: str | None = None

        self._initialize_sessions()

    @property
    def has_detect_model(self) -> bool:
        with self._lock:
            return self._detect_session is not None

    @property
    def has_inpaint_model(self) -> bool:
        with self._lock:
            return self._inpaint_session is not None

    @property
    def model_loaded(self) -> bool:
        with self._lock:
            return self._detect_session is not None or self._inpaint_session is not None

    @property
    def detect_provider(self) -> str | None:
        with self._lock:
            return self._detect_provider

    @property
    def inpaint_provider(self) -> str | None:
        with self._lock:
            return self._inpaint_provider

    def _build_candidate_providers(self) -> list[str]:
        override = (self._config.device_override or "auto").strip().lower()
        hw_backend = self._hardware_info.backend
        if override == "cpu" or hw_backend == "cpu":
            return [PROVIDER_CPU]
        if override == "cuda":
            return [PROVIDER_CUDA, PROVIDER_CPU]
        if override == "directml":
            return [PROVIDER_DIRECTML, PROVIDER_CPU]

        candidates: list[str] = []
        if hw_backend == "cuda":
            candidates.append(PROVIDER_CUDA)
            if PROVIDER_DIRECTML in self._hardware_info.available_providers:
                candidates.append(PROVIDER_DIRECTML)
        elif hw_backend == "directml":
            candidates.append(PROVIDER_DIRECTML)
        candidates.append(PROVIDER_CPU)
        return candidates

    def _create_onnx_session_with_fallback(
        self,
        model_path: Path,
        model_role: str,
        candidates: list[str] | None = None,
    ) -> tuple[Any | None, str | None, str | None]:
        """Return `(session, active_provider, sanitized_fallback_reason)` independently for an ONNX model."""
        if not model_path.exists() or not model_path.is_file():
            logger.info("ONNX %s weights not found at %s; using built-in fallback.", model_role, model_path)
            return None, None, None

        if self._ort is None:
            public_reason = f"onnxruntime unavailable; {model_role} model running on fallback"
            logger.warning("onnxruntime is not installed; cannot load %s model (%s)", model_role, model_path.name)
            return None, None, public_reason

        provider_chain = candidates if candidates is not None else self._build_candidate_providers()
        last_public_reason: str | None = None

        for provider in provider_chain:
            try:
                session = self._ort.InferenceSession(str(model_path), providers=[provider])
                effective_providers = list(session.get_providers()) if hasattr(session, "get_providers") else [provider]
                actual_provider = effective_providers[0] if effective_providers else provider

                if actual_provider != provider:
                    public_reason = (
                        f"ONNX Runtime silently downgraded {model_role} from {provider} to {actual_provider}"
                    )
                    logger.warning(public_reason)
                    return session, actual_provider, public_reason

                logger.info(
                    "Loaded ONNX %s model (%s) on %s",
                    model_role,
                    model_path.name,
                    actual_provider,
                )
                return session, actual_provider, last_public_reason
            except Exception as exc:
                logger.warning("%s failed for %s model (%s): %s", provider, model_role, model_path.name, exc)
                last_public_reason = f"{provider} initialization failed for {model_role}; fell back to next provider"

        final_reason = last_public_reason or f"Failed to initialize ONNX {model_role} session"
        return None, None, final_reason

    def _torch_cuda_available(self) -> bool:
        if self._torch is None:
            return False
        try:
            return bool(self._torch.cuda.is_available())
        except Exception:
            return False

    def _load_pytorch_inpaint_model(
        self,
        model_path: Path,
        force_cpu: bool = False,
    ) -> tuple[Any | None, str | None, str, str | None]:
        """
        Load PyTorch `big-lama.pt` (TorchScript via `torch.jit.load`, fallback `torch.load`).
        Returns `(model, active_provider, torch_device_str, sanitized_fallback_reason)`.
        """
        if not model_path.exists() or not model_path.is_file():
            reason = f"Inpaint weights ({model_path.name}) not found; using built-in OpenCV CPU fallback"
            logger.info("PyTorch inpaint weights not found at %s; using built-in OpenCV fallback.", model_path)
            return None, None, "cpu", reason

        if self._torch is None:
            reason = "PyTorch (torch) is not installed; inpaint model running on OpenCV CPU fallback"
            logger.warning("PyTorch (torch) is not installed; cannot load %s", model_path.name)
            return None, None, "cpu", reason

        override = (self._config.device_override or "auto").strip().lower()
        cuda_ok = False if force_cpu else self._torch_cuda_available()
        fallback_notes: list[str] = []

        if force_cpu or override == "cpu":
            device_candidates = [("cpu", PROVIDER_PYTORCH_CPU)]
        elif override == "cuda":
            if cuda_ok:
                device_candidates = [("cuda", PROVIDER_PYTORCH_CUDA), ("cpu", PROVIDER_PYTORCH_CPU)]
            else:
                fallback_notes.append("CUDA requested, but torch.cuda is unavailable; fell back to PyTorchCPU")
                device_candidates = [("cpu", PROVIDER_PYTORCH_CPU)]
        elif override == "directml":
            fallback_notes.append("PyTorch big-lama.pt uses CPU fallback when DirectML is requested")
            device_candidates = [("cpu", PROVIDER_PYTORCH_CPU)]
        else:
            # auto mode: prefer CUDA when available, otherwise smoothly run on CPU (AMD/Intel/CPU hosts)
            if cuda_ok:
                device_candidates = [("cuda", PROVIDER_PYTORCH_CUDA), ("cpu", PROVIDER_PYTORCH_CPU)]
            else:
                device_candidates = [("cpu", PROVIDER_PYTORCH_CPU)]

        last_err_reason: str | None = None
        for dev_str, provider_name in device_candidates:
            try:
                model = self._load_torch_archive(model_path, dev_str)
                model.eval()
                logger.info(
                    "Loaded PyTorch inpaint model (%s) on %s (%s)",
                    model_path.name,
                    dev_str,
                    provider_name,
                )
                reason = "; ".join(fallback_notes) if fallback_notes else last_err_reason
                return model, provider_name, dev_str, reason
            except Exception as exc:
                logger.warning("Failed to load PyTorch inpaint model (%s) on %s: %s", model_path.name, dev_str, exc)
                last_err_reason = f"{provider_name} initialization failed for inpaint; fell back to next device"
                fallback_notes.append(last_err_reason)

        final_reason = "Failed to load PyTorch inpaint model; using built-in OpenCV CPU fallback"
        return None, None, "cpu", final_reason

    def _load_torch_archive(self, model_path: Path, dev_str: str) -> Any:
        """Try `torch.jit.load` first (standard TorchScript `big-lama.pt`), then `torch.load` fallback."""
        torch = self._torch
        assert torch is not None
        jit_exc: Exception | None = None
        if hasattr(torch, "jit") and hasattr(torch.jit, "load"):
            try:
                return torch.jit.load(str(model_path), map_location=dev_str)
            except Exception as exc:
                jit_exc = exc

        if hasattr(torch, "load"):
            try:
                loaded = torch.load(str(model_path), map_location=dev_str, weights_only=False)
            except TypeError:
                loaded = torch.load(str(model_path), map_location=dev_str)
            if callable(loaded) and hasattr(loaded, "eval"):
                if hasattr(loaded, "to"):
                    loaded = loaded.to(dev_str)
                return loaded
            raise RuntimeError("Loaded PyTorch checkpoint is not an executable module")

        if jit_exc is not None:
            raise jit_exc
        raise RuntimeError("PyTorch runtime does not expose jit.load or load")

    def _initialize_sessions(self) -> None:
        with self._lock:
            self._detect_session, self._detect_provider, self._detect_fallback = (
                self._create_onnx_session_with_fallback(self._config.detect_model_path, model_role="detect")
            )

            inpaint_path = self._config.inpaint_model_path
            if inpaint_path.suffix.lower() == ".onnx":
                sess, prov, fb = self._create_onnx_session_with_fallback(inpaint_path, model_role="inpaint")
                self._inpaint_session = sess
                self._inpaint_provider = prov
                self._inpaint_fallback = fb
                self._inpaint_kind = "onnx" if sess is not None else None
                self._inpaint_torch_device = "cpu"
            else:
                model, prov, dev_str, fb = self._load_pytorch_inpaint_model(inpaint_path)
                self._inpaint_session = model
                self._inpaint_provider = prov
                self._inpaint_fallback = fb
                self._inpaint_kind = "pytorch" if model is not None else None
                self._inpaint_torch_device = dev_str

    def _downgrade_session_to_cpu(self, model_role: str) -> Any | None:
        """Attempt to rebuild a failing GPU model onto CPU at runtime."""
        if model_role == "detect":
            cpu_session, cpu_provider, _ = self._create_onnx_session_with_fallback(
                self._config.detect_model_path,
                model_role="detect",
                candidates=[PROVIDER_CPU],
            )
            reason = f"Runtime GPU inference failed for detect; downgraded to {PROVIDER_CPU}"
            with self._lock:
                self._detect_session = cpu_session
                self._detect_provider = cpu_provider
                self._detect_fallback = reason
            return cpu_session

        inpaint_path = self._config.inpaint_model_path
        if self._inpaint_kind == "onnx":
            cpu_session, cpu_provider, _ = self._create_onnx_session_with_fallback(
                inpaint_path,
                model_role="inpaint",
                candidates=[PROVIDER_CPU],
            )
            reason = f"Runtime GPU inference failed for inpaint; downgraded to {PROVIDER_CPU}"
            with self._lock:
                self._inpaint_session = cpu_session
                self._inpaint_provider = cpu_provider
                self._inpaint_fallback = reason
            return cpu_session

        cpu_model, cpu_provider, dev_str, _ = self._load_pytorch_inpaint_model(inpaint_path, force_cpu=True)
        reason = f"Runtime GPU inference failed for inpaint; downgraded to {PROVIDER_PYTORCH_CPU}"
        with self._lock:
            self._inpaint_session = cpu_model
            self._inpaint_provider = cpu_provider
            self._inpaint_torch_device = dev_str
            self._inpaint_fallback = reason
        return cpu_model

    def get_runtime_status(self) -> EngineRuntimeStatus:
        with self._lock:
            hw = self._hardware_info
            loaded_providers = [p for p in (self._inpaint_provider, self._detect_provider) if p is not None]
            is_loaded = bool(loaded_providers)

            reasons: list[str] = []
            if hw.fallback_reason:
                reasons.append(hw.fallback_reason)
            for r in (self._inpaint_fallback, self._detect_fallback):
                if r and r not in reasons:
                    reasons.append(r)

            if is_loaded:
                active_provider = max(loaded_providers, key=_provider_rank)
                backend = _provider_to_backend(active_provider)
            else:
                active_provider = PROVIDER_CPU
                backend = "cpu"
                if not reasons:
                    reasons.append("No model weights loaded; using built-in OpenCV CPU fallback")

            if backend == "cpu":
                gpu_name = None
                vram_free_mb = None
                summary = f"CPU: {hw.cpu_name} ({hw.cpu_threads} threads)"
            elif backend == "cuda":
                gpu_name = hw.gpu_name
                live_free = query_live_cuda_vram_free_mb()
                vram_free_mb = live_free if live_free is not None else hw.vram_free_mb
                vram = f" ({vram_free_mb} MB free)" if vram_free_mb is not None else ""
                summary = f"CUDA: {gpu_name or 'NVIDIA GPU'}{vram}"
            else:
                gpu_name = hw.gpu_name
                vram_free_mb = None
                vram = f" ({hw.vram_total_mb} MB VRAM)" if hw.vram_total_mb is not None else ""
                summary = f"DirectML: {gpu_name or 'Windows GPU'}{vram}"

            return EngineRuntimeStatus(
                backend=backend,
                active_provider=active_provider,
                gpu_name=gpu_name,
                vram_free_mb=vram_free_mb,
                device_summary=summary,
                fallback_reason="; ".join(reasons) if reasons else None,
                model_loaded=is_loaded,
            )

    def run_inpaint(self, crop_bgr: np.ndarray, crop_mask: np.ndarray) -> np.ndarray | None:
        """
        Run inpainting on a BGR ROI crop and binary uint8 mask (0 or 255).
        Uses PyTorch `big-lama.pt` by default (or legacy ONNX session if configured).
        Serialized via `_infer_lock`; retries once on CPU if a GPU provider fails at runtime.
        """
        with self._infer_lock:
            with self._lock:
                session = self._inpaint_session
                provider = self._inpaint_provider
                kind = self._inpaint_kind
                torch_dev = self._inpaint_torch_device
            if session is None:
                return None

            try:
                if kind == "pytorch":
                    return self._execute_lama_torch(session, torch_dev, crop_bgr, crop_mask)
                return self._execute_inpaint_onnx_session(session, crop_bgr, crop_mask)
            except Exception as exc:
                logger.warning("Inpaint runtime inference failed on %s: %s", provider, exc)
                if provider and provider not in (PROVIDER_CPU, PROVIDER_PYTORCH_CPU):
                    cpu_model = self._downgrade_session_to_cpu("inpaint")
                    if cpu_model is not None:
                        if kind == "pytorch":
                            return self._execute_lama_torch(cpu_model, "cpu", crop_bgr, crop_mask)
                        return self._execute_inpaint_onnx_session(cpu_model, crop_bgr, crop_mask)
                raise

    def _execute_lama_torch(
        self,
        model: Any,
        device_str: str,
        crop_bgr: np.ndarray,
        crop_mask: np.ndarray,
    ) -> np.ndarray:
        torch = self._torch
        assert torch is not None
        orig_h, orig_w = crop_bgr.shape[:2]
        img_t: Any = None
        mask_t: Any = None
        out_t: Any = None
        pred_rgb: np.ndarray | None = None

        try:
            rgb = cv2.cvtColor(crop_bgr, cv2.COLOR_BGR2RGB)
            bin_mask = (crop_mask > 127).astype(np.float32)

            max_dynamic_side = max(64, int(self._config.max_onnx_dynamic_side))
            scaled_dynamic = False
            work_h, work_w = orig_h, orig_w

            if max(orig_h, orig_w) > max_dynamic_side:
                scale = max_dynamic_side / float(max(orig_h, orig_w))
                work_w = max(8, int(round(orig_w * scale)))
                work_h = max(8, int(round(orig_h * scale)))
                rgb = cv2.resize(rgb, (work_w, work_h), interpolation=cv2.INTER_AREA)
                bin_mask = cv2.resize(bin_mask, (work_w, work_h), interpolation=cv2.INTER_NEAREST)
                scaled_dynamic = True

            # LaMa FFC architecture requires spatial dimensions divisible by 8
            pad_h = (8 - (work_h % 8)) % 8
            pad_w = (8 - (work_w % 8)) % 8
            rgb_work = (
                cv2.copyMakeBorder(rgb, 0, pad_h, 0, pad_w, cv2.BORDER_REFLECT_101)
                if (pad_h or pad_w)
                else rgb
            )
            mask_work = (
                cv2.copyMakeBorder(bin_mask, 0, pad_h, 0, pad_w, cv2.BORDER_CONSTANT, value=0.0)
                if (pad_h or pad_w)
                else bin_mask
            )

            img_np = np.ascontiguousarray(np.transpose(rgb_work.astype(np.float32) / 255.0, (2, 0, 1))[None, ...])
            mask_np = np.ascontiguousarray(mask_work[None, None, ...].astype(np.float32))

            img_t = torch.from_numpy(img_np).to(device_str)
            mask_t = torch.from_numpy(mask_np).to(device_str)

            no_grad_ctx = torch.no_grad() if hasattr(torch, "no_grad") else nullcontext()
            if device_str.startswith("cuda") and hasattr(torch, "amp") and hasattr(torch.amp, "autocast"):
                amp_ctx = torch.amp.autocast(device_type="cuda", dtype=getattr(torch, "float16", None))
            else:
                amp_ctx = nullcontext()

            with no_grad_ctx:
                with amp_ctx:
                    out_t = model(img_t, mask_t)

            if hasattr(out_t, "detach"):
                out_t = out_t.detach()
            if hasattr(out_t, "float"):
                out_t = out_t.float()
            if hasattr(out_t, "cpu"):
                out_t = out_t.cpu()
            raw_out = np.asarray(out_t.numpy() if hasattr(out_t, "numpy") else out_t, dtype=np.float32)

            if raw_out.ndim == 4:
                raw_out = raw_out[0]
            if raw_out.ndim != 3:
                raise RuntimeError(f"Unexpected PyTorch LaMa output shape: {raw_out.shape}")

            if raw_out.shape[0] == 3 and raw_out.shape[2] != 3:
                pred_rgb = np.transpose(raw_out, (1, 2, 0))
            else:
                pred_rgb = raw_out

            if float(np.nanmax(pred_rgb)) <= 1.5:
                pred_rgb = pred_rgb * 255.0
            pred_u8 = np.clip(np.rint(pred_rgb), 0, 255).astype(np.uint8)

            if pad_h or pad_w:
                pred_u8 = pred_u8[:work_h, :work_w]
            if scaled_dynamic:
                pred_u8 = cv2.resize(pred_u8, (orig_w, orig_h), interpolation=cv2.INTER_LINEAR)

            return cv2.cvtColor(pred_u8, cv2.COLOR_RGB2BGR)
        finally:
            del img_t, mask_t, out_t, pred_rgb
            if device_str.startswith("cuda") and hasattr(torch, "cuda") and hasattr(torch.cuda, "empty_cache"):
                try:
                    torch.cuda.empty_cache()
                except Exception:
                    pass

    def _execute_inpaint_onnx_session(
        self,
        session: Any,
        crop_bgr: np.ndarray,
        crop_mask: np.ndarray,
    ) -> np.ndarray:
        orig_h, orig_w = crop_bgr.shape[:2]
        img_tensor: np.ndarray | None = None
        mask_tensor: np.ndarray | None = None
        outputs: Any = None
        pred_rgb: np.ndarray | None = None

        try:
            inputs = session.get_inputs()
            if len(inputs) < 2:
                raise RuntimeError(f"Expected 2 ONNX inpaint inputs (image, mask), got {len(inputs)}")

            img_name = inputs[0].name
            mask_name = inputs[1].name
            static_hw = _resolve_static_hw(getattr(inputs[0], "shape", None))

            rgb = cv2.cvtColor(crop_bgr, cv2.COLOR_BGR2RGB)
            bin_mask = (crop_mask > 127).astype(np.float32)

            max_dynamic_side = max(64, int(self._config.max_onnx_dynamic_side))
            scaled_dynamic = False
            work_h, work_w = orig_h, orig_w

            if static_hw is not None:
                target_h, target_w = static_hw
                rgb_work = cv2.resize(rgb, (target_w, target_h), interpolation=cv2.INTER_AREA)
                mask_work = cv2.resize(bin_mask, (target_w, target_h), interpolation=cv2.INTER_NEAREST)
                pad_h, pad_w = 0, 0
            else:
                if max(orig_h, orig_w) > max_dynamic_side:
                    scale = max_dynamic_side / float(max(orig_h, orig_w))
                    work_w = max(8, int(round(orig_w * scale)))
                    work_h = max(8, int(round(orig_h * scale)))
                    rgb = cv2.resize(rgb, (work_w, work_h), interpolation=cv2.INTER_AREA)
                    bin_mask = cv2.resize(bin_mask, (work_w, work_h), interpolation=cv2.INTER_NEAREST)
                    scaled_dynamic = True

                pad_h = (8 - (work_h % 8)) % 8
                pad_w = (8 - (work_w % 8)) % 8
                rgb_work = (
                    cv2.copyMakeBorder(rgb, 0, pad_h, 0, pad_w, cv2.BORDER_REFLECT_101)
                    if (pad_h or pad_w)
                    else rgb
                )
                mask_work = (
                    cv2.copyMakeBorder(bin_mask, 0, pad_h, 0, pad_w, cv2.BORDER_CONSTANT, value=0.0)
                    if (pad_h or pad_w)
                    else bin_mask
                )

            img_tensor = np.ascontiguousarray(
                np.transpose(rgb_work.astype(np.float32) / 255.0, (2, 0, 1))[None, ...]
            )
            mask_tensor = np.ascontiguousarray(mask_work[None, None, ...].astype(np.float32))

            outputs = session.run(None, {img_name: img_tensor, mask_name: mask_tensor})
            raw_out = np.asarray(outputs[0], dtype=np.float32)

            if raw_out.ndim == 4:
                raw_out = raw_out[0]
            if raw_out.ndim != 3:
                raise RuntimeError(f"Unexpected ONNX inpaint output shape: {raw_out.shape}")

            if raw_out.shape[0] == 3 and raw_out.shape[2] != 3:
                pred_rgb = np.transpose(raw_out, (1, 2, 0))
            else:
                pred_rgb = raw_out

            if float(np.nanmax(pred_rgb)) <= 1.5:
                pred_rgb = pred_rgb * 255.0
            pred_u8 = np.clip(np.rint(pred_rgb), 0, 255).astype(np.uint8)

            if static_hw is not None:
                pred_u8 = cv2.resize(pred_u8, (orig_w, orig_h), interpolation=cv2.INTER_LINEAR)
            else:
                if pad_h or pad_w:
                    pred_u8 = pred_u8[:work_h, :work_w]
                if scaled_dynamic:
                    pred_u8 = cv2.resize(pred_u8, (orig_w, orig_h), interpolation=cv2.INTER_LINEAR)

            return cv2.cvtColor(pred_u8, cv2.COLOR_RGB2BGR)
        finally:
            del img_tensor, mask_tensor, outputs, pred_rgb

    def run_detect(self, rgb_img: np.ndarray) -> list[DetectedCandidate] | None:
        """
        Run ONNX watermark detection on an upright RGB uint8 image.
        Serialized via `_infer_lock`; retries once on CPUExecutionProvider if a GPU provider fails at runtime.
        """
        with self._infer_lock:
            with self._lock:
                session = self._detect_session
                provider = self._detect_provider
            if session is None:
                return None

            try:
                return self._execute_detect_session(session, rgb_img)
            except Exception as exc:
                logger.warning("ONNX detect runtime inference failed on %s: %s", provider, exc)
                if provider and provider != PROVIDER_CPU:
                    cpu_session = self._downgrade_session_to_cpu("detect")
                    if cpu_session is not None:
                        return self._execute_detect_session(cpu_session, rgb_img)
                return None

    def _execute_detect_session(self, session: Any, rgb_img: np.ndarray) -> list[DetectedCandidate]:
        orig_h, orig_w = rgb_img.shape[:2]
        img_tensor: np.ndarray | None = None
        outputs: Any = None

        try:
            inputs = session.get_inputs()
            if not inputs:
                raise RuntimeError("ONNX detect model has no declared inputs")
            input_name = inputs[0].name
            static_hw = _resolve_static_hw(getattr(inputs[0], "shape", None))

            if static_hw is not None:
                target_h, target_w = static_hw
                rgb_work = cv2.resize(rgb_img, (target_w, target_h), interpolation=cv2.INTER_AREA)
            else:
                target_h, target_w = orig_h, orig_w
                rgb_work = rgb_img

            img_tensor = np.ascontiguousarray(
                np.transpose(rgb_work.astype(np.float32) / 255.0, (2, 0, 1))[None, ...]
            )
            outputs = session.run(None, {input_name: img_tensor})
            raw_boxes = np.asarray(outputs[0], dtype=np.float32)
            if raw_boxes.ndim == 3 and raw_boxes.shape[0] == 1:
                raw_boxes = raw_boxes[0]

            candidates: list[DetectedCandidate] = []
            if raw_boxes.ndim == 2 and raw_boxes.shape[1] >= 5:
                for row in raw_boxes:
                    x1, y1, x2, y2, score = (float(row[0]), float(row[1]), float(row[2]), float(row[3]), float(row[4]))
                    if score < 0.25:
                        continue
                    if max(x1, y1, x2, y2) > 1.0:
                        x1 /= max(1.0, float(target_w))
                        x2 /= max(1.0, float(target_w))
                        y1 /= max(1.0, float(target_h))
                        y2 /= max(1.0, float(target_h))
                    left = max(0.0, min(1.0, min(x1, x2)))
                    right = max(0.0, min(1.0, max(x1, x2)))
                    top = max(0.0, min(1.0, min(y1, y2)))
                    bottom = max(0.0, min(1.0, max(y1, y2)))
                    if right <= left or bottom <= top:
                        continue
                    candidates.append(
                        DetectedCandidate(
                            norm_left=round(left, 6),
                            norm_top=round(top, 6),
                            norm_right=round(right, 6),
                            norm_bottom=round(bottom, 6),
                            score=round(max(0.0, min(1.0, score)), 4),
                            label=_map_detect_label(row),
                        )
                    )

            candidates.sort(key=lambda c: c.score, reverse=True)
            return candidates[:8]
        finally:
            del img_tensor, outputs

    def close(self) -> None:
        with self._infer_lock:
            with self._lock:
                self._detect_session = None
                self._inpaint_session = None
                self._inpaint_kind = None
                self._detect_provider = None
                self._inpaint_provider = None
                if self._torch is not None and self._torch_cuda_available():
                    try:
                        self._torch.cuda.empty_cache()
                    except Exception:
                        pass


# Alias reflecting hybrid PyTorch (big-lama.pt) + ONNX engine role
InferenceEngine = OnnxInferenceEngine
