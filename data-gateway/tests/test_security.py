from __future__ import annotations

import pytest

from data_gateway.models import DatasourceConfig
from data_gateway.security import SQLPolicyError, guard_sql, validate_identifier


def guard_mysql(sql: str, **kwargs):
    return guard_sql(
        datasource="demo",
        datasource_type="mysql",
        sql=sql,
        limit=10,
        allowed_schemas=["sales"],
        default_database="sales",
        **kwargs,
    )


def test_select_is_wrapped_with_limit() -> None:
    guarded = guard_mysql("select id, name from orders")
    assert guarded.is_query
    assert "LIMIT 10" in guarded.executable
    assert guarded.executable.startswith("SELECT * FROM (")


def test_cte_is_allowed() -> None:
    guarded = guard_mysql("with paid as (select id from orders where paid=1) select count(*) from paid")
    assert guarded.is_query
    assert guarded.statement_type == "query"


def test_show_describe_explain_are_allowed() -> None:
    assert guard_mysql("show tables").statement_type == "show"
    assert guard_mysql("describe orders").statement_type == "describe"
    assert guard_mysql("explain select * from orders").statement_type == "describe"


@pytest.mark.parametrize(
    "sql",
    [
        "insert into orders values (1)",
        "update orders set paid=1",
        "delete from orders",
        "drop table orders",
        "create table x (id int)",
        "select * from orders; select * from users",
        "select * from orders into outfile '/tmp/x'",
        "select * from orders for update",
        "set session sql_mode=''",
        "use other",
    ],
)
def test_write_statements_are_rejected(sql: str) -> None:
    with pytest.raises(SQLPolicyError):
        guard_mysql(sql)


def test_table_outside_allowed_schema_is_rejected() -> None:
    with pytest.raises(SQLPolicyError):
        guard_mysql("select * from hr.salary")


def test_table_inside_allowed_schema_is_allowed() -> None:
    guarded = guard_mysql("select * from sales.orders")
    assert guarded.is_query


def test_elasticsearch_appends_limit_and_checks_index_scope() -> None:
    guarded = guard_sql(
        datasource="logs",
        datasource_type="elasticsearch",
        sql='SELECT * FROM "app-logs-*"',
        limit=5,
        allowed_indexes=["app-logs-*"],
    )
    assert guarded.executable.endswith("LIMIT 5")
    with pytest.raises(SQLPolicyError):
        guard_sql(
            datasource="logs",
            datasource_type="elasticsearch",
            sql='SELECT * FROM "secret-*"',
            limit=5,
            allowed_indexes=["app-logs-*"],
        )


def test_elasticsearch_rejects_write() -> None:
    with pytest.raises(SQLPolicyError):
        guard_sql(
            datasource="logs",
            datasource_type="elasticsearch",
            sql="DELETE FROM logs",
            limit=5,
        )


def test_hive_statement_forms() -> None:
    guarded = guard_sql(
        datasource="dw",
        datasource_type="hive",
        sql="select dt, count(*) from dw.orders group by dt",
        limit=10,
        allowed_schemas=["dw"],
        default_database="dw",
    )
    assert "LIMIT 10" in guarded.executable
    with pytest.raises(SQLPolicyError):
        guard_sql(
            datasource="dw",
            datasource_type="hive",
            sql="msck repair table dw.orders",
            limit=10,
            allowed_schemas=["dw"],
            default_database="dw",
        )


def test_validate_identifier() -> None:
    assert validate_identifier("sales.orders") == "sales.orders"
    assert validate_identifier("app-logs-*", allow_pattern=True) == "app-logs-*"
    with pytest.raises(SQLPolicyError):
        validate_identifier("orders; drop table x")


def test_unknown_datasource_config_error() -> None:
    config = DatasourceConfig(id="x", type="mysql", host="h", port=1)
    assert config.effective_schemas() == []
