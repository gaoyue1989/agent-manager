from __future__ import annotations

import os
from typing import Any, Literal

from pydantic import BaseModel, Field, model_validator

DatasourceType = Literal["mysql", "elasticsearch", "hive"]
ExportFormat = Literal["csv", "parquet"]
StoredFileKind = Literal["export", "artifact"]

ARTIFACT_FORMATS: dict[str, str] = {
    "html": "text/html; charset=utf-8",
    "htm": "text/html; charset=utf-8",
    "pdf": "application/pdf",
    "png": "image/png",
    "jpg": "image/jpeg",
    "jpeg": "image/jpeg",
    "svg": "image/svg+xml",
    "csv": "text/csv; charset=utf-8",
    "json": "application/json",
    "md": "text/markdown; charset=utf-8",
    "txt": "text/plain; charset=utf-8",
    "zip": "application/zip",
}
EXPORT_MIME = {
    "csv": "text/csv; charset=utf-8",
    "parquet": "application/vnd.apache.parquet",
}


class DatasourceConfig(BaseModel):
    id: str = Field(pattern=r"^[a-z][a-z0-9-]{0,39}$")
    type: DatasourceType
    description: str = ""
    host: str | None = None
    port: int | None = None
    url: str | None = None
    database: str | None = None
    username: str | None = None
    password_env: str | None = None
    auth: str | None = None
    kerberos_service_name: str | None = None
    allowed_schemas: list[str] = Field(default_factory=list)
    allowed_indexes: list[str] = Field(default_factory=list)
    max_rows: int = Field(default=500, ge=1, le=5000)
    max_export_rows: int = Field(default=100000, ge=1, le=5000000)
    statement_timeout_seconds: int = Field(default=30, ge=1, le=3600)
    connect_timeout_seconds: int = Field(default=10, ge=1, le=120)
    verify_certs: bool = True

    @model_validator(mode="after")
    def validate_connection(self) -> DatasourceConfig:
        if self.type in ("mysql", "hive"):
            if not self.host:
                raise ValueError(f"{self.id}: host is required for {self.type}")
            if self.port is None:
                self.port = 3306 if self.type == "mysql" else 10000
        if self.type == "elasticsearch" and not self.url:
            raise ValueError(f"{self.id}: url is required for elasticsearch")
        return self

    def password(self) -> str | None:
        if not self.password_env:
            return None
        value = os.environ.get(self.password_env)
        if value is None:
            raise ValueError(f"{self.id}: environment variable {self.password_env} is not set")
        return value

    def effective_schemas(self) -> list[str]:
        if self.allowed_schemas:
            return list(self.allowed_schemas)
        return [self.database] if self.database else []


class QueryResult(BaseModel):
    datasource: str
    columns: list[str]
    rows: list[list[Any]]
    row_count: int
    truncated: bool
    elapsed_ms: int
    sql: str


class StoredFile(BaseModel):
    file_id: str
    kind: StoredFileKind = "export"
    datasource: str | None = None
    format: str
    file_name: str
    mime_type: str
    bytes: int
    row_count: int = 0
    sql: str | None = None
    created_at: str
    preview: list[dict[str, Any]] = Field(default_factory=list)
