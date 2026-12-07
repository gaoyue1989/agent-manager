from __future__ import annotations

import re
import time
from collections.abc import Iterator, Sequence
from fnmatch import fnmatch
from pathlib import Path
from typing import Any

from ..models import QueryResult
from ..security import GuardedSQL, SQLPolicyError
from ..storage import jsonable, write_export
from .base import Datasource, DatasourceError

INDEX_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._\-*]*$")
MAX_PAGE_SIZE = 1000


class ElasticsearchDatasource(Datasource):
    def _client(self) -> Any:
        from elasticsearch import Elasticsearch

        kwargs: dict[str, Any] = {
            "hosts": [self.config.url],
            "request_timeout": self.config.statement_timeout_seconds,
            "verify_certs": self.config.verify_certs,
        }
        if self.config.username:
            kwargs["basic_auth"] = (self.config.username, self.config.password())
        try:
            return Elasticsearch(**kwargs)
        except Exception as exc:
            raise DatasourceError(f"elasticsearch client failed: {exc}") from exc

    def _indices(self, client: Any, pattern: str = "*") -> list[str]:
        try:
            mapping = client.indices.get_mapping(index=pattern, allow_no_indices=True, ignore_unavailable=True)
            names = sorted(mapping.keys())
        except Exception as exc:
            raise DatasourceError(f"elasticsearch list indices failed: {exc}") from exc
        allowed = [item.lower() for item in self.config.allowed_indexes]
        if allowed:
            names = [name for name in names if any(fnmatch(name.lower(), item) for item in allowed)]
        return names

    @staticmethod
    def _flatten(properties: dict[str, Any], prefix: str = "") -> Iterator[dict[str, Any]]:
        for name, spec in properties.items():
            path = f"{prefix}.{name}" if prefix else name
            field_type = spec.get("type") or ("object" if "properties" in spec else "unknown")
            yield {"field": path, "type": field_type}
            if isinstance(spec.get("properties"), dict):
                yield from ElasticsearchDatasource._flatten(spec["properties"], path)
            if isinstance(spec.get("fields"), dict):
                for sub_name, sub_spec in spec["fields"].items():
                    yield {"field": f"{path}.{sub_name}", "type": sub_spec.get("type", "unknown")}

    def describe(self, object_name: str | None, limit: int) -> dict[str, Any]:
        client = self._client()
        names = self._indices(client, object_name or "*")
        if object_name:
            if not names:
                raise SQLPolicyError(f"index not found or outside allowed patterns: {object_name}")
            mapping = client.indices.get_mapping(index=object_name)
            fields: list[dict[str, Any]] = []
            for payload in mapping.values():
                properties = payload.get("mappings", {}).get("properties", {})
                fields.extend(self._flatten(properties))
            return {
                "datasource": self.config.id,
                "type": "elasticsearch",
                "object": object_name,
                "indices": list(mapping.keys()),
                "fields": fields[: min(limit, 1000)],
            }
        objects = []
        for name in names[: min(limit, 200)]:
            try:
                payload = client.indices.get_mapping(index=name)
                properties = next(iter(payload.values())).get("mappings", {}).get("properties", {})
                objects.append({"object": name, "field_count": len(list(self._flatten(properties)))})
            except Exception as exc:
                raise DatasourceError(f"elasticsearch describe failed: {exc}") from exc
        return {"datasource": self.config.id, "type": "elasticsearch", "objects": objects}

    def search(self, keyword: str, limit: int) -> list[dict[str, Any]]:
        client = self._client()
        names = self._indices(client)
        lowered = keyword.lower()
        matches: list[dict[str, Any]] = []
        for name in names[:50]:
            if lowered in name.lower():
                matches.append({"object": name, "field": "", "type": "index"})
            try:
                payload = client.indices.get_mapping(index=name)
                properties = next(iter(payload.values())).get("mappings", {}).get("properties", {})
                for field in self._flatten(properties):
                    if lowered in field["field"].lower():
                        matches.append({"object": name, **field})
            except Exception as exc:
                raise DatasourceError(f"elasticsearch search failed: {exc}") from exc
            if len(matches) >= limit:
                break
        return matches[:limit]

    def sample(self, object_name: str, limit: int) -> dict[str, Any]:
        if not INDEX_PATTERN.match(object_name):
            raise SQLPolicyError(f"invalid index name: {object_name!r}")
        allowed = [item.lower() for item in self.config.allowed_indexes]
        if allowed and not any(fnmatch(object_name.lower(), pattern) for pattern in allowed):
            raise SQLPolicyError(f"index {object_name!r} is outside the allowed index patterns")
        client = self._client()
        try:
            response = client.search(index=object_name, size=min(limit, 50), query={"match_all": {}})
        except Exception as exc:
            raise DatasourceError(f"elasticsearch sample failed: {exc}") from exc
        hits = [hit.get("_source", {}) for hit in response.get("hits", {}).get("hits", [])]
        columns: list[str] = []
        for row in hits:
            for key in row:
                if key not in columns:
                    columns.append(key)
        rows = [[jsonable(row.get(column)) for column in columns] for row in hits]
        return {
            "datasource": self.config.id,
            "object": object_name,
            "columns": columns,
            "rows": rows,
            "row_count": len(rows),
        }

    def query(self, guarded: GuardedSQL, max_rows: int) -> QueryResult:
        client = self._client()
        started = time.monotonic()
        try:
            response = client.sql.query(
                query=guarded.original,
                format="json",
                fetch_size=min(max_rows + 1, MAX_PAGE_SIZE),
                request_timeout=self.config.statement_timeout_seconds,
            )
        except Exception as exc:
            raise DatasourceError(f"elasticsearch query failed: {exc}") from exc
        body = dict(response)
        columns = [column.get("name", "") for column in body.get("columns", [])]
        raw_rows = body.get("rows") or []
        cursor = body.get("cursor")
        if cursor:
            try:
                client.sql.clear_cursor(cursor=cursor)
            except Exception:
                pass
        truncated = len(raw_rows) > max_rows
        rows = [[jsonable(value) for value in row] for row in raw_rows[:max_rows]]
        return QueryResult(
            datasource=self.config.id,
            columns=columns,
            rows=rows,
            row_count=len(rows),
            truncated=truncated,
            elapsed_ms=int((time.monotonic() - started) * 1000),
            sql=guarded.original,
        )

    def export(
        self,
        guarded: GuardedSQL,
        max_rows: int,
        path: Path,
        fmt: str,
    ) -> tuple[int, list[dict[str, Any]]]:
        client = self._client()
        page_size = min(MAX_PAGE_SIZE, max_rows + 1)
        try:
            first = dict(
                client.sql.query(
                    query=guarded.original,
                    format="json",
                    fetch_size=page_size,
                    request_timeout=self.config.statement_timeout_seconds,
                )
            )
        except Exception as exc:
            raise DatasourceError(f"elasticsearch export failed: {exc}") from exc
        columns = [column.get("name", "") for column in first.get("columns", [])]
        return write_export(path, fmt, columns, self._paginated_rows(client, first, max_rows), max_rows)

    @staticmethod
    def _paginated_rows(client: Any, first: dict[str, Any], max_rows: int) -> Iterator[Sequence[Any]]:
        body = first
        emitted = 0
        last_cursor: str | None = None
        try:
            while True:
                for row in body.get("rows") or []:
                    if emitted >= max_rows:
                        return
                    emitted += 1
                    yield row
                last_cursor = body.get("cursor")
                if not last_cursor or emitted >= max_rows:
                    return
                body = dict(client.sql.query(cursor=last_cursor, format="json", request_timeout=60))
        finally:
            if last_cursor:
                try:
                    client.sql.clear_cursor(cursor=last_cursor)
                except Exception:
                    pass

    def explain(self, guarded: GuardedSQL) -> dict[str, Any]:
        client = self._client()
        try:
            response = client.sql.translate(query=guarded.original)
        except Exception as exc:
            raise DatasourceError(f"elasticsearch translate failed: {exc}") from exc
        return {"datasource": self.config.id, "dsl": jsonable(dict(response))}
