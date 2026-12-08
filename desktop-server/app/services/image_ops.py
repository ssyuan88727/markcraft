"""
Image operations for MarkCraft Desktop Server:
- Safe `ImageOps.exif_transpose()` before any pixel processing in DETECT, ADD, and REMOVE
- Preserves non-sensitive EXIF (with Orientation & GPS stripped) when saving JPEG/WebP
- High-resolution text watermark rendering (ADD) aligned with Android WatermarkPreset fields
- Local ROI crop + ONNX/OpenCV inpainting + feathered stitch (REMOVE) preserving alpha (RGBA/LA/P+transparency)
"""

from __future__ import annotations

import io
import logging
from pathlib import Path
from typing import TYPE_CHECKING, Any

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont, ImageOps, UnidentifiedImageError

from app.config import MAX_IMAGE_PIXELS
from app.schemas.v1 import DetectedCandidate

if TYPE_CHECKING:
    from app.services.onnx_engine import OnnxInferenceEngine

logger = logging.getLogger(__name__)

# Enforce global Pillow decompression bomb ceiling aligned with SSOT constant
Image.MAX_IMAGE_PIXELS = MAX_IMAGE_PIXELS

_EXIF_ORIENTATION_TAG = 0x0112
_EXIF_GPS_IFD_TAG = 0x8825


class ImageLimitError(ValueError):
    """Raised when an uploaded image or mask exceeds allowed pixel/dimension limits."""


def _validate_image_dimensions(img: Image.Image, max_pixels: int | None = None) -> None:
    limit = min(MAX_IMAGE_PIXELS, max_pixels) if max_pixels is not None else MAX_IMAGE_PIXELS
    w, h = img.size
    if w <= 0 or h <= 0:
        raise ValueError("圖片尺寸無效")
    if (w * h) > limit:
        raise ImageLimitError(f"圖片像素總數 ({w}x{h}) 超出系統上限 ({limit} 像素)")


def _safe_exif_transpose(img: Image.Image) -> Image.Image:
    """Apply ImageOps.exif_transpose safely, falling back to original pixels if EXIF is corrupt."""
    try:
        return ImageOps.exif_transpose(img)
    except Exception as exc:
        logger.warning("Corrupt EXIF detected during exif_transpose; using raw pixel orientation: %s", exc)
        return img


def _extract_safe_exif_bytes(raw_img: Image.Image) -> bytes | None:
    """Extract non-sensitive EXIF bytes with Orientation (0x0112) and GPSInfo (0x8825) stripped without mutating raw_img."""
    try:
        exif = raw_img.getexif()
        if not exif or len(exif) == 0:
            return None
        copied = Image.Exif()
        for tag, val in exif.items():
            if tag in (_EXIF_ORIENTATION_TAG, _EXIF_GPS_IFD_TAG):
                continue
            copied[tag] = val
        if len(copied) == 0:
            return None
        return copied.tobytes()
    except Exception:
        return None


def _extract_valid_dpi(raw_img: Image.Image) -> tuple[float, float] | None:
    """Extract a valid (dpi_x, dpi_y) tuple from image metadata if present and within sane bounds."""
    dpi_raw = raw_img.info.get("dpi")
    if isinstance(dpi_raw, (tuple, list)) and len(dpi_raw) >= 2:
        try:
            dx, dy = float(dpi_raw[0]), float(dpi_raw[1])
            if np.isfinite(dx) and np.isfinite(dy) and 1.0 <= dx <= 10000.0 and 1.0 <= dy <= 10000.0:
                return (dx, dy)
        except (TypeError, ValueError):
            return None
    return None


def _has_transparency(img: Image.Image) -> bool:
    if img.mode in ("RGBA", "LA"):
        return True
    if img.mode == "P" and "transparency" in img.info:
        return True
    return False


def _argb_to_rgba(argb: int, opacity: float) -> tuple[int, int, int, int]:
    r = (argb >> 16) & 0xFF
    g = (argb >> 8) & 0xFF
    b = argb & 0xFF
    base_a = (argb >> 24) & 0xFF
    if base_a == 0:
        base_a = 255
    final_a = int(round(base_a * max(0.05, min(1.0, opacity))))
    return (r, g, b, max(0, min(255, final_a)))


def _load_font(font_size_px: int, font_style: str) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    style = font_style.strip().upper()
    if style == "SERIF_BOLD":
        candidates = [
            "C:/Windows/Fonts/timesbd.ttf",
            "C:/Windows/Fonts/georgiab.ttf",
            "C:/Windows/Fonts/mingliub.ttc",
            "DejaVuSerif-Bold.ttf",
        ]
    elif style == "SERIF_NORMAL":
        candidates = [
            "C:/Windows/Fonts/times.ttf",
            "C:/Windows/Fonts/georgia.ttf",
            "C:/Windows/Fonts/mingliu.ttc",
            "DejaVuSerif.ttf",
        ]
    elif style == "MONOSPACE":
        candidates = [
            "C:/Windows/Fonts/consola.ttf",
            "C:/Windows/Fonts/cour.ttf",
            "DejaVuSansMono.ttf",
        ]
    elif style == "SANS_ITALIC":
        candidates = [
            "C:/Windows/Fonts/ariali.ttf",
            "C:/Windows/Fonts/segoeuil.ttf",
            "DejaVuSans-Oblique.ttf",
        ]
    elif "BOLD" in style:
        candidates = [
            "C:/Windows/Fonts/msjhbd.ttc",
            "C:/Windows/Fonts/arialbd.ttf",
            "DejaVuSans-Bold.ttf",
        ]
    else:
        candidates = [
            "C:/Windows/Fonts/msjh.ttc",
            "C:/Windows/Fonts/arial.ttf",
            "DejaVuSans.ttf",
        ]

    # Always append universal sans fallback so missing style-specific fonts still render cleanly
    candidates.extend(["C:/Windows/Fonts/msjh.ttc", "C:/Windows/Fonts/arial.ttf", "DejaVuSans.ttf"])

    for path in candidates:
        try:
            return ImageFont.truetype(path, size=max(8, font_size_px))
        except OSError:
            continue
    return ImageFont.load_default()


def detect_watermark_candidates(
    image_bytes: bytes,
    engine: OnnxInferenceEngine | None = None,
    max_pixels: int | None = None,
) -> list[DetectedCandidate]:
    """
    Watermark candidate detector with safe EXIF orientation transposition.
    Uses ONNX detection session when loaded; otherwise falls back to Canny border heuristic.
    Returns normalized [0, 1] bounding boxes aligned with Android DesktopDetectedCandidate.
    """
    try:
        with Image.open(io.BytesIO(image_bytes)) as raw_img:
            _validate_image_dimensions(raw_img, max_pixels=max_pixels)
            upright = _safe_exif_transpose(raw_img).convert("RGB")
            rgb = np.array(upright)
    except ImageLimitError:
        raise
    except Image.DecompressionBombError as exc:
        raise ImageLimitError("待偵測圖片像素超出安全上限，已攔截") from exc
    except (UnidentifiedImageError, OSError) as exc:
        raise ValueError("無法解碼待偵測圖片") from exc

    if engine is not None and engine.has_detect_model:
        onnx_candidates = engine.run_detect(rgb)
        if onnx_candidates is not None:
            return onnx_candidates

    bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
    orig_h, orig_w = bgr.shape[:2]
    max_side = max(orig_w, orig_h)
    scale = 1024.0 / max_side if max_side > 1024 else 1.0
    if scale < 1.0:
        work = cv2.resize(bgr, (max(1, int(orig_w * scale)), max(1, int(orig_h * scale))), interpolation=cv2.INTER_AREA)
    else:
        work = bgr

    h, w = work.shape[:2]
    gray = cv2.cvtColor(work, cv2.COLOR_BGR2GRAY)
    edges = cv2.Canny(gray, 80, 180)
    kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (max(5, w // 80), max(3, h // 120)))
    dilated = cv2.dilate(edges, kernel, iterations=1)

    contours, _ = cv2.findContours(dilated, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    img_area = float(w * h)
    candidates: list[DetectedCandidate] = []

    for cnt in contours:
        x, y, cw, ch = cv2.boundingRect(cnt)
        area_ratio = (cw * ch) / img_area
        if area_ratio < 0.001 or area_ratio > 0.35:
            continue
        cx = (x + cw / 2.0) / w
        cy = (y + ch / 2.0) / h
        near_border = cx <= 0.30 or cx >= 0.70 or cy <= 0.22 or cy >= 0.78
        if not near_border:
            continue

        roi_edges = edges[y : y + ch, x : x + cw]
        edge_density = float(np.count_nonzero(roi_edges)) / max(1.0, float(cw * ch))
        score = float(min(0.92, max(0.42, 0.45 + edge_density * 1.8)))
        candidates.append(
            DetectedCandidate(
                norm_left=max(0.0, min(1.0, x / w)),
                norm_top=max(0.0, min(1.0, y / h)),
                norm_right=max(0.0, min(1.0, (x + cw) / w)),
                norm_bottom=max(0.0, min(1.0, (y + ch) / h)),
                score=round(score, 4),
                label="GRAPHIC_EDGE",
            )
        )

    candidates.sort(key=lambda c: c.score, reverse=True)
    return candidates[:8]


def render_text_watermark(
    source_path: Path,
    output_path: Path,
    preset: dict[str, Any] | None,
    max_pixels: int | None = None,
) -> Path:
    """
    Render adaptive text watermark matching Android WatermarkPreset fields.
    Mandatory safe `exif_transpose()` runs before pixel rendering so output is upright.
    """
    cfg = preset or {}
    text = str(cfg.get("text_content") or "MarkCraft").strip() or "MarkCraft"
    font_style = str(cfg.get("font_style") or "SANS_NORMAL")
    opacity = float(cfg.get("opacity", 0.65))
    text_color_argb = int(cfg.get("text_color_argb", 0xFFFFFFFF))
    grid_pos = str(cfg.get("grid_position") or "BOTTOM_RIGHT").upper()
    short_edge_ratio = float(cfg.get("short_edge_scale_ratio", 0.045))
    margin_ratio = float(cfg.get("margin_ratio", 0.04))
    rotation_deg = float(cfg.get("rotation_degrees", 0.0))
    line_spacing_mult = float(cfg.get("line_spacing_multiplier", 1.2))
    raw_align = str(cfg.get("text_alignment") or "CENTER").strip().lower()
    text_align = raw_align if raw_align in ("left", "center", "right") else "center"
    shadow_enabled = bool(cfg.get("shadow_enabled", True))
    shadow_color_argb = int(cfg.get("shadow_color_argb", 0x80000000))
    shadow_radius_ratio = max(0.0, float(cfg.get("shadow_radius_ratio", 0.0)))
    stroke_enabled = bool(cfg.get("stroke_enabled", False))
    stroke_color_argb = int(cfg.get("stroke_color_argb", 0xFF000000))
    stroke_width_ratio = float(cfg.get("stroke_width_ratio", 0.06))

    try:
        with Image.open(source_path) as raw_img:
            _validate_image_dimensions(raw_img, max_pixels=max_pixels)
            source_dpi = _extract_valid_dpi(raw_img)
            upright_img = _safe_exif_transpose(raw_img)
            safe_exif = _extract_safe_exif_bytes(raw_img)
            base_rgba = upright_img.convert("RGBA")
    except ImageLimitError:
        raise
    except Image.DecompressionBombError as exc:
        raise ImageLimitError("來源圖片像素超出安全上限，已攔截") from exc
    except (UnidentifiedImageError, OSError) as exc:
        raise ValueError("無法讀取來源圖片") from exc

    w, h = base_rgba.size
    short_edge = min(w, h)
    font_size = max(8, int(round(short_edge * short_edge_ratio)))
    max_allowed_w = w * 0.80

    # Auto-shrink to obey 80% max-width overflow guard (EC-06)
    font = _load_font(font_size, font_style)
    measure_draw = ImageDraw.Draw(Image.new("RGBA", (1, 1)))
    spacing_px = max(0, int(round(font_size * max(0.0, line_spacing_mult - 1.0))))
    bbox = measure_draw.multiline_textbbox((0, 0), text, font=font, spacing=spacing_px, align=text_align)
    text_w = max(1, int(round(bbox[2] - bbox[0])))
    if text_w > max_allowed_w and font_size > 8:
        shrink = max_allowed_w / float(text_w)
        font_size = max(8, int(round(font_size * shrink)))
        font = _load_font(font_size, font_style)
        spacing_px = max(0, int(round(font_size * max(0.0, line_spacing_mult - 1.0))))
        bbox = measure_draw.multiline_textbbox((0, 0), text, font=font, spacing=spacing_px, align=text_align)

    tw = max(1, int(round(bbox[2] - bbox[0])))
    th = max(1, int(round(bbox[3] - bbox[1])))
    stroke_w = max(1, int(round(font_size * stroke_width_ratio))) if stroke_enabled else 0
    blur_radius = font_size * shadow_radius_ratio if (shadow_enabled and shadow_radius_ratio > 0.0) else 0.0
    pad = max(8, stroke_w * 2 + int(round(blur_radius * 2.5)) + 6)

    stamp = Image.new("RGBA", (tw + pad * 2, th + pad * 2), (0, 0, 0, 0))
    origin = (int(round(pad - bbox[0])), int(round(pad - bbox[1])))

    if shadow_enabled:
        shadow_rgba = _argb_to_rgba(shadow_color_argb, opacity)
        offset = max(1, font_size // 20)
        if blur_radius >= 0.5:
            shadow_layer = Image.new("RGBA", stamp.size, (0, 0, 0, 0))
            shadow_draw = ImageDraw.Draw(shadow_layer)
            shadow_draw.multiline_text(
                (origin[0] + offset, origin[1] + offset),
                text,
                font=font,
                fill=shadow_rgba,
                spacing=spacing_px,
                align=text_align,
            )
            shadow_layer = shadow_layer.filter(ImageFilter.GaussianBlur(radius=blur_radius))
            stamp = Image.alpha_composite(stamp, shadow_layer)
        else:
            ImageDraw.Draw(stamp).multiline_text(
                (origin[0] + offset, origin[1] + offset),
                text,
                font=font,
                fill=shadow_rgba,
                spacing=spacing_px,
                align=text_align,
            )

    draw = ImageDraw.Draw(stamp)
    fill_rgba = _argb_to_rgba(text_color_argb, opacity)
    stroke_rgba = _argb_to_rgba(stroke_color_argb, opacity) if stroke_enabled else None
    draw.multiline_text(
        origin,
        text,
        font=font,
        fill=fill_rgba,
        spacing=spacing_px,
        align=text_align,
        stroke_width=stroke_w,
        stroke_fill=stroke_rgba,
    )

    if abs(rotation_deg) > 0.01:
        stamp = stamp.rotate(-rotation_deg, expand=True, resample=Image.Resampling.BICUBIC)
        tight_bbox = stamp.getbbox()
        if tight_bbox is not None:
            stamp = stamp.crop(tight_bbox)

    sw, sh = stamp.size
    margin_px = int(round(short_edge * margin_ratio))
    if "LEFT" in grid_pos:
        x = margin_px
    elif "RIGHT" in grid_pos:
        x = w - sw - margin_px
    else:
        x = (w - sw) // 2

    if "TOP" in grid_pos:
        y = margin_px
    elif "BOTTOM" in grid_pos:
        y = h - sh - margin_px
    else:
        y = (h - sh) // 2

    x = max(0, min(max(0, w - sw), x))
    y = max(0, min(max(0, h - sh), y))

    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    overlay.paste(stamp, (x, y), stamp)
    composited = Image.alpha_composite(base_rgba, overlay)
    _save_preserving_format(composited, output_path, exif_bytes=safe_exif, dpi=source_dpi)
    return output_path


def inpaint_watermark(
    source_path: Path,
    mask_path: Path | None,
    output_path: Path,
    engine: OnnxInferenceEngine | None = None,
    max_pixels: int | None = None,
) -> Path:
    """
    Local ROI crop + ONNX/OpenCV inpaint + feathered alpha-blend stitch with safe `exif_transpose()`.
    Preserves alpha channel for RGBA, LA, and palette-transparent PNG (`mode == "P"` + `transparency`).
    Untouched pixels outside the mask/feather band remain 100% identical to the upright source.
    """
    try:
        with Image.open(source_path) as raw_img:
            _validate_image_dimensions(raw_img, max_pixels=max_pixels)
            source_dpi = _extract_valid_dpi(raw_img)
            upright_img = _safe_exif_transpose(raw_img)
            safe_exif = _extract_safe_exif_bytes(raw_img)
            has_alpha = _has_transparency(upright_img)
            if has_alpha:
                rgba = np.array(upright_img.convert("RGBA"))
                bgr = cv2.cvtColor(rgba[:, :, :3], cv2.COLOR_RGB2BGR)
                alpha_channel = rgba[:, :, 3]
            else:
                rgb = np.array(upright_img.convert("RGB"))
                bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
                alpha_channel = None
    except ImageLimitError:
        raise
    except Image.DecompressionBombError as exc:
        raise ImageLimitError("來源圖片像素超出安全上限，已攔截") from exc
    except (UnidentifiedImageError, OSError) as exc:
        raise ValueError("無法讀取來源圖片") from exc

    if mask_path is None or not mask_path.exists():
        raise ValueError("去浮水印任務缺少遮罩檔案 (mask.png)")

    # Validate mask dimensions via Pillow header BEFORE OpenCV full decode (decompression bomb defense)
    try:
        with Image.open(mask_path) as raw_mask_img:
            _validate_image_dimensions(raw_mask_img, max_pixels=max_pixels)
    except ImageLimitError:
        raise
    except Image.DecompressionBombError as exc:
        raise ImageLimitError("遮罩圖片像素超出安全上限，已攔截") from exc
    except (UnidentifiedImageError, OSError) as exc:
        raise ValueError("無法解碼遮罩圖片 (mask.png)") from exc

    mask_raw = cv2.imread(str(mask_path), cv2.IMREAD_GRAYSCALE)
    if mask_raw is None:
        raise ValueError("無法解碼遮罩圖片 (mask.png)")

    h, w = bgr.shape[:2]
    if mask_raw.shape[:2] != (h, w):
        mask_raw = cv2.resize(mask_raw, (w, h), interpolation=cv2.INTER_NEAREST)

    binary_mask = (mask_raw > 127).astype(np.uint8) * 255
    ys, xs = np.nonzero(binary_mask)
    if len(xs) > 0:
        x0, x1 = int(xs.min()), int(xs.max())
        y0, y1 = int(ys.min()), int(ys.max())
        pad_x = max(32, int((x1 - x0 + 1) * 0.25))
        pad_y = max(32, int((y1 - y0 + 1) * 0.25))
        cx0 = max(0, x0 - pad_x)
        cy0 = max(0, y0 - pad_y)
        cx1 = min(w, x1 + pad_x + 1)
        cy1 = min(h, y1 + pad_y + 1)

        crop_bgr = bgr[cy0:cy1, cx0:cx1]
        crop_mask = binary_mask[cy0:cy1, cx0:cx1]
        inpainted_crop: np.ndarray | None = None
        try:
            if engine is not None and engine.has_inpaint_model:
                inpainted_crop = engine.run_inpaint(crop_bgr, crop_mask)
            if inpainted_crop is None:
                inpainted_crop = cv2.inpaint(crop_bgr, crop_mask, inpaintRadius=5, flags=cv2.INPAINT_TELEA)

            # Slightly dilate mask (3x3) before Gaussian feathering to eliminate 1px boundary halo
            # while keeping all pixels outside the feather band 100% identical to original source.
            base_alpha = (crop_mask > 127).astype(np.float32)
            dilated_alpha = cv2.dilate(base_alpha, np.ones((3, 3), np.uint8), iterations=1)
            feather_mask = cv2.GaussianBlur(dilated_alpha, (7, 7), 0)
            feather_mask = np.clip(np.maximum(base_alpha, feather_mask), 0.0, 1.0)
            alpha_3 = feather_mask[:, :, None]
            blended = (
                inpainted_crop.astype(np.float32) * alpha_3 + crop_bgr.astype(np.float32) * (1.0 - alpha_3)
            ).astype(np.uint8)
            bgr[cy0:cy1, cx0:cx1] = blended
        finally:
            del inpainted_crop

    if has_alpha and alpha_channel is not None:
        out_img = Image.fromarray(cv2.cvtColor(np.dstack([bgr, alpha_channel]), cv2.COLOR_BGRA2RGBA))
    else:
        out_img = Image.fromarray(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB))

    _save_preserving_format(out_img, output_path, exif_bytes=safe_exif, dpi=source_dpi)
    return output_path


def _save_preserving_format(
    img: Image.Image,
    output_path: Path,
    exif_bytes: bytes | None = None,
    dpi: tuple[float, float] | None = None,
) -> None:
    ext = output_path.suffix.lower()
    output_path.parent.mkdir(parents=True, exist_ok=True)
    if ext == ".png":
        png_kwargs: dict[str, Any] = {"format": "PNG"}
        if dpi is not None:
            png_kwargs["dpi"] = dpi
        img.save(output_path, **png_kwargs)
    elif ext == ".webp":
        webp_kwargs: dict[str, Any] = {"format": "WEBP", "quality": 95}
        if exif_bytes:
            webp_kwargs["exif"] = exif_bytes
        img.save(output_path, **webp_kwargs)
    else:
        jpg_kwargs: dict[str, Any] = {"format": "JPEG", "quality": 95, "subsampling": 0}
        if exif_bytes:
            jpg_kwargs["exif"] = exif_bytes
        if dpi is not None:
            jpg_kwargs["dpi"] = dpi
        img.convert("RGB").save(output_path, **jpg_kwargs)
