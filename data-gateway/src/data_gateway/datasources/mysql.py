from __future__ import annotations

import time
from collections.abc import Iterator, Sequence
from pathlib import Path
from typing import Any

from ..models import QueryResult
from ..security import GuardedSQL, SQLPolicyError, validate_identifier
from ..storage import jsonable, write_export
from .base import Datasource, DatasourceError

SYSTEM_SCHEMAS = {"information_schema", "mysql", "performance_schema", "sys"}


class MySQLDatasource(Datasource):
    def _connect(self, *, streaming: bool = False) -> Any:
        import pymysql
        from pymysql.cursors import Cursor, SSCursor

        try:
            return pymysql.connect(
                host=self.config.host,
                port=self.config.port,
                user=self.config.username,
                password=self.config.password(),
                database=self.config.database,
                charset="utf8mb4",
                autocommit=True,
                connect_timeout=self.config.connect_timeout_seconds,
                read_timeout=self.config.statement_timeout_seconds,
                cursorclass=SSCursor if streaming else Cursor,
            )
        except Exception as exc:
            raise DatasourceError(f"mysql connection failed: {exc}") from exc

    def _apply_timeout(self, cursor: Any) -> None:
        try:
            cursor.execute(
                f"SET SESSION MAX_EXECUTION_TIME = {self.config.statement_timeout_seconds * 1000}"
            )
        except Exception:
            return None

    def _schemas(self, cursor: Any) -> list[str]:
        schemas = self.config.effective_schemas()
        if schemas:
            return schemas
        cursor.execute("SHOW DATABASES")
        return [row[0] for row in cursor.fetchall() if row[0] not in SYSTEM_SCHEMAS]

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

    def query(self, guarded: GuardedSQL, max_rows: int) -> QueryResult:
        started = time.monotonic()
        connection = self._connect()
        try:
            with connection.cursor() as cursor:
                self._apply_timeout(cursor)
                cursor.execute(guarded.executable)
                columns = [item[0] for item in (cursor.description or [])]
                rows = cursor.fetchmany(max_rows + 1)
                truncated = len(rows) > max_rows
                payload = [[jsonable(value) for value in row] for row in rows[:max_rows]]
        except Exception as exc:
            raise DatasourceError(f"mysql query failed: {exc}") from exc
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
        connection = self._connect(streaming=True)
        try:
            with connection.cursor() as cursor:
                self._apply_timeout(cursor)
                try:
                    cursor.execute(guarded.executable)
                except Exception as exc:
                    raise DatasourceError(f"mysql export failed: {exc}") from exc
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
            with connection.cursor() as cursor:
                schemas = self._schemas(cursor)
                if not schemas:
                    return {"datasource": self.config.id, "type": "mysql", "objects": []}
                if object_name:
                    schema, table = self._split_object(object_name)
                    if schemas and schema not in schemas:
                        raise SQLPolicyError(f"schema {schema!r} is outside the allowed schemas")
                    return self._describe_table(cursor, schema, table)
                placeholders = ",".join(["%s"] * len(schemas))
                cursor.execute(
                    "SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE, TABLE_COMMENT, TABLE_ROWS "
                    f"FROM information_schema.TABLES WHERE TABLE_SCHEMA IN ({placeholders}) "
                    "ORDER BY TABLE_SCHEMA, TABLE_NAME LIMIT %s",
                    (*schemas, min(limit, 500)),
                )
                objects = [
                    {
                        "object": f"{row[0]}.{row[1]}",
                        "type": row[2],
                        "comment": row[3],
                        "estimated_rows": row[4],
                    }
                    for row in cursor.fetchall()
                ]
                return {"datasource": self.config.id, "type": "mysql", "schemas": schemas, "objects": objects}
        except SQLPolicyError:
            raise
        except Exception as exc:
            raise DatasourceError(f"mysql describe failed: {exc}") from exc
        finally:
            connection.close()

    def _describe_table(self, cursor: Any, schema: str, table: str) -> dict[str, Any]:
        cursor.execute(
            "SELECT COLUMN_NAME, DATA_TYPE, COLUMN_TYPE, IS_NULLABLE, COLUMN_KEY, COLUMN_DEFAULT, COLUMN_COMMENT "
            "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s ORDER BY ORDINAL_POSITION",
            (schema, table),
        )
        columns = [
            {
                "name": row[0],
                "type": row[2] or row[1],
                "nullable": row[3] == "YES",
                "key": row[4] or None,
                "default": jsonable(row[5]),
                "comment": row[6] or "",
            }
            for row in cursor.fetchall()
        ]
        if not columns:
            raise SQLPolicyError(f"table not found: {schema}.{table}")
        cursor.execute(
            "SELECT INDEX_NAME, COLUMN_NAME, NON_UNIQUE, SEQ_IN_INDEX "
            "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s "
            "ORDER BY INDEX_NAME, SEQ_IN_INDEX",
            (schema, table),
        )
        indexes: dict[str, dict[str, Any]] = {}
        for name, column, non_unique, _ in cursor.fetchall():
            entry = indexes.setdefault(name, {"name": name, "unique": not non_unique, "columns": []})
            entry["columns"].append(column)
        return {
            "datasource": self.config.id,
            "type": "mysql",
            "object": f"{schema}.{table}",
            "columns": columns,
            "indexes": list(indexes.values()),
        }

    def search(self, keyword: str, limit: int) -> list[dict[str, Any]]:
        connection = self._connect()
        try:
            with connection.cursor() as cursor:
                schemas = self._schemas(cursor)
                if not schemas:
                    return []
                placeholders = ",".join(["%s"] * len(schemas))
                like = f"%{keyword}%"
                cursor.execute(
                    "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, DATA_TYPE, COLUMN_COMMENT "
                    "FROM information_schema.COLUMNS "
                    f"WHERE TABLE_SCHEMA IN ({placeholders}) "
                    "AND (TABLE_NAME LIKE %s OR COLUMN_NAME LIKE %s OR COLUMN_COMMENT LIKE %s) "
                    "ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION LIMIT %s",
                    (*schemas, like, like, like, min(limit, 100)),
                )
                return [
                    {
                        "object": f"{row[0]}.{row[1]}",
                        "column": row[2],
                        "type": row[3],
                        "comment": row[4] or "",
                    }
                    for row in cursor.fetchall()
                ]
        except Exception as exc:
            raise DatasourceError(f"mysql search failed: {exc}") from exc
        finally:
            connection.close()

    def sample(self, object_name: str, limit: int) -> dict[str, Any]:
        schema, table = self._split_object(object_name)
        sql = f"SELECT * FROM {self._quote(f'{schema}.{table}')} LIMIT {min(limit, 50)}"
        result = self._run_raw(sql, min(limit, 50))
        return {
            "datasource": self.config.id,
            "object": f"{schema}.{table}",
            "columns": result.columns,
            "rows": result.rows,
            "row_count": result.row_count,
        }

    def explain(self, guarded: GuardedSQL) -> dict[str, Any]:
        connection = self._connect()
        try:
            with connection.cursor() as cursor:
                try:
                    cursor.execute(f"EXPLAIN FORMAT=JSON {guarded.original}")
                except Exception:
                    cursor.execute(f"EXPLAIN {guarded.original}")
                columns = [item[0] for item in (cursor.description or [])]
                rows = cursor.fetchall()
                return {
                    "datasource": self.config.id,
                    "columns": columns,
                    "rows": [[jsonable(value) for value in row] for row in rows],
                }
        except Exception as exc:
            raise DatasourceError(f"mysql explain failed: {exc}") from exc
        finally:
            connection.close()

    def _run_raw(self, sql: str, max_rows: int) -> QueryResult:
        started = time.monotonic()
        connection = self._connect()
        try:
            with connection.cursor() as cursor:
                self._apply_timeout(cursor)
                cursor.execute(sql)
                columns = [item[0] for item in (cursor.description or [])]
                rows = cursor.fetchmany(max_rows + 1)
                truncated = len(rows) > max_rows
                payload = [[jsonable(value) for value in row] for row in rows[:max_rows]]
        except Exception as exc:
            raise DatasourceError(f"mysql query failed: {exc}") from exc
        finally:
            connection.close()
        return QueryResult(
            datasource=self.config.id,
            columns=columns,
            rows=payload,
            row_count=len(payload),
            truncated=truncated,
            elapsed_ms=int((time.monotonic() - started) * 1000),
            sql=sql,
        )
