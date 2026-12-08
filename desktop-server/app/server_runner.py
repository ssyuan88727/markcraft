"""Background daemon-thread Uvicorn server controller with graceful shutdown."""

from __future__ import annotations

import logging
import threading
from collections.abc import Callable
from dataclasses import dataclass
from enum import Enum
from typing import Any

import uvicorn
from fastapi import FastAPI

from app.config import ServerConfig, detect_lan_ipv4_addresses
from app.main import create_app

logger = logging.getLogger("markcraft.desktop.runner")


class ServerState(str, Enum):
    STOPPED = "Stopped"
    STARTING = "Starting..."
    RUNNING = "Running"
    STOPPING = "Stopping..."
    ERROR = "Error"


@dataclass(frozen=True)
class ServerSnapshot:
    """Thread-safe snapshot of server lifecycle and inference runtime status."""

    state: ServerState
    host: str
    port: int
    lan_ips: tuple[str, ...]
    backend: str = "-"
    active_provider: str = "-"
    device_summary: str = "-"
    model_loaded: bool | None = None
    fallback_reason: str | None = None
    error_message: str | None = None


class _ThreadedUvicornServer(uvicorn.Server):
    """Uvicorn server subclass safe to run inside a non-main daemon thread."""

    def __init__(
        self,
        config: uvicorn.Config,
        on_started: Callable[[], None] | None = None,
    ) -> None:
        super().__init__(config)
        self._on_started = on_started

    def install_signal_handlers(self) -> None:
        # Signal handlers can only be registered on Python's main thread.
        return

    async def startup(self, sockets: list[Any] | None = None) -> None:
        await super().startup(sockets=sockets)
        if self.started and not self.should_exit and self._on_started is not None:
            self._on_started()


class ServerController:
    """
    Manages the FastAPI + Uvicorn server lifecycle on a background daemon thread.

    Shutdown is always triggered gracefully via `server.should_exit = True`, allowing
    FastAPI lifespan teardown (`bt_service.stop()`, `gpu_queue.stop()`,
    `inference_engine.close()`) to release ports and model memory cleanly.
    """

    def __init__(
        self,
        config: ServerConfig | None = None,
        on_state_change: Callable[[ServerSnapshot], None] | None = None,
        app_factory: Callable[[ServerConfig], FastAPI] = create_app,
    ) -> None:
        self._config = config or ServerConfig()
        self._on_state_change = on_state_change
        self._app_factory = app_factory

        self._lock = threading.RLock()
        self._state: ServerState = ServerState.STOPPED
        self._error_message: str | None = None
        self._stop_requested: bool = False
        self._server: _ThreadedUvicornServer | None = None
        self._app: FastAPI | None = None
        self._thread: threading.Thread | None = None
        self._lan_ips: tuple[str, ...] = ()

        # Last known telemetry so the GUI can display details cleanly
        self._backend: str = "-"
        self._active_provider: str = "-"
        self._device_summary: str = "-"
        self._model_loaded: bool | None = None
        self._fallback_reason: str | None = None

    @property
    def config(self) -> ServerConfig:
        return self._config

    @property
    def state(self) -> ServerState:
        with self._lock:
            return self._state

    @property
    def is_running(self) -> bool:
        with self._lock:
            return self._state == ServerState.RUNNING

    @property
    def is_busy(self) -> bool:
        with self._lock:
            return self._state in (ServerState.STARTING, ServerState.STOPPING)

    def refresh_lan_ips(self) -> tuple[str, ...]:
        ips = tuple(detect_lan_ipv4_addresses())
        with self._lock:
            self._lan_ips = ips
        self._emit_state()
        return ips

    def get_snapshot(self) -> ServerSnapshot:
        with self._lock:
            app = self._app
            if app is not None:
                engine = getattr(app.state, "inference_engine", None)
                if engine is not None:
                    try:
                        rt = engine.get_runtime_status()
                        self._backend = rt.backend
                        self._active_provider = rt.active_provider
                        self._device_summary = rt.device_summary
                        self._model_loaded = rt.model_loaded
                        self._fallback_reason = rt.fallback_reason
                    except Exception:
                        pass

            return ServerSnapshot(
                state=self._state,
                host=self._config.host,
                port=self._config.port,
                lan_ips=self._lan_ips,
                backend=self._backend,
                active_provider=self._active_provider,
                device_summary=self._device_summary,
                model_loaded=self._model_loaded,
                fallback_reason=self._fallback_reason,
                error_message=self._error_message,
            )

    def _emit_state(self) -> None:
        cb = self._on_state_change
        if cb is not None:
            try:
                cb(self.get_snapshot())
            except Exception:
                logger.exception("Error in server state change callback")

    def start(self) -> bool:
        """Start the Uvicorn server in a daemon thread. Returns False if already active."""
        with self._lock:
            if self._state in (ServerState.STARTING, ServerState.RUNNING, ServerState.STOPPING):
                return False
            self._state = ServerState.STARTING
            self._error_message = None
            self._stop_requested = False
            self._thread = threading.Thread(
                target=self._run_server,
                name="markcraft-uvicorn-server",
                daemon=True,
            )
            thread = self._thread

        logger.info("Starting MarkCraft Desktop Server on %s:%s ...", self._config.host, self._config.port)
        self._emit_state()
        thread.start()
        return True

    def stop(self, *, wait: bool = False, timeout: float = 10.0) -> bool:
        """Trigger graceful shutdown via `server.should_exit = True`."""
        with self._lock:
            thread = self._thread
            if self._state in (ServerState.STOPPED, ServerState.ERROR) and (
                thread is None or not thread.is_alive()
            ):
                return False
            self._stop_requested = True
            self._state = ServerState.STOPPING
            server = self._server
            if server is not None:
                server.should_exit = True

        logger.info("Stopping MarkCraft Desktop Server gracefully ...")
        self._emit_state()

        if wait and thread is not None and thread.is_alive() and thread is not threading.current_thread():
            thread.join(timeout=timeout)
        return True

    def _mark_started(self) -> None:
        with self._lock:
            if self._stop_requested:
                if self._server is not None:
                    self._server.should_exit = True
                return
            self._state = ServerState.RUNNING
        logger.info("MarkCraft Desktop Server is now listening on http://%s:%s", self._config.host, self._config.port)
        self._emit_state()

    def _run_server(self) -> None:
        started_ok = False
        try:
            self._config.ensure_directories()
            if not self._lan_ips:
                ips = tuple(detect_lan_ipv4_addresses())
                with self._lock:
                    self._lan_ips = ips

            fastapi_app = self._app_factory(self._config)
            with self._lock:
                self._app = fastapi_app
                if self._stop_requested:
                    # Stop was requested while model/app was initializing; close cleanly.
                    engine = getattr(fastapi_app.state, "inference_engine", None)
                    if engine is not None:
                        engine.close()
                    return

            uv_config = uvicorn.Config(
                app=fastapi_app,
                host=self._config.host,
                port=self._config.port,
                log_config=None,
                access_log=True,
                loop="asyncio",
            )
            server = _ThreadedUvicornServer(uv_config, on_started=self._mark_started)
            with self._lock:
                self._server = server
                if self._stop_requested:
                    server.should_exit = True
                    return

            server.run()
            started_ok = bool(server.started)
            if not started_ok and not self._stop_requested:
                msg = f"Server failed to bind {self._config.host}:{self._config.port} (port may be in use)"
                logger.error(msg)
                with self._lock:
                    self._state = ServerState.ERROR
                    self._error_message = msg
        except SystemExit as exc:
            if not self._stop_requested:
                msg = f"Uvicorn exited unexpectedly (code={exc.code}); port {self._config.port} may be in use"
                logger.error(msg)
                with self._lock:
                    self._state = ServerState.ERROR
                    self._error_message = msg
        except Exception as exc:
            logger.exception("MarkCraft Desktop Server crashed: %s", exc)
            with self._lock:
                self._state = ServerState.ERROR
                self._error_message = str(exc)
        finally:
            with self._lock:
                self._server = None
                self._app = None
                if self._state != ServerState.ERROR:
                    self._state = ServerState.STOPPED
                    self._model_loaded = None
                    self._backend = "-"
                    self._active_provider = "-"
                    self._device_summary = "-"
                    self._fallback_reason = None
            logger.info("MarkCraft Desktop Server stopped.")
            self._emit_state()
