from __future__ import annotations

import time
from pathlib import Path

import pytest

from data_gateway.models import StoredFile
from data_gateway.storage import (
    FileStore,
    build_download_url,
    build_upload_url,
    format_from_name,
    sanitize_file_name,
    sign_download,
    sign_upload,
    verify_download,
    verify_upload,
    write_export,
)


def record(file_id: str, **overrides) -> StoredFile:
    payload = {
        "file_id": file_id,
        "kind": "export",
        "datasource": "demo",
        "format": "csv",
        "file_name": "demo.csv",
        "mime_type": "text/csv; charset=utf-8",
        "bytes": 4,
        "row_count": 1,
        "sql": "select 1",
        "created_at": "2026-12-07T00:00:00+00:00",
        "preview": [{"id": 1}],
    }
    payload.update(overrides)
    return StoredFile(**payload)


def test_write_csv_limits_rows_and_builds_preview(tmp_path: Path) -> None:
    path = tmp_path / "out.csv"
    count, preview = write_export(path, "csv", ["id", "name"], [[1, "a"], [2, "b"], [3, "c"]], 2)
    assert count == 2
    assert preview == [{"id": 1, "name": "a"}, {"id": 2, "name": "b"}]
    assert path.read_text().splitlines() == ["id,name", "1,a", "2,b"]


def test_store_roundtrip_and_kind_filter(tmp_path: Path) -> None:
    store = FileStore(tmp_path)
    file_id = store.new_file_id()
    (tmp_path / f"{file_id}.csv").write_text("id\n1\n")
    store.save(record(file_id))
    artifact_id = store.new_file_id()
    store.save(record(artifact_id, kind="artifact", format="html", file_name="report.html", sql=None))
    assert store.get(file_id).file_name == "demo.csv"
    assert [item.file_id for item in store.list(kind="export")] == [file_id]
    assert [item.file_id for item in store.list(kind="artifact")] == [artifact_id]
    assert store.exists(file_id)
    assert not store.exists("f" * 32)


def test_store_rejects_path_traversal(tmp_path: Path) -> None:
    store = FileStore(tmp_path)
    with pytest.raises(ValueError):
        store.get("../../etc/passwd")


def test_download_signature_roundtrip() -> None:
    expires_at = int(time.time()) + 60
    signature = sign_download("secret", "a" * 32, expires_at)
    assert verify_download("secret", "a" * 32, expires_at, signature)
    assert not verify_download("other", "a" * 32, expires_at, signature)
    assert not verify_download("secret", "a" * 32, int(time.time()) - 1, signature)


def test_upload_signature_is_bound_to_file_name() -> None:
    expires_at = int(time.time()) + 60
    signature = sign_upload("secret", "c" * 32, expires_at, "report.html")
    assert verify_upload("secret", "c" * 32, expires_at, "report.html", signature)
    assert not verify_upload("secret", "c" * 32, expires_at, "other.html", signature)


def test_download_url_unsigned_when_no_token() -> None:
    url, _ = build_download_url("http://gw", "", "b" * 32)
    assert url == f"http://gw/files/{'b' * 32}"


def test_upload_url_uses_internal_base() -> None:
    url, _ = build_upload_url("http://gw", "secret", "d" * 32, "report.html")
    assert url.startswith(f"http://gw/artifacts/{'d' * 32}?exp=")
    assert "name=report.html" in url
    assert "sig=" in url


def test_sanitize_file_name() -> None:
    assert sanitize_file_name("my report/2026.csv") == "my_report_2026.csv"
    assert sanitize_file_name("...") == "file"


def test_format_from_name_whitelist() -> None:
    assert format_from_name("report.HTML") == "html"
    assert format_from_name("chart.pdf") == "pdf"
    with pytest.raises(ValueError):
        format_from_name("payload.exe")
