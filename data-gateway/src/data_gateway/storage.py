from __future__ import annotations

import base64
import csv
import hashlib
import hmac
import json
import os
import re
import time
from collections.abc import Iterable, Mapping, Sequence
from datetime import date, datetime
from datetime import time as time_value
from decimal import Decimal
from pathlib import Path
from typing import Any

from .models import ARTIFACT_FORMATS, StoredFile

FILE_ID_PATTERN = re.compile(r"^[0-9a-f]{32}$")
FILE_NAME_PATTERN = re.compile(r"[^A-Za-z0-9._-]+")
DOWNLOAD_TTL_SECONDS = 3600
UPLOAD_TTL_SECONDS = 900


def jsonable(value: Any) -> Any:
    if value is None or isinstance(value, (str, int, float, bool)):
        return value
    if isinstance(value, Decimal):
        return str(value)
    if isinstance(value, (datetime, date, time_value)):
        return value.isoformat()
    if isinstance(value, bytes):
        return base64.b64encode(value).decode("ascii")
    if isinstance(value, Mapping):
        return {str(key): jsonable(item) for key, item in value.items()}
    if isinstance(value, (list, tuple, set)):
        return [jsonable(item) for item in value]
    return str(value)


def csv_value(value: Any) -> str:
    converted = jsonable(value)
    if converted is None:
        return ""
    if isinstance(converted, (dict, list)):
        return json.dumps(converted, ensure_ascii=False)
    return str(converted)


def sanitize_file_name(name: str) -> str:
    cleaned = FILE_NAME_PATTERN.sub("_", name.strip()).strip("._-")
    return cleaned or "file"


def format_from_name(name: str) -> str:
    suffix = Path(name).suffix.lower().lstrip(".")
    if suffix not in ARTIFACT_FORMATS:
        allowed = ", ".join(sorted(ARTIFACT_FORMATS))
        raise ValueError(f"unsupported artifact extension {suffix!r}; allowed: {allowed}")
    return suffix


def mime_for(format_name: str) -> str:
    if format_name in ARTIFACT_FORMATS:
        return ARTIFACT_FORMATS[format_name]
    if format_name == "parquet":
        return "application/vnd.apache.parquet"
    return "application/octet-stream"


def write_export(
    path: Path,
    fmt: str,
    columns: Sequence[str],
    rows: Iterable[Sequence[Any]],
    limit: int,
) -> tuple[int, list[dict[str, Any]]]:
    if fmt == "csv":
        return _write_csv(path, columns, rows, limit)
    if fmt == "parquet":
        return _write_parquet(path, columns, rows, limit)
    raise ValueError(f"unsupported export format: {fmt}")


def _write_csv(
    path: Path,
    columns: Sequence[str],
    rows: Iterable[Sequence[Any]],
    limit: int,
) -> tuple[int, list[dict[str, Any]]]:
    preview: list[dict[str, Any]] = []
    count = 0
    with path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(columns)
        for row in rows:
            if count >= limit:
                break
            writer.writerow([csv_value(value) for value in row])
            if len(preview) < 10:
                preview.append({name: jsonable(value) for name, value in zip(columns, row, strict=False)})
            count += 1
    return count, preview


def _write_parquet(
    path: Path,
    columns: Sequence[str],
    rows: Iterable[Sequence[Any]],
    limit: int,
) -> tuple[int, list[dict[str, Any]]]:
    try:
        import pyarrow as pa
        import pyarrow.parquet as pq
    except ImportError as exc:
        raise RuntimeError("parquet export requires the 'parquet' extra (pyarrow)") from exc
    records: list[dict[str, Any]] = []
    for row in rows:
        if len(records) >= limit:
            break
        records.append({name: jsonable(value) for name, value in zip(columns, row, strict=False)})
    table = pa.Table.from_pylist(records)
    pq.write_table(table, path)
    return len(records), records[:10]


class FileStore:
    def __init__(self, root: Path) -> None:
        self.root = root
        self.root.mkdir(parents=True, exist_ok=True)

    def new_file_id(self) -> str:
        return os.urandom(16).hex()

    def data_path(self, file_id: str, fmt: str) -> Path:
        self._validate(file_id)
        return self.root / f"{file_id}.{fmt}"

    def save(self, record: StoredFile) -> None:
        self._validate(record.file_id)
        target = self.root / f"{record.file_id}.json"
        temp = target.with_suffix(".json.tmp")
        temp.write_text(json.dumps(record.model_dump(), ensure_ascii=False), encoding="utf-8")
        temp.replace(target)

    def get(self, file_id: str) -> StoredFile:
        self._validate(file_id)
        path = self.root / f"{file_id}.json"
        if not path.exists():
            raise FileNotFoundError(f"file not found: {file_id}")
        return StoredFile.model_validate_json(path.read_text(encoding="utf-8"))

    def exists(self, file_id: str) -> bool:
        return (self.root / f"{file_id}.json").exists()

    def list(self, limit: int = 20, kind: str | None = None) -> list[StoredFile]:
        records: list[StoredFile] = []
        for path in self.root.glob("*.json"):
            try:
                record = StoredFile.model_validate_json(path.read_text(encoding="utf-8"))
            except Exception:
                continue
            if kind and record.kind != kind:
                continue
            records.append(record)
        records.sort(key=lambda item: item.created_at, reverse=True)
        return records[:limit]

    @staticmethod
    def _validate(file_id: str) -> None:
        if not FILE_ID_PATTERN.match(file_id):
            raise ValueError(f"invalid file id: {file_id}")


def _sign(secret: str, payload: str) -> str:
    return hmac.new(secret.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256).hexdigest()


def sign_download(secret: str, file_id: str, expires_at: int) -> str:
    return _sign(secret, f"download:{file_id}:{expires_at}")


def verify_download(secret: str, file_id: str, expires_at: int, signature: str) -> bool:
    if expires_at < int(time.time()):
        return False
    return hmac.compare_digest(sign_download(secret, file_id, expires_at), signature)


def build_download_url(
    base_url: str,
    secret: str,
    file_id: str,
    ttl_seconds: int = DOWNLOAD_TTL_SECONDS,
) -> tuple[str, int]:
    expires_at = int(time.time()) + ttl_seconds
    if not secret:
        return f"{base_url}/files/{file_id}", expires_at
    signature = sign_download(secret, file_id, expires_at)
    return f"{base_url}/files/{file_id}?exp={expires_at}&sig={signature}", expires_at


def sign_upload(secret: str, file_id: str, expires_at: int, file_name: str) -> str:
    return _sign(secret, f"upload:{file_id}:{expires_at}:{file_name}")


def verify_upload(secret: str, file_id: str, expires_at: int, file_name: str, signature: str) -> bool:
    if expires_at < int(time.time()):
        return False
    return hmac.compare_digest(sign_upload(secret, file_id, expires_at, file_name), signature)


def build_upload_url(
    base_url: str,
    secret: str,
    file_id: str,
    file_name: str,
    ttl_seconds: int = UPLOAD_TTL_SECONDS,
) -> tuple[str, int]:
    expires_at = int(time.time()) + ttl_seconds
    if not secret:
        return f"{base_url}/artifacts/{file_id}?name={file_name}", expires_at
    signature = sign_upload(secret, file_id, expires_at, file_name)
    return f"{base_url}/artifacts/{file_id}?exp={expires_at}&name={file_name}&sig={signature}", expires_at
