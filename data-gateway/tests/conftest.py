from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest

from data_gateway.config import GatewaySettings
from data_gateway.datasources.base import Datasource
from data_gateway.models import DatasourceConfig, QueryResult
from data_gateway.security import GuardedSQL
from data_gateway.storage import write_export


class FakeDatasource(Datasource):
    def query(self, guarded: GuardedSQL, max_rows: int) -> QueryResult:
        rows = [[1, "a"], [2, "b"], [3, "c"]][:max_rows]
        return QueryResult(
            datasource=self.config.id,
            columns=["id", "name"],
            rows=rows,
            row_count=len(rows),
            truncated=3 > max_rows,
            elapsed_ms=1,
            sql=guarded.original,
        )

    def export(
        self,
        guarded: GuardedSQL,
        max_rows: int,
        path: Path,
        fmt: str,
    ) -> tuple[int, list[dict[str, Any]]]:
        return write_export(path, fmt, ["id", "name"], [[1, "a"], [2, "b"], [3, "c"]], max_rows)

    def describe(self, object_name: str | None, limit: int) -> dict[str, Any]:
        if object_name:
            return {"datasource": self.config.id, "object": object_name, "columns": [{"name": "id"}]}
        return {"datasource": self.config.id, "objects": [{"object": "sales.orders"}]}

    def search(self, keyword: str, limit: int) -> list[dict[str, Any]]:
        return [{"object": "sales.orders", "column": "id", "type": "int", "comment": ""}][:limit]

    def sample(self, object_name: str, limit: int) -> dict[str, Any]:
        return {"datasource": self.config.id, "object": object_name, "columns": ["id"], "rows": [[1]], "row_count": 1}

    def explain(self, guarded: GuardedSQL) -> dict[str, Any]:
        return {"datasource": self.config.id, "plan": "stub"}


class FakeRegistry:
    def __init__(self, configs: list[DatasourceConfig]) -> None:
        self._configs = {config.id: config for config in configs}

    def configs(self) -> list[DatasourceConfig]:
        return list(self._configs.values())

    def config(self, datasource_id: str) -> DatasourceConfig:
        from data_gateway.datasources import DatasourceError

        if datasource_id not in self._configs:
            raise DatasourceError(f"unknown datasource {datasource_id!r}")
        return self._configs[datasource_id]

    def get(self, datasource_id: str) -> Datasource:
        return FakeDatasource(self.config(datasource_id))

    def close(self) -> None:
        return None


@pytest.fixture
def settings(tmp_path: Path) -> GatewaySettings:
    return GatewaySettings(
        auth_token="secret",
        export_dir=tmp_path / "exports",
        public_base_url="http://gateway",
        internal_base_url="http://gateway",
        datasources=[DatasourceConfig(id="demo", type="mysql", host="db", port=1)],
    )


@pytest.fixture
def registry(settings: GatewaySettings) -> FakeRegistry:
    return FakeRegistry(settings.datasources)
