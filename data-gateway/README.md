# OAF Data Gateway

只读多数据源 MCP 网关，供 `data-analyst` 类 OAF Agent 调用。一个无状态服务同时接入 MySQL、Elasticsearch、Hive，向模型暴露 schema 自省、SQL 校验、查询、执行计划与导出能力；结果文件写共享存储，由签名 URL 交给沙箱下载分析。

## 职责边界

- 网关只做数据接入与安全裁决，不做 NL2SQL 推理。自然语言到 SQL 由 Agent 模型完成，schema、方言与语义层放在 OAF 包的 skills 里。
- 网关不保存用户数据，查询结果只落导出目录（共享 PVC）；元数据查询实时读取数据源。
- 只读：所有连接使用数据库只读账号，SQL 再经 AST/词法只读校验与 schema 白名单，二者互为防线。

## MCP 工具

| 工具 | 说明 |
|------|------|
| `list_datasources` | 列出数据源、类型、可访问范围与限额 |
| `describe_schema` | 无 object：列出表/索引；有 object：返回列、类型、注释、索引/分区 |
| `search_schema` | 按表名、列名、注释关键词搜索 |
| `sample_rows` | 取最多 50 行样本，了解枚举值与格式 |
| `validate_sql` | 方言解析、只读校验、schema 白名单、返回规范化 SQL |
| `explain_sql` | MySQL `EXPLAIN` / Hive `EXPLAIN` / ES `_sql/translate` |
| `run_sql` | 小结果查询，返回行数据并强制行数上限 |
| `export_sql` | 大结果流式导出 CSV/Parquet，返回签名下载 URL |
| `list_exports` | 近期导出记录 |
| `create_upload_url` | 为生成的报表（HTML/PDF/PNG）签发一次性 PUT URL |

## 运行

```bash
python3 -m venv .venv && . .venv/bin/activate
pip install -e ".[hive,parquet,dev]"
pytest -q
GATEWAY_CONFIG=config/datasources.example.yaml python -m data_gateway
```

MCP 端点：`POST /mcp`（streamable HTTP），健康检查 `GET /health`；文件下载 `GET /files/{file_id}?exp=&sig=`；报表上传 `PUT /artifacts/{file_id}?exp=&name=&sig=`（一次性）。

## 配置

数据源清单见 `config/datasources.example.yaml`。关键约定：

- 密码只经 `password_env` 引用环境变量，不写入配置文件。
- `allowed_schemas` / `allowed_indexes` 是查询范围白名单，同时在 SQL 校验层拦截越界表。
- MySQL/Hive 默认端口分别为 3306/10000；ES 使用 `url`。
- `max_rows` 限制交互式查询，`max_export_rows` 限制导出；`statement_timeout_seconds` 限制语句时长。

环境变量：

| 变量 | 默认 | 说明 |
|------|------|------|
| `GATEWAY_CONFIG` | `/config/datasources.yaml` | 数据源配置路径 |
| `GATEWAY_AUTH_TOKEN` | 空 | MCP Bearer Token 兼签名 URL 的 HMAC 密钥；生产必填 |
| `GATEWAY_EXPORT_DIR` | `/data/exports` | 导出与报表目录，需挂共享存储 |
| `GATEWAY_PUBLIC_BASE_URL` | `http://127.0.0.1:8080` | 浏览器可达的下载前缀（Ingress/NodePort） |
| `GATEWAY_INTERNAL_BASE_URL` | `http://127.0.0.1:8080` | 集群内上报下载/上传 URL 前缀（沙箱 curl 用） |
| `GATEWAY_ARTIFACT_TTL_SECONDS` | `604800` | 报表下载链接有效期（7 天） |
| `GATEWAY_MAX_ARTIFACT_BYTES` | `33554432` | 单份上传报表体积上限（32MB） |
| `GATEWAY_HOST` / `GATEWAY_PORT` | `0.0.0.0` / `8080` | 监听地址 |
| `GATEWAY_LOG_LEVEL` | `INFO` | 日志级别，审计日志为 JSON 行 |

## 安全模型

- 只读账号是兜底：即使校验被绕过，数据库也不允许写。
- 语句白名单 + 单语句 + 禁止 DML/DDL/锁定子句/`INTO OUTFILE`；SELECT 外层强制 LIMIT。
- schema/index 白名单在 AST 层裁决（MySQL/Hive）与 fnmatch（ES）。
- `/files` 用 HMAC 签名 URL，默认 1 小时有效；MCP 端点用 Bearer Token。
- 审计日志记录工具、数据源、用户头、SQL、行数、耗时、状态，不记录密码。

## 部署

`manifests/data-gateway.yaml` 提供 Deployment（2 副本）、Service、ConfigMap、Secret 占位符，导出目录挂 `platform-data` PVC 的 `data-gateway/exports` 子路径。镜像构建：`make docker-build`。

## 已知边界

- ES SQL 的方言校验是尽力而为（SQLGlot 无 ES 方言），只读由 `_sql` API 本身与索引白名单保证。
- MySQL SELECT 外层包 `SELECT * FROM (...)`，重复列名或含 `FOR UPDATE` 的语句会被拒绝，请改用显式别名。
- Hive Kerberos 依赖 `auth: KERBEROS` + `kerberos_service_name`，镜像内需额外安装 kerberos 客户端库。
- 导出文件目前不自动清理，建议用 CronJob 按 `GATEWAY_EXPORT_DIR` 的 mtime 清理。
