from __future__ import annotations

import os
from pathlib import Path

import yaml
from pydantic import BaseModel, Field, ValidationError

from .models import DatasourceConfig


class GatewaySettings(BaseModel):
    host: str = "0.0.0.0"
    port: int = 8080
    auth_token: str = ""
    export_dir: Path = Path("/data/exports")
    public_base_url: str = "http://127.0.0.1:8080"
    internal_base_url: str = "http://127.0.0.1:8080"
    artifact_ttl_seconds: int = 604800
    max_artifact_bytes: int = 32 * 1024 * 1024
    log_level: str = "INFO"
    datasources: list[DatasourceConfig] = Field(default_factory=list)

    def datasource(self, datasource_id: str) -> DatasourceConfig | None:
        for item in self.datasources:
            if item.id == datasource_id:
                return item
        return None


def load_settings(config_path: Path | None = None) -> GatewaySettings:
    path = config_path or Path(os.environ.get("GATEWAY_CONFIG", "/config/datasources.yaml"))
    if not path.exists():
        raise SystemExit(f"datasource config not found: {path}")
    raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    items = raw.get("datasources")
    if not isinstance(items, list) or not items:
        raise SystemExit(f"{path}: datasources must be a non-empty list")
    try:
        datasources = [DatasourceConfig(**item) for item in items]
    except ValidationError as exc:
        raise SystemExit(f"{path}: invalid datasource config: {exc}") from exc
    seen: set[str] = set()
    for ds in datasources:
        if ds.id in seen:
            raise SystemExit(f"{path}: duplicate datasource id: {ds.id}")
        seen.add(ds.id)
        try:
            ds.password()
        except ValueError as exc:
            raise SystemExit(f"{path}: {exc}") from exc
    return GatewaySettings(
        host=os.environ.get("GATEWAY_HOST", "0.0.0.0"),
        port=int(os.environ.get("GATEWAY_PORT", "8080")),
        auth_token=os.environ.get("GATEWAY_AUTH_TOKEN", ""),
        export_dir=Path(os.environ.get("GATEWAY_EXPORT_DIR", "/data/exports")),
        public_base_url=os.environ.get("GATEWAY_PUBLIC_BASE_URL", "http://127.0.0.1:8080").rstrip("/"),
        internal_base_url=os.environ.get("GATEWAY_INTERNAL_BASE_URL", "http://127.0.0.1:8080").rstrip("/"),
        artifact_ttl_seconds=int(os.environ.get("GATEWAY_ARTIFACT_TTL_SECONDS", "604800")),
        max_artifact_bytes=int(os.environ.get("GATEWAY_MAX_ARTIFACT_BYTES", str(32 * 1024 * 1024))),
        log_level=os.environ.get("GATEWAY_LOG_LEVEL", "INFO").upper(),
        datasources=datasources,
    )
