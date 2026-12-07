# 数据分析 Agent 设计（data-analyst + data-gateway）-261207

## 1. 背景与目标

平台需要一类「取数—分析—交付」的通用 Agent：用户用自然语言描述业务问题，Agent 自行摸清表结构、写只读 SQL、取数、计算指标、画图，交付 HTML/PDF 报告、CSV 与交互式看板。

难点不在对话，而在**数据接入的安全边界**与**交付物形态**：

- 数据库连接串、写权限、跨库越权都不能交给模型；
- 大结果集不能进上下文；
- 交互式图表无法走现有 `present_file` 通道（前端预览 iframe `sandbox=""` 禁止脚本）。

因此本设计把系统拆成三层：OAF 包（人设 + 技能 + MCP 连接器）、独立数据面服务 `data-gateway`（只读查询与安全裁决）、沙箱（计算与渲染）。

## 2. 范围

**做**：MySQL / Elasticsearch / Hive 三类数据源只读接入；schema 自省与抽样；SQL 校验与执行计划；大结果流式导出；报表/看板托管与签名下载；HTML/PDF/PNG/CSV 交付。

**不做**：写入与变更、DDL、用户级行列权限（v1 用每数据源统一只读账号）、SQL 编辑器 UI、数据血缘、查询结果缓存、网关自动清理报表（由 CronJob 兜底）。

## 3. 总体架构

```
用户 ── 浏览器 ──> 前端（chat + present_file/present_url）
                     │
                     └── agent-framework（业务面，OAF 包 data-analyst）
                              │  MCP streamableHttp + Bearer
                              ▼
                        data-gateway（数据面，2 副本无状态）
                              │  只读账号
                              ├──> MySQL / Elasticsearch / Hive
                              └──> 共享 PVC platform-data（导出与报表）
                                       ▲
沙箱（code-interpreter + 分析依赖）────┘  签名 URL 下载/上传
```

三条必须守住的边界：

1. **驱动与凭据不进 OAF 包**：包单文件上限 256KB，且凭据不得随包分发；驱动与连接串只在网关进程内。
2. **网关不参与对话**：它是纯工具服务，重启不影响已发布 Agent 服务本身（原则一）。
3. **签名 URL 双向代替长期凭证**：沙箱只拿短期 URL，拿不到网关 Token；浏览器只拿下载 URL。

## 4. data-gateway 设计

### 4.1 组成

| 模块 | 文件 | 职责 |
|------|------|------|
| 配置 | `config.py` / `models.py` | YAML 数据源配置、环境变量覆盖、pydantic 校验 |
| 适配器 | `datasources/{mysql,elasticsearch,hive}.py` | 统一的 `describe/search/sample/query/export/explain` 接口 |
| SQL 守卫 | `security.py` | 关键字白名单 + SQLGlot AST 校验 + schema/索引作用域 + 强制 LIMIT |
| 工具层 | `tools.py` | 10 个 MCP 工具 + 审计装饰器 |
| 存储 | `storage.py` | 文件登记、HMAC 签名 URL、CSV/Parquet 写入 |
| HTTP/MCP | `app.py` | streamableHttp `/mcp`、`/health`、`/files/{id}`、`/artifacts/{id}` |

### 4.2 工具契约

| 工具 | 用途 | 关键约束 |
|------|------|----------|
| `list_datasources` | 列出数据源与 scope | 入口工具，模型必须先调 |
| `describe_schema` | 无参列表；带 `object` 返回列/类型/注释/索引/分区 | 作用域内 |
| `search_schema` | 按关键字搜表名/列名/注释 | 关键字拒绝引号、反斜杠、分号 |
| `sample_rows` | 抽样 ≤50 行看真实值 | 标识符 + schema/索引作用域校验 |
| `validate_sql` | 方言解析 + 作用域校验 + 归一化 SQL | 只读、单语句 |
| `run_sql` | 执行并返回行（≤1000） | 超限 `truncated=true` |
| `explain_sql` | MySQL `EXPLAIN FORMAT=JSON` / Hive `EXPLAIN` / ES `_sql/translate` | 不跑数据 |
| `export_sql` | 流式导出 CSV/Parquet，返回签名 URL 与预览 | 上限 `max_export_rows` |
| `list_exports` | 近期导出记录（`kind=export`） | 带新签名的 URL |
| `create_upload_url` | 为报表签发一次性 PUT URL | 扩展名白名单、32MB 上限 |

设计取舍：工具**不返回全量行**。`export_sql` 只回元数据 + 前 10 行预览，模型据此判断是否继续，全量数据由沙箱 `curl` 拉取——这是控制上下文体量与防止数据外泄的关键。

### 4.3 只读安全模型（四层）

1. **账号层**：每数据源配置独立只读账号（`GRANT SELECT`），密码只经 `password_env` 引用环境变量/Secret。
2. **语句层**：首关键字白名单 `SELECT/WITH/SHOW/DESCRIBE/DESC/EXPLAIN`；正则拒绝 DML/DDL/`MSCK`/`LOAD DATA`/`OUTFILE` 等；拒绝 `FOR UPDATE`/`LOCK IN SHARE MODE`；拒绝多语句。
3. **AST 层**：SQLGlot 按方言解析（ES 无方言，按 `trino` 尽力解析 + 词法兜底），遍历 `exp.Table` 校验 schema 在 `allowed_schemas` 内、索引匹配 `allowed_indexes` 的 fnmatch 模式；CTE 名不计入。
4. **执行层**：MySQL/Hive 查询包成 `SELECT * FROM (<sql>) AS _oaf_gateway_limit LIMIT n`，ES 追加/覆盖 `LIMIT n`；连接级 statement timeout；导出行数与字节上限。

配套要求：`allowed_schemas` 是硬边界而非建议值；派生表要求列名唯一，已在 `nl2sql-mysql` 技能中明确写出（`a.id AS x, b.id AS y`），这是包装 LIMIT 的真实约束。

### 4.4 存储与签名 URL

共享 PVC `platform-data` 的 `data-gateway/exports/` 下平铺 `{file_id}.{ext}`，元数据落 `{file_id}.json`。

- `download`：`HMAC-SHA256(token, "download:{file_id}:{exp}")`，默认 1 小时；报表下载 7 天。
- `upload`：`HMAC-SHA256(token, "upload:{file_id}:{exp}:{file_name}")`，默认 15 分钟，**一次性**（已存在返回 409），文件名绑定防替换。
- 两个 base URL 分离：`GATEWAY_INTERNAL_BASE_URL`（集群内，给沙箱 `curl`）、`GATEWAY_PUBLIC_BASE_URL`（浏览器可达，给 `present_url`）。

不做对象存储：v1 用 PVC 足够，且跨集群导出场景已有自己的存储方案；后续需要多集群共享再换 S3 适配器，签名逻辑不变。

### 4.5 审计

每次工具调用输出一行 JSON：`tool / datasource / user / status(ok|rejected|error) / elapsed_ms / row_count / bytes / error`。`X-User-Id` 由 MCP 连接器 `userHeaders` 注入，模型不可伪造。拒绝（`rejected`）单独计数，便于发现越权探测。

## 5. OAF 包设计（demo/data-analyst）

### 5.1 人设

`AGENTS.md` 只写不可协商的铁律与工作流，把细节下沉到技能：先看数据再写 SQL、只读、大结果走导出、SQL 必须可复核、不猜口径、结论必须有数字支撑。工作流固定为：明确需求 → 选源摸结构 → 写 SQL 校验 → 取数 → 沙箱分析 → 交付 → 汇报。

### 5.2 技能拆分

| 技能 | 解决什么 |
|------|----------|
| `data-analysis-playbook` | 需求澄清四要素、口径模板、数据质量检查、七类常见陷阱 |
| `nl2sql-mysql` | 派生表包装约束、日期区间写法、窗口函数、EXPLAIN 判读 |
| `nl2sql-hive` | 分区裁剪优先、复杂类型展开、倾斜与超时处理 |
| `nl2sql-es` | 能力边界表（join/窗口函数不支持）、`.keyword` 聚合、时间格式 |
| `data-visualization` | 问题→图表映射、配色、中文字体、Plotly 自包含看板 |
| `report-builder` | 报告固定结构、自包含 HTML 模板、WeasyPrint PDF |

拆分原则：按**方言**拆而不是按任务拆，模型选源后只加载对应一份，避免三份方言混在一个技能里互相干扰。

### 5.3 MCP 连接器

`mcp-configs/data-gateway/config.yaml`：`streamableHttp` 指向集群内 Service；`auth: bearer` + `${GATEWAY_AUTH_TOKEN}` 由 agent-framework 从服务环境解析；`userHeaders: X-User-Id: userId`，缺失时 passthrough 不阻断；10 个工具全 `allow`（只读 + 签名 URL 已经构成约束，再叠人工确认会让多轮取数不可用）。

## 6. 沙箱镜像

`demo/data-analyst/sandbox-image/Dockerfile` 基于 `opensandbox/code-interpreter:v1.1.0`，补齐 `pandas / pyarrow / duckdb / matplotlib / plotly / jinja2 / weasyprint / openpyxl / tabulate` 与文泉驿中文字体（`fonts-wqy-zenhei` / `fonts-wqy-microhei`）、Pango/Cairo 运行库。镜像源经 `APT_MIRROR` / `PIP_INDEX_URL` 构建参数注入，离线/内网可切换。

- 保留基础镜像 ENTRYPOINT（execd 语义不变）。
- 依赖装独立 venv 并前置 PATH，不污染系统 Python。
- 中文字体是硬需求：缺失时 matplotlib 出方框、PDF 中文变空白。
- 内存/CPU 默认 2048MB / 2 核：4.8MB 级 Plotly 内联 JS 看板与 PDF 渲染都有峰值。

## 7. 部署

`manifests/data-gateway.yaml`：ConfigMap（数据源 YAML）+ Secret（Token 与库密码占位）+ Deployment（2 副本、非 root、只读根文件系统、挂 `platform-data`）+ Service + Ingress（`/data-gateway` rewrite 到 `/`，`proxy-body-size: 64m`）+ 报表清理 CronJob（7 天）。

`demo/data-analyst/deploy.sh`：构建网关镜像并 `ctr import` → apply 清单 → rollout → 构建沙箱镜像 → 打包 OAF 包上传 → 从 `oaf-release-agent-env` 复用 LLM/Checkpoint 配置派生服务 env → 发布/更新服务 → 轮询 `running`。`RECREATE=1` 先删后建，`down` 下线演示服务（保留网关）。

## 8. 交付通道决策

| 形态 | 通道 | 原因 |
|------|------|------|
| HTML 报告、PDF、PNG、CSV | `present_file` | 静态内容，前端可直接预览/下载 |
| 交互式看板（Plotly） | `create_upload_url` → 沙箱 `curl` 上传 → `present_url` | 前端预览 iframe `sandbox=""` 禁脚本；`present_url` 打开真实标签页可交互 |

`present_url` 的 URL 需与 Agent 同源才会走 internal 分支，否则走 external；网关经 Ingress 暴露为浏览器可达地址，因此统一走 external，无需同源。

否决方案：

- 把 Plotly JS 内联进 `present_file` 的 HTML：iframe 禁脚本，看板退化为静态图，失去交互价值。
- 网关直接接收 base64 文件内容：几 MB 的文件进模型上下文，token 成本与超时都不可接受。
- 复用 `present_file` 的 `/files/{id}` 代理：那是业务 Pod 本地存储，与网关共享 PVC 是两套 SSOT。

## 9. 架构约束核对

**原则一（控制面不碰业务面）**：网关是独立 Deployment，不写任何业务 K8s 资源；无 ownerReferences 指向平台对象；报表存储走 PVC 而非业务 Pod 本地盘。backend 重启不影响已发布 Agent，仅影响发布动作。

**原则二（业务面无状态 + 数据隔离）**：网关 2 副本无会话状态（MCP `stateless_http=True`），文件在共享 PVC，签名无服务端会话；导出文件名以 `file_id` 为主键，无跨租户共享键。多数据源隔离靠配置中每库独立账号与 schema 白名单，而非运行时推导。

## 10. 已知边界

1. **无用户级权限**：v1 所有用户共用数据源只读账号，行级/列级授权未实现；多租户场景需在网关增加按 `X-User-Id` 的行过滤策略。
2. **报表不自动回收**：仅 CronJob 按 mtime 7 天删除；`list_exports` 元数据 JSON 与文件同目录，清理后 URL 失效属预期。
3. **ES 方言为尽力解析**：SQLGlot 无 ES 方言，复杂语法可能误判；已在技能中约束写法，最终以 `_sql/translate` 报错为准。
4. **未做查询缓存与结果复用**：同一问题重复取数会重复扫库。
5. **未在真实集群验证**：本设计落地时本地无可达集群，网关与 MySQL 走 docker 真实冒烟（9 工具全通、导出下载、上传一次性），ES/Hive 适配器为 mock 单测；Ingress 与 deploy.sh 需在集群环境补一次真机验收。
6. **Hive 依赖可选安装**：`pyhive/thrift` 在 `[hive]` extra 里，镜像需显式安装才可用。

## 11. 验收

- 单测：`pytest` 56 例通过，`ruff check` 零告警；CI job「data-gateway 单测 (ruff + pytest)」。
- 真实冒烟（docker MySQL + 本地网关）：`list_datasources` / `describe_schema` / `search_schema` / `sample_rows` / `validate_sql`（含写操作拒绝、越界 schema 拒绝）/ `run_sql` / `explain_sql` / `export_sql` + 签名下载 / `list_exports` / `create_upload_url` + PUT + 下载 + 重放 409，全部通过，审计日志含 `ok/rejected`。
- 本地无集群验证（`demo/data-analyst/scripts/local-demo.sh`）：Docker MySQL + 真实网关跑通 21 项断言，静态报告与可交互看板经签名 URL 在浏览器打开验证（看板 JS 生效、报告 0 脚本）。
- 集群验收（待补）：`deploy.sh` → 服务 `running` → 对话完成一次 MySQL 取数并交付 HTML 报告与交互看板。
