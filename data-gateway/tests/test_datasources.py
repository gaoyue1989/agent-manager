from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest

from data_gateway.datasources.elasticsearch import ElasticsearchDatasource
from data_gateway.datasources.hive import HiveDatasource
from data_gateway.datasources.mysql import MySQLDatasource
from data_gateway.models import DatasourceConfig
from data_gateway.security import SQLPolicyError, guard_sql


class FakeCursor:
    description = [("id",), ("name",)]

    def __init__(self, rows: list[tuple[Any, ...]]) -> None:
        self.rows = list(rows)
        self.executed: list[str] = []

    def __enter__(self) -> FakeCursor:
        return self

    def __exit__(self, *args: Any) -> None:
        return None

    def execute(self, sql: str, params: Any = None) -> None:
        self.executed.append(sql)

    def fetchmany(self, size: int) -> list[tuple[Any, ...]]:
        batch, self.rows = self.rows[:size], self.rows[size:]
        return batch

    def fetchall(self) -> list[tuple[Any, ...]]:
        rows, self.rows = self.rows, []
        return rows

    def close(self) -> None:
        return None


class FakeConnection:
    def __init__(self, cursor: FakeCursor) -> None:
        self._cursor = cursor

    def cursor(self, *args: Any, **kwargs: Any) -> FakeCursor:
        return self._cursor

    def close(self) -> None:
        return None


def mysql_config() -> DatasourceConfig:
    return DatasourceConfig(id="orders", type="mysql", host="db", port=3306, database="sales")


def guard(datasource_type: str, sql: str) -> Any:
    schema = "dw" if datasource_type == "hive" else "sales"
    return guard_sql(
        datasource="orders",
        datasource_type=datasource_type,
        sql=sql,
        limit=2,
        allowed_schemas=[schema],
        default_database=schema,
    )


def test_mysql_query_maps_rows_and_truncation(monkeypatch: pytest.MonkeyPatch) -> None:
    cursor = FakeCursor([(1, "a"), (2, "b"), (3, "c")])
    monkeypatch.setattr(MySQLDatasource, "_connect", lambda self, streaming=False: FakeConnection(cursor))
    datasource = MySQLDatasource(mysql_config())
    result = datasource.query(guard("mysql", "select * from orders"), 2)
    assert result.columns == ["id", "name"]
    assert result.rows == [[1, "a"], [2, "b"]]
    assert result.truncated is True


def test_mysql_quote_and_split() -> None:
    datasource = MySQLDatasource(mysql_config())
    assert datasource._quote("sales.orders") == "`sales`.`orders`"
    assert datasource._split_object("sales.orders") == ("sales", "orders")
    assert datasource._split_object("orders") == ("sales", "orders")


def test_mysql_sample_uses_raw_query(monkeypatch: pytest.MonkeyPatch) -> None:
    cursor = FakeCursor([(1, "a")])
    monkeypatch.setattr(MySQLDatasource, "_connect", lambda self, streaming=False: FakeConnection(cursor))
    datasource = MySQLDatasource(mysql_config())
    payload = datasource.sample("sales.orders", 5)
    assert payload["row_count"] == 1
    assert cursor.executed[-1].startswith("SELECT * FROM `sales`.`orders` LIMIT 5")


def test_mysql_sample_rejects_schema_outside_scope() -> None:
    datasource = MySQLDatasource(mysql_config())
    with pytest.raises(SQLPolicyError, match="outside the allowed schemas"):
        datasource.sample("hr.orders", 5)


class FakeSql:
    def __init__(self) -> None:
        self.calls: list[dict[str, Any]] = []

    def query(self, **kwargs: Any) -> dict[str, Any]:
        self.calls.append(kwargs)
        if kwargs.get("cursor"):
            return {"columns": [{"name": "id"}], "rows": [[3], [4]], "cursor": None}
        return {"columns": [{"name": "id"}], "rows": [[1], [2]], "cursor": "c1"}

    def clear_cursor(self, cursor: str | None = None) -> None:
        return None

    def translate(self, query: str) -> dict[str, Any]:
        return {"query": query}


class FakeEsClient:
    def __init__(self) -> None:
        self.sql = FakeSql()


def es_config() -> DatasourceConfig:
    return DatasourceConfig(id="logs", type="elasticsearch", url="http://es:9200", allowed_indexes=["app-*"])


def test_elasticsearch_export_pages(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    client = FakeEsClient()
    monkeypatch.setattr(ElasticsearchDatasource, "_client", lambda self: client)
    datasource = ElasticsearchDatasource(es_config())
    guarded = guard_sql(
        datasource="logs",
        datasource_type="elasticsearch",
        sql='SELECT * FROM "app-*"',
        limit=3,
        allowed_indexes=["app-*"],
    )
    path = tmp_path / "out.csv"
    count, preview = datasource.export(guarded, 3, path, "csv")
    assert count == 3
    assert path.read_text().splitlines()[1:] == ["1", "2", "3"]
    assert preview[0] == {"id": 1}


def test_elasticsearch_sample_rejects_index_outside_whitelist(monkeypatch: pytest.MonkeyPatch) -> None:
    def fail(self: Any) -> Any:
        raise AssertionError("client must not be created for out-of-scope index")

    monkeypatch.setattr(ElasticsearchDatasource, "_client", fail)
    datasource = ElasticsearchDatasource(es_config())
    with pytest.raises(SQLPolicyError, match="outside the allowed index patterns"):
        datasource.sample("secret-2026", 5)


class FakeStatus:
    operationState = 0


class FakeHiveCursor:
    description = [("id",)]

    def __init__(self, rows: list[tuple[Any, ...]]) -> None:
        self.rows = list(rows)
        self.executed: list[str] = []

    def execute(self, sql: str, async_: bool = False) -> None:
        self.executed.append(sql)

    def poll(self) -> FakeStatus:
        return FakeStatus()

    def fetchmany(self, size: int) -> list[tuple[Any, ...]]:
        batch, self.rows = self.rows[:size], self.rows[size:]
        return batch

    def fetchall(self) -> list[tuple[Any, ...]]:
        rows, self.rows = self.rows, []
        return rows

    def cancel(self) -> None:
        return None


class FakeHiveConnection:
    def __init__(self, cursor: FakeHiveCursor) -> None:
        self._cursor = cursor

    def cursor(self) -> FakeHiveCursor:
        return self._cursor

    def close(self) -> None:
        return None


def hive_config() -> DatasourceConfig:
    return DatasourceConfig(id="dw", type="hive", host="hive", port=10000, database="dw")


def test_hive_query(monkeypatch: pytest.MonkeyPatch) -> None:
    cursor = FakeHiveCursor([(1,), (2,)])
    monkeypatch.setattr(HiveDatasource, "_connect", lambda self: FakeHiveConnection(cursor))
    datasource = HiveDatasource(hive_config())
    result = datasource.query(guard("hive", "select id from dw.orders"), 5)
    assert result.columns == ["id"]
    assert result.rows == [[1], [2]]
    assert "LIMIT 2" in cursor.executed[0]


def test_hive_sample_rejects_schema_outside_scope() -> None:
    datasource = HiveDatasource(hive_config())
    with pytest.raises(SQLPolicyError, match="outside the allowed schemas"):
        datasource.sample("secret.orders", 5)


def test_hive_describe_parses_partitions(monkeypatch: pytest.MonkeyPatch) -> None:
    rows = [
        ("id", "bigint", "订单 id"),
        ("dt", "string", "分区"),
        ("# Partition Information", None, None),
        ("dt", "string", "分区"),
    ]
    cursor = FakeHiveCursor(rows)
    monkeypatch.setattr(HiveDatasource, "_connect", lambda self: FakeHiveConnection(cursor))
    datasource = HiveDatasource(hive_config())
    payload = datasource.describe("dw.orders", 100)
    names = [column["name"] for column in payload["columns"]]
    assert names == ["id", "dt", "dt"]
    assert payload["columns"][1]["partition"] is False
    assert payload["columns"][2]["partition"] is True
