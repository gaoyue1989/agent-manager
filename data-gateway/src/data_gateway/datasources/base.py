from __future__ import annotations

from abc import ABC, abstractmethod
from pathlib import Path
from typing import Any

from ..models import DatasourceConfig, QueryResult
from ..security import GuardedSQL, SQLPolicyError


class DatasourceError(RuntimeError):
    pass


class Datasource(ABC):
    def __init__(self, config: DatasourceConfig) -> None:
        self.config = config

    @property
    def datasource_type(self) -> str:
        return self.config.type

    @abstractmethod
    def query(self, guarded: GuardedSQL, max_rows: int) -> QueryResult:
        raise NotImplementedError

    @abstractmethod
    def export(
        self,
        guarded: GuardedSQL,
        max_rows: int,
        path: Path,
        fmt: str,
    ) -> tuple[int, list[dict[str, Any]]]:
        raise NotImplementedError

    @abstractmethod
    def describe(self, object_name: str | None, limit: int) -> dict[str, Any]:
        raise NotImplementedError

    @abstractmethod
    def search(self, keyword: str, limit: int) -> list[dict[str, Any]]:
        raise NotImplementedError

    @abstractmethod
    def sample(self, object_name: str, limit: int) -> dict[str, Any]:
        raise NotImplementedError

    @abstractmethod
    def explain(self, guarded: GuardedSQL) -> dict[str, Any]:
        raise NotImplementedError

    def check_schema_scope(self, schema: str) -> None:
        allowed = [item.lower() for item in self.config.effective_schemas()]
        if schema and allowed and schema.lower() not in allowed:
            raise SQLPolicyError(f"schema {schema!r} is outside the allowed schemas")

    def close(self) -> None:
        return None
