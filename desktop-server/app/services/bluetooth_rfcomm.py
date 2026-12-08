"""
Windows Bluetooth RFCOMM (SPP) auxiliary pairing server (SPEC_DELTA_V2.md §2.2).

SECURITY RED LINE:
- Exclusively serves the small UTF-8 pairing JSON payload (<= 4096 bytes) on PAIR_SERVICE_UUID
  and immediately closes the client socket.
- NEVER truncates oversized JSON payloads (raises ValueError instead).
- NEVER receives or transmits image files or mask data over Bluetooth.
- Uses Winsock `BT_PORT_ANY` (-1) or explicit RFCOMM channels 1..30 (never port 0) and registers/
  unregisters `PAIR_SERVICE_UUID` in Windows SDP via `Ws2_32.dll` `WSASetServiceW`.
- Gracefully degrades with a warning log if Bluetooth hardware, driver, or permission is unavailable,
  never crashing or blocking the FastAPI HTTP /v1 server.
"""

from __future__ import annotations

import ctypes
import json
import logging
import platform
import socket
import threading
import uuid
from typing import Any, Callable

from app.config import BLUETOOTH_MAX_PAYLOAD_BYTES, PAIR_SERVICE_UUID

logger = logging.getLogger(__name__)

_REQUIRED_PAIRING_KEYS = ("server_id", "server_name", "ips", "port", "pairing_code", "expires_at")

# Win32 Winsock Bluetooth SDP constants
_AF_BTH = 32
_BTHPROTO_RFCOMM = 3
_NS_BTH = 16
_SOCK_STREAM = 1
_RNRSERVICE_REGISTER = 0
_RNRSERVICE_DELETE = 2


class _GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", ctypes.c_uint32),
        ("Data2", ctypes.c_uint16),
        ("Data3", ctypes.c_uint16),
        ("Data4", ctypes.c_ubyte * 8),
    ]

    @classmethod
    def from_uuid_str(cls, uuid_str: str) -> "_GUID":
        u = uuid.UUID(uuid_str)
        data4 = (ctypes.c_ubyte * 8).from_buffer_copy(u.bytes[8:16])
        return cls(
            Data1=u.time_low,
            Data2=u.time_mid,
            Data3=u.time_hi_version,
            Data4=data4,
        )


class _SOCKADDR_BTH(ctypes.Structure):
    _pack_ = 1  # ws2bth.h uses #include <pshpack1.h> (30 bytes total)
    _fields_ = [
        ("addressFamily", ctypes.c_uint16),
        ("btAddr", ctypes.c_uint64),
        ("serviceClassId", _GUID),
        ("port", ctypes.c_uint32),
    ]


class _SOCKET_ADDRESS(ctypes.Structure):
    _fields_ = [
        ("lpSockaddr", ctypes.c_void_p),
        ("iSockaddrLength", ctypes.c_int),
    ]


class _CSADDR_INFO(ctypes.Structure):
    _fields_ = [
        ("LocalAddr", _SOCKET_ADDRESS),
        ("RemoteAddr", _SOCKET_ADDRESS),
        ("iSocketType", ctypes.c_int),
        ("iProtocol", ctypes.c_int),
    ]


class _WSAQUERYSETW(ctypes.Structure):
    _fields_ = [
        ("dwSize", ctypes.c_uint32),
        ("lpszServiceInstanceName", ctypes.c_wchar_p),
        ("lpServiceClassId", ctypes.POINTER(_GUID)),
        ("lpVersion", ctypes.c_void_p),
        ("lpszComment", ctypes.c_wchar_p),
        ("dwNameSpace", ctypes.c_uint32),
        ("lpNSProviderId", ctypes.c_void_p),
        ("lpszContext", ctypes.c_wchar_p),
        ("dwNumberOfProtocols", ctypes.c_uint32),
        ("lpafpProtocols", ctypes.c_void_p),
        ("lpszQueryString", ctypes.c_wchar_p),
        ("dwNumberOfCsAddrs", ctypes.c_uint32),
        ("lpcsaBuffer", ctypes.POINTER(_CSADDR_INFO)),
        ("dwOutputFlags", ctypes.c_uint32),
        ("lpBlob", ctypes.c_void_p),
    ]


class _WindowsSdpHandle:
    """Holds ctypes backing buffers for a live Windows SDP registration until deleted."""

    def __init__(self, service_uuid: str, channel: int, service_name: str = "MarkCraft Pairing") -> None:
        self._guid = _GUID.from_uuid_str(service_uuid)
        self._sockaddr = _SOCKADDR_BTH(
            addressFamily=_AF_BTH,
            btAddr=0,
            serviceClassId=_GUID.from_uuid_str(service_uuid),
            port=int(channel),
        )
        local_addr = _SOCKET_ADDRESS(
            lpSockaddr=ctypes.addressof(self._sockaddr),
            iSockaddrLength=ctypes.sizeof(self._sockaddr),
        )
        remote_addr = _SOCKET_ADDRESS(lpSockaddr=None, iSockaddrLength=0)
        self._csaddr = _CSADDR_INFO(
            LocalAddr=local_addr,
            RemoteAddr=remote_addr,
            iSocketType=_SOCK_STREAM,
            iProtocol=_BTHPROTO_RFCOMM,
        )
        self._service_name = ctypes.c_wchar_p(service_name)
        self._comment = ctypes.c_wchar_p("MarkCraft Desktop RFCOMM Auxiliary Pairing")
        self._queryset = _WSAQUERYSETW(
            dwSize=ctypes.sizeof(_WSAQUERYSETW),
            lpszServiceInstanceName=self._service_name,
            lpServiceClassId=ctypes.pointer(self._guid),
            lpVersion=None,
            lpszComment=self._comment,
            dwNameSpace=_NS_BTH,
            lpNSProviderId=None,
            lpszContext=None,
            dwNumberOfProtocols=0,
            lpafpProtocols=None,
            lpszQueryString=None,
            dwNumberOfCsAddrs=1,
            lpcsaBuffer=ctypes.pointer(self._csaddr),
            dwOutputFlags=0,
            lpBlob=None,
        )
        self._registered = False

    def register(self) -> bool:
        ws2 = ctypes.WinDLL("Ws2_32.dll", use_last_error=True)
        ws2.WSASetServiceW.argtypes = [ctypes.POINTER(_WSAQUERYSETW), ctypes.c_int, ctypes.c_uint32]
        ws2.WSASetServiceW.restype = ctypes.c_int
        rc = ws2.WSASetServiceW(ctypes.byref(self._queryset), _RNRSERVICE_REGISTER, 0)
        if rc != 0:
            err = ctypes.get_last_error()
            raise OSError(f"WSASetServiceW(REGISTER) failed with code {rc} (WSA error {err})")
        self._registered = True
        return True

    def unregister(self) -> None:
        if not self._registered:
            return
        try:
            ws2 = ctypes.WinDLL("Ws2_32.dll", use_last_error=True)
            ws2.WSASetServiceW.argtypes = [ctypes.POINTER(_WSAQUERYSETW), ctypes.c_int, ctypes.c_uint32]
            ws2.WSASetServiceW.restype = ctypes.c_int
            ws2.WSASetServiceW(ctypes.byref(self._queryset), _RNRSERVICE_DELETE, 0)
        except Exception as exc:
            logger.warning("Failed to unregister Windows Bluetooth SDP service: %s", exc)
        finally:
            self._registered = False


def serialize_pairing_payload(payload: dict[str, Any]) -> bytes:
    """
    Validate required fields and serialize pairing payload to UTF-8 JSON.
    Strictly enforces byte length <= 4096 bytes without truncation.
    """
    missing = [k for k in _REQUIRED_PAIRING_KEYS if k not in payload]
    if missing:
        raise ValueError(f"Pairing payload missing required keys: {missing}")

    expires_at = payload.get("expires_at")
    if not isinstance(expires_at, int) or len(str(expires_at)) != 10:
        raise ValueError(f"expires_at must be a 10-digit Unix epoch integer, got {expires_at!r}")

    encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > BLUETOOTH_MAX_PAYLOAD_BYTES:
        raise ValueError(
            f"Pairing JSON payload ({len(encoded)} bytes) exceeds strict {BLUETOOTH_MAX_PAYLOAD_BYTES} bytes limit"
        )
    return encoded


def _bind_rfcomm_socket(sock: socket.socket) -> int:
    """
    Bind an AF_BLUETOOTH / BTPROTO_RFCOMM socket using BT_PORT_ANY (-1) first,
    falling back to explicit RFCOMM channels 1..30 (never port 0 on Windows).
    Returns the bound RFCOMM channel number.
    """
    bt_port_any = getattr(socket, "BT_PORT_ANY", -1)
    candidates = [bt_port_any, *range(1, 31)]
    last_exc: Exception | None = None
    for port in candidates:
        try:
            sock.bind(("00:00:00:00:00:00", port))
            sockname = sock.getsockname()
            if isinstance(sockname, tuple) and len(sockname) >= 2 and isinstance(sockname[1], int):
                return int(sockname[1])
            return int(port) if port > 0 else 1
        except OSError as exc:
            last_exc = exc
            continue
    raise OSError(f"Unable to bind any Bluetooth RFCOMM channel: {last_exc}")


class BluetoothRfcommPairingService:
    """Background RFCOMM listener that serves pairing JSON once per connection and closes immediately."""

    def __init__(
        self,
        payload_provider: Callable[[], dict[str, Any]],
        service_uuid: str = PAIR_SERVICE_UUID,
    ) -> None:
        self._payload_provider = payload_provider
        self._service_uuid = service_uuid
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._server_socket: socket.socket | None = None
        self._sdp_handle: _WindowsSdpHandle | None = None
        self._bound_channel: int | None = None
        self._is_running: bool = False
        self._last_error: str | None = None

    @property
    def is_running(self) -> bool:
        return self._is_running

    @property
    def last_error(self) -> str | None:
        return self._last_error

    @property
    def service_uuid(self) -> str:
        return self._service_uuid

    @property
    def bound_channel(self) -> int | None:
        return self._bound_channel

    def _register_windows_sdp(self, channel: int) -> _WindowsSdpHandle | None:
        if platform.system().lower() != "windows":
            return None
        handle = _WindowsSdpHandle(service_uuid=self._service_uuid, channel=channel)
        handle.register()
        return handle

    def start(self) -> bool:
        """Start RFCOMM listener if host supports AF_BLUETOOTH; degrades gracefully on any host/driver error."""
        if self._thread is not None and self._thread.is_alive():
            return True

        af_bt = getattr(socket, "AF_BLUETOOTH", None)
        proto_rfcomm = getattr(socket, "BTPROTO_RFCOMM", None)
        if af_bt is None or proto_rfcomm is None:
            self._last_error = "Host Python runtime does not expose AF_BLUETOOTH/BTPROTO_RFCOMM"
            logger.warning("Bluetooth RFCOMM auxiliary pairing degraded/disabled: %s", self._last_error)
            return False

        sock: socket.socket | None = None
        try:
            sock = socket.socket(af_bt, socket.SOCK_STREAM, proto_rfcomm)
            channel = _bind_rfcomm_socket(sock)
            sock.listen(1)
            sock.settimeout(1.0)
            self._bound_channel = channel
            self._server_socket = sock
        except Exception as exc:
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
            self._server_socket = None
            self._bound_channel = None
            self._last_error = f"Bluetooth RFCOMM unavailable: {exc}"
            logger.warning(
                "Bluetooth RFCOMM listener unavailable; degrading gracefully (Wi-Fi/QR pairing remains active): %s",
                exc,
            )
            return False

        # Register PAIR_SERVICE_UUID in Windows SDP so Android can resolve the RFCOMM channel by UUID
        try:
            self._sdp_handle = self._register_windows_sdp(self._bound_channel)
        except Exception as exc:
            self._last_error = (
                f"Windows Bluetooth SDP registration failed (UUID={self._service_uuid}, ch={self._bound_channel}): {exc}"
            )
            logger.warning(
                "Windows Bluetooth SDP registration failed (UUID=%s, ch=%s); degrading gracefully: %s",
                self._service_uuid,
                self._bound_channel,
                exc,
            )
            self._sdp_handle = None

        self._stop_event.clear()
        self._is_running = True
        self._thread = threading.Thread(
            target=self._accept_loop,
            name="markcraft-bt-rfcomm",
            daemon=True,
        )
        self._thread.start()
        logger.info(
            "Bluetooth RFCOMM auxiliary pairing listening (UUID=%s, channel=%s, sdp_registered=%s)",
            self._service_uuid,
            self._bound_channel,
            self._sdp_handle is not None,
        )
        return True

    def stop(self) -> None:
        self._stop_event.set()
        self._is_running = False
        if self._sdp_handle is not None:
            self._sdp_handle.unregister()
            self._sdp_handle = None
        if self._server_socket is not None:
            try:
                self._server_socket.close()
            except OSError:
                pass
            self._server_socket = None
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None
        self._bound_channel = None

    def _accept_loop(self) -> None:
        sock = self._server_socket
        if sock is None:
            return
        while not self._stop_event.is_set():
            try:
                client_sock, _addr = sock.accept()
            except TimeoutError:
                continue
            except OSError:
                break

            try:
                data = serialize_pairing_payload(self._payload_provider())
                client_sock.sendall(data)
            except Exception as exc:
                logger.warning("Failed to send Bluetooth pairing payload: %s", exc)
            finally:
                # Immediately close Bluetooth socket after sending JSON payload
                try:
                    client_sock.close()
                except OSError:
                    pass
