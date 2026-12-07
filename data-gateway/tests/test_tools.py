from __future__ import annotations

import asyncio
import json
from pathlib import Path

from mcp.server.mcpserver import MCPServer

from data_gateway.config import GatewaySettings
from data_gateway.storage import FileStore
from data_gateway.tools import GatewayTools


def build_server(settings: GatewaySettings, registry, store: FileStore) -> MCPServer:
    server = MCPServer("test")
    GatewayTools(settings, registry, store).register(server)
    return server


def call(server: MCPServer, name: str, arguments: dict) -> dict:
    result = asyncio.run(server.call_tool(name, arguments))
    assert not result.is_error
    return json.loads(result.content[0].text)


def test_registers_all_tools(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert names == {
        "list_datasources",
        "describe_schema",
        "search_schema",
        "sample_rows",
        "validate_sql",
        "run_sql",
        "explain_sql",
        "export_sql",
        "list_exports",
        "create_upload_url",
    }


def test_run_sql_returns_rows(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(server, "run_sql", {"datasource": "demo", "sql": "select * from orders", "max_rows": 2})
    assert payload["ok"] is True
    assert payload["row_count"] == 2
    assert payload["truncated"] is True
    assert payload["note"]


def test_validate_sql_rejects_write(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(server, "validate_sql", {"datasource": "demo", "sql": "delete from orders"})
    assert payload["ok"] is False
    assert "read-only" in payload["error"]


def test_export_sql_creates_signed_file(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(
        server,
        "export_sql",
        {"datasource": "demo", "sql": "select * from orders", "max_rows": 2, "file_name": "orders.csv"},
    )
    assert payload["ok"] is True
    assert payload["row_count"] == 2
    assert "sig=" in payload["download_url"]
    assert (tmp_path / f"{payload['file_id']}.csv").exists()
    listed = call(server, "list_exports", {})
    assert listed["exports"][0]["file_id"] == payload["file_id"]


def test_create_upload_url_rejects_unsupported_extension(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(server, "create_upload_url", {"file_name": "payload.exe"})
    assert payload["ok"] is False
    assert "unsupported artifact extension" in payload["error"]


def test_create_upload_url_returns_signed_put(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(server, "create_upload_url", {"file_name": "dashboard.html"})
    assert payload["ok"] is True
    assert payload["format"] == "html"
    assert payload["upload_method"] == "PUT"
    assert payload["upload_url"].startswith("http://gateway/artifacts/")
    assert "sig=" in payload["upload_url"]


def test_search_schema_rejects_quote(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(server, "search_schema", {"datasource": "demo", "keyword": "x'; drop"})
    assert payload["ok"] is False


def test_unknown_datasource_returns_error(settings: GatewaySettings, registry, tmp_path: Path) -> None:
    server = build_server(settings, registry, FileStore(tmp_path))
    payload = call(server, "run_sql", {"datasource": "nope", "sql": "select 1"})
    assert payload["ok"] is False
    assert "unknown datasource" in payload["error"]
