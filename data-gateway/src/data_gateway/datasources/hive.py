from __future__ import annotations

import time
from collections.abc import Iterator, Sequence
from pathlib import Path
from typing import Any

from ..models import QueryResult
from ..security import GuardedSQL, SQLPolicyError, validate_identifier
from ..storage import jsonable, write_export
from .base import Datasource, DatasourceError

FINISHED_STATES = {0, 1}
ERROR_STATE = 3
INVALID_HANDLE_STATE = 4


class HiveDatasource(Datasource):
    def _connect(self) -> Any:
        try:
            from pyhive import hive
        except ImportError as exc:
            raise DatasourceError("hive support is not installed; install the 'hive' extra") from exc
        auth = (self.config.auth or "NOSASL").upper()
        kwargs: dict[str, Any] = {
            "host": self.config.host,
            "port": self.config.port,
            "username": self.config.username or "anonymous",
            "database": self.config.database or "default",
            "auth": auth,
        }
        password = self.config.password()
        if password is not None:
            kwargs["password"] = password
        if self.config.kerberos_service_name:
            kwargs["kerberos_service_name"] = self.config.kerberos_service_name
        try:
            return hive.Connection(**kwargs)
        except Exception as exc:
            raise DatasourceError(f"hive connection failed: {exc}") from exc

    def _execute(self, cursor: Any, sql: str) -> None:
        try:
            cursor.execute(sql, async_=True)
        except Exception as exc:
            raise DatasourceError(f"hive execute failed: {exc}") from exc
        deadline = time.monotonic() + self.config.statement_timeout_seconds
        while True:
            try:
                status = cursor.poll()
            except Exception as exc:
                raise DatasourceError(f"hive poll failed: {exc}") from exc
            state = status.operationState
            if state in FINISHED_STATES:
                return
            if state in (ERROR_STATE, INVALID_HANDLE_STATE):
                message = getattr(status, "errorMessage", None) or f"state={state}"
                raise DatasourceError(f"hive query failed: {message}")
            if time.monotonic() > deadline:
                try:
                    cursor.cancel()
                except Exception:
                    pass
                raise DatasourceError("hive query timed out")
            time.sleep(0.2)

    @staticmethod
    def _quote(name: str) -> str:
        return ".".join(f"`{part}`" for part in name.split("."))

    def _split_object(self, object_name: str) -> tuple[str, str]:
        text = validate_identifier(object_name)
        if "." in text:
            schema, table = text.split(".", 1)
            return schema, table
        if not self.config.database:
            raise SQLPolicyError("object must be schema-qualified when no default database is configured")
        return self.config.database, text

    def _schemas(self, cursor: Any) -> list[str]:
        schemas = self.config.effective_schemas()
        if schemas:
            return schemas
        cursor.execute("SHOW DATABASES")
        return [row[0] for row in cursor.fetchall() if row[0] != "information_schema"]

    def query(self, guarded: GuardedSQL, max_rows: int) -> QueryResult:
        started = time.monotonic()
        connection = self._connect()
        try:
            cursor = connection.cursor()
            self._execute(cursor, guarded.executable)
            columns = [item[0] for item in (cursor.description or [])]
            rows = cursor.fetchmany(max_rows + 1)
            truncated = len(rows) > max_rows
            payload = [[jsonable(value) for value in row] for row in rows[:max_rows]]
        finally:
            connection.close()
        return QueryResult(
            datasource=self.config.id,
            columns=columns,
            rows=payload,
            row_count=len(payload),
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
        connection = self._connect()
        try:
            cursor = connection.cursor()
            self._execute(cursor, guarded.executable)
            columns = [item[0] for item in (cursor.description or [])]
            return write_export(path, fmt, columns, self._iter_rows(cursor), max_rows)
        finally:
            connection.close()

    @staticmethod
    def _iter_rows(cursor: Any) -> Iterator[Sequence[Any]]:
        while True:
            batch = cursor.fetchmany(1000)
            if not batch:
                return
            yield from batch

    def describe(self, object_name: str | None, limit: int) -> dict[str, Any]:
        connection = self._connect()
        try:
            cursor = connection.cursor()
            schemas = self._schemas(cursor)
            if object_name:
                schema, table = self._split_object(object_name)
                if schemas and schema not in schemas:
                    raise SQLPolicyError(f"schema {schema!r} is outside the allowed schemas")
                return self._describe_table(cursor, schema, table)
            objects: list[dict[str, Any]] = []
            for schema in schemas[:20]:
                cursor.execute(f"SHOW TABLES IN {self._quote(schema)}")
                for row in cursor.fetchall():
                    objects.append({"object": f"{schema}.{row[0]}", "type": "table", "comment": ""})
                    if len(objects) >= limit:
                        break
                if len(objects) >= limit:
                    break
            return {"datasource": self.config.id, "type": "hive", "schemas": schemas, "objects": objects}
        finally:
            connection.close()

    def _describe_table(self, cursor: Any, schema: str, table: str) -> dict[str, Any]:
        cursor.execute(f"DESCRIBE {self._quote(f'{schema}.{table}')}")
        columns: list[dict[str, Any]] = []
        partition_section = False
        for row in cursor.fetchall():
            name = (row[0] or "").strip() if row else ""
            if name.startswith("#"):
                partition_section = "Partition Information" in name
                continue
            if not name or name.startswith("#"):
                continue
            columns.append(
                {
                    "name": name,
                    "type": (row[1] or "").strip(),
                    "comment": (row[2] or "").strip() if len(row) > 2 else "",
                    "partition": partition_section,
                }
            )
        if not columns:
            raise SQLPolicyError(f"table not found: {schema}.{table}")
        return {
            "datasource": self.config.id,
            "type": "hive",
            "object": f"{schema}.{table}",
            "columns": columns,
        }

    def search(self, keyword: str, limit: int) -> list[dict[str, Any]]:
        connection = self._connect()
        matches: list[dict[str, Any]] = []
        try:
            cursor = connection.cursor()
            schemas = self._schemas(cursor)
            for schema in schemas[:20]:
                cursor.execute(f"SHOW TABLES IN {self._quote(schema)} LIKE '*{keyword}*'")
                for row in cursor.fetchall():
                    matches.append({"object": f"{schema}.{row[0]}", "column": "", "type": "table", "comment": ""})
                    if len(matches) >= limit:
                        return matches
            return matches
        finally:
            connection.close()

    def sample(self, object_name: str, limit: int) -> dict[str, Any]:
        schema, table = self._split_object(object_name)
        sql = f"SELECT * FROM {self._quote(f'{schema}.{table}')} LIMIT {min(limit, 50)}"
        connection = self._connect()
        try:
            cursor = connection.cursor()
            self._execute(cursor, sql)
            columns = [item[0] for item in (cursor.description or [])]
            rows = cursor.fetchmany(min(limit, 50))
            return {
                "datasource": self.config.id,
                "object": f"{schema}.{table}",
                "columns": columns,
                "rows": [[jsonable(value) for value in row] for row in rows],
                "row_count": len(rows),
            }
        finally:
            connection.close()

    def explain(self, guarded: GuardedSQL) -> dict[str, Any]:
        connection = self._connect()
        try:
            cursor = connection.cursor()
            self._execute(cursor, f"EXPLAIN {guarded.original}")
            columns = [item[0] for item in (cursor.description or [])]
            rows = cursor.fetchmany(200)
            return {
                "datasource": self.config.id,
                "columns": columns,
                "rows": [[jsonable(value) for value in row] for row in rows],
            }
        finally:
            connection.close()
