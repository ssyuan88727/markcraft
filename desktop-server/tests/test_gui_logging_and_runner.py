"""Tests for PyInstaller path resolution, daily rotating logs, threaded Uvicorn runner, and GUI helpers."""

from __future__ import annotations

import logging
import queue
import socket
import sys
import time
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest

from app.config import ServerConfig, resolve_app_base_dir
from app.gui import build_config_from_args, create_tray_icon_image, parse_args
from app.logging_setup import DailyDateFileHandler, configure_logging
from app.server_runner import ServerController, ServerSnapshot, ServerState


def _find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def test_resolve_app_base_dir_source_and_pyinstaller_frozen(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    # 1. Source mode: resolves to desktop-server/
    source_root = resolve_app_base_dir()
    assert (source_root / "app" / "main.py").is_file()

    # 2. Frozen PyInstaller mode: resolves to executable directory, NOT _MEIPASS
    fake_exe_dir = tmp_path / "dist" / "MarkCraftDesktopServer"
    fake_exe_dir.mkdir(parents=True)
    fake_exe = fake_exe_dir / "MarkCraftDesktopServer.exe"
    fake_exe.write_bytes(b"")
    fake_meipass = tmp_path / "_MEI12345"
    fake_meipass.mkdir()

    monkeypatch.setattr(sys, "frozen", True, raising=False)
    monkeypatch.setattr(sys, "executable", str(fake_exe))
    monkeypatch.setattr(sys, "_MEIPASS", str(fake_meipass), raising=False)

    cfg = ServerConfig()
    assert cfg.base_dir == fake_exe_dir.resolve()
    assert cfg.base_dir != fake_meipass.resolve()
    assert cfg.logs_dir == fake_exe_dir.resolve() / "logs"
    assert cfg.inpaint_model_path == fake_exe_dir.resolve() / "models" / "weights" / "big-lama.pt"


def test_daily_rotating_logging_and_noconsole_safety(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    logs_dir = tmp_path / "logs"
    log_q: queue.Queue[tuple[int, str]] = queue.Queue(maxsize=100)

    # Simulate PyInstaller --noconsole where sys.stderr is None
    monkeypatch.setattr(sys, "stderr", None)

    session = configure_logging(
        logs_dir,
        log_queue=log_q,
        backup_count=2,
        install_excepthooks=False,
        enable_console=True,
    )
    try:
        assert session.console_handler is None
        today_str = datetime.now().strftime("%Y-%m-%d")
        expected_file = logs_dir / f"server_{today_str}.log"
        assert session.current_log_path == expected_file

        logging.getLogger("markcraft.desktop").info("中文啟動訊息 test-app")
        logging.getLogger("uvicorn.access").info("127.0.0.1 - GET /v1/health 200")
        logging.getLogger("uvicorn.error").warning("uvicorn warning sample")
        session.file_handler.flush()

        content = expected_file.read_text(encoding="utf-8")
        assert "中文啟動訊息 test-app" in content
        assert "GET /v1/health 200" in content
        assert "uvicorn warning sample" in content

        queued_lines: list[str] = []
        while not log_q.empty():
            _, line = log_q.get_nowait()
            queued_lines.append(line)
        joined = "\n".join(queued_lines)
        assert "中文啟動訊息 test-app" in joined
        assert "GET /v1/health 200" in joined

        # Verify old dated files beyond backup_count are pruned on rollover
        (logs_dir / "server_2020-01-01.log").write_text("old1", encoding="utf-8")
        (logs_dir / "server_2020-01-02.log").write_text("old2", encoding="utf-8")
        (logs_dir / "server_2020-01-03.log").write_text("old3", encoding="utf-8")
        session.file_handler.doRollover()

        remaining = sorted(p.name for p in logs_dir.glob("server_*.log"))
        assert len(remaining) <= 2
        assert expected_file.name in remaining
    finally:
        session.close()


def test_server_controller_start_health_and_graceful_stop(tmp_path: Path) -> None:
    port = _find_free_port()
    cfg = ServerConfig(
        base_dir=tmp_path,
        host="127.0.0.1",
        port=port,
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
        server_name="GUI-TEST-SERVER",
    )
    session = configure_logging(cfg.logs_dir, install_excepthooks=False, enable_console=False)
    observed_states: list[ServerState] = []

    def _on_state(snap: ServerSnapshot) -> None:
        observed_states.append(snap.state)

    controller = ServerController(config=cfg, on_state_change=_on_state)
    try:
        assert controller.start() is True
        # Duplicate start while starting/running must be rejected
        assert controller.start() is False

        deadline = time.time() + 15.0
        while time.time() < deadline and controller.state != ServerState.RUNNING:
            assert controller.state != ServerState.ERROR, f"Unexpected server error: {controller.get_snapshot()}"
            time.sleep(0.05)

        assert controller.state == ServerState.RUNNING
        snap = controller.get_snapshot()
        assert snap.backend == "cpu"
        assert snap.model_loaded is False

        # Verify live HTTP /v1/health endpoint
        resp = httpx.get(f"http://127.0.0.1:{port}/v1/health", timeout=5.0)
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ok"
        assert body["server_name"] == "GUI-TEST-SERVER"
        assert body["model_loaded"] is False

        # Graceful stop via server.should_exit = True
        assert controller.stop(wait=True, timeout=10.0) is True
        assert controller.state == ServerState.STOPPED

        # Port must be cleanly released
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", port))

        # Verify daily log captured both startup and /v1/health request
        session.file_handler.flush()
        log_text = session.current_log_path.read_text(encoding="utf-8")
        assert "MarkCraft Desktop Server ready" in log_text
        assert "/v1/health" in log_text
        assert ServerState.STARTING in observed_states
        assert ServerState.RUNNING in observed_states
        assert ServerState.STOPPING in observed_states
        assert ServerState.STOPPED in observed_states
    finally:
        controller.stop(wait=True, timeout=5.0)
        session.close()


def test_gui_cli_args_and_tray_icon_generation() -> None:
    args = parse_args(["--autostart", "--minimized", "--host", "127.0.0.1", "--port", "9876", "--device", "cpu"])
    assert args.autostart is True
    assert args.minimized is True
    cfg = build_config_from_args(args)
    assert cfg.host == "127.0.0.1"
    assert cfg.port == 9876
    assert cfg.device_override == "cpu"

    img_running = create_tray_icon_image(ServerState.RUNNING)
    img_stopped = create_tray_icon_image(ServerState.STOPPED)
    assert img_running.size == (64, 64)
    assert img_stopped.size == (64, 64)
    assert img_running.tobytes() != img_stopped.tobytes()


def test_desktop_gui_window_and_tray_state_transitions(tmp_path: Path) -> None:
    import tkinter as tk
    from app.gui import DesktopServerGUI

    cfg = ServerConfig(
        base_dir=tmp_path,
        host="127.0.0.1",
        port=_find_free_port(),
        device_override="cpu",
        enable_bluetooth_rfcomm=False,
    )
    try:
        gui = DesktopServerGUI(config=cfg, autostart=False, start_minimized=False, enable_tray=False)
    except tk.TclError:
        pytest.skip("Tkinter display is unavailable in this environment")

    try:
        # Simulate tray enabled to verify withdraw / deiconify behavior without spawning OS tray icon
        gui.enable_tray = True
        gui.hide_to_tray()
        assert gui._is_hidden_to_tray is True
        gui.show_window()
        assert gui._is_hidden_to_tray is False

        # Verify button state updates across Running / Stopped snapshots
        running_snap = ServerSnapshot(
            state=ServerState.RUNNING,
            host="127.0.0.1",
            port=cfg.port,
            lan_ips=("192.168.1.50",),
            backend="cpu",
            active_provider="PyTorchCPU",
            device_summary="CPU: Test",
            model_loaded=True,
        )
        gui._apply_snapshot(running_snap)
        assert str(gui.start_btn.cget("state")) == "disabled"
        assert str(gui.stop_btn.cget("state")) == "normal"
        assert "model_loaded: true" in gui.model_loaded_var.get()
        assert "192.168.1.50" in gui.lan_ip_var.get()

        # Verify log queue drains cleanly into ScrolledText
        gui.log_queue.put((logging.INFO, "sample gui log line"))
        gui._poll_logs()
        text_content = gui.log_text.get("1.0", tk.END)
        assert "sample gui log line" in text_content
        gui.clear_log_view()
        assert gui.log_text.get("1.0", tk.END).strip() == ""
    finally:
        gui._exiting = True
        gui._finalize_exit()
