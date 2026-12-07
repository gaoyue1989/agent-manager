# data-analyst：企业数据分析师

用自然语言取数的 OAF Agent。模型负责理解需求、写 SQL、解释结果；`data-gateway` 负责只读数据接入与安全裁决；沙箱负责计算、画图与生成报告。

## 组成

| 部分 | 位置 | 职责 |
|------|------|------|
| OAF 包 | 本目录（`AGENTS.md` + `skills/` + `mcp-configs/`） | 分析师人设、方法论、方言/可视化/报告技能、MCP 连接器 |
| 数据网关 | [data-gateway](../../data-gateway) + [manifests/data-gateway.yaml](../../manifests/data-gateway.yaml) | MySQL/ES/Hive 只读查询、schema 自省、SQL 校验、导出与报表托管 |
| 沙箱镜像 | [sandbox-image/Dockerfile](sandbox-image/Dockerfile) | pandas/duckdb/matplotlib/plotly/jinja2/weasyprint + 文泉驿中文字体（`APT_MIRROR`/`PIP_INDEX_URL` 可切源） |

## 为什么拆成网关而不是连库工具塞进包里

OAF 包单文件上限 256KB，数据库驱动与三方依赖无法随包分发；同时只读校验、schema 白名单、导出与下载签名这些安全能力必须独立于模型。网关作为数据面服务常驻，Agent 通过 MCP 调用，权限边界清晰：模型只能提交 SQL，不能接触连接串与写权限。

## 能力矩阵

| 输入 | 输出 |
|------|------|
| 自然语言取数需求 | 只读 SQL + 数据预览 |
| 大结果集 | CSV/Parquet 导出（签名 URL 下载到沙箱） |
| 趋势/构成/对比 | matplotlib PNG 图表 |
| 分析报告 | 自包含 HTML（前端可预览）/ PDF |
| 交互式看板 | Plotly 自包含 HTML，`present_url` 新标签页打开 |
| 明细数据 | CSV 下载 |

## 部署

```bash
# 1. 数据源只读账号（业务库示例，详见 data-gateway/README.md）
mysql -h <host> -uroot -p -e "
  CREATE USER IF NOT EXISTS 'readonly'@'%' IDENTIFIED BY '<password>';
  GRANT SELECT ON <db>.* TO 'readonly'@'%';"

# 2. 改网关清单：datasources.yaml（库/表白名单）与 secret 占位符
$EDITOR manifests/data-gateway.yaml

# 3. 一键构建并发布（网关 + 沙箱镜像 + OAF 包）
./demo/data-analyst/deploy.sh

# 4. 可选：灌演示数据（需要写权限账号）
mysql -h oaf-mysql.agent-platform.svc.cluster.local -uroot -p < demo/data-analyst/scripts/seed-demo.sql
```

发布后访问 `http://127.0.0.1:8911/agent/data-analyst/`。

## 本地验证（无集群）

不需要 kind / kubectl，只依赖 docker 与 python3：

```bash
./demo/data-analyst/scripts/local-demo.sh up       # 起 MySQL + 网关并跑完整链路
./demo/data-analyst/scripts/local-demo.sh restart  # 只重启网关（改代码/换数据源后）
./demo/data-analyst/scripts/local-demo.sh status   # 看容器/网关/报告
./demo/data-analyst/scripts/local-demo.sh down     # 停网关 + 删演示容器（报告保留）
```

脚本做的事：Docker MySQL 8.0（`dg-mysql`，:13306）灌 `seed-demo.sql` 并建只读账号 →
`data-gateway/.venv` 起网关（:18090，Bearer `devtoken`）→ 用 MCP 客户端跑一遍
取数、越权拒绝、导出下载、报表/看板上传 → 打印可点开的签名 URL。

覆盖的断言（21 项）：10 个工具在位、schema 自省、写操作拒绝、越界 schema 拒绝、
`sample_rows` 越界拒绝、执行计划、按天/渠道聚合、全量导出 + 签名下载、`list_exports`、
静态报告与交互看板生成并可下载（看板含 `<script>`，报告 0 个脚本）。

产物与日志：`demo/data-analyst/.runtime/`（`gateway.log` 为 JSON 审计行，`report/` 为交付文件）。

手工调用单个工具（与模型同一条 MCP 链路）：

```bash
GW=data-gateway/.venv/bin/python; CLI=demo/data-analyst/scripts/gw_cli.py
$GW $CLI                                                              # 列出工具
$GW $CLI describe_schema '{"datasource":"sales"}'
$GW $CLI run_sql '{"datasource":"sales","sql":"select status, count(*) as n from sales.orders group by status"}'
$GW $CLI validate_sql '{"datasource":"sales","sql":"drop table sales.orders"}'   # 期望被拒
```

接入自己的库（不改脚本、不重启演示库）：

```bash
export MY_DB_PASSWORD=...        # config 里 password_env 引用的变量
GATEWAY_CONFIG=/path/to/datasources.yaml ./demo/data-analyst/scripts/local-demo.sh restart
```

环境变量（deploy.sh 自动派生）：

| 变量 | 说明 |
|------|------|
| `GATEWAY_AUTH_TOKEN` | 网关 MCP Bearer Token，取自 `data-gateway-secret`，标记为 secretKey |
| `SANDBOX_ENABLED` / `SANDBOX_IMAGE` | 开启沙箱并指定分析镜像 |
| `SANDBOX_MEMORY_MB` / `SANDBOX_CPU_COUNT` | 4.8MB 的 Plotly 看板与 PDF 渲染需要余量，默认 2048MB / 2 核 |
| `LLM_*` / `CHECKPOINT_*` | 沿用 `oaf-release-agent-env` 的平台默认配置 |

## 数据源配置要点

- `allowed_schemas` / `allowed_indexes` 是硬边界：SQL 校验与表名解析都会拦截越界访问。
- `max_rows` 限制交互式查询返回行数，`max_export_rows` 限制单次导出，`statement_timeout_seconds` 限制执行时长。
- 密码只通过 `password_env` 引用环境变量，不写入 ConfigMap。
- 一个网关可接多个库；`list_datasources` 会带出每个库的 scope，模型据此选源。

## 安全边界

1. 只读账号兜底 + SQL 白名单（SELECT/WITH/SHOW/DESCRIBE/EXPLAIN）+ 单语句 + 强制 LIMIT。
2. 下载/上传统一走 HMAC 签名 URL：沙箱只拿到短期 URL，拿不到网关长期 Token。
3. MCP 端点 Bearer Token，`X-User-Id` 透传到审计日志。
4. 报表 HTML 由沙箱生成后上传网关托管，`present_url` 打开新标签页执行脚本；`present_file` 的预览 iframe 禁用脚本，只放静态内容。

## 目录

```
demo/data-analyst/
├── AGENTS.md                       # 分析师人设与工作流
├── mcp-configs/data-gateway/       # MCP 连接器（Bearer + userHeaders）
├── skills/
│   ├── data-analysis-playbook/     # 需求澄清、口径、数据质量
│   ├── nl2sql-mysql|es|hive/       # 方言写法与坑位
│   ├── data-visualization/         # 图表选型与可运行代码
│   └── report-builder/             # HTML/PDF 报告模板
├── sandbox-image/Dockerfile        # 分析沙箱镜像
├── scripts/
│   ├── local-demo.sh               # 本地无集群验证（起库/网关/跑链路）
│   ├── gw_cli.py                   # 手工调用单个网关工具（MCP）
│   ├── demo_flow.py                # MCP 全链路 + 报告/看板生成与上传
│   └── seed-demo.sql               # 演示数据（MySQL）
└── deploy.sh                       # 集群一键部署
```

设计与取舍见 [docs/design/data-analysis-agent-design-261207.md](../../docs/design/data-analysis-agent-design-261207.md)。
