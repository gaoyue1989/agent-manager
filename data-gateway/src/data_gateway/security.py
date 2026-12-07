from __future__ import annotations

import re
from dataclasses import dataclass, field
from fnmatch import fnmatch

import sqlglot
from sqlglot import exp


class SQLPolicyError(ValueError):
    pass


SQLGLOT_DIALECT = {"mysql": "mysql", "hive": "hive", "elasticsearch": "trino"}
ALLOWED_FIRST_KEYWORDS = {"SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "EXPLAIN"}
FORBIDDEN_PATTERN = re.compile(
    r"\b(INSERT|UPDATE|DELETE|MERGE|DROP|ALTER|CREATE|TRUNCATE|GRANT|REVOKE|LOAD|OUTFILE|DUMPFILE|"
    r"CALL|SET|USE|KILL|SHUTDOWN|MSCK|REFRESH|ANALYZE|OPTIMIZE|VACUUM|ATTACH|DETACH|COPY|EXPORT|"
    r"UNLOAD|REPLACE|RENAME)\b",
    re.IGNORECASE,
)
LOCK_PATTERN = re.compile(r"\bFOR\s+UPDATE\b|\bLOCK\s+IN\s+SHARE\s+MODE\b", re.IGNORECASE)
COMMENT_PATTERN = re.compile(r"^\s*(?:--[^\n]*(?:\n|$)|#[^\n]*(?:\n|$)|/\*.*?\*/)", re.DOTALL)


@dataclass(frozen=True)
class GuardedSQL:
    datasource: str
    statement_type: str
    original: str
    normalized: str
    executable: str
    is_query: bool
    warnings: tuple[str, ...] = field(default_factory=tuple)


def strip_sql(sql: str) -> str:
    text = sql.strip()
    while text.endswith(";"):
        text = text[:-1].rstrip()
    if not text:
        raise SQLPolicyError("SQL is empty")
    return text


def first_keyword(sql: str) -> str:
    text = sql
    while True:
        match = COMMENT_PATTERN.match(text)
        if not match:
            break
        text = text[match.end():]
    match = re.match(r"[A-Za-z]+", text.lstrip())
    return match.group(0).upper() if match else ""


def _cte_names(statement: exp.Expression) -> set[str]:
    return {cte.alias_or_name.lower() for cte in statement.find_all(exp.CTE) if cte.alias_or_name}


def _check_table_scope(
    statement: exp.Expression,
    allowed_schemas: list[str],
    default_database: str | None,
    allowed_indexes: list[str],
    is_elasticsearch: bool,
) -> None:
    ctes = _cte_names(statement)
    for table in statement.find_all(exp.Table):
        name = table.name.lower() if table.name else ""
        if not name or name in ctes:
            continue
        if is_elasticsearch:
            if allowed_indexes and not any(fnmatch(name, pattern.lower()) for pattern in allowed_indexes):
                raise SQLPolicyError(f"index {name!r} is outside the allowed index patterns")
            continue
        schema = table.db.lower() if table.db else ""
        if allowed_schemas:
            if schema and schema not in allowed_schemas:
                raise SQLPolicyError(f"schema {schema!r} is outside the allowed schemas")
            if not schema and default_database and default_database not in allowed_schemas:
                raise SQLPolicyError(f"default database {default_database!r} is outside the allowed schemas")


def _check_read_only(sql: str) -> None:
    if FORBIDDEN_PATTERN.search(sql):
        token = FORBIDDEN_PATTERN.search(sql)
        raise SQLPolicyError(f"statement keyword {token.group(0).upper()!r} is not allowed")
    if LOCK_PATTERN.search(sql):
        raise SQLPolicyError("row locking clauses are not allowed")


def _parse(dialect: str, sql: str) -> list[exp.Expression]:
    try:
        return sqlglot.parse(sql, read=dialect)
    except sqlglot.errors.ParseError as exc:
        raise SQLPolicyError(f"SQL parse error: {exc}") from exc


def guard_sql(
    *,
    datasource: str,
    datasource_type: str,
    sql: str,
    limit: int,
    allowed_schemas: list[str] | None = None,
    default_database: str | None = None,
    allowed_indexes: list[str] | None = None,
) -> GuardedSQL:
    text = strip_sql(sql)
    keyword = first_keyword(text)
    if keyword not in ALLOWED_FIRST_KEYWORDS:
        raise SQLPolicyError(f"only read-only statements are allowed, got {keyword or 'unknown'}")
    _check_read_only(text)
    schemas = [schema.lower() for schema in (allowed_schemas or [])]
    indexes = [index.lower() for index in (allowed_indexes or [])]
    warnings: list[str] = []
    is_elasticsearch = datasource_type == "elasticsearch"

    if is_elasticsearch:
        if ";" in text:
            raise SQLPolicyError("multiple statements are not allowed")
        parsed: list[exp.Expression] = []
        try:
            parsed = _parse("trino", text)
        except SQLPolicyError as exc:
            warnings.append(f"SQL is accepted by lexical checks only: {exc}")
        statement_type = "query" if keyword in {"SELECT", "WITH"} else keyword.lower()
        is_query = statement_type == "query"
        if parsed:
            if len(parsed) != 1:
                raise SQLPolicyError("multiple statements are not allowed")
            _check_table_scope(parsed[0], schemas, default_database, indexes, True)
        normalized = text
    else:
        dialect = SQLGLOT_DIALECT[datasource_type]
        parsed = _parse(dialect, text)
        if len(parsed) != 1:
            raise SQLPolicyError("multiple statements are not allowed")
        statement = parsed[0]
        if isinstance(statement, (exp.Select, exp.Union, exp.Subquery)):
            statement_type = "query"
            is_query = True
        elif isinstance(statement, (exp.Describe, exp.Show)):
            statement_type = statement.key
            is_query = False
        elif isinstance(statement, exp.Command) and keyword in {"SHOW", "DESCRIBE", "DESC", "EXPLAIN"}:
            statement_type = keyword.lower()
            is_query = False
        else:
            raise SQLPolicyError(f"statement type {type(statement).__name__} is not allowed")
        _check_table_scope(statement, schemas, default_database, indexes, False)
        normalized = statement.sql(dialect=dialect)

    executable = text
    if is_query:
        if is_elasticsearch:
            if not re.search(r"\blimit\b", text, re.IGNORECASE):
                executable = f"{text}\nLIMIT {limit}"
        else:
            executable = f"SELECT * FROM (\n{text}\n) AS _oaf_gateway_limit\nLIMIT {limit}"

    return GuardedSQL(
        datasource=datasource,
        statement_type=statement_type,
        original=text,
        normalized=normalized,
        executable=executable,
        is_query=is_query,
        warnings=tuple(warnings),
    )


def validate_identifier(name: str, *, allow_pattern: bool = False) -> str:
    text = name.strip()
    pattern = r"^[A-Za-z0-9_\-*]+(\.[A-Za-z0-9_\-*]+)?$" if allow_pattern else r"^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)?$"
    if not re.match(pattern, text):
        raise SQLPolicyError(f"invalid identifier: {name!r}")
    return text
