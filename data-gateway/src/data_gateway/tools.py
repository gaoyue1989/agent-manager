from __future__ import annotations

import functools
import logging
import re
import time
from collections.abc import Callable
from datetime import UTC, datetime
from typing import Any, Literal

from mcp.server.mcpserver import MCPServer

from .audit import audit
from .config import GatewaySettings
from .datasources import DatasourceError, DatasourceRegistry
from .models import EXPORT_MIME, StoredFile
from .security import SQLPolicyError, guard_sql, validate_identifier
from .storage import (
    FileStore,
    build_download_url,
    build_upload_url,
    format_from_name,
    mime_for,
    sanitize_file_name,
)

logger = logging.getLogger("data_gateway.tools")
UNSAFE_KEYWORD = re.compile(r"['\"\\;\r\n]")
MAX_PREVIEW_ROWS = 10


def audited(tool_name: str) -> Callable[..., Any]:
    def decorator(fn: Callable[..., Any]) -> Callable[..., Any]:
        @functools.wraps(fn)
        def wrapper(self: GatewayTools, *args: Any, **kwargs: Any) -> dict[str, Any]:
            datasource = kwargs.get("datasource")
            if datasource is None and args and isinstance(args[0], str):
                datasource = args[0]
            started = time.monotonic()
            try:
                result = fn(self, *args, **kwargs)
                fields: dict[str, Any] = {"elapsed_ms": int((time.monotonic() - started) * 1000)}
                for key in ("row_count", "bytes", "truncated"):
                    if key in result:
                        fields[key] = result[key]
                audit(tool_name, datasource=datasource or "", status="ok", **fields)
                return result
            except SQLPolicyError as exc:
                audit(tool_name, datasource=datasource or "", status="rejected", error=str(exc))
                return {"ok": False, "error": str(exc)}
            except DatasourceError as exc:
                audit(tool_name, datasource=datasource or "", status="error", error=str(exc))
                return {"ok": False, "error": str(exc)}
            except Exception as exc:
                logger.exception("tool %s failed", tool_name)
                audit(tool_name, datasource=datasource or "", status="error", error=str(exc))
                return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}

        return wrapper

    return decorator


class GatewayTools:
    def __init__(self, settings: GatewaySettings, registry: DatasourceRegistry, store: FileStore) -> None:
        self.settings = settings
        self.registry = registry
        self.store = store

    def register(self, server: MCPServer) -> None:
        server.add_tool(
            self.list_datasources,
            name="list_datasources",
            description="List the data sources this gateway can query. Call this before any other tool.",
        )
        server.add_tool(
            self.describe_schema,
            name="describe_schema",
            description=(
                "Without object: list tables/indices in the allowed scope. With object (schema.table or index): "
                "return columns, types, comments, indexes/partitions. Always inspect the schema before writing SQL."
            ),
        )
        server.add_tool(
            self.search_schema,
            name="search_schema",
            description="Search table and column names/comments by keyword. Use it when the schema is wide.",
        )
        server.add_tool(
            self.sample_rows,
            name="sample_rows",
            description="Return up to 50 rows from a table or index so you can learn real value formats and enums.",
        )
        server.add_tool(
            self.validate_sql,
            name="validate_sql",
            description=(
                "Validate a read-only SQL statement for the target dialect, check schema scope, and return "
                "normalized SQL. Use it before run_sql/export_sql and after every fix."
            ),
        )
        server.add_tool(
            self.run_sql,
            name="run_sql",
            description=(
                "Run a validated read-only query and return rows (capped by max_rows). Use it only for small "
                "result sets; use export_sql for anything larger."
            ),
        )
        server.add_tool(
            self.explain_sql,
            name="explain_sql",
            description="Return the execution plan or translated query without running the data query.",
        )
        server.add_tool(
            self.export_sql,
            name="export_sql",
            description=(
                "Run a validated read-only query and stream the full result to CSV/Parquet on shared storage. "
                "Returns a file_id and a signed download URL for sandbox analysis; never returns the full rows."
            ),
        )
        server.add_tool(
            self.list_exports,
            name="list_exports",
            description="List recent exports with download URLs.",
        )
        server.add_tool(
            self.create_upload_url,
            name="create_upload_url",
            description=(
                "Create a one-time signed PUT URL for a generated artifact (HTML/PDF/chart). Do not pass file "
                "content here: upload it from the sandbox with curl, then call present_url with the returned "
                "download_url."
            ),
        )

    @audited("list_datasources")
    def list_datasources(self) -> dict[str, Any]:
        items = []
        for config in self.registry.configs():
            scope = config.allowed_indexes if config.type == "elasticsearch" else config.effective_schemas()
            items.append(
                {
                    "id": config.id,
                    "type": config.type,
                    "description": config.description,
                    "scope": scope,
                    "max_rows": config.max_rows,
                    "max_export_rows": config.max_export_rows,
                    "statement_timeout_seconds": config.statement_timeout_seconds,
                }
            )
        return {"ok": True, "datasources": items}

    @audited("describe_schema")
    def describe_schema(self, datasource: str, object: str | None = None, limit: int = 200) -> dict[str, Any]:
        adapter = self.registry.get(datasource)
        payload = adapter.describe(object.strip() if object and object.strip() else None, max(1, min(limit, 500)))
        return {"ok": True, **payload}

    @audited("search_schema")
    def search_schema(self, datasource: str, keyword: str, limit: int = 20) -> dict[str, Any]:
        text = keyword.strip()
        if not text or UNSAFE_KEYWORD.search(text):
            raise SQLPolicyError("keyword must be non-empty and must not contain quotes, backslashes or semicolons")
        adapter = self.registry.get(datasource)
        matches = adapter.search(text, max(1, min(limit, 100)))
        return {"ok": True, "datasource": datasource, "keyword": text, "matches": matches}

    @audited("sample_rows")
    def sample_rows(self, datasource: str, object: str, limit: int = 10) -> dict[str, Any]:
        validate_identifier(object, allow_pattern=self.registry.config(datasource).type == "elasticsearch")
        adapter = self.registry.get(datasource)
        payload = adapter.sample(object.strip(), max(1, min(limit, 50)))
        return {"ok": True, **payload}

    @audited("validate_sql")
    def validate_sql(self, datasource: str, sql: str) -> dict[str, Any]:
        config = self.registry.config(datasource)
        guarded = guard_sql(
            datasource=datasource,
            datasource_type=config.type,
            sql=sql,
            limit=config.max_rows,
            allowed_schemas=config.effective_schemas(),
            default_database=config.database,
            allowed_indexes=config.allowed_indexes,
        )
        return {
            "ok": True,
            "datasource": datasource,
            "dialect": config.type,
            "statement_type": guarded.statement_type,
            "normalized_sql": guarded.normalized,
            "warnings": list(guarded.warnings),
            "next_step": "run_sql for a small preview, export_sql for full data",
        }

    @audited("run_sql")
    def run_sql(self, datasource: str, sql: str, max_rows: int = 200) -> dict[str, Any]:
        config = self.registry.config(datasource)
        limit = max(1, min(max_rows, config.max_rows, 1000))
        guarded = guard_sql(
            datasource=datasource,
            datasource_type=config.type,
            sql=sql,
            limit=limit + 1,
            allowed_schemas=config.effective_schemas(),
            default_database=config.database,
            allowed_indexes=config.allowed_indexes,
        )
        result = self.registry.get(datasource).query(guarded, limit)
        payload = result.model_dump()
        payload["ok"] = True
        if result.truncated:
            payload["note"] = "result was truncated; narrow the query or use export_sql for full data"
        return payload

    @audited("explain_sql")
    def explain_sql(self, datasource: str, sql: str) -> dict[str, Any]:
        config = self.registry.config(datasource)
        guarded = guard_sql(
            datasource=datasource,
            datasource_type=config.type,
            sql=sql,
            limit=config.max_rows,
            allowed_schemas=config.effective_schemas(),
            default_database=config.database,
            allowed_indexes=config.allowed_indexes,
        )
        return {"ok": True, **self.registry.get(datasource).explain(guarded)}

    @audited("export_sql")
    def export_sql(
        self,
        datasource: str,
        sql: str,
        format: Literal["csv", "parquet"] = "csv",
        max_rows: int = 20000,
        file_name: str | None = None,
    ) -> dict[str, Any]:
        config = self.registry.config(datasource)
        limit = max(1, min(max_rows, config.max_export_rows))
        guarded = guard_sql(
            datasource=datasource,
            datasource_type=config.type,
            sql=sql,
            limit=limit + 1,
            allowed_schemas=config.effective_schemas(),
            default_database=config.database,
            allowed_indexes=config.allowed_indexes,
        )
        file_id = self.store.new_file_id()
        stamp = datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ")
        resolved_name = sanitize_file_name(file_name or f"{datasource}-{stamp}.{format}")
        if not resolved_name.lower().endswith(f".{format}"):
            resolved_name = f"{resolved_name}.{format}"
        path = self.store.data_path(file_id, format)
        row_count, preview = self.registry.get(datasource).export(guarded, limit, path, format)
        record = StoredFile(
            file_id=file_id,
            kind="export",
            datasource=datasource,
            format=format,
            file_name=resolved_name,
            mime_type=EXPORT_MIME[format],
            bytes=path.stat().st_size,
            row_count=row_count,
            sql=guarded.normalized,
            created_at=datetime.now(UTC).isoformat(),
            preview=preview,
        )
        self.store.save(record)
        url, expires_at = build_download_url(self.settings.public_base_url, self.settings.auth_token, file_id)
        return {
            "ok": True,
            "file_id": record.file_id,
            "file_name": record.file_name,
            "format": record.format,
            "row_count": record.row_count,
            "bytes": record.bytes,
            "sql": record.sql,
            "preview": record.preview,
            "download_url": url,
            "expires_at": expires_at,
            "note": (
                "download_url is for the agent/sandbox to fetch the file; after downloading into the workspace "
                "call present_file/present_files to deliver it to the user"
            ),
        }

    @audited("list_exports")
    def list_exports(self, datasource: str | None = None, limit: int = 20) -> dict[str, Any]:
        records = self.store.list(max(1, min(limit, 100)), kind="export")
        if datasource:
            records = [record for record in records if record.datasource == datasource]
        items = []
        for record in records:
            url, expires_at = build_download_url(
                self.settings.public_base_url, self.settings.auth_token, record.file_id
            )
            items.append({**record.model_dump(), "download_url": url, "expires_at": expires_at})
        return {"ok": True, "exports": items}

    @audited("create_upload_url")
    def create_upload_url(self, file_name: str) -> dict[str, Any]:
        resolved_name = sanitize_file_name(file_name)
        fmt = format_from_name(resolved_name)
        file_id = self.store.new_file_id()
        upload_url, upload_expires_at = build_upload_url(
            self.settings.internal_base_url, self.settings.auth_token, file_id, resolved_name
        )
        return {
            "ok": True,
            "file_id": file_id,
            "file_name": resolved_name,
            "format": fmt,
            "mime_type": mime_for(fmt),
            "upload_url": upload_url,
            "upload_method": "PUT",
            "expires_at": upload_expires_at,
            "max_bytes": self.settings.max_artifact_bytes,
            "download_url_ttl_seconds": self.settings.artifact_ttl_seconds,
            "note": (
                "upload from the sandbox: curl -sf --upload-file <path> '<upload_url>'. "
                "The response contains download_url; pass it to present_url to open the artifact in a browser tab."
            ),
        }
