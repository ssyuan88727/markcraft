"""Disk storage manager for uploaded job inputs and dated server result backups with path & Windows safety."""

from __future__ import annotations

import datetime
import io
import re
import shutil
from pathlib import Path

from PIL import Image, UnidentifiedImageError

from app.config import ServerConfig

_SAFE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
_SAFE_STEM_RE = re.compile(r"[^a-zA-Z0-9._-]+")

# Windows reserved DOS device names (invalid as filenames or stems like NUL.png, CON, COM1..COM9, LPT1..LPT9)
_WINDOWS_RESERVED_NAMES = frozenset(
    {
        "CON",
        "PRN",
        "AUX",
        "NUL",
        *(f"COM{i}" for i in range(1, 10)),
        *(f"LPT{i}" for i in range(1, 10)),
    }
)

_EXT_TO_MIME = {
    ".png": "image/png",
    ".webp": "image/webp",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
}

_PIL_FORMAT_TO_EXT = {
    "PNG": ".png",
    "WEBP": ".webp",
    "JPEG": ".jpg",
    "JPG": ".jpg",
}


def is_windows_reserved_name(name: str) -> bool:
    """Return True if the base stem (before first '.') matches a Windows reserved device name."""
    trimmed = name.strip().rstrip(". ")
    if not trimmed:
        return False
    base = trimmed.split(".", 1)[0].upper()
    return base in _WINDOWS_RESERVED_NAMES


def validate_safe_identifier(value: str, field_name: str = "id") -> str:
    """
    Strictly reject path traversal ('..', '/', '\\', null bytes, drive prefixes, leading dots)
    and Windows reserved device names (CON, PRN, AUX, NUL, COM1..9, LPT1..9)
    on job_id and client_item_id before any filesystem access.
    """
    if not isinstance(value, str):
        raise ValueError(f"無效的 {field_name}")
    trimmed = value.strip()
    if (
        not trimmed
        or ".." in trimmed
        or "/" in trimmed
        or "\\" in trimmed
        or "\x00" in trimmed
        or ":" in trimmed
        or not _SAFE_ID_RE.match(trimmed)
        or is_windows_reserved_name(trimmed)
    ):
        raise ValueError(f"非法的 {field_name}（含不允許之路徑或保留名稱）：{value!r}")
    return trimmed


def sanitize_filename_stem(raw: str, fallback: str = "image") -> str:
    base_name = Path(raw.replace("\\", "/")).name
    stem = Path(base_name).stem
    cleaned = _SAFE_STEM_RE.sub("_", stem).strip("._")
    if not cleaned or is_windows_reserved_name(cleaned):
        return fallback
    return cleaned


def detect_image_extension(content: bytes, fallback_filename: str = "") -> str:
    """
    Sniff true image format via Magic Bytes first, then Pillow header inspection,
    falling back to filename extension only if unrecognized. Prevents filename-less
    transparent PNG/WebP uploads from being mis-saved as `.jpg`.
    """
    if content:
        if content.startswith(b"\x89PNG\r\n\x1a\n"):
            return ".png"
        if len(content) >= 12 and content[:4] == b"RIFF" and content[8:12] == b"WEBP":
            return ".webp"
        if content.startswith(b"\xff\xd8\xff"):
            return ".jpg"
        try:
            with Image.open(io.BytesIO(content)) as img:
                fmt = (img.format or "").upper()
                if fmt in _PIL_FORMAT_TO_EXT:
                    return _PIL_FORMAT_TO_EXT[fmt]
        except (UnidentifiedImageError, OSError, Image.DecompressionBombError):
            pass

    ext = Path(Path((fallback_filename or "image.jpg").replace("\\", "/")).name).suffix.lower()
    if ext in _EXT_TO_MIME:
        return ".jpg" if ext == ".jpeg" else ext
    return ".jpg"


def guess_mime_from_path(path: Path) -> str:
    return _EXT_TO_MIME.get(path.suffix.lower(), "image/jpeg")


def _ensure_within_root(target: Path, root: Path) -> Path:
    resolved_root = root.resolve()
    resolved_target = target.resolve()
    if not resolved_target.is_relative_to(resolved_root):
        raise ValueError("拒絕存取：目標路徑超出允許工作目錄")
    return resolved_target


class JobStorageManager:
    """Manages per-job staging uploads and `backups/<YYYY-MM-DD>/<job_id>/` output persistence."""

    def __init__(self, config: ServerConfig) -> None:
        self._config = config
        self._config.ensure_directories()

    def job_upload_dir(self, job_id: str) -> Path:
        safe_job = validate_safe_identifier(job_id, "job_id")
        path = _ensure_within_root(self._config.uploads_dir / safe_job, self._config.uploads_dir)
        path.mkdir(parents=True, exist_ok=True)
        return path

    def cleanup_upload_dir(self, job_id: str) -> None:
        safe_job = validate_safe_identifier(job_id, "job_id")
        path = _ensure_within_root(self._config.uploads_dir / safe_job, self._config.uploads_dir)
        if path.exists():
            shutil.rmtree(path, ignore_errors=True)

    def cleanup_item_inputs(self, source_path: Path | None, mask_path: Path | None) -> None:
        """Safely remove per-item staging upload files once processed/cancelled without touching backups or results."""
        for target in (source_path, mask_path):
            if target is None:
                continue
            try:
                resolved = _ensure_within_root(target, self._config.uploads_dir)
                if resolved.exists() and resolved.is_file():
                    resolved.unlink(missing_ok=True)
            except (ValueError, OSError):
                continue

    def create_backup_dir(self, job_id: str, save_backup: bool) -> tuple[Path, str | None]:
        date_folder = datetime.date.today().isoformat()
        safe_job = validate_safe_identifier(job_id, "job_id")
        if save_backup:
            out_dir = _ensure_within_root(
                self._config.backups_dir / date_folder / safe_job,
                self._config.backups_dir,
            )
            rel = f"backups/{date_folder}/{safe_job}"
        else:
            out_dir = _ensure_within_root(
                self._config.uploads_dir / safe_job / "results",
                self._config.uploads_dir,
            )
            rel = None
        out_dir.mkdir(parents=True, exist_ok=True)
        return out_dir, rel

    def save_uploaded_file(self, job_id: str, client_item_id: str, filename: str, content: bytes) -> Path:
        upload_dir = self.job_upload_dir(job_id)
        safe_item = validate_safe_identifier(client_item_id, "client_item_id")
        ext = detect_image_extension(content, fallback_filename=filename)
        target = _ensure_within_root(upload_dir / f"{safe_item}_src{ext}", upload_dir)
        target.write_bytes(content)
        return target

    def save_uploaded_mask(self, job_id: str, client_item_id: str, content: bytes) -> Path:
        upload_dir = self.job_upload_dir(job_id)
        safe_item = validate_safe_identifier(client_item_id, "client_item_id")
        target = _ensure_within_root(upload_dir / f"{safe_item}_mask.png", upload_dir)
        target.write_bytes(content)
        return target

    def resolve_output_path(
        self,
        output_dir: Path,
        original_display_name: str,
        mode: str,
        preferred_ext: str,
    ) -> Path:
        stem = sanitize_filename_stem(original_display_name or "image", "image")
        suffix = "_wm" if mode == "ADD" else "_clean"
        ext = preferred_ext.lower() if preferred_ext.startswith(".") else f".{preferred_ext.lower()}"
        if ext not in _EXT_TO_MIME:
            ext = ".jpg"

        candidate = _ensure_within_root(output_dir / f"{stem}{suffix}{ext}", output_dir)
        if not candidate.exists():
            return candidate
        counter = 1
        while True:
            candidate = _ensure_within_root(output_dir / f"{stem}{suffix}_{counter}{ext}", output_dir)
            if not candidate.exists():
                return candidate
            counter += 1
