"""Tests for lightweight image_ops refinements inspired by ai_image_enhancer_studio."""

from __future__ import annotations

from pathlib import Path

import numpy as np
from PIL import Image, JpegImagePlugin

from app.services.image_ops import inpaint_watermark, render_text_watermark


def test_rotated_watermark_tight_getbbox_crop_aligns_to_grid_quadrant(tmp_path: Path) -> None:
    src = tmp_path / "canvas.png"
    base_color = (20, 40, 80, 255)
    Image.new("RGBA", (300, 300), base_color).save(src, format="PNG")

    out_tl = tmp_path / "rot_tl.png"
    render_text_watermark(
        src,
        out_tl,
        {
            "text_content": "MarkCraft",
            "font_style": "SERIF_BOLD",
            "rotation_degrees": 35.0,
            "grid_position": "TOP_LEFT",
            "margin_ratio": 0.04,
            "opacity": 1.0,
            "text_color_argb": 0xFFFFFFFF,
            "shadow_enabled": True,
            "shadow_radius_ratio": 0.05,
        },
    )

    with Image.open(out_tl) as img:
        assert img.mode == "RGBA"
        arr = np.array(img)
        diff = np.any(arr != np.array(base_color, dtype=np.uint8), axis=2)
        ys, xs = np.nonzero(diff)
        assert len(xs) > 0
        # Tightly cropped rotated watermark in TOP_LEFT must sit close to top-left margin (around 12px)
        assert int(xs.min()) <= 20
        assert int(ys.min()) <= 20
        # Bottom-right quadrant remains completely untouched
        assert not np.any(diff[200:, 200:])


def test_dilated_feathered_inpaint_preserves_untouched_pixels_and_palette_alpha(tmp_path: Path) -> None:
    # 1. Palette-transparent PNG (mode == "P" + transparency)
    src_p = tmp_path / "pal.png"
    pal_img = Image.new("P", (80, 80), 1)
    palette = [0, 0, 0, 40, 100, 180, 255, 255, 255] + [0] * (768 - 9)
    pal_img.putpalette(palette)
    for y in range(16):
        for x in range(16):
            pal_img.putpixel((x, y), 0)  # transparent top-left
    for y in range(45, 65):
        for x in range(45, 65):
            pal_img.putpixel((x, y), 2)  # bright watermark block
    pal_img.save(src_p, format="PNG", transparency=0)

    mask_p = tmp_path / "mask.png"
    mask_arr = np.zeros((80, 80), dtype=np.uint8)
    mask_arr[45:65, 45:65] = 255
    Image.fromarray(mask_arr).save(mask_p, format="PNG")

    out_p = tmp_path / "pal_clean.png"
    inpaint_watermark(src_p, mask_p, out_p)

    with Image.open(out_p) as out_img:
        assert out_img.format == "PNG"
        assert out_img.mode == "RGBA"
        # Transparent pixel remains alpha == 0
        assert out_img.getpixel((4, 4))[3] == 0
        # Untouched opaque pixel far outside mask/feather band stays exact (40, 100, 180, 255)
        assert out_img.getpixel((25, 25)) == (40, 100, 180, 255)
        # Watermark core was repaired toward surrounding blue
        repaired_px = out_img.getpixel((55, 55))
        assert repaired_px[0] < 120 and repaired_px[2] > 120


def test_dpi_preserved_for_png_and_jpeg_uses_subsampling_zero(tmp_path: Path) -> None:
    # 1. JPEG with 300 DPI -> retains ~300 DPI, JPEG format, and subsampling=0 (4:4:4)
    src_jpg = tmp_path / "photo_300dpi.jpg"
    Image.new("RGB", (120, 90), (60, 120, 180)).save(src_jpg, format="JPEG", quality=95, dpi=(300, 300))

    out_jpg = tmp_path / "photo_300dpi_wm.jpg"
    render_text_watermark(src_jpg, out_jpg, {"text_content": "DPI Test", "grid_position": "BOTTOM_RIGHT"})

    with Image.open(out_jpg) as img_jpg:
        assert img_jpg.format == "JPEG"
        dpi = img_jpg.info.get("dpi")
        assert dpi is not None
        assert abs(dpi[0] - 300.0) <= 1.0 and abs(dpi[1] - 300.0) <= 1.0
        assert JpegImagePlugin.get_sampling(img_jpg) == 0

    # 2. Transparent RGBA PNG with 240 DPI -> retains ~240 DPI and RGBA transparency (never forced RGB)
    src_png = tmp_path / "alpha_240dpi.png"
    rgba = Image.new("RGBA", (100, 100), (10, 50, 90, 255))
    rgba.putpixel((0, 0), (0, 0, 0, 0))
    rgba.save(src_png, format="PNG", dpi=(240, 240))

    out_png = tmp_path / "alpha_240dpi_wm.png"
    render_text_watermark(src_png, out_png, {"text_content": "Alpha DPI", "grid_position": "BOTTOM_RIGHT"})

    with Image.open(out_png) as img_png:
        assert img_png.format == "PNG"
        assert img_png.mode == "RGBA"
        assert img_png.getpixel((0, 0))[3] == 0
        dpi = img_png.info.get("dpi")
        assert dpi is not None
        assert abs(dpi[0] - 240.0) <= 1.0 and abs(dpi[1] - 240.0) <= 1.0
