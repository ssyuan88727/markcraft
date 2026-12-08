"""FastAPI application entrypoint for MarkCraft Desktop Server."""

from __future__ import annotations

import json
import logging
from contextlib import asynccontextmanager
from urllib.parse import urlencode

import uvicorn
from fastapi import FastAPI

from app.auth import AuthManager
from app.config import ServerConfig
from app.logging_setup import configure_logging
from app.routers.v1 import router as v1_router
from app.services.bluetooth_rfcomm import BluetoothRfcommPairingService
from app.services.gpu_queue import SerialGpuJobQueue
from app.services.hardware import detect_hardware
from app.services.onnx_engine import OnnxInferenceEngine
from app.services.storage import JobStorageManager

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
logger = logging.getLogger("markcraft.desktop")


def build_pair_deep_link(payload: dict) -> str:
    params = {
        "server_id": payload["server_id"],
        "server_name": payload["server_name"],
        "ips": ",".join(payload.get("ips", [])),
        "port": str(payload["port"]),
        "pairing_code": payload["pairing_code"],
        "expires_at": str(payload["expires_at"]),
    }
    return f"markcraft://pair?{urlencode(params)}"


def create_app(config: ServerConfig | None = None) -> FastAPI:
    cfg = config or ServerConfig()
    cfg.ensure_directories()

    hardware_info = detect_hardware(cfg.device_override)
    inference_engine = OnnxInferenceEngine(config=cfg, hardware_info=hardware_info)
    auth_manager = AuthManager(cfg)
    storage_manager = JobStorageManager(cfg)
    gpu_queue = SerialGpuJobQueue(
        storage=storage_manager,
        orphan_ttl_seconds=cfg.orphan_job_ttl_seconds,
        inference_engine=inference_engine,
        completed_job_retention_seconds=cfg.completed_job_retention_seconds,
        max_image_pixels=cfg.max_image_pixels,
    )
    bt_service = BluetoothRfcommPairingService(payload_provider=auth_manager.get_pairing_payload)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        gpu_queue.start()
        if cfg.enable_bluetooth_rfcomm:
            bt_service.start()

        rt = inference_engine.get_runtime_status()
        pairing = auth_manager.get_pairing_payload()
        logger.info(
            "MarkCraft Desktop Server ready (%s | provider=%s | model_loaded=%s)",
            rt.device_summary,
            rt.active_provider,
            rt.model_loaded,
        )
        if rt.fallback_reason:
            logger.warning("Hardware/ONNX fallback active: %s", rt.fallback_reason)
        logger.info("Pairing JSON: %s", json.dumps(pairing, ensure_ascii=False))
        logger.info("Pairing URI : %s", build_pair_deep_link(pairing))
        try:
            yield
        finally:
            bt_service.stop()
            gpu_queue.stop()
            inference_engine.close()

    app = FastAPI(
        title="MarkCraft Desktop Server",
        version="2.0.0-phase3",
        lifespan=lifespan,
    )
    app.state.config = cfg
    app.state.hardware_info = hardware_info
    app.state.inference_engine = inference_engine
    app.state.auth_manager = auth_manager
    app.state.storage_manager = storage_manager
    app.state.gpu_queue = gpu_queue
    app.state.bt_service = bt_service

    app.include_router(v1_router)
    return app


if __name__ == "__main__":
    cfg = ServerConfig()
    configure_logging(cfg.logs_dir)
    uvicorn.run(
        "app.main:create_app",
        host=cfg.host,
        port=cfg.port,
        factory=True,
        reload=False,
        log_config=None,
    )
