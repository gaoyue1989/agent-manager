from __future__ import annotations

from pathlib import Path

import pytest

from data_gateway.config import load_settings


def write_config(tmp_path: Path, body: str) -> Path:
    path = tmp_path / "datasources.yaml"
    path.write_text(body, encoding="utf-8")
    return path


def test_loads_datasource_defaults(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("DEMO_PASSWORD", "pw")
    path = write_config(
        tmp_path,
        """
datasources:
  - id: demo
    type: mysql
    host: db
    username: readonly
    password_env: DEMO_PASSWORD
""",
    )
    settings = load_settings(path)
    assert settings.datasources[0].port == 3306
    assert settings.datasource("demo") is not None
    assert settings.datasource("missing") is None


def test_missing_password_env_fails_fast(tmp_path: Path) -> None:
    path = write_config(
        tmp_path,
        """
datasources:
  - id: demo
    type: mysql
    host: db
    password_env: NOT_SET_PASSWORD
""",
    )
    with pytest.raises(SystemExit):
        load_settings(path)


def test_duplicate_ids_fail_fast(tmp_path: Path) -> None:
    path = write_config(
        tmp_path,
        """
datasources:
  - {id: demo, type: mysql, host: db}
  - {id: demo, type: mysql, host: db2}
""",
    )
    with pytest.raises(SystemExit):
        load_settings(path)


def test_empty_datasources_fail_fast(tmp_path: Path) -> None:
    path = write_config(tmp_path, "datasources: []\n")
    with pytest.raises(SystemExit):
        load_settings(path)


def test_elasticsearch_requires_url(tmp_path: Path) -> None:
    path = write_config(
        tmp_path,
        """
datasources:
  - {id: logs, type: elasticsearch}
""",
    )
    with pytest.raises(SystemExit):
        load_settings(path)
