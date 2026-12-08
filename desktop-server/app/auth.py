"""Server identity, timed 6-digit pairing codes, per-IP + global lockout, and SHA-256 Bearer token auth."""

from __future__ import annotations

import hashlib
import hmac
import json
import logging
import os
import secrets
import threading
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from fastapi import Depends, HTTPException, Request, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from app.config import (
    ServerConfig,
    detect_lan_ipv4_addresses,
)

logger = logging.getLogger(__name__)

_bearer_scheme = HTTPBearer(auto_error=False)


def hash_token(token: str) -> str:
    """Return hex-encoded SHA-256 digest of a Bearer access token."""
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


@dataclass
class PairingSession:
    pairing_code: str
    expires_at: int  # 10-digit Unix epoch seconds


class AuthManager:
    """
    Manages server_id, timed pairing codes, per-IP + global brute-force lockout,
    and persistent SHA-256 hashed Bearer tokens.
    """

    def __init__(
        self,
        config: ServerConfig,
        clock: Callable[[], float] = time.time,
        ip_provider: Callable[[], list[str]] = detect_lan_ipv4_addresses,
    ) -> None:
        self._config = config
        self._clock = clock
        self._ip_provider = ip_provider
        self._lock = threading.RLock()

        self._config.ensure_directories()
        self._state_path: Path = self._config.auth_state_path

        self._server_id: str = ""
        self._server_name: str = self._config.server_name
        # Maps SHA-256 token_hash -> metadata dict (plaintext tokens are NEVER stored on disk)
        self._tokens: dict[str, dict[str, Any]] = {}
        self._current_pairing: PairingSession | None = None

        # Per-client-IP lockout (prevents single-source DoS on other LAN devices) + higher global abuse ceiling
        self._ip_failures: dict[str, int] = {}
        self._ip_lockout_until: dict[str, float] = {}
        self._global_failures: int = 0
        self._global_lockout_until: float = 0.0

        self._load_or_initialize_state()
        self.rotate_pairing_code(force=True)

    @property
    def server_id(self) -> str:
        with self._lock:
            return self._server_id

    @property
    def server_name(self) -> str:
        with self._lock:
            return self._server_name

    @property
    def _lockout_until(self) -> float:
        with self._lock:
            max_ip = max(self._ip_lockout_until.values(), default=0.0)
            return max(self._global_lockout_until, max_ip)

    @_lockout_until.setter
    def _lockout_until(self, value: float) -> None:
        with self._lock:
            if value <= 0.0:
                self._global_lockout_until = 0.0
                self._global_failures = 0
                self._ip_lockout_until.clear()
                self._ip_failures.clear()
            else:
                self._global_lockout_until = float(value)

    def reset_lockout(self) -> None:
        """Clear all per-IP and global pairing lockouts."""
        self._lockout_until = 0.0

    def is_locked_out(self, client_ip: str | None = None) -> bool:
        with self._lock:
            now = self._clock()
            if now < self._global_lockout_until:
                return True
            if client_ip is not None:
                return now < self._ip_lockout_until.get(client_ip, 0.0)
            return any(now < until for until in self._ip_lockout_until.values())

    def _load_or_initialize_state(self) -> None:
        migrated = False
        if self._state_path.exists():
            try:
                raw = json.loads(self._state_path.read_text(encoding="utf-8"))
                self._server_id = str(raw.get("server_id") or "").strip()
                self._server_name = str(raw.get("server_name") or self._config.server_name).strip()
                tokens = raw.get("tokens")
                if isinstance(tokens, dict):
                    loaded_tokens: dict[str, dict[str, Any]] = {}
                    for key, meta in tokens.items():
                        if not isinstance(key, str) or not isinstance(meta, dict):
                            continue
                        # Migrate any legacy plaintext mc_* key to SHA-256 digest
                        if key.startswith("mc_"):
                            loaded_tokens[hash_token(key)] = meta
                            migrated = True
                        else:
                            loaded_tokens[key] = meta
                    self._tokens = loaded_tokens
            except (OSError, ValueError):
                pass

        if not self._server_id:
            self._server_id = f"srv_{uuid.uuid4().hex[:10]}"
            self._persist_state()
        elif migrated:
            self._persist_state()

    def _persist_state(self) -> None:
        """Atomically persist hashed auth_state.json (write temp + chmod + fsync + replace) under lock."""
        self._state_path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "server_id": self._server_id,
            "server_name": self._server_name,
            "token_hash_alg": "sha256",
            "tokens": self._tokens,
        }
        tmp_path = self._state_path.with_suffix(".json.tmp")
        encoded = json.dumps(payload, indent=2, ensure_ascii=False).encode("utf-8")
        with open(tmp_path, "wb") as fh:
            fh.write(encoded)
            fh.flush()
            os.fsync(fh.fileno())
        try:
            os.chmod(tmp_path, 0o600)
        except OSError:
            pass
        os.replace(tmp_path, self._state_path)

    def rotate_pairing_code(self, ttl_seconds: int | None = None, *, force: bool = False) -> PairingSession:
        """
        Generate a fresh 6-digit pairing code with 10-digit Unix seconds expires_at.
        Refuses to rotate during an active lockout window unless `force=True`.
        """
        ttl = ttl_seconds if ttl_seconds is not None else self._config.pairing_ttl_seconds
        with self._lock:
            now = self._clock()
            if not force and now < self._global_lockout_until:
                raise RuntimeError("配對目前處於全域鎖定期，暫停輪替新配對碼")
            code = f"{secrets.randbelow(1_000_000):06d}"
            expires_at = int(now) + int(ttl)
            self._current_pairing = PairingSession(pairing_code=code, expires_at=expires_at)
            logger.info("MarkCraft pairing code rotated: %s (expires_at=%d)", code, expires_at)
            return self._current_pairing

    def get_pairing_payload(self, client_ip: str | None = None) -> dict[str, Any]:
        """
        Build the unified pairing JSON payload shared via QR Code, CLI, and Bluetooth RFCOMM.
        Never rotates or mints a new pairing code while an active lockout is in effect.
        """
        with self._lock:
            now = self._clock()
            if now < self._global_lockout_until:
                raise RuntimeError("配對目前處於鎖定期，暫停發放新配對碼")
            if client_ip is not None and now < self._ip_lockout_until.get(client_ip, 0.0):
                raise RuntimeError("此來源目前處於鎖定期，暫停發放新配對碼")
            if self._current_pairing is None and self.is_locked_out():
                raise RuntimeError("配對目前處於鎖定期，暫停發放新配對碼")

            if self._current_pairing is None or int(now) >= self._current_pairing.expires_at:
                self.rotate_pairing_code()
            assert self._current_pairing is not None
            return {
                "server_id": self._server_id,
                "server_name": self._server_name,
                "ips": self._ip_provider(),
                "port": self._config.port,
                "pairing_code": self._current_pairing.pairing_code,
                "expires_at": self._current_pairing.expires_at,
            }

    def verify_and_issue_token(
        self,
        pairing_code: str,
        device_name: str,
        device_id: str | None = None,
        client_ip: str = "unknown",
    ) -> dict[str, str]:
        """
        Validate pairing_code & expires_at.
        - Per-source lockout: 5 consecutive failures from the same client_ip locks that source for 60s (HTTP 429).
        - Global anti-abuse ceiling: 15 failures across sources invalidates the pairing code and locks globally 60s.
        - On re-pairing by the same device, revokes prior stale token hash(es), stores only SHA-256 digest on disk,
          and rotates the pairing code.
        """
        source_key = (client_ip or "unknown").strip() or "unknown"
        with self._lock:
            now = self._clock()

            # 1. Check global lockout
            if now < self._global_lockout_until:
                remaining = max(1, int(self._global_lockout_until - now))
                raise HTTPException(
                    status_code=status.HTTP_429_TOO_MANY_REQUESTS,
                    detail=f"配對錯誤次數過多，已鎖定 {remaining} 秒後再試",
                )

            # 2. Check per-IP lockout
            ip_lock_until = self._ip_lockout_until.get(source_key, 0.0)
            if now < ip_lock_until:
                remaining = max(1, int(ip_lock_until - now))
                raise HTTPException(
                    status_code=status.HTTP_429_TOO_MANY_REQUESTS,
                    detail=f"配對碼錯誤次數過多，已鎖定 {remaining} 秒後再試",
                )

            session = self._current_pairing
            if session is None or int(now) >= session.expires_at:
                raise HTTPException(
                    status_code=status.HTTP_401_UNAUTHORIZED,
                    detail="配對碼已過期，請在桌機重新產生配對碼",
                )

            submitted = pairing_code.strip()
            if not secrets.compare_digest(submitted, session.pairing_code):
                self._ip_failures[source_key] = self._ip_failures.get(source_key, 0) + 1
                self._global_failures += 1

                if self._global_failures >= self._config.pairing_global_max_failures:
                    self._current_pairing = None
                    self._global_failures = 0
                    self._ip_failures.pop(source_key, None)
                    self._global_lockout_until = now + self._config.pairing_lockout_seconds
                    self._ip_lockout_until[source_key] = now + self._config.pairing_lockout_seconds
                    raise HTTPException(
                        status_code=status.HTTP_429_TOO_MANY_REQUESTS,
                        detail=f"配對錯誤次數過多，配對碼已作廢並鎖定 {self._config.pairing_lockout_seconds} 秒",
                    )

                if self._ip_failures[source_key] >= self._config.pairing_max_failures:
                    self._ip_failures[source_key] = 0
                    self._ip_lockout_until[source_key] = now + self._config.pairing_lockout_seconds
                    raise HTTPException(
                        status_code=status.HTTP_429_TOO_MANY_REQUESTS,
                        detail=f"連續錯誤達 {self._config.pairing_max_failures} 次，此裝置已鎖定 {self._config.pairing_lockout_seconds} 秒",
                    )

                raise HTTPException(
                    status_code=status.HTTP_401_UNAUTHORIZED,
                    detail="配對碼錯誤",
                )

            # Success: reset counters for this source, revoke stale token hashes for same device, issue new token
            self._ip_failures.pop(source_key, None)
            self._ip_lockout_until.pop(source_key, None)
            self._global_failures = 0
            clean_name = device_name.strip() or "Android Phone"
            clean_device_id = device_id.strip() if device_id and device_id.strip() else None

            stale_hashes = [
                tok_hash
                for tok_hash, meta in self._tokens.items()
                if (clean_device_id and meta.get("device_id") == clean_device_id)
                or (clean_device_id is None and meta.get("device_name") == clean_name)
            ]
            for old_hash in stale_hashes:
                self._tokens.pop(old_hash, None)

            token = f"mc_{secrets.token_urlsafe(32)}"
            token_digest = hash_token(token)
            self._tokens[token_digest] = {
                "device_name": clean_name,
                "device_id": clean_device_id,
                "issued_at": int(now),
            }
            self._persist_state()
            self.rotate_pairing_code(force=True)

            return {
                "server_id": self._server_id,
                "server_name": self._server_name,
                "access_token": token,
            }

    def verify_token_and_get_hash(self, token: str) -> str | None:
        """Validate Bearer token using SHA-256 + constant-time hmac.compare_digest and return its hash."""
        if not token:
            return None
        candidate_digest = hash_token(token)
        with self._lock:
            matched: str | None = None
            for stored_hash in self._tokens.keys():
                if hmac.compare_digest(stored_hash, candidate_digest):
                    matched = stored_hash
            return matched

    def is_valid_token(self, token: str) -> bool:
        return self.verify_token_and_get_hash(token) is not None

    def revoke_token(self, token: str) -> bool:
        digest = hash_token(token)
        with self._lock:
            existed = self._tokens.pop(digest, None) is not None
            if existed:
                self._persist_state()
            return existed


def require_bearer_token(
    request: Request,
    credentials: HTTPAuthorizationCredentials | None = Depends(_bearer_scheme),
) -> str:
    """
    FastAPI dependency enforcing `Authorization: Bearer <access_token>` on protected /v1/* endpoints.
    Returns the verified SHA-256 token hash for per-device job ownership isolation.
    """
    if credentials is None or credentials.scheme.lower() != "bearer" or not credentials.credentials:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="缺少或無效的 Authorization Bearer 權杖",
        )
    auth_manager: AuthManager = request.app.state.auth_manager
    token_hash = auth_manager.verify_token_and_get_hash(credentials.credentials)
    if token_hash is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="存取權杖無效或已撤銷，請重新配對桌機",
        )
    return token_hash
