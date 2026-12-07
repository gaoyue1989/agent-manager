from __future__ import annotations

import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

from starlette.testclient import TestClient

from data_gateway.app import create_app
from data_gateway.models import StoredFile
from data_gateway.storage import FileStore, sign_download, sign_upload


@contextmanager
def build_client(settings, registry, tmp_path: Path) -> Iterator[tuple[TestClient, FileStore]]:
    store = FileStore(tmp_path / "exports")
    app = create_app(settings, registry=registry, store=store)
    with TestClient(app) as client:
        yield client, store


def test_health_is_public(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, _):
        response = client.get("/health")
        assert response.status_code == 200
        assert response.json()["datasources"] == ["demo"]


def test_mcp_requires_bearer(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, _):
        assert client.post("/mcp", json={}).status_code == 401
        response = client.post("/mcp", json={}, headers={"Authorization": "Bearer secret"})
        assert response.status_code != 401


def test_file_download_requires_signature(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        store.data_path(file_id, "csv").write_text("id\n1\n")
        store.save(
            StoredFile(
                file_id=file_id,
                format="csv",
                file_name="demo.csv",
                mime_type="text/csv; charset=utf-8",
                bytes=4,
                sql="select 1",
                created_at="2026-12-07T00:00:00+00:00",
            )
        )
        assert client.get(f"/files/{file_id}").status_code == 403
        expires_at = int(time.time()) + 60
        signature = sign_download(settings.auth_token, file_id, expires_at)
        response = client.get(f"/files/{file_id}?exp={expires_at}&sig={signature}")
        assert response.status_code == 200
        assert response.text == "id\n1\n"


def test_file_download_rejects_bad_signature(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        store.data_path(file_id, "csv").write_text("id\n1\n")
        expires_at = int(time.time()) + 60
        assert client.get(f"/files/{file_id}?exp={expires_at}&sig=deadbeef").status_code == 403


def test_artifact_upload_then_download(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        expires_at = int(time.time()) + 60
        signature = sign_upload(settings.auth_token, file_id, expires_at, "report.html")
        url = f"/artifacts/{file_id}?exp={expires_at}&name=report.html&sig={signature}"
        body = b"<html><body>ok</body></html>"
        response = client.put(url, content=body)
        assert response.status_code == 200
        payload = response.json()
        assert payload["bytes"] == len(body)
        assert payload["mime_type"].startswith("text/html")
        stored = store.get(file_id)
        assert stored.kind == "artifact"
        assert stored.file_name == "report.html"
        download = payload["download_url"].split("http://gateway", 1)[1]
        downloaded = client.get(download)
        assert downloaded.content == body
        assert downloaded.headers["content-type"].startswith("text/html")
        assert downloaded.headers["content-disposition"].startswith("inline")


def test_csv_download_is_attachment(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        store.data_path(file_id, "csv").write_text("id\n1\n")
        store.save(
            StoredFile(
                file_id=file_id,
                format="csv",
                file_name="demo.csv",
                mime_type="text/csv; charset=utf-8",
                bytes=4,
                sql="select 1",
                created_at="2026-12-07T00:00:00+00:00",
            )
        )
        expires_at = int(time.time()) + 60
        signature = sign_download(settings.auth_token, file_id, expires_at)
        response = client.get(f"/files/{file_id}?exp={expires_at}&sig={signature}")
        assert response.headers["content-disposition"].startswith("attachment")


def test_artifact_upload_is_one_time(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        expires_at = int(time.time()) + 60
        signature = sign_upload(settings.auth_token, file_id, expires_at, "report.pdf")
        url = f"/artifacts/{file_id}?exp={expires_at}&name=report.pdf&sig={signature}"
        assert client.put(url, content=b"%PDF-1.4").status_code == 200
        assert client.put(url, content=b"%PDF-1.5").status_code == 409


def test_artifact_upload_rejects_bad_extension(settings, registry, tmp_path: Path) -> None:
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        expires_at = int(time.time()) + 60
        signature = sign_upload(settings.auth_token, file_id, expires_at, "payload.exe")
        url = f"/artifacts/{file_id}?exp={expires_at}&name=payload.exe&sig={signature}"
        assert client.put(url, content=b"MZ").status_code == 400


def test_artifact_upload_enforces_size_cap(settings, registry, tmp_path: Path) -> None:
    settings.max_artifact_bytes = 8
    with build_client(settings, registry, tmp_path) as (client, store):
        file_id = store.new_file_id()
        expires_at = int(time.time()) + 60
        signature = sign_upload(settings.auth_token, file_id, expires_at, "big.csv")
        url = f"/artifacts/{file_id}?exp={expires_at}&name=big.csv&sig={signature}"
        assert client.put(url, content=b"0123456789").status_code == 413
        assert not store.exists(file_id)
