from __future__ import annotations

import hmac
import logging
from datetime import UTC, datetime
from typing import Any

from mcp.server.mcpserver import MCPServer
from starlette.applications import Starlette
from starlette.middleware.base import BaseHTTPMiddleware, RequestResponseEndpoint
from starlette.requests import Request
from starlette.responses import FileResponse, JSONResponse, Response
from starlette.routing import Route

from .config import GatewaySettings
from .datasources import DatasourceRegistry
from .models import StoredFile
from .request_context import current_user_id
from .storage import (
    FileStore,
    build_download_url,
    format_from_name,
    mime_for,
    verify_download,
    verify_upload,
)
from .tools import GatewayTools

logger = logging.getLogger("data_gateway")

INSTRUCTIONS = """
Read-only data access gateway. Workflow:
1. list_datasources to discover sources and their scope.
2. describe_schema/search_schema/sample_rows to understand tables, columns and value formats.
3. Write read-only SQL for the source dialect, then validate_sql.
4. Use run_sql for a small preview. Use export_sql for full data and fetch the download URL in the sandbox.
5. To deliver an interactive report, call create_upload_url, upload the file with curl, then present_url.
Never assume a table or column exists: inspect the schema first.
""".strip()

AUTH_EXEMPT_PREFIXES = ("/health", "/files/", "/artifacts/")
CHUNK_SIZE = 1024 * 1024


class BearerAuthMiddleware(BaseHTTPMiddleware):
    def __init__(self, app: Any, token: str) -> None:
        super().__init__(app)
        self.token = token

    async def dispatch(self, request: Request, call_next: RequestResponseEndpoint) -> Response:
        current_user_id.set(request.headers.get("x-user-id", ""))
        if self.token and not request.url.path.startswith(AUTH_EXEMPT_PREFIXES):
            provided = request.headers.get("authorization", "")
            if not hmac.compare_digest(provided, f"Bearer {self.token}"):
                return JSONResponse({"error": "unauthorized"}, status_code=401)
        return await call_next(request)


def create_app(
    settings: GatewaySettings,
    registry: DatasourceRegistry | None = None,
    store: FileStore | None = None,
) -> Starlette:
    logging.basicConfig(level=settings.log_level, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    if not settings.auth_token:
        logger.warning("GATEWAY_AUTH_TOKEN is empty: the MCP endpoint is unauthenticated")

    registry = registry or DatasourceRegistry(settings.datasources)
    store = store or FileStore(settings.export_dir)
    tools = GatewayTools(settings, registry, store)

    server = MCPServer(
        name="oaf-data-gateway",
        version="0.1.0",
        instructions=INSTRUCTIONS,
    )
    tools.register(server)

    app = server.streamable_http_app(
        streamable_http_path="/mcp",
        stateless_http=True,
        json_response=False,
        host="0.0.0.0",
    )
    app.add_middleware(BearerAuthMiddleware, token=settings.auth_token)

    async def health(_: Request) -> JSONResponse:
        return JSONResponse(
            {
                "status": "ok",
                "version": "0.1.0",
                "datasources": [config.id for config in registry.configs()],
            }
        )

    async def download(request: Request) -> Response:
        file_id = request.path_params["file_id"]
        if settings.auth_token:
            expires_at_raw = request.query_params.get("exp", "")
            signature = request.query_params.get("sig", "")
            try:
                expires_at = int(expires_at_raw)
            except ValueError:
                return JSONResponse({"error": "invalid signature"}, status_code=403)
            if not verify_download(settings.auth_token, file_id, expires_at, signature):
                return JSONResponse({"error": "invalid or expired signature"}, status_code=403)
        try:
            record = store.get(file_id)
        except (FileNotFoundError, ValueError):
            return JSONResponse({"error": "file not found"}, status_code=404)
        path = store.data_path(file_id, record.format)
        if not path.exists():
            return JSONResponse({"error": "file missing"}, status_code=404)
        inline = record.mime_type.startswith(("text/html", "application/pdf", "image/"))
        return FileResponse(
            path,
            media_type=record.mime_type,
            filename=record.file_name,
            content_disposition_type="inline" if inline else "attachment",
        )

    async def upload(request: Request) -> Response:
        file_id = request.path_params["file_id"]
        file_name = request.query_params.get("name", "")
        try:
            expires_at = int(request.query_params.get("exp", ""))
        except ValueError:
            return JSONResponse({"error": "invalid signature"}, status_code=403)
        signature = request.query_params.get("sig", "")
        if not verify_upload(settings.auth_token, file_id, expires_at, file_name, signature):
            return JSONResponse({"error": "invalid or expired signature"}, status_code=403)
        try:
            fmt = format_from_name(file_name)
        except ValueError as exc:
            return JSONResponse({"error": str(exc)}, status_code=400)
        if store.exists(file_id):
            return JSONResponse({"error": "upload url already used"}, status_code=409)
        path = store.data_path(file_id, fmt)
        written = 0
        temp = path.with_suffix(f".{fmt}.part")
        try:
            with temp.open("wb") as handle:
                async for chunk in request.stream():
                    written += len(chunk)
                    if written > settings.max_artifact_bytes:
                        raise OverflowError
                    handle.write(chunk)
        except OverflowError:
            temp.unlink(missing_ok=True)
            return JSONResponse(
                {"error": f"artifact exceeds {settings.max_artifact_bytes} bytes"}, status_code=413
            )
        if written == 0:
            temp.unlink(missing_ok=True)
            return JSONResponse({"error": "empty artifact"}, status_code=400)
        temp.replace(path)
        record = StoredFile(
            file_id=file_id,
            kind="artifact",
            format=fmt,
            file_name=file_name,
            mime_type=mime_for(fmt),
            bytes=written,
            created_at=datetime.now(UTC).isoformat(),
        )
        store.save(record)
        url, download_expires_at = build_download_url(
            settings.public_base_url, settings.auth_token, file_id, settings.artifact_ttl_seconds
        )
        logger.info("artifact stored file_id=%s bytes=%d format=%s", file_id, written, fmt)
        return JSONResponse(
            {
                "file_id": file_id,
                "file_name": file_name,
                "format": fmt,
                "mime_type": record.mime_type,
                "bytes": written,
                "download_url": url,
                "expires_at": download_expires_at,
            }
        )

    app.routes.append(Route("/health", health, methods=["GET"]))
    app.routes.append(Route("/files/{file_id}", download, methods=["GET"]))
    app.routes.append(Route("/artifacts/{file_id}", upload, methods=["PUT"]))
    return app
