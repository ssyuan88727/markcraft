"""Tkinter desktop GUI and Windows System Tray controller for MarkCraft Desktop Server."""

from __future__ import annotations

import argparse
import logging
import os
import platform
import queue
import subprocess
import sys
import threading
import tkinter as tk
from collections.abc import Sequence
from dataclasses import replace
from pathlib import Path
from tkinter import scrolledtext, ttk
from typing import Any

from PIL import Image, ImageDraw

from app.config import ServerConfig
from app.logging_setup import LoggingSession, configure_logging
from app.server_runner import ServerController, ServerSnapshot, ServerState

try:
    import pystray  # type: ignore[import-not-found]
except Exception:  # pragma: no cover - optional fallback when pystray is unavailable
    pystray = None

logger = logging.getLogger("markcraft.desktop.gui")

MAX_LOG_LINES = 1000
LOG_POLL_INTERVAL_MS = 100
STATUS_POLL_INTERVAL_MS = 1500

_STATE_COLORS: dict[ServerState, str] = {
    ServerState.STOPPED: "#64748b",
    ServerState.STARTING: "#d97706",
    ServerState.RUNNING: "#16a34a",
    ServerState.STOPPING: "#d97706",
    ServerState.ERROR: "#dc2626",
}

_TRAY_BADGE_COLORS: dict[ServerState, tuple[int, int, int, int]] = {
    ServerState.STOPPED: (148, 163, 184, 255),
    ServerState.STARTING: (245, 158, 11, 255),
    ServerState.RUNNING: (34, 197, 94, 255),
    ServerState.STOPPING: (245, 158, 11, 255),
    ServerState.ERROR: (239, 68, 68, 255),
}


def create_tray_icon_image(state: ServerState = ServerState.STOPPED, size: int = 64) -> Image.Image:
    """Generate a crisp RGBA icon distinguishing Running / Stopped / Busy / Error states."""
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    margin = max(2, size // 16)
    radius = max(6, size // 5)
    # Dark indigo/slate tile background
    draw.rounded_rectangle(
        (margin, margin, size - margin, size - margin),
        radius=radius,
        fill=(30, 41, 59, 255),
        outline=(71, 85, 105, 255),
        width=max(1, size // 32),
    )

    # Stylized "M" mark in center
    left = int(size * 0.24)
    right = int(size * 0.76)
    top = int(size * 0.26)
    bottom = int(size * 0.72)
    mid_x = size // 2
    mid_y = int(size * 0.52)
    stroke = max(3, size // 11)
    draw.line(
        [(left, bottom), (left, top), (mid_x, mid_y), (right, top), (right, bottom)],
        fill=(248, 250, 252, 255),
        width=stroke,
        joint="curve",
    )

    # Status indicator dot at bottom-right
    dot_r = max(6, size // 6)
    dot_cx = size - margin - dot_r + 1
    dot_cy = size - margin - dot_r + 1
    badge_color = _TRAY_BADGE_COLORS.get(state, (148, 163, 184, 255))
    draw.ellipse(
        (dot_cx - dot_r - 2, dot_cy - dot_r - 2, dot_cx + dot_r + 2, dot_cy + dot_r + 2),
        fill=(15, 23, 42, 255),
    )
    draw.ellipse(
        (dot_cx - dot_r, dot_cy - dot_r, dot_cx + dot_r, dot_cy + dot_r),
        fill=badge_color,
    )
    return img


def open_directory_in_explorer(directory: Path) -> None:
    """Open a directory in the OS file manager (Windows Explorer by default)."""
    directory.mkdir(parents=True, exist_ok=True)
    target = str(directory.resolve())
    try:
        if platform.system().lower() == "windows":
            os.startfile(target)  # type: ignore[attr-defined]
        elif platform.system().lower() == "darwin":
            subprocess.Popen(["open", target])
        else:
            subprocess.Popen(["xdg-open", target])
    except Exception as exc:
        logger.warning("Failed to open folder %s: %s", target, exc)


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="MarkCraftDesktopServer",
        description="MarkCraft Desktop Server GUI with Windows System Tray and Daily Rotating Logs.",
    )
    parser.add_argument(
        "--autostart",
        action="store_true",
        help="Automatically start the FastAPI server when the GUI launches.",
    )
    parser.add_argument(
        "--minimized",
        action="store_true",
        help="Start hidden in the system tray instead of showing the main window.",
    )
    parser.add_argument(
        "--host",
        type=str,
        default=None,
        help="Override bind host (defaults to MARKCRAFT_HOST or 0.0.0.0).",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=None,
        help="Override bind port (defaults to MARKCRAFT_PORT or 8765).",
    )
    parser.add_argument(
        "--device",
        type=str,
        default=None,
        help="Override inference device (auto / cuda / directml / cpu).",
    )
    return parser.parse_args(argv)


class DesktopServerGUI:
    """Main Tkinter desktop control panel with System Tray integration."""

    def __init__(
        self,
        config: ServerConfig,
        *,
        autostart: bool = False,
        start_minimized: bool = False,
        enable_tray: bool = True,
    ) -> None:
        self.config = config
        self.config.ensure_directories()
        self.autostart = autostart
        self.start_minimized = start_minimized
        self.enable_tray = enable_tray and (pystray is not None)

        self.log_queue: queue.Queue[tuple[int, str]] = queue.Queue(maxsize=2000)
        self.logging_session: LoggingSession = configure_logging(
            self.config.logs_dir,
            log_queue=self.log_queue,
            install_excepthooks=True,
            enable_console=True,
        )

        self.root = tk.Tk()
        self.root.title("MarkCraft Desktop Server")
        self.root.geometry("800x580")
        self.root.minsize(700, 500)

        self._is_hidden_to_tray = False
        self._exiting = False
        self._tray_icon: Any = None
        self._window_icon_photo: Any = None

        self.controller = ServerController(
            config=self.config,
            on_state_change=self._on_controller_state_change,
        )

        self._build_ui()
        self._apply_window_icon(ServerState.STOPPED)
        self._bind_window_events()

        if self.enable_tray:
            self._start_tray_icon()

        # Refresh LAN IP asynchronously so startup never stalls on ipconfig
        threading.Thread(
            target=self.controller.refresh_lan_ips,
            name="markcraft-lan-ip-scan",
            daemon=True,
        ).start()

        self._apply_snapshot(self.controller.get_snapshot())
        self.root.after(LOG_POLL_INTERVAL_MS, self._poll_logs)
        self.root.after(STATUS_POLL_INTERVAL_MS, self._poll_status)

        if self.start_minimized and self.enable_tray:
            self.root.after(50, self.hide_to_tray)

        if self.autostart:
            self.root.after(150, self.start_server)

        logger.info(
            "Desktop GUI initialized (base_dir=%s, logs=%s, autostart=%s)",
            self.config.base_dir,
            self.logging_session.current_log_path,
            self.autostart,
        )

    def _build_ui(self) -> None:
        style = ttk.Style(self.root)
        for theme in ("vista", "xpnative", "clam"):
            if theme in style.theme_names():
                try:
                    style.theme_use(theme)
                    break
                except tk.TclError:
                    pass

        container = ttk.Frame(self.root, padding=14)
        container.pack(fill=tk.BOTH, expand=True)

        # --- Top Header & Control Buttons ---
        header = ttk.Frame(container)
        header.pack(fill=tk.X, pady=(0, 10))

        title_block = ttk.Frame(header)
        title_block.pack(side=tk.LEFT, fill=tk.X, expand=True)

        ttk.Label(
            title_block,
            text="MarkCraft Desktop Server",
            font=("Segoe UI", 15, "bold"),
        ).pack(anchor=tk.W)

        status_row = ttk.Frame(title_block)
        status_row.pack(anchor=tk.W, pady=(2, 0))
        ttk.Label(status_row, text="狀態：", font=("Segoe UI", 10)).pack(side=tk.LEFT)
        self.status_badge = tk.Label(
            status_row,
            text="● Stopped",
            font=("Segoe UI", 10, "bold"),
            fg=_STATE_COLORS[ServerState.STOPPED],
        )
        self.status_badge.pack(side=tk.LEFT)

        btn_bar = ttk.Frame(header)
        btn_bar.pack(side=tk.RIGHT)

        self.start_btn = ttk.Button(
            btn_bar,
            text="啟動 Server (Start)",
            command=self.start_server,
            width=18,
        )
        self.start_btn.pack(side=tk.LEFT, padx=(0, 6))

        self.stop_btn = ttk.Button(
            btn_bar,
            text="關閉 Server (Stop)",
            command=self.stop_server,
            width=18,
            state=tk.DISABLED,
        )
        self.stop_btn.pack(side=tk.LEFT, padx=(0, 6))

        self.tray_btn = ttk.Button(
            btn_bar,
            text="縮至系統匣",
            command=self.hide_to_tray,
            width=12,
        )
        self.tray_btn.pack(side=tk.LEFT)

        # --- Connection & Inference Info Card ---
        info_frame = ttk.LabelFrame(container, text="連線與推論引擎資訊", padding=10)
        info_frame.pack(fill=tk.X, pady=(0, 10))
        info_frame.columnconfigure(1, weight=1)
        info_frame.columnconfigure(3, weight=1)

        self.listen_var = tk.StringVar(value=f"{self.config.host}:{self.config.port}")
        self.lan_ip_var = tk.StringVar(value="偵測中...")
        self.backend_var = tk.StringVar(value="-")
        self.model_loaded_var = tk.StringVar(value="-")
        self.detail_var = tk.StringVar(value="等待啟動 Server...")

        ttk.Label(info_frame, text="監聽位址：", font=("Segoe UI", 9, "bold")).grid(
            row=0, column=0, sticky=tk.W, padx=(0, 6), pady=3
        )
        ttk.Label(info_frame, textvariable=self.listen_var).grid(
            row=0, column=1, sticky=tk.W, padx=(0, 16), pady=3
        )

        ttk.Label(info_frame, text="推論後端：", font=("Segoe UI", 9, "bold")).grid(
            row=0, column=2, sticky=tk.W, padx=(0, 6), pady=3
        )
        ttk.Label(info_frame, textvariable=self.backend_var).grid(
            row=0, column=3, sticky=tk.W, pady=3
        )

        ttk.Label(info_frame, text="區域網路 IP：", font=("Segoe UI", 9, "bold")).grid(
            row=1, column=0, sticky=tk.W, padx=(0, 6), pady=3
        )
        ttk.Label(info_frame, textvariable=self.lan_ip_var).grid(
            row=1, column=1, sticky=tk.W, padx=(0, 16), pady=3
        )

        ttk.Label(info_frame, text="模型載入：", font=("Segoe UI", 9, "bold")).grid(
            row=1, column=2, sticky=tk.W, padx=(0, 6), pady=3
        )
        ttk.Label(info_frame, textvariable=self.model_loaded_var).grid(
            row=1, column=3, sticky=tk.W, pady=3
        )

        ttk.Label(info_frame, text="裝置 / 說明：", font=("Segoe UI", 9, "bold")).grid(
            row=2, column=0, sticky=tk.W, padx=(0, 6), pady=3
        )
        self.detail_label = ttk.Label(info_frame, textvariable=self.detail_var, wraplength=620)
        self.detail_label.grid(row=2, column=1, columnspan=3, sticky=tk.W, pady=3)

        # --- Real-time Log Viewer ---
        log_frame = ttk.LabelFrame(container, text="即時日誌 (Real-time Logs)", padding=8)
        log_frame.pack(fill=tk.BOTH, expand=True)

        log_toolbar = ttk.Frame(log_frame)
        log_toolbar.pack(fill=tk.X, pady=(0, 6))

        self.log_file_var = tk.StringVar(value=f"日誌檔案：{self.logging_session.current_log_path}")
        ttk.Label(log_toolbar, textvariable=self.log_file_var, font=("Segoe UI", 8)).pack(
            side=tk.LEFT, fill=tk.X, expand=True
        )

        ttk.Button(
            log_toolbar,
            text="清除畫面",
            command=self.clear_log_view,
            width=11,
        ).pack(side=tk.RIGHT, padx=(6, 0))

        ttk.Button(
            log_toolbar,
            text="開啟 Log 資料夾",
            command=self.open_logs_folder,
            width=16,
        ).pack(side=tk.RIGHT)

        self.log_text = scrolledtext.ScrolledText(
            log_frame,
            state=tk.DISABLED,
            wrap=tk.WORD,
            font=("Consolas", 9),
            bg="#0f172a",
            fg="#e2e8f0",
            insertbackground="#e2e8f0",
            relief=tk.FLAT,
            padx=8,
            pady=6,
        )
        self.log_text.pack(fill=tk.BOTH, expand=True)
        self.log_text.tag_configure("INFO", foreground="#e2e8f0")
        self.log_text.tag_configure("WARNING", foreground="#fbbf24")
        self.log_text.tag_configure("ERROR", foreground="#f87171")
        self.log_text.tag_configure("CRITICAL", foreground="#fca5a5", font=("Consolas", 9, "bold"))

    def _apply_window_icon(self, state: ServerState) -> None:
        try:
            from PIL import ImageTk

            icon_img = create_tray_icon_image(state=state, size=32)
            self._window_icon_photo = ImageTk.PhotoImage(icon_img)
            self.root.iconphoto(True, self._window_icon_photo)
        except Exception:
            pass

    def _bind_window_events(self) -> None:
        self.root.protocol("WM_DELETE_WINDOW", self._on_close_button)
        self.root.bind("<Unmap>", self._on_unmap)

    def _on_close_button(self) -> None:
        if self.enable_tray:
            self.hide_to_tray()
        else:
            self.exit_application()

    def _on_unmap(self, event: tk.Event[Any]) -> None:
        if event.widget is not self.root:
            return
        if not self.enable_tray or self._exiting or self._is_hidden_to_tray:
            return
        try:
            if self.root.state() == "iconic":
                self.root.after(0, self.hide_to_tray)
        except tk.TclError:
            pass

    def hide_to_tray(self) -> None:
        if self._exiting:
            return
        if not self.enable_tray:
            self.root.iconify()
            return
        self._is_hidden_to_tray = True
        try:
            self.root.withdraw()
        except tk.TclError:
            pass
        logger.info("Main window minimized to system tray; server continues running in background.")

    def show_window(self) -> None:
        if self._exiting:
            return
        self._is_hidden_to_tray = False
        try:
            self.root.deiconify()
            self.root.state("normal")
            self.root.lift()
            self.root.attributes("-topmost", True)
            self.root.after(60, lambda: self.root.attributes("-topmost", False))
            self.root.focus_force()
        except tk.TclError:
            pass

    def _start_tray_icon(self) -> None:
        if pystray is None:
            return
        menu = pystray.Menu(
            pystray.MenuItem(
                "顯示主視窗 (Show Window)",
                self._tray_show_window,
                default=True,
            ),
            pystray.MenuItem(
                self._tray_toggle_server_label,
                self._tray_toggle_server,
                enabled=lambda _item: not self.controller.is_busy,
            ),
            pystray.MenuItem(
                "開啟日誌資料夾 (Open Logs Folder)",
                self._tray_open_logs,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                "完全結束程式 (Exit)",
                self._tray_exit,
            ),
        )
        self._tray_icon = pystray.Icon(
            name="MarkCraftDesktopServer",
            icon=create_tray_icon_image(ServerState.STOPPED),
            title="MarkCraft Desktop Server — Stopped",
            menu=menu,
        )
        try:
            self._tray_icon.run_detached()
        except Exception as exc:
            logger.warning("Failed to start system tray icon: %s", exc)
            self._tray_icon = None
            self.enable_tray = False

    def _tray_toggle_server_label(self, _item: Any) -> str:
        if self.controller.state in (ServerState.RUNNING, ServerState.STARTING):
            return "關閉 Server (Stop Server)"
        return "啟動 Server (Start Server)"

    def _tray_show_window(self, _icon: Any = None, _item: Any = None) -> None:
        self._schedule_on_ui(self.show_window)

    def _tray_toggle_server(self, _icon: Any = None, _item: Any = None) -> None:
        def _toggle() -> None:
            if self.controller.state in (ServerState.RUNNING, ServerState.STARTING):
                self.stop_server()
            else:
                self.start_server()

        self._schedule_on_ui(_toggle)

    def _tray_open_logs(self, _icon: Any = None, _item: Any = None) -> None:
        self._schedule_on_ui(self.open_logs_folder)

    def _tray_exit(self, _icon: Any = None, _item: Any = None) -> None:
        self._schedule_on_ui(self.exit_application)

    def _schedule_on_ui(self, fn: Any) -> None:
        if self._exiting:
            return
        try:
            self.root.after(0, fn)
        except tk.TclError:
            pass

    def _on_controller_state_change(self, snapshot: ServerSnapshot) -> None:
        self._schedule_on_ui(lambda: self._apply_snapshot(snapshot))

    def _apply_snapshot(self, snap: ServerSnapshot) -> None:
        if self._exiting:
            return

        color = _STATE_COLORS.get(snap.state, "#64748b")
        self.status_badge.configure(text=f"● {snap.state.value}", fg=color)

        if snap.state in (ServerState.STOPPED, ServerState.ERROR):
            self.start_btn.configure(state=tk.NORMAL)
            self.stop_btn.configure(state=tk.DISABLED)
        elif snap.state == ServerState.RUNNING:
            self.start_btn.configure(state=tk.DISABLED)
            self.stop_btn.configure(state=tk.NORMAL)
        elif snap.state == ServerState.STARTING:
            self.start_btn.configure(state=tk.DISABLED)
            self.stop_btn.configure(state=tk.NORMAL)
        else:  # STOPPING
            self.start_btn.configure(state=tk.DISABLED)
            self.stop_btn.configure(state=tk.DISABLED)

        self.listen_var.set(f"{snap.host}:{snap.port}")
        if snap.lan_ips:
            lan_text = ", ".join(f"http://{ip}:{snap.port}" for ip in snap.lan_ips)
        else:
            lan_text = f"http://127.0.0.1:{snap.port} (無可用區域網 IP)"
        self.lan_ip_var.set(lan_text)

        if snap.backend != "-" or snap.active_provider != "-":
            self.backend_var.set(f"{snap.backend} / {snap.active_provider}")
        else:
            self.backend_var.set("-")

        if snap.model_loaded is True:
            self.model_loaded_var.set("已載入 (model_loaded: true)")
        elif snap.model_loaded is False:
            self.model_loaded_var.set("未載入 (model_loaded: false)")
        else:
            self.model_loaded_var.set("-")

        if snap.error_message:
            self.detail_var.set(f"錯誤：{snap.error_message}")
        elif snap.fallback_reason:
            self.detail_var.set(f"{snap.device_summary} | 降級：{snap.fallback_reason}")
        elif snap.device_summary != "-":
            self.detail_var.set(snap.device_summary)
        else:
            self.detail_var.set("等待啟動 Server...")

        self.log_file_var.set(f"日誌檔案：{self.logging_session.current_log_path}")
        self._apply_window_icon(snap.state)

        if self._tray_icon is not None:
            try:
                self._tray_icon.icon = create_tray_icon_image(snap.state)
                self._tray_icon.title = f"MarkCraft Desktop Server — {snap.state.value}"
                self._tray_icon.update_menu()
            except Exception:
                pass

    def start_server(self) -> None:
        if self._exiting:
            return
        self.controller.start()

    def stop_server(self) -> None:
        if self._exiting:
            return
        self.controller.stop(wait=False)

    def clear_log_view(self) -> None:
        self.log_text.configure(state=tk.NORMAL)
        self.log_text.delete("1.0", tk.END)
        self.log_text.configure(state=tk.DISABLED)

    def open_logs_folder(self) -> None:
        open_directory_in_explorer(self.config.logs_dir)

    def _poll_logs(self) -> None:
        if self._exiting:
            return
        batch: list[tuple[int, str]] = []
        while len(batch) < 100:
            try:
                batch.append(self.log_queue.get_nowait())
            except queue.Empty:
                break

        if batch:
            self.log_text.configure(state=tk.NORMAL)
            for levelno, line in batch:
                if levelno >= logging.CRITICAL:
                    tag = "CRITICAL"
                elif levelno >= logging.ERROR:
                    tag = "ERROR"
                elif levelno >= logging.WARNING:
                    tag = "WARNING"
                else:
                    tag = "INFO"
                self.log_text.insert(tk.END, line + "\n", tag)

            # Enforce bounded line history
            line_count = int(self.log_text.index("end-1c").split(".")[0])
            if line_count > MAX_LOG_LINES:
                excess = line_count - MAX_LOG_LINES
                self.log_text.delete("1.0", f"{excess + 1}.0")

            self.log_text.see(tk.END)
            self.log_text.configure(state=tk.DISABLED)

        self.root.after(LOG_POLL_INTERVAL_MS, self._poll_logs)

    def _poll_status(self) -> None:
        if self._exiting:
            return
        if self.controller.state == ServerState.RUNNING:
            self._apply_snapshot(self.controller.get_snapshot())
        self.root.after(STATUS_POLL_INTERVAL_MS, self._poll_status)

    def exit_application(self) -> None:
        if self._exiting:
            return
        self._exiting = True
        logger.info("Exiting MarkCraft Desktop Server GUI ...")

        def _shutdown_worker() -> None:
            try:
                self.controller.stop(wait=True, timeout=10.0)
            except Exception:
                logger.exception("Error while stopping server during exit")
            try:
                self.root.after(0, self._finalize_exit)
            except tk.TclError:
                self._finalize_exit()

        threading.Thread(
            target=_shutdown_worker,
            name="markcraft-gui-shutdown",
            daemon=True,
        ).start()

    def _finalize_exit(self) -> None:
        if self._tray_icon is not None:
            try:
                self._tray_icon.stop()
            except Exception:
                pass
            self._tray_icon = None

        try:
            self.logging_session.close()
        except Exception:
            pass

        try:
            self.root.quit()
            self.root.destroy()
        except tk.TclError:
            pass

    def run(self) -> None:
        self.root.mainloop()


def build_config_from_args(args: argparse.Namespace) -> ServerConfig:
    cfg = ServerConfig()
    overrides: dict[str, Any] = {}
    if args.host:
        overrides["host"] = args.host
    if args.port is not None:
        overrides["port"] = int(args.port)
    if args.device:
        overrides["device_override"] = args.device.strip().lower()
    return replace(cfg, **overrides) if overrides else cfg


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    cfg = build_config_from_args(args)
    gui = DesktopServerGUI(
        config=cfg,
        autostart=bool(args.autostart),
        start_minimized=bool(args.minimized),
    )
    gui.run()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
