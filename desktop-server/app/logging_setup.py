"""Daily rotating file logging and GUI log queue integration for MarkCraft Desktop Server."""

from __future__ import annotations

import logging
import logging.handlers
import os
import queue
import re
import sys
import threading
import time
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from types import TracebackType
from typing import Any

LOG_FORMAT = "%(asctime)s [%(levelname)s] %(name)s: %(message)s"
LOG_DATE_FORMAT = "%Y-%m-%d %H:%M:%S"
_MANAGED_HANDLER_ATTR = "_markcraft_managed_handler"
_INTEGRATED_LOGGERS = (
    "uvicorn",
    "uvicorn.error",
    "uvicorn.access",
    "fastapi",
    "markcraft",
    "markcraft.desktop",
)

_orig_sys_excepthook = sys.excepthook
_orig_threading_excepthook = getattr(threading, "excepthook", None)
_hooks_installed = False
_setup_lock = threading.RLock()


class DailyDateFileHandler(logging.handlers.TimedRotatingFileHandler):
    """
    Daily rotating log handler built on stdlib `TimedRotatingFileHandler`.

    Writes directly to `<log_dir>/<prefix>_YYYY-MM-DD.log` (UTF-8) so every day's
    logs live in their own dated file immediately on startup and roll over cleanly
    at local midnight without Windows open-file rename conflicts.
    """

    def __init__(
        self,
        log_dir: Path,
        prefix: str = "server",
        backup_count: int = 30,
        encoding: str = "utf-8",
        delay: bool = False,
    ) -> None:
        self.log_dir = Path(log_dir)
        self.log_dir.mkdir(parents=True, exist_ok=True)
        self.prefix = prefix
        self._filename_pattern = re.compile(rf"^{re.escape(prefix)}_(\d{{4}}-\d{{2}}-\d{{2}})\.log$")
        initial_path = self._path_for_date(datetime.now())
        super().__init__(
            filename=str(initial_path),
            when="midnight",
            interval=1,
            backupCount=backup_count,
            encoding=encoding,
            delay=delay,
            utc=False,
        )

    def _path_for_date(self, dt: datetime) -> Path:
        return self.log_dir / f"{self.prefix}_{dt.strftime('%Y-%m-%d')}.log"

    @property
    def current_log_path(self) -> Path:
        return Path(self.baseFilename)

    def _prune_old_logs(self) -> None:
        if self.backupCount <= 0:
            return
        dated_files: list[Path] = []
        try:
            for entry in self.log_dir.iterdir():
                if entry.is_file() and self._filename_pattern.match(entry.name):
                    dated_files.append(entry)
        except OSError:
            return
        dated_files.sort(key=lambda p: p.name)
        excess = len(dated_files) - self.backupCount
        for stale in dated_files[: max(0, excess)]:
            try:
                if stale.resolve() != self.current_log_path.resolve():
                    stale.unlink(missing_ok=True)
            except OSError:
                pass

    def doRollover(self) -> None:
        if self.stream:
            self.stream.close()
            self.stream = None  # type: ignore[assignment]

        now_ts = int(time.time())
        target_path = self._path_for_date(datetime.fromtimestamp(now_ts))
        self.baseFilename = os.path.abspath(target_path)

        new_rollover_at = self.computeRollover(now_ts)
        while new_rollover_at <= now_ts:
            new_rollover_at += self.interval
        self.rolloverAt = new_rollover_at

        self._prune_old_logs()

        if not self.delay:
            self.stream = self._open()


class QueueLogHandler(logging.Handler):
    """Non-blocking thread-safe handler that forwards formatted log lines to a GUI `queue.Queue`."""

    def __init__(self, log_queue: queue.Queue[tuple[int, str]]) -> None:
        super().__init__()
        self.log_queue = log_queue

    def emit(self, record: logging.LogRecord) -> None:
        try:
            msg = self.format(record)
            item = (record.levelno, msg)
            try:
                self.log_queue.put_nowait(item)
            except queue.Full:
                try:
                    self.log_queue.get_nowait()
                except queue.Empty:
                    pass
                try:
                    self.log_queue.put_nowait(item)
                except queue.Full:
                    pass
        except Exception:
            self.handleError(record)


@dataclass
class LoggingSession:
    """Handle to active MarkCraft managed logging handlers."""

    log_dir: Path
    file_handler: DailyDateFileHandler
    queue_handler: QueueLogHandler | None = None
    console_handler: logging.Handler | None = None

    @property
    def current_log_path(self) -> Path:
        return self.file_handler.current_log_path

    def close(self) -> None:
        root = logging.getLogger()
        for handler in (self.file_handler, self.queue_handler, self.console_handler):
            if handler is None:
                continue
            try:
                root.removeHandler(handler)
            except Exception:
                pass
            try:
                handler.close()
            except Exception:
                pass


def _handle_uncaught_exception(
    exc_type: type[BaseException],
    exc_value: BaseException,
    exc_traceback: TracebackType | None,
) -> None:
    if issubclass(exc_type, KeyboardInterrupt):
        _orig_sys_excepthook(exc_type, exc_value, exc_traceback)
        return
    logging.getLogger("markcraft.uncaught").critical(
        "Uncaught exception in main thread",
        exc_info=(exc_type, exc_value, exc_traceback),
    )
    if sys.stderr is not None:
        _orig_sys_excepthook(exc_type, exc_value, exc_traceback)


def _handle_thread_exception(args: Any) -> None:
    if issubclass(args.exc_type, SystemExit):
        return
    thread_name = getattr(args.thread, "name", "unknown")
    logging.getLogger("markcraft.uncaught").critical(
        "Uncaught exception in thread '%s'",
        thread_name,
        exc_info=(args.exc_type, args.exc_value, args.exc_traceback),
    )
    if sys.stderr is not None and _orig_threading_excepthook is not None:
        _orig_threading_excepthook(args)


def install_exception_hooks() -> None:
    """Route uncaught main-thread and worker-thread exceptions to the logging system."""
    global _hooks_installed
    with _setup_lock:
        if _hooks_installed:
            return
        sys.excepthook = _handle_uncaught_exception
        if hasattr(threading, "excepthook"):
            threading.excepthook = _handle_thread_exception
        _hooks_installed = True


def _clear_managed_handlers(root: logging.Logger) -> None:
    for handler in list(root.handlers):
        if getattr(handler, _MANAGED_HANDLER_ATTR, False):
            root.removeHandler(handler)
            try:
                handler.close()
            except Exception:
                pass


def configure_logging(
    logs_dir: Path,
    *,
    level: int = logging.INFO,
    log_queue: queue.Queue[tuple[int, str]] | None = None,
    backup_count: int = 30,
    install_excepthooks: bool = True,
    enable_console: bool = True,
) -> LoggingSession:
    """
    Configure unified daily rotating file logging, optional GUI queue forwarding,
    and optional console output (automatically skipped when `sys.stderr is None`
    under PyInstaller `--noconsole`).
    """
    with _setup_lock:
        root = logging.getLogger()
        _clear_managed_handlers(root)
        root.setLevel(level)

        formatter = logging.Formatter(LOG_FORMAT, datefmt=LOG_DATE_FORMAT)

        file_handler = DailyDateFileHandler(
            log_dir=Path(logs_dir),
            prefix="server",
            backup_count=backup_count,
            encoding="utf-8",
        )
        file_handler.setLevel(level)
        file_handler.setFormatter(formatter)
        setattr(file_handler, _MANAGED_HANDLER_ATTR, True)
        root.addHandler(file_handler)

        queue_handler: QueueLogHandler | None = None
        if log_queue is not None:
            queue_handler = QueueLogHandler(log_queue)
            queue_handler.setLevel(level)
            queue_handler.setFormatter(formatter)
            setattr(queue_handler, _MANAGED_HANDLER_ATTR, True)
            root.addHandler(queue_handler)

        console_handler: logging.Handler | None = None
        if enable_console and sys.stderr is not None:
            # Avoid adding duplicate console handlers if one is already attached
            has_non_managed_stream = any(
                isinstance(h, logging.StreamHandler) and not isinstance(h, logging.FileHandler)
                for h in root.handlers
                if not getattr(h, _MANAGED_HANDLER_ATTR, False)
            )
            if not has_non_managed_stream:
                console_handler = logging.StreamHandler(sys.stderr)
                console_handler.setLevel(level)
                console_handler.setFormatter(formatter)
                setattr(console_handler, _MANAGED_HANDLER_ATTR, True)
                root.addHandler(console_handler)

        # Unify uvicorn & FastAPI loggers so they propagate cleanly into root handlers
        for logger_name in _INTEGRATED_LOGGERS:
            sub_logger = logging.getLogger(logger_name)
            sub_logger.handlers.clear()
            sub_logger.setLevel(level)
            sub_logger.propagate = True

        if install_excepthooks:
            install_exception_hooks()

        return LoggingSession(
            log_dir=Path(logs_dir),
            file_handler=file_handler,
            queue_handler=queue_handler,
            console_handler=console_handler,
        )
