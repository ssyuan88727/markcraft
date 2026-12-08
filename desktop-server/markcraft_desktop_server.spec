# -*- mode: python ; coding: utf-8 -*-
r"""
PyInstaller spec for MarkCraft Desktop Server (--onedir --noconsole).

Build command:
    .\.venv\Scripts\pyinstaller.exe --noconfirm .\markcraft_desktop_server.spec

Output executable:
    dist\markcraft-desktop-server\markcraft-desktop-server.exe

Place model weights next to the executable:
    dist\markcraft-desktop-server\models\weights\big-lama.pt
Daily logs are automatically written to:
    dist\markcraft-desktop-server\logs\server_YYYY-MM-DD.log
"""

import importlib.util
from PyInstaller.utils.hooks import (
    collect_all,
    collect_data_files,
    collect_dynamic_libs,
    collect_submodules,
)

datas = []
binaries = []
hidden_imports = [
    "tkinter",
    "_tkinter",
    "tkinter.ttk",
    "tkinter.scrolledtext",
    "pystray",
    "pystray._win32",
    "PIL",
    "PIL.Image",
    "PIL.ImageDraw",
    "PIL.ImageTk",
    "PIL._tkinter_finder",
    "uvicorn",
    "uvicorn.logging",
    "uvicorn.loops",
    "uvicorn.loops.auto",
    "uvicorn.loops.asyncio",
    "uvicorn.protocols",
    "uvicorn.protocols.http",
    "uvicorn.protocols.http.auto",
    "uvicorn.protocols.http.h11_impl",
    "uvicorn.protocols.http.httptools_impl",
    "uvicorn.protocols.websockets",
    "uvicorn.protocols.websockets.auto",
    "uvicorn.lifespan",
    "uvicorn.lifespan.on",
    "uvicorn.lifespan.off",
    "fastapi",
    "starlette",
    "pydantic",
    "anyio",
    "anyio._backends._asyncio",
    "h11",
    "multipart",
    "python_multipart",
    "cv2",
    "numpy",
]

hidden_imports += collect_submodules("app")

for pkg_name in ("pystray", "uvicorn", "fastapi", "starlette"):
    if importlib.util.find_spec(pkg_name) is not None:
        pkg_datas, pkg_binaries, pkg_hidden = collect_all(pkg_name)
        datas += pkg_datas
        binaries += pkg_binaries
        hidden_imports += pkg_hidden

if importlib.util.find_spec("onnxruntime") is not None:
    ort_datas, ort_binaries, ort_hidden = collect_all("onnxruntime")
    datas += ort_datas
    binaries += ort_binaries
    hidden_imports += ort_hidden

if importlib.util.find_spec("torch") is not None:
    hidden_imports += [
        "torch",
        "torch._C",
        "torch.jit",
        "torch.nn",
        "torch.nn.functional",
        "torch.cuda",
        "torch.amp",
    ]
    binaries += collect_dynamic_libs("torch")
    datas += collect_data_files("torch", includes=["**/*.pyi", "lib/*.dll"])

if importlib.util.find_spec("pynvml") is not None:
    hidden_imports.append("pynvml")

# Deduplicate while preserving order
hidden_imports = list(dict.fromkeys(hidden_imports))

a = Analysis(
    ["desktop_gui.py"],
    pathex=["."],
    binaries=binaries,
    datas=datas,
    hiddenimports=hidden_imports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["pytest", "_pytest"],
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="markcraft-desktop-server",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    disable_windowed_traceback=False,
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name="markcraft-desktop-server",
)
