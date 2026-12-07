from __future__ import annotations

from ..models import DatasourceConfig
from .base import Datasource, DatasourceError
from .elasticsearch import ElasticsearchDatasource
from .hive import HiveDatasource
from .mysql import MySQLDatasource


def build_datasource(config: DatasourceConfig) -> Datasource:
    if config.type == "mysql":
        return MySQLDatasource(config)
    if config.type == "elasticsearch":
        return ElasticsearchDatasource(config)
    if config.type == "hive":
        return HiveDatasource(config)
    raise DatasourceError(f"unsupported datasource type: {config.type}")


class DatasourceRegistry:
    def __init__(self, configs: list[DatasourceConfig]) -> None:
        self._configs = {config.id: config for config in configs}
        self._instances: dict[str, Datasource] = {}

    def configs(self) -> list[DatasourceConfig]:
        return list(self._configs.values())

    def config(self, datasource_id: str) -> DatasourceConfig:
        config = self._configs.get(datasource_id)
        if config is None:
            raise DatasourceError(
                f"unknown datasource {datasource_id!r}; call list_datasources first"
            )
        return config

    def get(self, datasource_id: str) -> Datasource:
        instance = self._instances.get(datasource_id)
        if instance is None:
            instance = build_datasource(self.config(datasource_id))
            self._instances[datasource_id] = instance
        return instance

    def close(self) -> None:
        for instance in self._instances.values():
            instance.close()
        self._instances.clear()
