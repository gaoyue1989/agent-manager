# Nacos 技能源（nacos-skill-sync）设计文档

- 文档状态：前十二期设计与实现均已完成并部署（当前部署：backend v11 / nacos-skill-sync 0.1.5 / frontend v22；部署镜像与清单见 §11）；分支 `nacos-skill-sync-multi-source` 已合并全部关联分支并提交统一 PR 待合入 master。阶段：一 初始落地（backend v6 / syncer 0.1.1 / frontend v10）；二 页面化配置；三 全量自动发现；四 控制台技能展示（frontend v10）；五 多同步源 + 每源验证（backend v7 / syncer 0.1.3 / frontend v11）；六 每源独立目标服务（backend v8 / syncer 0.1.4 / frontend v12）；七 同步源自定义名称（backend v9 / frontend v13）；八 逐源保存 + 目标可空 + 移除确认（backend v10 / frontend v18）；九 控制台技能列表分页（frontend v19）；十 控制台技能列表检索（frontend v20）；十一 未配置 S3 目标提示（frontend v21）；十二 技能同步页游标分页与检索（frontend v22）；另含同步器写闸默认改为 APPLY=true / ALLOWLIST=*（syncer 0.1.5）、平台新建包预建 skills/（backend v11）、同步器部署移除 env 代理兜底与 nacos-skill-proxy 文档归档（§12）。
- 关联分支：`nacos-skill-sync`、`nacos-skill-sync-page-config`、`nacos-skill-sync-auto-discover`、`agent-skills-tab`、`nacos-skill-sync-multi-source`
- 关联文档：[nacos-skill-sync-changes-261222.md](nacos-skill-sync-changes-261222.md)（全部变更记录与提交对照）、[../../nacos-skill-sync/README.md](../../nacos-skill-sync/README.md)（环境变量、指标、告警与排障手册）、[user-skill-admin-design.md](user-skill-admin-design.md)（L4 用户技能管理面）

## 1. 背景与目标

### 1.1 背景

平台托管的 Agent 服务运行在 agent-framework 上，技能来源有两类：OAF 包内置技能（L2，`/config/skills`）与用户技能（L4）。业务侧在 Nacos AI skills 中沉淀了一批市场技能，需要将其作为平台技能源同步到目标 Agent 服务的技能目录，并经目标服务既有的 `/skills/batch` 写入口进入 S3 技能托管链路；平台与同步器在任何情况下都不直连 Nacos，只经 `nacos-skill-proxy` 的只读接口访问。

此前这条链路由一个独立同步器和控制面表结构承载，首版依赖人工维护的「服务-技能绑定表」与版本 pin，存在运维成本高、同步源凭据只能写在部署环境变量、无法在页面验证配置正确性、技能版本追新不自动、控制台看不到同步技能等问题。本设计在既有链路上分十二期演进为：控制面页面化配置 + 全量自动发现 + 多同步源 + 每源验证 + 控制台技能展示 + 同步源独立目标服务 + 同步源自定义名称（仅控制面展示与识别，不进入同步器运行时）。

### 1.2 目标与需求

| # | 需求 | 设计落点 |
|---|---|---|
| R1 | Nacos 技能可同步到指定 Agent 服务 | 独立同步器 `nacos-skill-sync` + 目标服务 `POST /skills/batch` 写入口 + 控制面游标 `nacos_skill_cursor` |
| R2 | 同步源连接配置可在控制台页面维护并动态生效 | 配置表 + 源表 + 口令加密；同步器每轮拉取 `/runtime`，按指纹热重建代理客户端 |
| R3 | 同步源支持多个（各自 baseUrl / namespace / 账号 / 口令 / 超时） | `nacos_skill_sync_source` 表（1–10 个，`sort_order` 即优先级）+ `/config` 的 `sources[]` 整表替换 + 页面源卡片 |
| R4 | 每个同步源可一键验证 url / namespace / 账号 / 口令正确性 | `POST /api/v1/admin/skill-sync/verify` 真实调用 `skills/list`，返回枚举化诊断结果 |
| R5 | 同步范围全量自动发现、版本自动追新 | 每轮分页拉取 `skills/list`；按 `labels.latest`（缺失回退最高 online 版本）解析；快速路径稳态零 Detail |
| R6 | 多源同名技能行为确定，且升级/回滚不重推、不误淘汰 | 先声明者胜 + `blocked_conflict`；游标主键加 `source_id`、旧行归 1；`/runtime` 双字段兼容；写闸仅在 env |
| R7 | 控制台技能 tab 可见同步到目标服务的全部技能 | 包级区块改调运行时 `GET /skills`（实时扫描 `/config/skills` ∪ frontmatter） |
| R8 | 每个同步源可单独配置目标服务，且一个目标服务只能绑定一个同步源 | `nacos_skill_sync_source.target_services`（每源 0–20 个）；`PUT /config` 跨源唯一校验；`/runtime` schemaVersion 4 每源下发 `targets`；同步器按源目标同步；页面源卡片内嵌目标多选，已绑定其他源的目标禁用 |
| R9 | 每个同步源可在页面自定义名称，用于页面标题、目标绑定归属与错误提示识别 | `nacos_skill_sync_source.name`（可选、trim 后 ≤64 字符、非空时组内唯一、空则显示默认 `同步源 #N`）；`/config` 的 `sources[].name`；页面名称输入 `sync-source-name` 与标题/归属展示 |

### 1.3 非目标

- 不做同一目标上按源分目录的技能隔离（目标端技能以名称为键，同名唯一）；目标服务已按源独占绑定，跨源同名冲突仅在旧后端或共享目标场景出现。
- 不在页面暴露写开关与调度参数：`NACOS_SYNC_APPLY` / `NACOS_SYNC_ALLOWLIST` / `NACOS_SYNC_EVICT` 与 `INTERVAL` / `JITTER` / `ROUND_TIMEOUT` / `MAX_BATCH*` / `MAX_ZIP_BYTES` 等仍只由部署环境变量决定。
- 不提供「0 源 = 停用同步」开关；不保留 verify 结果缓存或历史；不引入新依赖。
- 同步器只经代理的只读接口（`skills/list`、`skills` 详情、`version/download`）访问 Nacos，不直连 Nacos。
- 同步源名称仅用于控制面展示与识别，不进入 `/runtime`、同步器日志（仍按 source id）、游标、冲突判定与指标；名称变更不会触发重推或游标重置。

## 2. 总体架构

### 2.1 组件与链路

```
/admin/skill-sync（控制台管理页）
  │ GET/PUT /config、GET /runtime、POST /verify、GET /targets、GET /cursor
  ▼
platform-backend（控制面，/api/v1/admin/skill-sync，RequireAdmin）
  │ 表：nacos_skill_sync_config（id=1，镜像源[0]）
  │     nacos_skill_sync_source（1..10，sort_order=优先级）
  │     nacos_skill_cursor（主键 source_id, namespace, skill_name, target_service）
  │ GET /runtime（明文源列表及每源 targets + 顶层 targets 并集）、GET/PUT /cursor
  ▼
nacos-skill-sync（独立 Go 模块，单副本 Deployment，仅 stdlib）
  │ GET /api/nacos/ai/skills/list、GET /api/nacos/ai/skills、
  │ GET /api/nacos/ai/skills/version/download（凭据只放 multipart body）
  ▼
nacos-skill-proxy → Nacos AI skills
  │ POST /skills/batch、DELETE /skills/{name}（写闸：APPLY + ALLOWLIST + EVICT）
  ▼
目标服务 oaf-{short}（agent-framework，S3 技能托管）
  │ GET /skills（控制台技能 tab 经 proxy.ts 反代直连）
  ▼
/console/agents/[id] 技能 tab
```

| 组件 | 位置 | 职责 |
|---|---|---|
| 控制面 | `backend/internal/service/skillsync*.go`、`internal/handler/skillsync.go`、`internal/store/model.go` / `migrate*.go` | 配置与源管理、口令加解密、`/runtime` 投影、目标服务判定、游标读写、verify 校验 |
| 同步器 | `nacos-skill-sync/` | 每轮拉运行时配置与游标 → 逐源分页发现 → 版本判定 → 批推/淘汰 → 按源刷游标 → 指标与日志 |
| 同步器部署物 | `manifests/nacos-skill-sync-deployment.yaml`、`charts/nacos-skill-sync/`、`Makefile` | 单副本（`Recreate`）、`/healthz` 与 `/metrics` 监听 `:9090`、Secret 仅保留控制面令牌 `control-auth-token`（同步源代理地址与凭据统一由页面配置经 `/runtime` 下发，部署清单不再设置 `NACOS_SYNC_PROXY_*` / `NACOS_SYNC_NAMESPACE` env 兜底） |
| 管理页 | `frontend/src/app/(admin)/admin/skill-sync/page.tsx`、`src/lib/skill-sync.ts`、`src/lib/api.ts` | 同步源卡片、每源验证、每源目标服务多选（跨源互斥）、生效目标（含源归属）与游标表（含源列） |
| 控制台展示 | `frontend/src/app/(console)/console/agents/[id]/page.tsx`、`src/lib/agent-skills.ts`、`src/proxy.ts` | 技能 tab 包级区块调运行时 `GET /skills` |
| 测试 | `e2e/nacos-skill-sync-e2e.sh`、`e2e/mock-skill-proxy.py`、`e2e/mock-skill-sync-control.py` | 双 mock 自举 33 场景（S1–S29 + S11b + S30–S32） |

### 2.2 nacos-skill-proxy 接口详情

平台访问 Nacos AI skills 的唯一通道是 `nacos-skill-proxy`（集群内默认地址 `http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080`，由页面同步源 `proxyBaseUrl` 配置；env `NACOS_SYNC_PROXY_BASE_URL` 仅作无页面配置时的兜底，本环境部署清单已不配置）。代理只暴露只读 GET 接口，平台使用其中 3 个：列表、详情、下载。同步器 `nacos-skill-sync/proxy_client.go` 是唯一完整调用方（`List` / `Detail` / `Download`），backend 的 `POST /verify` 只调用列表（`skillsync_verify.go`）。代理本身不做调用方鉴权，网络层隔离是唯一防线。

> 本地模拟环境搭建与验证（Nacos 3.2.2 启动/鉴权、`nacos-skill-proxy` 构建运行与实现说明、四个接口的完整契约与冒烟脚本、接入 agent-manager 同步源的端到端步骤）见 [nacos-skill-proxy-local-deploy-verify-261223.md](../nacos-skill-proxy-local-deploy-verify-261223.md)；接口摘要见 [nacos-skill-proxy-api-261223.md](../nacos-skill-proxy-api-261223.md)，工程说明见 [nacos-skill-proxy-261223.md](../nacos-skill-proxy-261223.md)。

#### 2.2.1 通用约定

| 项 | 约定 |
|---|---|
| 方法与路径 | 仅 `GET`；代理对 `POST` 返回 `{"code":"405","message":"不支持的请求方法: POST"}` |
| 凭据 | `Content-Type: multipart/form-data; boundary=...`，请求体只含 `username`、`password` 两个表单字段；query 不含任何凭据，日志与错误信息也不得出现凭据 |
| 业务参数 | 全部通过 query string 传递 |
| 响应信封 | `{"code":"0","message":"...","data":...}`，`code` 为字符串；业务成功/失败通常由 HTTP 200 + `code` 表达 |
| 非 2xx HTTP | 视为传输异常：同步器按 transient 重试（最多重试 3 次，退避 1s/2s/4s、单次封顶 30s）；verify 不重试，HTTP 状态进 `httpStatus`，响应非 JSON 信封时归 `upstream_error` |
| 单请求超时 | 同步器 = 源 `proxyTimeout`（必须 >20s，默认 30s）；verify = `min(proxyTimeout, 10s)` 且不低于 2s |
| 响应体上限 | 同步器 2xx 最多读 64 MiB；非 2xx 丢弃上限 1 MiB；verify 最多读 1 MiB |

#### 2.2.2 列表 `GET /api/nacos/ai/skills/list`

请求 query：

| 参数 | 必填 | 说明 |
|---|---|---|
| `namespaceId` | 是 | 同步源的 namespace（配置为空时归一为 `public`） |
| `pageNo` | 是 | 正整数，从 1 开始；`0` 返回 `code=20002`（parameter validate error） |
| `pageSize` | 否 | 代理默认 10 且不设上限；同步器固定 100，verify 传 1（只取 `total`） |

响应 `data`（示例值仅示意）：

```json
{
  "total": 174,
  "pageNo": 1,
  "pageSize": 100,
  "skills": [
    {
      "namespaceId": "public",
      "name": "brand-guidelines",
      "description": "brand guidelines skill",
      "updateTime": 1766000000000,
      "owner": "admin",
      "enable": true,
      "bizTags": [],
      "from": "local",
      "scope": "public",
      "labels": { "latest": "1.2.0" },
      "editingVersion": null,
      "reviewingVersion": null,
      "onlineCnt": 2,
      "downloadCount": 8
    }
  ]
}
```

- 列表项字段共 14 个：`namespaceId`、`name`、`description`、`updateTime`、`owner`、`enable`、`bizTags`、`from`、`scope`、`labels`、`editingVersion`、`reviewingVersion`、`onlineCnt`、`downloadCount`；**不含 `versions`**（需要版本清单时调详情）。
- 不存在的 namespace 返回合法空集：`code="0"`、`data.total=0`、`skills=[]`。
- 超出末页（如 `pageNo=99`）返回 `code="0"`、`data.total` 仍为真实值、`skills=[]`，因此不能用空 `skills` 推断 `total=0`。
- `enable` 与 `labels.latest` 是版本闸和快速路径的输入：列表项 `enable=false` 直接判 `disabled`；`enable=true` + `labels.latest` 非空 + 游标 `state=applied` 且 `resolvedVersion==latest` 可直接 `hit`（不调详情）。
- 分页完整性（`total` 各页一致、`pageNo` 回显、无重名、未收满 `total` 却出现空页、条目数越界等）由同步器 `discover.go` 在消费侧做 fail-closed 校验，见 §5.4；代理本身不做一致性保证。
- 实测 public namespace 全量 174 个技能：`enable=true` 100%、`labels` 仅 `latest` 键且全部有值、无重名；`pageSize=100` 时单页约 30–60 KB。

#### 2.2.3 详情 `GET /api/nacos/ai/skills`

请求 query：`namespaceId`（必填）、`skillName`（必填）；**不传 `version`**。

响应 `data`（`SkillDetail`，示例值仅示意）：

```json
{
  "namespaceId": "public",
  "name": "brand-guidelines",
  "description": "brand guidelines skill",
  "updateTime": 1766000000000,
  "owner": "admin",
  "enable": true,
  "bizTags": [],
  "from": "local",
  "scope": "public",
  "labels": { "latest": "1.2.0" },
  "editingVersion": null,
  "reviewingVersion": null,
  "onlineCnt": 2,
  "downloadCount": 8,
  "versions": [
    {
      "version": "1.1.0",
      "status": "online",
      "author": "admin",
      "commitMsg": "fix",
      "createTime": 1765900000000,
      "updateTime": 1765900000000,
      "downloadCount": 3
    },
    {
      "version": "1.2.0",
      "status": "online",
      "author": "admin",
      "commitMsg": "feat",
      "createTime": 1766000000000,
      "updateTime": 1766000000000,
      "downloadCount": 5
    }
  ]
}
```

- `versions[]` 元素字段：`version`、`status`、`author`、`commitMsg`、`createTime`、`updateTime`、`downloadCount`。
- 版本解析输入：`enable`、`labels.latest` 与 `versions[].status`（仅 `online` 可用；`labels.latest` 必须命中 `versions[].version`；无 `latest` 时回退最高 online 版本），见 §5.4。
- 技能不存在返回 `code="20004"`；列表中存在但详情返回 `20004` 视为上游竞态（单技能失败、不淘汰、不写游标，下轮重试）。
- 同一源同一轮内详情结果按 `namespace|name` 缓存，供多个 target 复用（详情 HTTP 次数与 target 数解耦）。

#### 2.2.4 下载 `GET /api/nacos/ai/skills/version/download`

请求 query：`namespaceId`、`skillName`、`version`（必填，通常取版本解析结果）。

成功响应（HTTP 200，`Content-Type` 以 `application/zip` 开头）：body 为技能 zip 字节；响应头：

| 响应头 | 说明 |
|---|---|
| `X-Nacos-Skill-Md5` | 32 位十六进制 MD5；缺失或格式非法时同步器对响应字节自行计算并记 `md5Source=local`，命中响应头时记 `md5Source=header` |
| `X-Nacos-Skill-Resolved-Version` | 实际解析到的版本；缺失时回退为请求的 `version` |

- 非 zip 响应（`Content-Type` 不以 `application/zip` 开头）按 JSON 信封解析：`20004` → 上游不存在（走淘汰判定）、`401/403` → 鉴权失败、`400/404/405` → 配置/请求错误、其他 `code` → transient；信封 `code="0"` 却非 zip → transient `not_zip`。
- 下载成功后进入 `zipcheck` 闸：`SKILL.md` 存在、名称口径校验、拒绝路径穿越与符号链接、包大小 ≤ `NACOS_SYNC_MAX_ZIP_BYTES`（默认 20 MiB）。
- 通过校验的 zip 经目标服务 `POST /skills/batch` 写入（multipart 字段 `files`，文件名 `<skill>.zip`；单批 ≤20 个且 ≤ `NACOS_SYNC_MAX_BATCH_BYTES` 默认 32 MiB）；淘汰走 `DELETE /skills/{name}`。

#### 2.2.5 错误码与平台处理

| 代理观测 | 同步器错误 | 同步器处理 | verify 的 `status` |
|---|---|---|---|
| `code="0"` + 合法 data/zip | 成功 | 正常推进 | `ok` |
| `code="20004"` | `ErrUpstreamNotFound` | 详情：单技能 `push_failed`、不写游标、不淘汰；下载：游标记 `upstream_missing`，仅当 `EVICT && APPLY && allowlisted` 且有 `appliedName` 才 `DELETE /skills/{name}` | `not_found` |
| `code="401"` / `"403"` | `ErrProxyAuth` | 不重试；该源本轮 abort（零推送、零删除、零游标写），`upstream_total{result="auth"}` | `auth_failed` |
| `code="400"` / `"404"` / `"405"` | `ErrProxyConfig` | 不重试；该源本轮 abort，`upstream_total{result="config"}`；404/405 绝不触发淘汰 | `config_error` |
| 其他 `code`（如 `"500"`、`"502"`、`"20002"`）、`code` 非字符串、JSON 解析失败、响应体读取失败 | `TransientError` | 重试 3 次（退避 1s/2s/4s）后该源本轮 abort，重试期间记 `upstream_total{result="retry"}`，耗尽记 `error` | `upstream_error` |
| 非 2xx HTTP、连接拒绝、DNS 失败、超时 | `TransientError{Code:"net"}` / 超时 | 同上；verify 区分 `timeout` 与 `network_error` | `timeout` / `network_error` |
| 下载 HTTP 200 但 `Content-Type` 非 zip 且信封 `code="0"` | `TransientError{Code:"not_zip"}` | 同 transient | —（verify 仅调用列表） |

- 同步器列表、详情、下载共用同一套信封分类与重试策略；列表失败或列表不完整只中止「该源」本轮（其余源继续，整轮记 `partial`），见 §5.3 与 §5.4。
- verify 只调用列表接口（`pageNo=1&pageSize=1`），不重试、不缓存；上游 HTTP 401/403 但响应体不是可解析 JSON 信封时按 `upstream_error` 处理（已知 Low 项，见 §10 R14）。
- `e2e/mock-skill-proxy.py` 额外提供 `/__stats`、`/__preset`、`/__reset` 供测试控制，不属于真实代理契约；本地 e2e 还断言请求方法为 GET、`Content-Type` 为 multipart、请求体含 `username`/`password` 且 query 不含凭据。

## 3. 数据模型与迁移

### 3.1 表结构

| 表 | 用途 | 关键字段 |
|---|---|---|
| `nacos_skill_sync_config` | 配置单行（`id=1`），保留版本与目标服务并集，并镜像源[0]旧 5 列以兼容旧后端/旧同步器 | `proxy_base_url`、`namespace`、`username`、`password_cipher`、`proxy_timeout`、`target_services`（JSON 数组文本，第六期起为各源目标并集的兼容镜像，事实源在各源行）、`version`（乐观锁）、`updated_by`、`updated_at` |
| `nacos_skill_sync_source` | 多同步源（1–10 个），`(sort_order ASC, id ASC)` 即优先级 | `id`、`name`（自定义名称，可空，trim 后 ≤64 字符；空=未命名，页面显示默认 `同步源 #N`）、`sort_order`（索引 `idx_source_sort`）、`proxy_base_url`、`namespace`、`username`、`password_cipher`、`proxy_timeout`、`target_services`（JSON 数组文本，每源 0–20 个，跨源互斥）、`created_at`、`updated_at` |
| `nacos_skill_cursor` | 同步游标，主键 `(source_id, namespace, skill_name, target_service)` | `md5`、`resolved_version`、`applied_version`、`applied_md5`、`applied_name`、`state`（索引 `idx_cursor_state`）、`last_error`、`updated_at` |
| `service_skill_bindings` | 首版绑定表，已停用读写；保留模型与数据仅用于升级回填与回滚安全 | `service_k8s_name`、`skill_namespace`、`skill_name`、`version_pin`、`label_pin`、`mode`、`enabled` |

- 游标 `state` 白名单：`pending`、`applied`、`failed`、`upstream_missing`、`evicted`、`skipped_not_s3`、`blocked_conflict`（第五期新增）。
- `source_id` 为 `uint` 主键首列，默认 `1`；游标 JSON 字段名为 `source`；旧 174 行迁移后全部归 `source_id=1`，不重推、不误淘汰。
- `(proxy_base_url, namespace)` 唯一性不建数据库唯一索引，改在配置行 `FOR UPDATE` 事务内由 service 层校验（避免 512+128 字符索引边界问题，错误信息可读）。目标服务跨源互斥（同一服务名只能出现在一个源的 `target_services`）同样在配置行锁事务内由 service 层校验，不建唯一索引。
- 源名称非空时在同一组同步源内唯一、trim 后按 rune 最多 64 字符，同样在配置行 `FOR UPDATE` 事务内由 service 层校验，不建唯一索引；请求缺省 `name`（含旧前端/旧单源请求）时已有源保留原名称、新源为空串，显式空串清空名称。名称不参与源唯一性（`(proxy_base_url, namespace)`）判定。

### 3.2 迁移与回填

`store.Open()` 顺序：`dedupPackageVersions` → `reshapeSkillSyncCursorKey`（`AutoMigrate` 之前）→ `AutoMigrate`（建 `nacos_skill_sync_source` 等，含新增列 `nacos_skill_sync_source.target_services` 与 `nacos_skill_sync_source.name`）→ `Backfill` → 路由装配。

`name` 列由 AutoMigrate 自动新增，存量行空串（未命名）即可，无需数据回填/迁移；旧同步器/旧前端不读该列。

`migrate_skill_sync_source.go` 的幂等步骤：

1. `reshapeSkillSyncCursorKey`（表重建状态机，MySQL DDL 隐式提交下可崩溃恢复）：
   1. 表已有 `source_id` 列 → 清理残留 `nacos_skill_cursor_legacy` 后返回（幂等闸门）；
   2. 仅有 `nacos_skill_cursor_legacy` 且无在线表 → 改回在线表名（恢复「已重命名未建新表」）；
   3. 两表并存 → 删除遗留表（以在线表为准）；
   4. 无在线表 → 返回 nil，交给 `AutoMigrate` 建新表（全新库）；
   5. 在线表改名 `nacos_skill_cursor_legacy`；sqlite 分支额外 `DROP INDEX IF EXISTS idx_cursor_state`（sqlite 索引名全库唯一，避免新表建同名索引失败）；
   6. 用新模型 `CreateTable`（复合主键 + 索引），`INSERT ... SELECT 1, ...` 拷贝旧行；
   7. 删除 `nacos_skill_cursor_legacy`。
2. `importLegacySkillSyncSource`（`Backfill` 末尾，紧随 `backfillSkillSyncTargetServices`）：源表为空、且 `nacos_skill_sync_config` 行 `id=1` 的 url / username / 密文均非空时，导入为 `id=1, sort_order=0` 的同步源（`created_at/updated_at` 沿用原配置行），并把父表 `target_services`（为空则 `"[]"`）写入该源；`name` 不设（空串，页面显示默认 `同步源 #1`）。
3. `backfillSkillSyncSourceTargetServices`（`Backfill` 末尾，紧随 `importLegacySkillSyncSource`，第六期新增）：仅当源表存在 `target_services IS NULL` 的行（AutoMigrate 给存量表加列留下的 NULL）时执行：读父表 `id=1` 的目标列表（解析失败/为空按空数组），按 `sort_order asc, id asc` 把父表目标写入第一个源、其余源写 `"[]"`，`UpdateColumn` 不改 `updated_at`；没有任何 NULL 行直接返回（严格幂等，不会覆盖显式 `""`/`"[]"`）。存量多源库升级时，原全局目标只归第一个源，其余源需在页面重新绑定目标后才能同步。

`backfillSkillSyncTargetServices`（第三期新增，位于 `importLegacySkillSyncSource` 之前）：先把配置行 `target_services IS NULL` 置空串；若配置行 `target_services` 为空，则从旧 `service_skill_bindings` 取 `DISTINCT service_k8s_name`（排序、最多 20 个）写入配置行，不改 `version` / `updated_by` / `updated_at`；旧表不存在时跳过。

## 4. 控制面 API 契约

全部端点挂载在 `/api/v1/admin/skill-sync`（`RequireAdmin`：`AUTH_TOKEN` 直通或 admin 角色 JWT）。校验失败返回 400，`version` 冲突返回 409，凭据密钥不可用/密文不可读返回 500；响应统一 `{code, message, data}` 信封。

| 端点 | schemaVersion | 说明 |
|---|---|---|
| `GET /config` | — | 脱敏配置视图：`configured`、`sources[]`（每项含 `name` 与 `targetServices`）、镜像字段、顶层 `targetServices`（各源并集，兼容旧前端）、`version`、`updatedBy`、`updatedAt`；绝不返回口令，只返回 `passwordConfigured` |
| `PUT /config` | — | 整表替换保存：`version` 必填乐观锁；`sources[]` 数组顺序即优先级；`id` 缺省为新增；缺失的旧源即删除；新源必填口令；旧源空口令沿用密文；`(proxyBaseUrl, namespace)` 去重；源数 1–10；每源 `name` 可选（`*string`：缺省/null 时已有源保留原名称、新源为空串；显式空串清空；trim 后 ≤64 字符；非空名称跨源唯一，重复返回 `sources[<i>]: name "<name>" is duplicated with sources[<j>]`，超长返回 `sources[<i>]: name must be at most 64 chars`）；每源 `targetServices` 0–20、去重、必须存在；同一目标服务跨源重复 400（`sources[<i>]: targetServices[<j>] "<name>" is already bound to sources[<k>]`）；允许所有源均为 0 个目标服务；请求无 `sources` 且现有源 ≤1 走旧单源兼容输入（顶层 `targetServices` 归该源，已有单源保留原 `name`），请求有 `sources` 且所有源均缺省 `targetServices` 时顶层列表落到 `sources[0]`，现有源 ≥2 且无 `sources` 时返回 400 |
| `GET /runtime` | `4` | 同步器每轮消费：`configVersion`、`sources[]`（含明文口令与各自的 `targets[]`：仅该源绑定且 `syncEnabled=true` 的目标，按该源配置顺序；**不输出 `name`**）、`config`（源[0] 镜像，未配置时为 `null`）、顶层 `targets[]`（所有源目标按源顺序去重的并集，兼容旧同步器）；任一源密文为空或解密失败 → 整个端点报错（fail-closed） |
| `GET /targets` | `2` | 目标服务列表；`includeDisabled=1` 返回选中的全部目标（页面展示用，含 `syncEnabled=false`）；其余只返回可同步目标 |
| `GET /cursor` | `2` | 行带 `source` 字段；支持 `?namespace=&skill=&state=&source=` 过滤（`source` 非法值 400）；按 `(source_id, namespace, skill_name, target_service)` 排序 |
| `PUT /cursor` | — | 行带 `source`（缺省或 0 兜底为排序第一的源 id；无源时 400）；单次最多 500 行；`state` 必须在白名单内；按四列主键 upsert |
| `POST /verify` | — | 用表单当前值真实校验单个源（见 §6.4），返回 HTTP 200 + 业务结果，仅参数非法返回 400 |

请求/响应示例（口令与密钥相关字段为占位符）：

```json
PUT /api/v1/admin/skill-sync/config
{
  "version": 7,
  "sources": [
    { "id": 1, "name": "生产 Nacos", "proxyBaseUrl": "http://proxy-a:18080", "namespace": "public",
      "username": "ro-user-a", "password": "", "proxyTimeout": "30s",
      "targetServices": ["oaf-verify-agent"] },
    { "name": "备源", "proxyBaseUrl": "http://proxy-b:18080", "namespace": "internal",
      "username": "ro-user-b", "password": "<placeholder>", "proxyTimeout": "45s",
      "targetServices": ["oaf-demo"] }
  ]
}
```

```json
GET /api/v1/admin/skill-sync/runtime
{
  "schemaVersion": 4,
  "generatedAt": "2026-12-22T08:00:00Z",
  "configVersion": 7,
  "sources": [
    { "id": 1, "proxyBaseUrl": "http://proxy-a:18080", "namespace": "public",
      "username": "ro-user-a", "password": "<placeholder>", "proxyTimeout": "30s",
      "targets": [
        { "service": "oaf-verify-agent", "shortName": "verify-agent", "workspaceId": 1,
          "baseUrl": "http://oaf-verify-agent-svc.agent-platform.svc.cluster.local:8100",
          "storageType": "s3", "syncEnabled": true }
      ] }
  ],
  "config": { "proxyBaseUrl": "http://proxy-a:18080", "namespace": "public",
              "username": "ro-user-a", "password": "<placeholder>", "proxyTimeout": "30s" },
  "targets": [
    { "service": "oaf-verify-agent", "shortName": "verify-agent", "workspaceId": 1,
      "baseUrl": "http://oaf-verify-agent-svc.agent-platform.svc.cluster.local:8100",
      "storageType": "s3", "syncEnabled": true }
  ]
}
```

## 5. 同步器设计

### 5.1 模块结构

| 文件 | 职责 |
|---|---|
| `main.go` | 配置解析与启动校验、日志器、HTTP 服务（`:9090` `/healthz` `/metrics`）、`ONCE` 模式与信号退出 |
| `loop.go` | `Syncer` 结构、`Loop` 退避与抖动、`RunOnce`、多源循环、逐 target 同步、游标刷新 |
| `control.go` | 控制面客户端：`GET /runtime`（404/405 识别为不支持 → env 兜底）、`GET /targets`、`GET/PUT /cursor` |
| `runtime_config.go` | 运行时源解析（`sources[]` / 旧 `config` / env / idle）、`proxySettings` 校验与指纹 |
| `proxy_client.go` | 代理只读接口客户端：`GET` + multipart 凭据、信封解析（`code` 为字符串）、错误分类、有界重试 |
| `discover.go` | `skills/list` 分页发现与完整性校验（`ErrListIncomplete`） |
| `gate.go` | 版本解析 `ResolveLatest`（`enable` 闸、`labels.latest`、最高 online 版本回退） |
| `plan.go` | 纯函数 `Decide`（游标状态 + 版本闸 + allowlist 写闸 → `hit` / `would_push` / `blocked` 等） |
| `push.go` | `BatchWriter`：按字节/数量分片调用 `POST /skills/batch`，淘汰调用 `DELETE /skills/{name}` |
| `cursor.go` | 游标键 `(source, namespace, skill, target)`、索引、批量变更收集与 pending 统计 |
| `zipcheck.go` | 技能包校验（`SKILL.md`、大小上限、ZipSlip） |
| `metrics.go` | Prometheus 文本格式指标渲染（15 项） |

### 5.2 单轮流程

```
RunOnce(ctx)
  ├─ roundCtx = WithTimeout(NACOS_SYNC_ROUND_TIMEOUT)
  ├─ GET /runtime（失败 → 本轮 error 并退避，不沿用上轮配置；404/405 → 视为不支持，走 env）
  ├─ resolveSources：sources[]（逐项校验）→ 旧 config 单源 id=1 → env 单源 id=1 → idle；
  │    源目标：schemaVersion >= 4 取各源 `sources[i].targets`，<= 3 回退顶层 `targets` 给所有源（按服务名排序）
  ├─ 非法源计 source_invalid；可用源为 0 且存在非法源 → fail-closed（不回落 env）
  ├─ applySources：按源指纹重建/复用代理客户端，runtime 消失的源清理缓存；
  │    并把缓存中的客户端回填到本轮 sources[i].Proxy（c5e1cc5e 修复：未回填时源对象 Proxy 为空）
  ├─ 计算所有源 targets 的唯一服务数作为 targets 指标；为 0 → targets_empty 结束（不调代理）
  ├─ GET /cursor 全量一次拉取并建索引（source==0 归一为 1）
  ├─ 按源顺序循环：
  │    ├─ 该源无绑定目标 → 跳过（action=source_skipped gateReason=no_targets，source_rounds_total{result="no_targets"}，不计失败）
  │    ├─ 剩余预算 < 10s → 跳过该源（budget_exhausted）
  │    ├─ runSourceRound：先 discoverSkills（完整列表）→ 登记该源抢占的技能名（按目标服务维度）
  │    │    → 逐该源 target 同步（快速路径/冲突判定/Detail/下载/推送/淘汰）
  │    │    → 任一源轮内致命错误（鉴权/契约/列表失败/列表不完整/轮超时）只 abort 该源
  │    └─ 源结束立即 flushCursors（该源本轮变更；失败仅影响该源，下轮幂等重推）
  └─ 汇总 cycle_total：全部成功 ok；部分源失败 partial；全部失败 error
```

### 5.3 运行时源解析与失败域

| 情形 | 行为 | 周期结果 |
|---|---|---|
| `/runtime` 返回 `sources[]` | 逐项校验，合格者按数组顺序（=优先级）入列，不合格者计入 `invalid` 并跳过；目标服务按 `schemaVersion >= 4` 取各源 `targets`，`<= 3`（旧后端）回退顶层 `targets` 给所有源 | 有可用源 → `ok`/`partial`；全非法 → `error`（fail-closed，不回落 env） |
| 某源 `targets` 为空（仅 schemaVersion 4） | 跳过该源本轮：不 discover、不抢占、不写游标；`action=source_skipped gateReason=no_targets`、`source_rounds_total{result="no_targets"}`，不计失败 | 其它源成功 → `ok`；不产生 `partial` |
| 所有源 `targets` 均为空 | 整轮 `targets_empty` 结束：零代理调用、零游标写入 | `ok`（或存在非法源时 `partial`） |
| `sources[]` 为空、`config` 存在（旧后端 v6 或旧契约） | 单源模式，`id=1`，用 `config` 连接四元组 | 同单源语义 |
| `sources[]` 与 `config` 都空、env 完整 | env 兜底单源 `id=1` | 同单源语义 |
| 都空且 env 不全 | idle 轮：零代理调用、零游标写入、进程不退出 | `idle` |
| runtime 拉取失败（网络/5xx/解码） | 本轮中止并退避，不沿用上一轮有效配置 | `error` |
| runtime 404/405 | 视为控制面不提供页面配置，回落 env 兜底（并回落 `GET /targets`） | 按兜底结果 |
| 源轮内被 abort（鉴权/配置/列表失败/列表不完整/超时） | 该源本轮已收集的游标变更整体丢弃（fail-closed），其余源继续；`source_rounds_total{result}` 记 `list_failed` / `round_aborted` | 其余源成功 → `partial` |
| 每源结束刷游标失败 | 该源本轮进度丢弃，下轮幂等重推；`source_rounds_total{result="cursor_upsert_failed"}` | `partial` |
| 后续源预算不足 | 跳过该源（`action=source_skipped gateReason=budget_exhausted`），已完成源游标已落盘 | `partial` |

- 源指纹包含 baseUrl / username / password / namespace / timeout，不包含源 id（仅改优先级不重建客户端）。
- 日志脱敏对全部源口令做替换。

### 5.4 全量发现与版本解析

- 发现：每轮对每个可用源调用 `GET /api/nacos/ai/skills/list?namespaceId=<该源 namespace>&pageNo=p&pageSize=100`，凭据同样只在 multipart body；上限 `listMaxPages=200`、`listMaxSkills=20000`。
- 完整性校验（任一违例 → `ErrListIncomplete` → 中止该源本轮，零推送零删除零游标）：`total` 非负且各页一致、`pageNo` 回显等于请求页、`pageSize>0` 且 `len(skills)<=pageSize`、技能名非空且去重、未收满 `total` 却出现空页、累计条数超过 `total`、超过页数/技能数上限。结果按技能名排序。
- 版本解析 `ResolveLatest`：
  1. 列表项 `enable=false` → `blocked(gateReason=disabled)`，不调 Detail；
  2. `labels.latest` 非空 → 必须命中 `versions[]`（否则 `version_missing`）且该版本 `status=online`（否则 `status_<status>`）；
  3. 缺失 `labels.latest` → 取所有 online 版本中的最高者（`x.y.z` 按数值比较；仅一方可解析时该方更大；都不可解析按字符串比较）；无 online 版本 → `no_online_version`；
  4. 版本闸失败统一记 `upstream_total{result="version_not_online"}`。
- 快速路径：列表项 `enable=true` + `labels.latest` 非空 + 游标 `state=applied` 且 `resolvedVersion == latest` → 直接 `hit`，不调 Detail（稳态轮 Detail=0）。`latest` 变化或游标非 `applied` 必然回 Detail 校验。
- 轮内 Detail 按 `namespace|name` 缓存，多 target 复用；列表每轮每个源只拉一次。

### 5.5 写闸与淘汰

| 闸 | 来源 | 行为 |
|---|---|---|
| `APPLY` | env `NACOS_SYNC_APPLY`（默认 `true`） | false → 需推送项记 `would_push`、游标写 `pending`，不下载不推送；dry-run 需显式设 `false` |
| `ALLOWLIST` | env `NACOS_SYNC_ALLOWLIST`（默认 `*`） | 条目 `service/skill`、`service/*` 或 `*`；未配置或空串回退默认 `*`；未命中 → `would_push(gateReason=not_allowlisted)`；`*/skill`、`*/*` 启动期报非法。多源模式目标由控制面页面决定，默认 `*` 放行全部控制面目标；写死单个服务通配会导致页面新绑定的目标被 `not_allowlisted` 静默拦截（见变更记录 §12） |
| `EVICT` | env `NACOS_SYNC_EVICT` | 仅当技能从**完整**列表中消失、游标属于当前源与当前 namespace、有 `appliedName`、`state!=evicted`，且 `EVICT&&APPLY&&allowlisted` 时调用 `DELETE /skills/{name}`；否则只把游标记 `upstream_missing` |
| 版本闸 | 上游 `enable` / `labels.latest` | 未过闸 → `blocked`，游标不变、不下载 |

- 淘汰只认「完整列表里消失」：列表失败/不完整一律不淘汰。
- burst 保险丝：同一目标单轮同一源消失候选 > 50 → 该源本轮全部拒绝删除（日志 `action=evict_refused gateReason=evict_burst_limit`）。
- 列表存在但 Detail 返回 `20004` → 单技能失败（`push_failed`），不写游标、不淘汰，下一轮重试。

### 5.6 多源同名冲突策略

- 术语：优先级 = `(sort_order ASC, id ASC)`；抢占集 = 某源本轮在自身 namespace 列表中发现的技能名集合（**与闸门结论无关**，先源同名技能即使 `disabled` / 未上线，名字仍归先源）。
- **冲突按目标服务维度判定（第六期）**：抢占记录为「源声明技能名 + 该源覆盖的目标服务集合」；`owner(name, targetService)` 只返回覆盖该目标的先声明源。因目标服务独占绑定，绑定到互不重叠目标的两个源出现同名技能互不冲突（各自推送成功、无 `blocked_conflict`）；仅当两源都覆盖同一目标（旧后端 schemaVersion <= 3 回退、或兼容场景共享目标）时先声明者胜。
- 后源同名项：游标状态 `blocked_conflict`、`lastError=name_conflict: owned by source <N>`；不下载、不推送、不淘汰；日志 `action=blocked gateReason=name_conflict source=<id>`；指标 `nacos_skill_sync_conflict_total` 与 `upstream_total{result="name_conflict"}`。状态与 `lastError` 未变时不重写游标（稳态零写放大）。
- 自愈与切换：先源移除该技能后，后源下一轮抢占不再被拦并恢复正常判定；源重排后新胜出源立即接管（一次覆盖写入）；源删除后其抢占集消失，其它源下一轮接管，已下发技能保留在目标端（不回收）。
- 淘汰与 `handleAbsent` 只在当前源名下匹配游标（`key.source == 当前源` 且 namespace 一致），不跨源淘汰。
- 目标改绑（目标服务从源 A 移到源 B）不回收源 A 已下发技能；源 B 对该目标无历史游标，下一轮按自身技能覆盖推送。

### 5.7 观测

指标共 15 项（Prometheus 文本格式，`/metrics`）：

| 指标 | 说明 |
|---|---|
| `nacos_skill_sync_cycle_total{result="ok\|idle\|partial\|error"}` | 轮次结果计数（`partial` 计入 `last_success`） |
| `nacos_skill_sync_cycle_duration_seconds` | 上一轮耗时 |
| `nacos_skill_sync_last_success_timestamp_seconds` | 最近成功轮时间戳（`ok` 与 `partial` 均刷新） |
| `nacos_skill_sync_targets` | 本轮所有源绑定的目标服务按服务名去重后的数量 |
| `nacos_skill_sync_pending` | 未推平的待推游标数（按 `(source, namespace, skill, target)`） |
| `nacos_skill_sync_config_version` | 当前生效页面配置版本（0 = 未使用页面配置） |
| `nacos_skill_sync_discovered` | 本轮发现技能数（跨源累加；每轮开始置零） |
| `nacos_skill_sync_skill_total{action=...}` | `hit/would_push/pushed/push_failed/blocked/upstream_missing/evicted/skipped_not_s3` |
| `nacos_skill_sync_upstream_total{result=...}` | `ok/not_found/auth/config/retry/error/disabled/version_not_online/name_conflict` |
| `nacos_skill_sync_target_unavailable_total{reason=...}` | `not_s3/unreachable/read_only` |
| `nacos_skill_sync_batch_total{service,result}` | 批量写结果 |
| `nacos_skill_sync_sources` | 本轮可用源数 |
| `nacos_skill_sync_source_rounds_total{result=...}` | 单源轮结果：`ok/list_failed/round_aborted/budget_exhausted/cursor_upsert_failed/config_invalid/no_targets` |
| `nacos_skill_sync_source_invalid_total{reason=...}` | 运行时源校验失败（`config_invalid`） |
| `nacos_skill_sync_conflict_total` | 同名冲突被拦截的 `(源, 技能, 目标)` 次数 |

- 日志每行 `ts= level= cycle= [source=] action= ...`（`source` 为空不输出）；`round_summary` 追加 `sources`、`sourcesInvalid`、`conflict`。
- 常用 `action`：`config_applied`、`config_missing`、`config_invalid`、`source_invalid`、`source_skipped`、`targets_empty`、`skills_discovered`、`list_failed`、`evict_refused`、`hit`、`would_push`、`pushed`、`push_failed`、`blocked`、`upstream_missing`、`evicted`、`skipped_not_s3`、`cursor_upsert`、`round_summary`、`round_aborted`。
- 告警注意：`cycle_total{result}` 判失败规则需允许 `partial`，否则单源故障会误报为全量失败。

## 6. 安全设计

### 6.1 口令存储与加密

- 同步源口令落库前使用 AES-256-GCM 加密：密钥材料为密钥字符串的 SHA-256（32 字节），12 字节随机 nonce，密文格式 `v1:base64(nonce||ciphertext||tag)`，无 AAD。
- 密钥回退链：`SKILL_SYNC_SECRET_KEY` → `AUTH_TOKEN` → `JWT_SECRET`，仅在 `backend/cmd/server/main.go` 一处展开后注入 `Core`；service 层只认该值（测试可直接赋值）。
- 密钥轮换（更换上述任一变量）后旧密文不可解：`/runtime` 返回 500 → 同步器 fail-closed；页面脱敏视图仍可读，重存一次口令即可恢复。`ErrSkillSyncKeyUnavailable`（无密钥）与 `ErrSkillSyncConfigUnreadable`（密文不可读）显式区分。

### 6.2 明文暴露面与凭据传递

- `GET /config`、`PUT /config`、`POST /verify` 响应均不返回口令，只返回 `passwordConfigured`；明文只出现在 `GET /runtime`（唯一消费者是同步器，仍在 `RequireAdmin` 内）。
- 同步器与 verify 调用代理时，凭据只放 `multipart/form-data` 请求体（`username` / `password` 字段），业务参数走 query；不加「降级到 query」的开关。
- 日志只打 `hasProxyCreds=<bool> proxyUserLen=N` 与源 id，不打用户名/口令；脱敏覆盖全部源口令；单测断言日志全量缓冲中不含口令明文。

### 6.3 凭据复用防越权（verify 空口令规则）

- 请求口令为空时，必须同时满足：带 `sourceId`、该源存在、请求 `proxyBaseUrl`（归一化后）与存储值逐字符相等、`username` 相等；否则返回 400。防止管理员拿源 1 的密文去探测任意 URL。
- 请求口令非空时以表单值覆盖，不读库中密文；`namespace` 允许不同（只影响 query，不泄凭据）。

### 6.4 验证接口（`POST /verify`）

- 真实调用 `GET {baseUrl}/api/nacos/ai/skills/list?namespaceId=<ns>&pageNo=1&pageSize=1`（凭据走 multipart body），响应体最多读取 1 MiB。
- 超时：`eff = min(proxyTimeout, 10s)` 且不低于 2s；**无重试**；不缓存，每次点击发一次真实请求。
- 结果字段：`ok`、`status`、`message`、`skillCount`、`durationMs`、`httpStatus`、`upstreamCode`、`checkedAt`。`status` 枚举：

| 观测 | status |
|---|---|
| HTTP 200 && 信封 `code=="0"` && `data.total` 合法 | `ok`（`skillCount=total`） |
| 信封 `code` ∈ {401,403} | `auth_failed` |
| 信封 `code` ∈ {400,404,405} | `config_error` |
| 信封 `code == "20004"` | `not_found` |
| 请求超时 | `timeout` |
| 连接失败/DNS 等传输错误 | `network_error` |
| 其他上游状态码、未预期 `code`、响应不可解析、`data` 缺失或 `total<0` | `upstream_error` |

- `message` 剔除控制字符、把长度 ≥4 的口令替换为 `<redacted>`、按 rune 截断至 160 字符；响应不回显 URL query、密文或明文口令。
- 仅请求参数非法返回 400；验证失败均为 HTTP 200 + `ok=false` + 枚举状态。日志仅记录 `source`、`status`、`durationMs`、`httpStatus`。
- SSRF 边界：该 URL 本就会被同步器周期访问（同输入同信任级），仍限制仅 `http/https`、单次、无重试、超时 ≤10s、只走 `list` 只读路径；`RequireAdmin` 限制主体，前端按钮在验证中禁用。

## 7. 前端设计

### 7.1 技能同步管理页 `/admin/skill-sync`

- 页面结构：顶部版本信息与消息行；「同步源配置」区（源卡片列表 + 计数 `N / 10` + `+ 添加同步源`）；每张源卡片内嵌该源的「目标服务」多选与独立「保存」按钮（逐源保存，无全局保存按钮）；配置冲突时显示刷新按钮；生效目标（含同步源归属列）/ 游标只读区。
- 每张源卡片（`data-testid="sync-source-card"`）：
  - 标题（`sync-source-title` 显示自定义名称，未命名显示默认 `同步源 #N`、`sync-source-id`、`sync-source-priority`）、字段 `sync-source-name`（自定义名称，可选，placeholder `可选，默认 同步源 #N`；改名走独立的 `updateSourceName`，不使验证结果过期）/ `sync-source-url` / `namespace` / `username` / `password` / `timeout`；
  - 「目标服务」子区（`sync-source-targets-hint`、`sync-source-targets-selected`、`sync-source-target-chip` / `-name` / `-remove`、`sync-source-target-search`、`sync-source-targets-picker`、`sync-source-targets-empty`，均带 `data-source-index`）：已选 chips（不存在标红 `data-missing="1"`）、每源独立搜索词；下拉选项沿用 `sync-target-option` / `sync-target-option-checkbox`，被其他源绑定的服务复选框禁用并追加文案「· 已绑定同步源「名称」」（未命名显示 `同步源 #N`，`data-bound-source-index`）；服务未配置 S3 技能存储（`envJson` 的 `SKILL_STORAGE_TYPE` 非 `s3`，含缺失/空串/非法 JSON）时选项尾部追加琥珀标记「未配置 S3」（`sync-target-option-non-s3`）；已选目标中存在未配置 S3 的服务时，在已选 chips 下方显示琥珀提示条（`sync-source-non-s3-hint`，文案含服务名列表、说明保存后不会同步、指引到「运维侧 → 服务 → 对应服务 → 环境变量」配置 S3 并滚动重启）；该提示不阻止保存（后端仍允许保存、由 `/runtime` 过滤非 `syncEnabled` 目标）；提示文案说明「一个目标服务只能绑定一个同步源；解绑、删除源或改绑不会回收已下发技能」；目标为空时显示提示「可不选目标服务，保存后该源暂不同步」；点击 chip 移除或在选择器中取消勾选已选目标时先弹出确认「确认从{同步源标识}移除目标服务「{服务名}」？保存后该源不再向该服务同步，已下发的技能不会被回收。」，取消则不修改表单；
  - 「验证」按钮（`sync-source-verify`，验证中禁用并显示「验证中…」）与验证结果行（`sync-source-verify-result`）：成功绿色（`通过 · N 个技能 · Xms`），失败红色（状态映射中文前缀 + 脱敏消息）；字段修改后结果标记「表单已修改，结果已过期」；
  - 「保存」按钮（`sync-source-save`，`data-source-index`，主按钮；当前源保存中显示「保存中…」，任何源保存期间禁用同页验证/保存/删除操作）：仅保存该源当前表单值；
  - 删除按钮（`sync-source-remove`，`data-source-index`；总源数 ≤ 1、当前为已保存源且已保存源数 ≤ 1、或写操作进行中时禁用；确认文案带 `sourceReferenceLabel`（`同步源「名称」` 或 `同步源 #N`），并告知「该源绑定的目标服务将被释放，已同步技能不回收；重新添加同一地址与 namespace 视为新源并重新推送」）。
- 验证点击流程：先客户端校验 `verifyPrecheckError(source, savedSourceFor(source, savedSnapshots))`（`validateSource(source, false)` 校验字段/口令长度，`canVerifySource` 在口令为空时要求该源已保存且 url/username 与已保存一致，失败不发请求）→ 调 `api.admin.skillSync.verify(buildVerifyPayload(source))` → HTTP 200 写结果；HTTP 400/500 生成失败结果展示；401 由请求层跳登录。已保存源（`id>0`）携带 `sourceId`，空口令以空字符串发送，由后端按 §6.3 校验并沿用已存凭据。
- 单源保存流程：勾选源卡片「保存」→ `savedFormSourcesFromView(config)` 取已保存基线，`planSingleSourceSave` 将当前源替换进基线（已有 `id` 按位置替换，新源追加末尾；其他源的未保存草稿不进入请求）→ `validateSingleSourceSave` 仅校验当前源（名称 trim 后 ≤64 字符、字段与口令规则、目标服务 0–20，允许清空任意源的目标服务，保存后该源暂不同步；所有源均为 0 目标也允许保存）并检查与基线其他源的名称唯一、`(url, namespace)` 去重、目标互斥、总源数 ≤10 → 目标服务并集增长二次确认 → `PUT /config`（整表基线 + 当前源 + 顶层并集 `targetServices`，带 `version`）→ 成功回填该卡（刷新 `id`/`passwordConfigured`、清空口令框与该源验证状态），其他卡未保存编辑保留；409 提示并发修改并提供刷新。保存后若全源目标并集为空，后端允许保存，同步器下一轮以 `targets_empty` 结束本轮不推送。
- 删除/新增流程：两类删除均先弹确认；新源（无 `id`）确认后仅移除本地卡片；已有源确认后以基线去掉该源并 `PUT /config` 持久化（已保存源数 ≤ 1 时按钮禁用；若竞态触发则提示「至少保留一个已保存的同步源，请先保存其他新同步源后再删除」）；`+ 添加同步源` 仅追加本地卡片，由该卡「保存」持久化。
- 生效目标表：新增「同步源」列（`sync-target-owner`，按 `config.sources` 的目标归属显示 `同步源「名称」`（未命名显示 `同步源 #N`），找不到显示 `—`）。
- 游标表：列含 source（`row.source ?? "—"`，`sync-cursor-source`）、namespace、skill、target、state（`blocked_conflict` 高亮，`sync-cursor-state`）、appliedVersion、updatedAt；支持按技能名检索（顶部输入框 `sync-cursors-search`，输入变化即过滤并回到第 1 页；纯函数 `filterSyncCursorsBySkillName` 对 `skillName` 做 trim + 小写包含匹配，空关键词返回全部；关键词非空显示「匹配 N 条」`sync-cursors-match-count`；有数据但无匹配时显示「未找到匹配「关键词」的游标」`sync-cursors-no-match`；`cursors.length === 0` 时仍显示「暂无游标」）；支持纯前端分页（复用 `paginateSkills`，默认 20 条/页、可选 10/20/50；页脚 `sync-cursors-pagination` 显示「共 N 条，第 X / Y 页」并带 `sync-cursors-page-size` / `sync-cursors-prev-page` / `sync-cursors-next-page`；`cursorKeyword` 或页大小变化时回到第 1 页；保存/刷新游标后若当前页越界，effect 将页码收敛到 `totalPages`；`total=0` 不渲染页脚）。
- 纯函数集中在 `src/lib/skill-sync.ts`（`SKILL_SYNC_SOURCE_LIMIT`、`SKILL_SYNC_SOURCE_NAME_LIMIT`、`blankSource`、`sourceKey`、`sourceDisplayName`、`sourceReferenceLabel`、`sourcesFromView`（旧后端把顶层目标回退到源[0]）、`savedSourcesFromView`、`savedSourceFor`、`validateSource`、`validateSourceName`、`savedFormSourcesFromView`、`planSingleSourceSave`、`validateSingleSourceSave`、`sourcesNameUniqueError`、`sourcesUniqueError`、`targetOwnerSource`、`allSourceTargets`、`sourcesTargetsUniqueError`、`targetListGrew`、`isS3SkillStorageEnv`、`nonS3SelectedTargets`、`filterSyncCursorsBySkillName`、`validateSyncConfigForm`、`buildConfigPayload`、`buildVerifyPayload`、`canVerifySource`、`verifyPrecheckError`、`verifyStatusLabel`、`verifyBadge`、`verifyResultText`、`verifyStateText`、`verifyStateTone` 等），由 `node --test src/lib/skill-sync.test.mjs` 覆盖（52 例；`npm test` 全量 203 例）。
- 兼容性：Chrome >= 90 约束（不使用 `at()`、`Object.hasOwn`、`structuredClone`、`??=`/`||=`、`findLast`），通过 `npm run check:compat`。

### 7.2 控制台技能 tab 的运行时展示

- 问题：控制台 `skills` tab 的包级区块此前读取 `services.skills_json`（存量快照），同步到目标服务的新技能不可见。根因确认：`verify-agent` 目标服务上已有 174 个同步技能，但 `skills_json` 未更新。
- 方案：包级区块改为调用运行时 `GET /agent/{shortName}/skills`（由 `frontend/src/proxy.ts` 反代到 `http://oaf-{short}-svc.agent-platform.svc.cluster.local:8100` 并注入 `X-User-Id`），数据由 agent-framework `ToolController` → `SkillCatalogService.list()` 实时扫描 `/config/skills` ∪ frontmatter 声明（过滤禁用项，`source=local-dynamic`）得到。
- 归一化：`frontend/src/lib/agent-skills.ts` 的 `normalizeRuntimeSkills(raw)`——非数组返回 `[]`、跳过非对象与空 `name`、缺省字段补空串、`enabled` 非布尔归一为 `true`、保持原序；`paginateSkills(items, page, pageSize)` 前端分页纯函数（页大小缺省 20、可选 10/20/50，非法/越界页码自动收敛到第 1 页或末页，空列表 `totalPages=1`）；`filterSkillsByName(items, keyword)` 按技能名检索纯函数（关键词 trim + 小写做包含匹配，包级同时匹配 `displayName`，空关键词返回全部）；14 个单测（含 4 个分页用例与 2 个检索用例）。
- 交互：`SkillsTab` 带 `cancelled` 标记防止切换 Agent 串号；列技能 / 来源（原始 `source`）/ 状态（启用或停用徽标）；补充错误行、空态「当前无可用技能」与口径说明。
- 分页：包级技能与用户级技能两张表各自独立分页（默认 20 条/页，可选 10/20/50 条/页），页脚显示「共 N 条，第 X / Y 页」与上一页/下一页按钮（`pkg-skills-*` / `l4-skills-*` 的 `pagination`/`page-size`/`prev-page`/`next-page` 测试定位）；切换 Agent 时回到第 1 页，切换页大小时回到第 1 页；数据减少导致当前页越界时由 `paginateSkills` 自动收敛显示末页，`total=0` 时不渲染页脚。检索：两张表顶部各有「按技能名检索」输入框（`pkg-skills-search` / `l4-skills-search`），输入变化即过滤并重置到第 1 页；关键词非空时显示「匹配 N 条」（`pkg-skills-match-count` / `l4-skills-match-count`），无匹配时该表显示「未找到匹配「关键词」的技能」（`pkg-skills-no-match` / `l4-skills-no-match`）；原空态「当前无可用技能」/「暂无用户级技能…」保持不变；切换 Agent 时清空关键词。检索与分页均为纯前端处理，后端与同步器零改动。
- 沙箱语义：`/skills` 是宿主 L2 目录视图，不含 L4 用户技能；沙箱模式下的技能变更在下一次沙箱启动/换代时生效；`SANDBOX_PROJECTION_ENABLED=false` 或 `SANDBOX_SKILLS_SHARED_STORE=off` 时可能出现假阳性；回写 L4 时同步技能属包基线，被 `SANDBOX_SYNC_SKIP_PACKAGE_BASELINE` 跳过。L4 用户技能区块与 `ServiceDetail.skillsJson` 类型保持不变，backend 零改动。

## 8. 兼容、发布与回滚

### 8.1 发布顺序

推荐顺序：**backend v7 → syncer 0.1.2 → frontend v11**（每步观察一轮 `/metrics` 与游标表）。

| 步 | 动作 | 兼容性 |
|---|---|---|
| 1 | backend v7 | `reshapeSkillSyncCursorKey` 将旧游标重建并归 `source_id=1`；`Backfill` 导入源 `id=1`。旧同步器 0.1.1 只读 `/runtime.config`（源[0] 镜像）→ 只同步最高优先级源；旧前端 v10 在源数 ≤1 时可正常读写（源数 ≥2 时保存被 400 拒绝，不静默删源） |
| 2 | syncer 0.1.2 | 与 v7 全功能；连到 v6 时 `/runtime` 无 `sources` → 单源 `id=1`，游标多带 `source:1` 被 v6 忽略，单源模式永不产出 `blocked_conflict` → 可先于 v7 部署（功能退化但不报错） |
| 3 | frontend v11 | 依赖 v7 的 `sources[]` 与 `/verify`；连到 v6 时页面退化为单源展示，验证按钮报错提示而不崩溃 |

- 第五期实际部署镜像：`platform-backend:v7`、`gaoyue1989/nacos-skill-sync:0.1.3`（`0.1.2` 后追加 `c5e1cc5e` 代理客户端回填修复；构建参数 `BUILD_SHA`）、`platform-frontend:v11`；该阶段已随分支 `nacos-skill-sync-multi-source` 并入统一 PR。
- 升级核对项：旧 174 条游标 `source_id=1` 且行数与 `updated_at` 不变；源表出现 `id=1, sort_order=0` 且字段与旧配置一致；新同步器首轮 `sources=1`、`hit` 占绝大多数、无 `pushed` 峰值（不重推）；旧同步器跑在 v7 上游标仍落 `source_id=1`；旧前端在 v7 上 `GET/PUT /config` 正常。

**第六期（每源独立目标服务，已部署 backend v8 / syncer 0.1.4 / frontend v12，清单 `210ad05d`）**：

- 推荐顺序：**backend v8 → syncer 0.1.4 → frontend v12**（第六期起版本建议，实际标签以部署清单为准）。
- 兼容矩阵：
  - backend v8 对旧前端 v11：`GET /config` 顶层 `targetServices` 仍为并集，`sources[]` 多出 `targetServices` 被忽略；旧前端保存时 `sources[]` 缺省 `targetServices`，后端把顶层目标落到 `sources[0]`（多源时其余源目标置空）。
  - backend v8 对旧同步器 0.1.3：`/runtime` 顶层 `targets` 仍为并集，旧同步器忽略 `sources[].targets` 与 `schemaVersion=4`，行为与第五期一致（各源仍推全部目标）。
  - syncer 0.1.4 对旧后端 v7：`/runtime` schemaVersion 3 无 per-source targets → 回退顶层 `targets` 给所有源，行为与第五期一致。
  - syncer 0.1.4 对 backend v8：按每源 `targets` 隔离同步；空目标源跳过（`no_targets`）；同名冲突按目标维度判定。
  - 新前端 v12 对旧后端 v7：`sourcesFromView` 检测到所有源缺 `targetServices` 时把顶层 `targetServices` 回退到源[0]；保存请求不被旧后端理解 per-source 字段（旧后端只读顶层并集）→ 多源目标配置需后端先升级。
- 升级核对项：`nacos_skill_sync_source.target_services` 列由 AutoMigrate 新增；回填日志 `[migrate] skill-sync source target_services backfilled: first source id=...`；现有单源库 `GET /config` 中 `sources[0].targetServices` 等于原 `targetServices`；同步器首轮日志 `round_summary targets=1 sources=1`，`/runtime` 中 `sources[0].targets` 含 `oaf-verify-agent`；页面源卡片显示目标 chips 且另一源选项中该目标禁用。
- 回滚：backend v8 → v7：父表 `target_services` 仍为并集，v7 的 `/config`、`/runtime`（schemaVersion 3 无 per-source targets）可用，旧同步器/旧前端继续按全局目标工作；`nacos_skill_sync_source.target_services` 列保留但不被 v7 读写，回滚窗口内不要编辑目标服务（v7 只写父表，重升后源表目标为旧值，需页面重存一次）。syncer 0.1.4 → 0.1.3：旧同步器按顶层并集对所有源同步，功能退化但不报错。frontend v12 → v11：旧前端只读写顶层 `targetServices`，后端兼容分支生效。全部回滚后重升：回填仅在 `target_services IS NULL` 时执行，已存在列值不会被覆盖。

**第七期（同步源自定义名称，已部署 backend v9 / frontend v13，清单 `bc8f79fd`）**：

- 推荐顺序：**backend v9 → frontend v13**；syncer 保持 0.1.4 无需重建（`/runtime` schemaVersion 4 契约不变，不输出 `name`）。
- 兼容矩阵：
  - backend v9 对旧前端 v12：`GET /config` 的 `sources[].name` 被旧前端忽略；旧前端保存请求不带 `name`，后端 `Name *string == nil` → 已有源保留原名称、新源空串，不会因旧前端保存丢失名称。
  - frontend v13 对旧后端 v8：旧后端忽略请求中的 `name`；`GET /config` 无 `name` 时新前端回退 `""` 显示默认 `同步源 #N`；在旧后端上改名保存不生效（名称丢失），需先升级 backend。
  - 同步器 0.1.4（或 0.1.3）对 backend v9：`/runtime` 无变化（schemaVersion 4、每源 `targets`、`sources[]` 不含 `name`），同步/游标/冲突判定与指标完全一致。
- 升级核对项：`nacos_skill_sync_source.name` 由 AutoMigrate 自动新增，存量行空串（页面显示 `同步源 #N`）；`GET /config` 的 `sources[]` 每项含 `name`；页面为两源分别命名保存后刷新回显，卡片标题、目标选项绑定文案与生效目标表同步源列显示新名称；重名或超 64 字符保存返回 400；`/runtime` 响应无 `name` 字段，同步器行为不变。
- 回滚：backend v9 → v8：`name` 列保留但 v8 不读写，回滚窗口内改名不持久化（重升后仍为 v9 时的旧值）；frontend v13 → v12：v12 不发送也不展示名称，v9 因缺省 `name` 保留已存名称（无损）；syncer 无需回滚。

**第八期（逐源保存、目标服务可空与移除确认，已部署 backend v10 / frontend v18，syncer 保持 0.1.4）**：

- 改动：全局保存改为每张源卡片独立「保存」并按已保存基线单源提交；`PUT /config` 与页面校验均允许任意源 0 目标及全源均 0 目标（仅保留每源 0–20、跨源互斥与目标存在性校验）；移除已选目标（chip × 或选择器取消勾选）前弹出确认；页面空目标提示统一为「可不选目标服务，保存后该源暂不同步」。
- 推荐顺序：**backend v10 → frontend v18**；syncer 0.1.4 无需重建（空目标源 `no_targets` 跳过，全空 `targets_empty` 结束本轮）。
- 兼容：backend v10 对旧前端（v14–v17）兼容——旧前端仅按自身校验提交，不会传非法字段；frontend v18/v17 对 backend v9：保存全空目标会被 v9 以 400 拒绝（逐源保存本身兼容），需先升级 backend v10；旧同步器对全空配置安全（跳过该源或空轮结束）。
- 回滚：backend v10 → v9 恢复「全源并集至少 1 目标」校验（已有全空配置仍可读取并被同步器安全跳过，但重新保存需至少选 1 个目标）；frontend v18 → v17 仅失去移除目标确认弹窗，其余逐源保存与空目标能力保留；syncer 无需回滚。

**第九期（控制台 Agent 技能列表分页，已部署 frontend v19）**：

- 改动：控制台 Agent 详情「技能」tab 的包级技能（运行时 `GET /skills`）与用户级技能两张表增加前端分页，默认 20 条/页，可选 10/20/50，页脚显示「共 N 条，第 X / Y 页」并提供上一页/下一页；新增 `paginateSkills` 纯函数与 `SKILLS_PAGE_SIZE_OPTIONS` / `DEFAULT_SKILLS_PAGE_SIZE` 常量，`SkillsTab` 接入 `SkillPager` 组件。
- 推荐顺序：仅需升级 **frontend v19**；backend v10、syncer 0.1.4 无需变更（运行时 `/skills` 仍返回全量列表，分页在浏览器端完成）。
- 兼容：frontend v19 与原 backend/syncer 完全兼容；旧前端（v18 及更早）不分页，功能不受影响。
- 回滚：frontend v19 → v18 仅失去分页（列表恢复全量展示），无数据影响。

**第十期（控制台 Agent 技能列表按技能名检索，已部署 frontend v20）**：

- 改动：技能 tab 包级/用户级两张表顶部增加「按技能名检索」输入框，`filterSkillsByName` 做 trim + 小写包含匹配（包级同时匹配 `displayName`），与分页联动（过滤后从第 1 页开始分页、重置页码）；显示匹配条数与无匹配提示。
- 推荐顺序：仅需升级 **frontend v20**；backend v10、syncer 0.1.4 无需变更。
- 兼容：frontend v20 与原 backend/syncer 完全兼容；旧前端（v19 及更早）无检索框，功能不受影响。
- 回滚：frontend v20 → v19 仅失去技能名检索（分页保留），无接口/数据影响。

**第十一期（勾选未配置 S3 的目标服务提示，已部署 frontend v21）**：

- 改动：`frontend/src/lib/skill-sync.ts` 新增 `isS3SkillStorageEnv(envJson)`（解析 `envJson`，`SKILL_STORAGE_TYPE` trim + 小写等于 `s3` 才为 true，空值/非法 JSON/非对象均 false，与后端 `k8s.S3SkillsEnabled` 一致）与 `nonS3SelectedTargets(selected, services)`（已选目标中未配置 S3 的服务名，去重保序）；页面目标选项追加琥珀标记「未配置 S3」（`sync-target-option-non-s3`），已选 chips 下方显示 `sync-source-non-s3-hint` 提示条并列出服务名，不阻止保存（后端契约与同步器零改动，`/runtime` 继续过滤非 `syncEnabled` 目标）。同时将 `platform-frontend` 滚动策略固定为 `maxSurge=0 / maxUnavailable=1`（写入 `manifests/frontend.yaml`），避免单节点 kind 内存 requests 不足时默认 `maxSurge=25%` 导致新 Pod Pending。
- 推荐顺序：仅需升级 **frontend v21**；backend v10、syncer 0.1.5 无需变更。
- 兼容与回滚：frontend v21 与原 backend/syncer 完全兼容；回滚 v21 → v20 仅失去未配置 S3 标记与提示，无接口/数据影响。

**第十二期（技能同步页游标分页与按技能名检索，已部署 frontend v22）**：

- 改动：`/admin/skill-sync` 游标表新增按技能名检索（`filterSyncCursorsBySkillName`，trim + 小写包含匹配 `skillName`）与前端分页（复用 `paginateSkills`，默认 20 条/页、可选 10/20/50，页脚「共 N 条，第 X / Y 页」与上一页/下一页），并显示匹配条数、无匹配提示与无数据空态；保存/刷新游标后页码越界自动收敛。
- 推荐顺序：仅需升级 **frontend v22**；backend v11、syncer 0.1.5 无需变更（`GET /cursor` 仍返回全量）。
- 兼容：frontend v22 与原 backend/syncer 完全兼容；旧前端（v21 及更早）不分页不检索，功能不受影响。
- 回滚：frontend v22 → v21 仅失去游标分页与检索（恢复全量表格），无接口/数据影响。


**平台修复（新建包预建 `skills/` 目录，已部署 backend v11）**：

- 改动：`backend/internal/store/fs.go` 的 `ExtractZipTo` 解包成功末尾预建 `<dest>/skills`（`0755`），覆盖上传、生成与在线编辑 `CreateVersion` 全部建包路径；S3 技能模式下 `/config` 以 subPath 只读挂载包目录并把 `emptyDir` 挂到 `/config/skills`，挂载点目录必须预先存在于只读包目录中，否则 runc 报 `mkdirat .../rootfs/config/skills: read-only file system`（Exit 128）并致服务 `deploy_failed`。仅对新建/派生包生效，存量缺 `skills/` 的包（如 `packages/7`、`packages/8`）需手工补目录或重建；包内自带 `skills/` 内容时保持原样（详见 `s3-skill-storage-design-261202.md` §5）。
- 测试：`store.fs_test.TestExtractZipToPrecreatesSkillsDir`、`service.TestUploadPrecreatesSkillsDir`、`service.TestCreateVersionPrecreatesSkillsDir`。
- 部署：`platform-backend:v11`；`manifests/platform.yaml` 的 `platform-backend` 滚动策略同步固定 `maxSurge=0 / maxUnavailable=1`。
- 回滚：backend v11 → v10 仅失去自动预建（新包需包内自带 `skills/` 或手工补目录），存量包不受影响。

**部署清理（移除同步器 env 代理兜底，syncer 0.1.5 不变）**：

- `manifests/nacos-skill-sync-deployment.yaml` 删除 `NACOS_SYNC_PROXY_BASE_URL` / `NACOS_SYNC_NAMESPACE` / `NACOS_SYNC_PROXY_TIMEOUT` 及 Secret 注入的 `NACOS_SYNC_PROXY_USERNAME` / `NACOS_SYNC_PROXY_PASSWORD`（集群 Secret 同步删除 `proxy-username` / `proxy-password`，仅保留 `control-auth-token`）；同步器代码仍保留 env 兜底能力，同步源统一由页面配置经 `/runtime` 下发。

### 8.2 回滚

| 回滚 | 影响 |
|---|---|
| syncer 0.1.2 → 0.1.1 | 只同步源[0]；`source_id>1` 游标行与 `blocked_conflict` 行变惰性残留，无副作用 |
| backend v7 → v6 | 父表旧列镜像保证 v6 的 `/config`、`/runtime` 可用（内容=源[0]）；v6 写游标走旧主键，`source_id` 列默认 1 → 不产生重复行；`nacos_skill_sync_source` 表保留但 v6 不读不写；**回滚窗口内不要编辑同步源配置**（源表与镜像列会不一致，重升后在页面重存一次即可） |
| frontend v11 → v10 | v10 只读写顶层字段；源数=1 时完全正常；源数 ≥2 保存被 400 拒绝 |
| 全部回滚后重升 | 迁移步骤均幂等（已存在 `source_id` 列直接早退；源表非空跳过导入），零写入 |
| backend v9 → v8 | `nacos_skill_sync_source.name` 列保留但 v8 不读写；回滚窗口内改名不持久化，重升后仍为旧值；同步行为无影响 |
| frontend v13 → v12 | v12 不发送也不展示名称；v9 因缺省 `name` 保留已存名称，无损 |
| backend v10 → v9 | 恢复全源并集至少 1 目标校验；已有全空目标配置仍可读取且同步器 `targets_empty` 安全跳过，但 v9 下重新保存需至少选 1 个目标 |
| frontend v18 → v17 | 仅失去移除目标服务前的确认弹窗；逐源保存与空目标能力保留 |
| frontend v19 → v18 | 仅失去 Agent 技能列表分页（恢复全量展示），无接口/数据影响 |
| frontend v20 → v19 | 仅失去 Agent 技能列表按技能名检索（分页保留），无接口/数据影响 |
| frontend v21 → v20 | 仅失去未配置 S3 目标服务的标记与提示条，无接口/数据影响 |
| frontend v22 → v21 | 仅失去技能同步页游标分页与检索（恢复全量表格），无接口/数据影响 |
| backend v11 → v10 | 新建/派生包不再自动预建 `skills/`（存量包不受影响）；新包需包内自带 `skills/` 或手工补目录 |

### 8.3 已知不一致窗口

1. 回滚到 v6 且在 v6 上编辑配置 → 再升回 v7 时源表仍是旧值（导入步骤因源表非空而跳过），以源表为准，需页面重新保存。
2. 回滚到 v6 且源表有多个源 → v6 只能看到源[0]，升回 v7 恢复。
3. 回滚到 v8 后修改名称：v8 忽略 `name` 且不持久化；重升 v9 后名称仍为回滚前值，需页面重新改名。
4. 回滚到 backend v9 后提交全源 0 目标会被 400 拒绝；重升 v10 后恢复，无需数据修复。

## 9. 测试与验收

| 层 | 覆盖内容 | 状态 |
|---|---|---|
| backend store | 游标主键迁移（旧表 174 行、幂等、崩溃残留恢复、全新库、不同源可存同名技能）；`importLegacySkillSyncSource` 各分支；`target_services` 回填（含旧表不存在）；第六期：源 `target_services` 回填（NULL 行首源拿父表目标、其余 `"[]"`、幂等二次零写、显式 `""`/`"[]"` 不覆盖、缺表/无列 no-op、`importLegacySkillSyncSource` 写目标）；第七期：源表 `name` 列由 AutoMigrate 自动新增（无数据迁移/回填，存量空串） | 定向与全包单测已通过（见变更记录 §6.6、§7、§8） |
| backend service | 多源整表替换保存、口令加密/复用、`(url, namespace)` 去重、源数边界、顺序优先级、源删除、version 409、旧单源兼容；第六期：每源 `targetServices` 保存/回环、跨源重复 400（含双下标）、源内重复、不存在服务、旧请求兼容与 `sources[0]` 回退、`/runtime` schemaVersion 4 每源 targets 与顶层并集；第八期：单源空目标、全源空目标均允许保存（源行/父表 `[]`、`/runtime` targets 为空）；第七期：源名称保存/回环、trim、64 字符（rune）边界、非空重名 400（含双下标）、缺失保留旧名、空串清空、旧单源请求保留名称、`/runtime` 不含 name；`/targets` 保持 2；游标 source 缺省/过滤/上限 500/`blocked_conflict`；verify 全部 status、请求形状、超时上限、脱敏截断、凭据复用规则 | 单测已通过 |
| backend handler | 鉴权矩阵（无 token 401、admin 200、非 admin 403）、参数非法 400、响应不含密码、runtime schemaVersion 4 与 per-source targets、跨源重复 400、空目标保存 200、第七期源名称回显/重名 400/runtime 不含 name 等 | 单测已通过 |
| backend 建包目录 | `ExtractZipTo` 解包成功末尾预建 `skills/`（0755）：`fs_test.TestExtractZipToPrecreatesSkillsDir`、`service.TestUploadPrecreatesSkillsDir`、`service.TestCreateVersionPrecreatesSkillsDir`（带 `skills/` 内容的包保持原样） | 单测已通过 |
| syncer | 单源/多源解析、全源非法 fail-closed、一源失败 `partial`、冲突抢占（按目标维度）与自愈、源重排/删除、跨源不误淘汰、游标 source 归一、预算耗尽、日志不含口令、指标 15 项；第六期：v4 每源 targets 隔离、v3 顶层回退、空目标源跳过（`no_targets`）、全空 targets_empty、目标互不重叠同名不冲突、共享目标先声明者胜、targets gauge 唯一服务计数 | `go test ./...` 已通过（`multi_source_test.go` 等） |
| 同步器 e2e | 33 场景（S1–S29 + S11b + S30–S32）：dry-run/apply、命中快速路径、淘汰两档、非 s3 跳过、batch 部分失败、代理 502 重试、分片、无 targets、上游禁用/版本下线、凭据仅 multipart、20004、页面配置覆盖 env/无 env/非法/404/500、分页、列表 500/401/截断、latest 追新/回退最高 online/无 online、多 target 缓存、allowlist 服务通配、namespace 隔离；S30 schemaVersion 4 两源各自只推绑定目标、S31 空目标源零调用跳过且不计失败、S32 目标不重叠时同名技能两边均推送无冲突；第七期：mock `/config` 名称回显/缺失保留/空串清空/重名与超长 400、`/runtime` 不输出 `name`（临时契约自测）；第八期：mock `/config` 同步放宽为允许每源 0 目标及全源 0 目标（与 backend v10 一致） | mock 与脚本 33 场景回归通过（第八期改动后复跑 PASS 33 / FAIL 0）；S33–S39 其余多源场景未补 |
| frontend | `skill-sync.test.mjs` 52 例（第六期每源目标校验/跨源重复/旧后端回退/payload 并集/targetOwnerSource 等；第七期源名称映射/展示回退/64 字符边界/重名与空名/payload trim；第八期逐源保存计划与单源校验、新建源/已绑定源/全空目标允许；第十一期 S3 env 解析与 `nonS3SelectedTargets`；第十二期 `filterSyncCursorsBySkillName` trim/大小写/无匹配/空关键词浅拷贝）、`agent-skills.test.mjs` 14 例（含 `paginateSkills` 分页切片/越界收敛/默认页大小/空列表与页大小选项 4 例，`filterSkillsByName` 大小写与 trim/displayName 匹配与条目保真 2 例）、`npm test` 全量 203 例、`tsc --noEmit`、`npm run build` 与 `check:compat` | 已通过 |
| 集群验证 | 前四期：frontend v10 部署后 `/agent/verify-agent/skills` 返回 170 条（含 `local-dynamic` / `teach-impeccable`），页面 chunk 命中，`/login` 200。第五期：已部署 backend v7 / syncer 0.1.3 / frontend v11；MySQL 游标 174 行全部 `source_id=1`、源表 `id=1, sort_order=0, namespace=public, timeout=30s`、配置行 `version=5, target_services=["oaf-verify-agent"]`；syncer 首轮日志 `sources=1 discovered=174 pages=2 hits=168 failed=6 pushed=0`（6 个技能 `push_failed`，代理返回 `code=30000 server error`，待上游排查）；`/login` 200、无鉴权 `POST /verify` 401、前端 v11 chunk 命中 `sync-source-verify`；页面验证按钮与 `+ 添加同步源` 人工点验待补。第六期：已构建部署（backend v8 / syncer 0.1.4 / frontend v12，清单 `210ad05d`）。第七期：已部署 backend v9 / frontend v13（清单 `bc8f79fd`）；第八期：已部署 backend v10 / frontend v18（清单 `dcec46ab` / `cd12efbe`）；第九期：已部署 frontend v19（清单 `618d2d32`，`pkg-skills-*` 分页 chunk 已入构建产物）；第十期：已部署 frontend v20（检索输入框与 `filterSkillsByName` 入构建产物），healthz 与 /login 均 200，页面人工点验待补。2026-12-23 运行修复：同步器线上 env 实际为 `NACOS_SYNC_APPLY=true`、`NACOS_SYNC_ALLOWLIST=oaf-verify-agent/*`（与仓库清单不一致），新增目标 `oaf-agent` 处于 `would_push(gateReason=not_allowlisted)` 未推送；已将线上与仓库清单统一为 `APPLY=true` / `ALLOWLIST=*` 并重启同步器，首轮 `targets=2 pushed=168 failed=12`，`oaf-agent` 的 168 个技能写入 S3 `oaf-skills/oaf-agent/`，运行时 `/skills` 返回 169 条；`docx/pptx/xlsx/ui-ux-pro-max/web-artifacts-builder/writing-skills` 6 个技能上游返回 `30000 Failed to create skill zip: Illegal base64 character 3c`（Nacos 打包失败，两目标均缺，待上游修复）；第十一期（frontend v21）、第十二期（frontend v22）与平台修复（backend v11）已部署，`/healthz`、`/login` 200 | 前四期已通过；第五至十二期部署冒烟通过；页面交互人工点验待补 |

- 独立 QA 验收因代理额度限制尚未完成；已知 Low 项见 §10。

## 10. 风险、已知边界与待确认

| # | 风险 / 边界 | 缓解 |
|---|---|---|
| R1 | 改同步 namespace 会全量重推一次（游标主键含 `source + namespace`，旧行变陈旧但无害且不参与淘汰） | 改前先 dry-run 观察；运维手册注明 |
| R2 | 同名冲突「按发现抢占」导致先源坏技能（如永久 `disabled`）长期拦住后源同名好技能 | 有意为之（确定性优先）；`lastError` 写明归属源；调整源顺序或删除先源该技能可切换 |
| R3 | 删除源不回收已下发技能 | 与「删除 target 不回收」一致；页面删除确认文案明示；需回收可保留源并在上游下线技能走 `handleAbsent` |
| R4 | 游标行数随「源数 × 技能数 × 目标数」膨胀（最坏 10 × 2000 × 20） | `PUT /cursor` 上限 500；稳态零写入（`hit` 与未变化的 `blocked_conflict` 不写）；`skipped_not_s3` 为已知持续写成本，本期不优化 |
| R5 | 游标迁移在 MySQL 上非事务（DDL 隐式提交） | 7 步状态机 + 幂等闸门 + 崩溃恢复路径；sqlite 单测覆盖；升级前建议备份两张表 |
| R6 | 旧同步器 0.1.1 跑在 v7 + 多源下只读 `/cursor` 全量行，可能偶发跳过本应推送的技能 | 发布顺序保证窗口短；文档要求多源启用后尽快升 syncer |
| R7 | 旧后端 v6 的游标白名单不含 `blocked_conflict` | 单源模式不产生该状态；后端先于同步器升级；失败表现为 `cursor_upsert_failed` 而非静默 |
| R8 | verify 可被 admin 用来对任意内网地址发一次 GET（SSRF 面） | 与同步器同信任级；限制 `http/https`、单次、无重试、超时 ≤10s、只走 `list` 只读路径、不回显凭据；`RequireAdmin` |
| R9 | verify 无速率限制 | admin 单主体 + 前端验证中禁用按钮；后续可加进程内节流（未做） |
| R10 | 新增标签值 `cycle_total{result="partial"}` 与 `upstream_total{result="name_conflict"}` | 面板 `sum by (result)` 兼容；告警规则需允许 `partial`，否则单源故障误报全量失败 |
| R11 | 快速路径不校验版本下线：`latest` 未变但版本被下线时仍显示 `hit` | 写路径安全（不推送），仅观测差异；`latest` 变化立即回 Detail 校验 |
| R12 | 单写者约束：游标无 CAS | chart 对 `replicas>1` 直接 fail，Deployment 单副本 `Recreate` |
| R13 | 代理无调用方鉴权，网络层是唯一防线 | 集群 CNI 支持时可加 NetworkPolicy（flannel 集群跳过） |
| R14 | 已知 Low 项（未修）：verify 上游 HTTP 401/403 但响应体非 JSON 信封时归 `upstream_error`；verify 成功文案 `namespace` 带反引号；多源 e2e 仅补 S30–S32，S33–S39 其余场景未补 | 记录待后续修复/补齐 |
| R15 | 第六期：目标服务改绑/解绑不回收已下发技能（源 A 的技能仍留在目标端；源 B 对该目标无历史游标，按自身技能覆盖推送） | 页面每源提示与删除确认文案明示；需回收可在新源 upstream 下线该技能走 `handleAbsent` |
| R16 | 第六期：存量多源库升级时原全局目标只回填给第一个源，其余源 `target_services="[]"`，升级后这些源不会同步（不报错，`no_targets` 跳过） | 迁移日志打印首源与其余源数量；升级核对项要求在页面为其余源重新绑定目标；页面允许新建/已有源清空目标及全空保存 |
| R17 | 第六期：backend v8 与页面均允许任意源保存 0 个目标服务（含所有源均为空），保存后该源暂不同步；全部源为空时同步器以 `targets_empty` 结束本轮不推送；无目标源被同步器跳过 | 契约文档写明（§4）；需停用某源可直接删除源或保持空目标，行为确定 |
| R18 | 第七期：源名称仅作控制面标识；同步器日志、游标、冲突/指标仍按 source id，名称不进入 `/runtime` | 改名不影响同步行为也不触发重推；排障时按 source id 对照页面名称 |
| R19 | 第七期：滚动升级窗口旧后端 v8 忽略 `name`，新前端在旧后端上改名不生效；旧前端 v12 向 v9 保存不发送 `name` | 推荐 backend 先于 frontend 升级；旧前端保存不丢名称由 `Name *string` 缺省保留语义保证 |

默认取舍（已按默认值实现，待最终确认）：源上限 10；不提供 0 源停用；同名冲突先声明者胜（第六期起按目标服务维度判定，目标互斥时同名不冲突）；删除源/解绑目标/改绑不回收已下发技能；页面不提供上下移动按钮（顺序=保存数组顺序）；`partial` 计入 `last_success`；每源目标 0–20（后端/页面校验），可清空任意源目标（允许全部为空），跨源互斥；源名称可选（空=页面显示默认 `同步源 #N`），trim 后 ≤64 字符，非空时组内唯一，改名不使验证结果过期也不触发重推。

## 11. 实现与部署对照

| 阶段 | 合并提交 | 部署 | 说明 |
|---|---|---|---|
| 初始落地 | `819ebc27` | 已部署（syncer 0.1.x / backend / frontend 同批） | 同步器、绑定表与游标、管理端点、e2e 13 场景 |
| 页面化配置 | `b422716c` | 已部署 | 配置表与加密、`/config` `/runtime`、动态热更新、管理页、e2e 19 场景 |
| 全量自动发现 | `cc011061` | 已部署（backend v6 / syncer 0.1.1 / frontend 同步 chore `3aefdeee`） | 去绑定表、`target_services`、全量发现与 latest 追新、11 指标、e2e 30 场景 |
| 控制台技能展示 | `b7f2d496`（chore `ec5874cc`） | 已部署（frontend v10） | 技能 tab 改调运行时 `/skills` |
| 多同步源 + 每源验证 | 分支 `nacos-skill-sync-multi-source`：`ac9c8443` `0b1d4719` `c1e700e9` `f1825f1b`；部署期修复与清单更新 `c5e1cc5e`；文档提交 `84c64202` `7ecbdb29` `acaf73b3` | **已构建部署（backend v7 / syncer 0.1.3 / frontend v11），已并入统一 PR 待合入 master** | 新表与迁移、多源配置与 `/verify`、同步器多源与冲突、前端源卡片；目标镜像 backend v7 / syncer 0.1.3 / frontend v11 |
| 同步源独立目标服务（第六期） | 分支 `nacos-skill-sync-multi-source`：`22a553e4`、部署清单 `210ad05d` | **已构建部署（backend v8 / syncer 0.1.4 / frontend v12），已并入统一 PR 待合入 master** | 每源 `target_services` 与回填、`/config` 按源目标与跨源互斥、`/runtime` schemaVersion 4 每源 targets、同步器按源目标隔离与目标维度冲突、前端每源目标多选 |
| 同步源自定义名称（第七期） | 分支 `nacos-skill-sync-multi-source`：`a689bf11`、部署清单 `bc8f79fd` | **已构建部署（backend v9 / frontend v13），已并入统一 PR 待合入 master** | 源表 `name`、`/config` 名称读写/缺失保留/空串清空与 64 字符/非空唯一校验、`/runtime` 不暴露名称、页面名称输入与标题/绑定/生效目标归属展示 |
| 逐源保存、目标服务可空与移除确认（第八期） | 分支 `nacos-skill-sync-multi-source`：`ed99c913` `a55911ac` `7cf72f7b` `dcec46ab` `cd12efbe` | **已构建部署（backend v10 / frontend v18，syncer 保持 0.1.4），已并入统一 PR 待合入 master** | 每源独立保存按钮与单源校验、允许任意源/全源 0 目标（后端+前端）、移除目标确认、空目标提示、单测与文档同步 |
| 控制台 Agent 技能列表分页（第九期） | 分支 `nacos-skill-sync-multi-source`：`618d2d32`（见变更记录 §10） | **已构建部署（frontend v19；backend v10 / syncer 0.1.4 不变），已并入统一 PR 待合入 master** | `paginateSkills` 纯函数与分页组件、包级/用户级技能表独立分页（10/20/50 条/页）、页脚计数与上一页/下一页、单测与文档同步 |
| 控制台 Agent 技能列表检索（第十期） | 分支 `nacos-skill-sync-multi-source`：`4a5ed991`（见变更记录 §11） | **已构建部署（frontend v20；backend v10 / syncer 0.1.4 不变），已并入统一 PR 待合入 master** | `filterSkillsByName` 纯函数、两表顶部技能名检索框、匹配条数与无匹配提示、检索与分页联动、单测与文档同步 |
| 勾选未配置 S3 目标提示（第十一期） | 分支 `nacos-skill-sync-multi-source`：`707cd80b`（见变更记录 §14） | **已构建部署（frontend v21；backend v10 / syncer 0.1.5 不变），已并入统一 PR** | `isS3SkillStorageEnv` / `nonS3SelectedTargets`、选项「未配置 S3」标记与已选提示条、`manifests/frontend.yaml` 固定 `maxSurge=0 / maxUnavailable=1` |
| 技能同步页游标分页与检索（第十二期） | 分支 `nacos-skill-sync-multi-source`：`67807fc3`（见变更记录 §17） | **已构建部署（frontend v22；backend v11 / syncer 0.1.5 不变），已并入统一 PR** | `filterSyncCursorsBySkillName` 纯函数、游标表技能名检索框、匹配条数与无匹配提示、前端分页（10/20/50 条/页）、单测与文档同步 |
| 平台修复：新建包预建 `skills/`（backend v11） | 分支 `nacos-skill-sync-multi-source`：`1dfcb024`（见变更记录 §16） | **已构建部署（backend v11；frontend v22 / syncer 0.1.5 不变），已并入统一 PR** | `ExtractZipTo` 预建 `skills/` 覆盖上传/生成/派生、3 个单测、`manifests/platform.yaml` 固定 `maxSurge=0 / maxUnavailable=1`、S3 设计补记 |
| 部署清理：移除同步器 env 代理兜底 | 分支 `nacos-skill-sync-multi-source`：`7f1e3c2d`（见变更记录 §18） | **已部署（syncer 0.1.5，清单/Secret 变更），已并入统一 PR** | 移除 `NACOS_SYNC_PROXY_*` / `NACOS_SYNC_NAMESPACE` env 与 Secret `proxy-*` 键，同步源统一页面下发 |
| 文档归档：nacos-skill-proxy 文档迁入 `docs/` | 分支 `nacos-skill-sync-multi-source`：`bfd3ca1e`（见变更记录 §19） | 文档提交（无部署） | 三份文档重命名迁入 `docs/`，设计文档 §2.2 与 §12 附录加链接 |
| PR #1184 Code Review 修复 | 分支 `nacos-skill-sync-multi-source`（工作树改动，待主理人汇总提交；见变更记录 §20） | 无部署（仅代码/配置/文档） | 非 root 65532、SSRF/重定向防护、zipcheck 流式溢出校验、游标迁移恢复、CI 覆盖同步器与 Chart、Chart 0.1.5/proxy 条件渲染/duration 校验、清单策略回退、脱敏与 WARN、游标清理与 source 校验、409 映射、runtime 事务、constant-time 比较、claim 语义、前端页码回退与检索迁移、错误码映射、注释清理与文档同步 |

逐提交的文件清单、API 示例与测试证据见 [nacos-skill-sync-changes-261222.md](nacos-skill-sync-changes-261222.md)；环境变量全表、告警建议与故障处置见 [../../nacos-skill-sync/README.md](../../nacos-skill-sync/README.md)。

## 12. 附录：nacos-skill-proxy 本地部署与验证

本地模拟/联调环境的完整部署与验证说明：**[nacos-skill-proxy-local-deploy-verify-261223.md](../nacos-skill-proxy-local-deploy-verify-261223.md)**。

该文档包含：Nacos 3.2.2 本地 Docker 启动与鉴权初始化、`nacos-skill-proxy` 实现说明与配置项、四个只读接口的完整契约与 errcode、本地冒烟脚本与 curl 验证命令、以及接入 agent-manager（同步源配置、目标服务 S3 前提、同步器配置、预期日志与排查表）。配套接口文档见 [nacos-skill-proxy-api-261223.md](../nacos-skill-proxy-api-261223.md)，工程说明见 [nacos-skill-proxy-261223.md](../nacos-skill-proxy-261223.md)。
