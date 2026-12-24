# Nacos 作为技能源（nacos-skill-sync）全部变更记录（2026-12-21 ~ 2026-12-23）

- 文档状态：前四期已合并并部署（backend v6 / nacos-skill-sync 0.1.1 / frontend v10）；第五至十二期与平台修复、部署清理均已构建部署到集群（当前：backend v11 / nacos-skill-sync 0.1.5 / frontend v22）：五 多源+每源验证（v7/0.1.3/v11）、六 每源独立目标服务（v8/0.1.4/v12）、七 同步源自定义名称（v9/v13）、八 逐源保存+目标可空+移除确认（v10/v18）、九 控制台技能分页（v19）、十 控制台技能检索（v20）、十一 未配置 S3 目标提示（v21，§14）、十二 游标分页与检索（v22，§17）、同步器写闸默认 APPLY=true/ALLOWLIST=*（0.1.5，§13）、平台新建包预建 skills/（backend v11，§16）、部署移除 env 代理兜底（§18）、nacos-skill-proxy 文档迁入（§19）；分支 `nacos-skill-sync-multi-source` 已合并全部关联分支并提交统一 PR 待合入 master
- 关联模块：`backend`、`nacos-skill-sync`、`frontend`、`charts/nacos-skill-sync`、`manifests`、`e2e`
- 运维与排障手册：[../../nacos-skill-sync/README.md](../../nacos-skill-sync/README.md)（环境变量、指标、告警、回滚与故障处置以该文档为事实源）

## 1. 背景与范围

Nacos 作为技能源：平台不直连 Nacos，而是通过 `nacos-skill-proxy` 的只读接口（`skills/list` 列表、`skills` 详情、`version/download` 下载）发现并拉取 Nacos AI skills，再经目标服务既有的 `POST /skills/batch` 写入口注入 S3 技能托管链路。同步状态由控制面表 `nacos_skill_cursor` 持有，同步动作由独立单副本 Deployment `nacos-skill-sync` 执行，写开关（`APPLY` / `ALLOWLIST` / `EVICT`）只由部署环境变量控制。

本记录按时间顺序汇总围绕「Nacos 作为技能源」的全部改动，覆盖数据模型、后端管理端点、同步器、前端页面、控制台展示、部署物与测试。

### 1.1 变更阶段总览

| 阶段 | 日期 | 分支 / 合并提交 | 提交 | 核心内容 | 部署状态 |
|---|---|---|---|---|---|
| 一、初始落地 | 2026-12-21 | `nacos-skill-sync` / 合并 `819ebc27` | `88c8d1be` `dc42883c` `49efdde6` `5e04ad09` `9380bd83` | 同步器组件、proxy/control 客户端、绑定表与游标、4 个管理端点、e2e 13 场景与双 mock | 已部署 |
| 二、页面化配置 | 2026-12-22 | `nacos-skill-sync-page-config` / 合并 `b422716c` | `6abaad17` `d5341b8b` `62763cab` `21856fe1` `8e748afc`，chore `6a90fd03` | 配置表 + 口令 AES-256-GCM 加密、`/config` `/runtime`、同步器每轮拉取运行时配置并热重建客户端、`/admin/skill-sync` 页面、e2e 19 场景 | 已部署 |
| 三、全量自动发现 | 2026-12-22 | `nacos-skill-sync-auto-discover` / 合并 `cc011061` | `05a13ddf` `056aabe5` `8031f1e3` `c589f221` `be1f01d7` `e1b54564` `21e8c546`，chore `3aefdeee` | 去绑定表、`target_services`、发现全量 namespace 技能并跟随 `latest` 追新、allowlist 服务通配、指标扩至 11 项、e2e 30 场景 | 已部署 |
| 四、控制台技能展示 | 2026-12-22 | `agent-skills-tab` / 合并 `b7f2d496` | `e492013b`，chore `ec5874cc` | 控制台技能 tab 包级区块改调运行时 `GET /skills`，同步技能可见；`frontend:v10` | 已部署 |
| 五、多同步源 + 每源验证 | 2026-12-22 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `ac9c8443` `0b1d4719` `c1e700e9` `f1825f1b`，部署期修复与清单 `c5e1cc5e` | 新表 `nacos_skill_sync_source`、游标主键加 `source_id`、`/runtime` schemaVersion 3、同名冲突策略、`POST /verify`、页面源卡片列表与验证按钮；`c5e1cc5e` 修复多源轮次 `sources[i].Proxy` 未回填 | 已部署（backend v7 / syncer 0.1.3 / frontend v11） |
| 六、同步源独立目标服务 | 2026-12-22 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `22a553e4`，部署清单 `210ad05d` | 源表 `target_services` 与幂等回填、`/config` 每源 `targetServices`（0–20、跨源互斥、旧请求兼容）、`/runtime` schemaVersion 4 每源 `targets` 与顶层并集、同步器按源目标隔离/空目标源跳过/目标维度同名冲突、前端源卡片内嵌目标多选与归属列、e2e 33 场景（S30–S32） | 已部署（backend v8 / syncer 0.1.4 / frontend v12） |
| 七、同步源自定义名称 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `a689bf11`，部署清单 `bc8f79fd` | 源表 `name`（≤64 字符、非空唯一、空则默认显示 `同步源 #N`）、`/config` 读写 `sources[].name`（缺失保留旧名、空串清空）、`/runtime` 不暴露名称、页面源卡片名称输入与标题/绑定/生效目标归属展示、e2e mock 名称契约、单测与文档 | 已部署（backend v9 / frontend v13） |
| 八、逐源保存与目标服务可空 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `ed99c913` `a55911ac` `7cf72f7b` `dcec46ab` `cd12efbe`，部署清单见各提交 | 全局保存改每源卡片独立保存（单源校验/基线替换/草稿保留/删除即时持久化）；允许新建源、任意源及全源 0 目标（后端移除并集非空校验，前端同步放宽）；移除已选目标前确认；空目标提示与前后端/e2e mock 契约、单测和文档同步 | 已部署（backend v10 / frontend v18，syncer 保持 0.1.4） |
| 九、控制台技能列表分页 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `618d2d32`（见 §10） | 控制台 Agent 详情「技能」tab 的包级技能与用户级技能列表增加前端分页（默认 20 条/页，可选 10/20/50；页脚「共 N 条，第 X / Y 页」+ 上一页/下一页）；`paginateSkills` 纯函数、`SkillPager` 组件、测试与文档 | 已部署（frontend v19；backend v10 / syncer 0.1.4 不变） |
| 十、控制台技能列表检索 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `4a5ed991`（见 §11） | 技能 tab 两表顶部增加「按技能名检索」输入框，`filterSkillsByName` 做 trim + 小写包含匹配（包级同时匹配 `displayName`），检索与分页联动并显示匹配条数/无匹配提示；单测与文档 | 已部署（frontend v20；backend v10 / syncer 0.1.4 不变） |
| 十一、未配置 S3 目标服务提示 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `707cd80b`（见 §14） | 目标选项未配置 S3 标记（`sync-target-option-non-s3`）与已选提示条（`sync-source-non-s3-hint`），`isS3SkillStorageEnv` / `nonS3SelectedTargets` 纯函数；`manifests/frontend.yaml` 固定 `maxSurge=0` | 已部署（frontend v21；backend v10 / syncer 0.1.5 不变） |
| 十二、技能同步页游标分页与检索 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `67807fc3`（见 §17） | 游标表按技能名检索（`filterSyncCursorsBySkillName`）与前端分页（复用 `paginateSkills`，10/20/50 条/页）、匹配条数/无匹配/空态与页码收敛 | 已部署（frontend v22；backend v11 / syncer 0.1.5 不变） |
| 平台修复：新建包预建 `skills/` | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `1dfcb024`（见 §16） | `ExtractZipTo` 解包末尾预建 `skills/`（0755），覆盖上传/生成/CreateVersion；3 个单测；`manifests/platform.yaml` 固定 `maxSurge=0` | 已部署（backend v11） |
| 部署清理：移除同步器 env 代理兜底 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `7f1e3c2d`（见 §18） | 部署清单删除 `NACOS_SYNC_PROXY_*` / `NACOS_SYNC_NAMESPACE`，Secret 删除 `proxy-username` / `proxy-password`，同步源统一页面管理 | 已部署（syncer 0.1.5） |
| 文档归档：nacos-skill-proxy 文档迁入 | 2026-12-23 | `nacos-skill-sync-multi-source`（已并入统一 PR 待合入 master） | `bfd3ca1e`（见 §19） | `README.md` / `API.md` / `LOCAL_DEPLOY_AND_VERIFY.md` 重命名迁入 `docs/` 并更新互链，设计文档 §2.2 与 §12 附录链接 | 文档提交（无部署） |

## 2. 阶段一：初始落地（2026-12-21）

### 2.1 数据模型与后端管理端点

- 新增两张表（`backend/internal/store/model.go`、`db.go` AutoMigrate）：
  - `nacos_skill_cursor`：同步游标（原始主键 `(namespace, skill_name, target_service)`），记录 `md5/resolved_version/applied_version/applied_md5/applied_name/state/last_error/updated_at`。
  - `service_skill_bindings`：技能与服务绑定（`service_k8s_name/skill_namespace/skill_name/version_pin/label_pin/mode/enabled/note`），用于初始的「按绑定条目同步」模式。
- `backend/internal/handler/skillsync.go` 注册 `/api/v1/admin/skill-sync`（`RequireAdmin`）：
  - `GET /targets`：目标服务列表；
  - `GET /cursor`、`PUT /cursor`：游标查询与批量写入；
  - `GET /bindings`、`PUT /bindings`：绑定表查询与整体替换。
- 服务层 `backend/internal/service/skillsync.go`：目标服务组装（仅 s3 + running + 有 baseUrl 的服务可同步）、游标输入校验、批量 upsert。

### 2.2 同步器组件 `nacos-skill-sync/`

- 独立 Go 模块，仅用标准库、零第三方依赖；独立镜像与单副本 Deployment（`manifests/nacos-skill-sync-deployment.yaml`、`charts/nacos-skill-sync`）；`Makefile` 新增构建目标。
- 核心组成：
  - `proxy_client.go`：代理只读接口客户端，凭据只放 `multipart/form-data` 请求体，不进日志与 query；
  - `gate.go`：版本闸（按 pin 解析目标版本，未上线/被禁用拦截）；
  - `zipcheck.go`：技能包 zip 校验与大小上限闸；
  - `control.go`：控制面客户端（拉配置、目标、读写游标）；
  - `plan.go`、`loop.go`、`push.go`、`cursor.go`、`main.go`：单轮同步流程、判定、批量推送与游标收敛；
  - `metrics.go`：`/metrics` 与 `/healthz`（`:9090`）。
- `9380bd83` 修复 chart 数值型环境变量按 64 位整数渲染，并补轮次超时中止语义（`round_ctx` 超时按失败处理）。

### 2.3 e2e 与文档

- `e2e/mock-skill-proxy.py`（代理 mock）、`e2e/mock-skill-sync-control.py`（控制面 mock）、`e2e/nacos-skill-sync-e2e.sh`（13 场景 S1–S13，进程内自举，不依赖集群）；`nacos-skill-sync/README.md` 初版运维说明。

## 3. 阶段二：页面化配置（2026-12-22）

### 3.1 配置表与密钥加密

- 新表 `nacos_skill_sync_config`（单行 `id=1`）：`proxy_base_url`、`namespace`、`username`、`password_cipher`、`proxy_timeout`、`version`、`updated_by`、`updated_at`。
- `backend/internal/service/skillsync_crypto.go`：口令使用 AES-256-GCM 加密存储，密钥材料为密钥字符串的 SHA-256，密文格式 `v1:base64(nonce||ciphertext)`；密钥回退链 `SKILL_SYNC_SECRET_KEY` → `AUTH_TOKEN` → `JWT_SECRET`（只在 `cmd/server/main.go` 展开）；`ErrSkillSyncKeyUnavailable` / `ErrSkillSyncConfigUnreadable` 两类错误显式区分。
- 只读视图 `GET /config` 永不返回口令，仅返回 `passwordConfigured`；明文只出现在 `GET /runtime`（唯一供同步器消费的端点）。

### 3.2 管理端点扩展

- 新增 `GET /config`、`PUT /config`（`version` 乐观锁，冲突返回 409）、`GET /runtime`。
- `/runtime` 返回 `schemaVersion`、`generatedAt`、`configVersion`、`config`（连接四元组 + 超时明文）与 `targets`（仅 `syncEnabled=true` 的目标）。
- `GET /bindings` 与既有 `/targets`、`/cursor` 保持原契约。

### 3.3 同步器运行时配置

- 每轮开头拉取 `GET /runtime`（新增 `runtime_config.go`）：
  - 优先级：页面配置 > env 兜底 > idle；不做逐字段混用；
  - 按源指纹（baseUrl / username / password / namespace / timeout 的哈希）变化才重建代理客户端，日志 `action=config_applied`；
  - runtime 拉取失败（网络 / 5xx / 解码）本轮中止并退避，不沿用上一轮配置；
  - runtime 404/405 视为控制面不提供页面配置，回退 env 兜底（并回落 `GET /targets`），保证升级窗口可用；
  - 页面配置字段非法 → fail-closed，不回落 env；无配置且无 env → idle 轮（零代理调用、零游标写入、进程不退出）；
  - 写开关与调度参数仍只由 env 决定，页面不可写。
- 指标新增 `nacos_skill_sync_config_version`（共 10 项）。

### 3.4 前端页面

- 新增 `/admin/skill-sync` 页面（`frontend/src/app/(admin)/admin/skill-sync/page.tsx`）与运维侧导航入口：同步源配置表单、绑定管理表、生效目标与游标只读区块。
- `frontend/src/lib/api.ts` 扩展配置/运行时/目标/游标/绑定接口类型；`frontend/src/lib/skill-sync.ts` 承载可单测的纯函数（`skill-sync.test.mjs`）。

### 3.5 e2e 与 QA 修复

- e2e 扩至 19 场景（S1–S19），新增页面配置覆盖 env、页面配置无 env 兜底、无配置 idle、配置非法 fail-closed、runtime 404 回退 env、runtime 500 fail-closed（S14–S19）。
- `8e748afc` 修复 QA 缺陷 D1–D4（chart secret 模板、runtime 配置分支与测试补充）。

## 4. 阶段三：全量自动发现（2026-12-22）

### 4.1 去绑定表，目标服务下沉到配置

- `GET/PUT /bindings` 端点与绑定表写入路径移除；`service_skill_bindings` 表与模型保留用于一次性迁移回填。
- `nacos_skill_sync_config` 新增 `target_services` 列；`PUT /config` 接收 `targetServices`（1..20 个、去重、必须存在，服务名校验）。同一份目标列表对所有源生效。
- `backend/internal/store/migrate.go` 的 Backfill 增加 `backfillSkillSyncTargetServices`：先检查配置表是否存在（`e1b54564` 修），再把旧 `service_skill_bindings` 中各服务名去重排序、最多截取 20 个回填进配置行 `id=1`。

### 4.2 同步器全量发现与追新

- 新增 `discover.go`：每轮在任何写动作前分页调用 `GET /api/nacos/ai/skills/list` 枚举该 namespace 全部技能（`pageSize=100`、最多 200 页、最多 20000 个）；完整性校验（`total` 一致、`pageNo` 回显、空页提前、重名、越界等任一违例 → `ErrListIncomplete` → 中止该源/本轮，绝不淘汰）；结果按名称排序后交给目标同步。
- `gate.go` 的 `ResolveLatest`：`enable=false` 直接 `blocked(disabled)` 且不调 Detail；有 `labels.latest` 时必须命中且该版本 `online`；缺失时取最高 online 版本（`x.y.z` 数值比较）；无 online 版本 `no_online_version`。
- 快速路径（D8）：列表项 `enable=true` + `labels.latest` 非空 + 游标 `state=applied` 且 `resolvedVersion==latest` → 直接 `hit`，不调 Detail（稳态轮 Detail=0）。
- `plan.go`：allowlist 支持 `service/*` 与整体 `*`；删除 `pin` / `pinKind` 语义。
- 淘汰规则：仅当技能从**完整**列表中消失、游标属于该源该 namespace、有 `appliedName` 且非 `evicted` 时，才按 `EVICT&&APPLY&&allowlisted` 执行 `DELETE /skills/{name}`；同一目标单轮消失候选 > 50 触发 burst 保险丝整源拒绝删除。
- 列表失败分类与边界（`21e8c546`）：
  - 401/403 立即失败（`upstream_total{result="auth"}`）；400/404/405 立即失败（`config`）；5xx/网络重试 3 次后放弃；
  - 列表调用失败或列表不完整 → 中止本轮（零推送、零删除、零游标写），`upstream_total` 分别记 `auth` / `config` / `error`；
  - 每轮开始 `discovered` 指标清零，失败/空轮为 0。
- 指标由 10 项扩至 11 项（新增 `nacos_skill_sync_discovered`，去掉 `pin` 相关语义）。

### 4.3 前端与部署

- `/admin/skill-sync` 页面改为「同步源配置 + 目标服务多选」，移除绑定表区块；`be1f01d7` 去掉提示文案里的反引号。
- `c589f221` 预置首次全量参数：chart 与 `manifests/nacos-skill-sync-deployment.yaml` 默认 `NACOS_SYNC_ROUND_TIMEOUT=600s`、`NACOS_SYNC_INTERVAL=300s`；`README.md` 补充全量发现注意事项。
- e2e：`mock-skill-proxy.py` 对齐真实 `skills/list` 契约，场景扩至 30 个（S1–S19 + S11b + S20–S29，其中 S20 分页、S21 列表 500 重试耗尽、S22 列表 401 立即中止、S23 列表截断 fail-closed、S24 latest 追新、S25 latest 缺失回退最高 online、S26 无 online、S27 多 target 复用列表与 Detail 缓存、S28 allowlist 服务通配、S29 namespace 隔离）。

## 5. 阶段四：控制台技能展示（2026-12-22）

- 问题：`verify-agent` 同步成功但控制台「技能」tab 看不到更新，原因是包级区块读取 `services.skills_json` 旧数据。
- 修复（分支 `agent-skills-tab`，`e492013b`，合并 `b7f2d496`）：
  - 新增 `frontend/src/lib/agent-skills.ts`：`normalizeRuntimeSkills(raw)` 归一运行时返回（非数组 → `[]`、跳过非对象与空 name、字段缺省空串、`enabled` 非布尔归一为 true、保序），配 8 个单测；
  - `frontend/src/app/(console)/console/agents/[id]/page.tsx` 的 `SkillsTab` 改为拉取 `/agent/{shortName}/skills`（带 `cancelled` 标记防切换串号），展示技能 / 来源（原始 `source`）/ 状态（启用 / 停用徽标），补错误行、空态与口径说明；
  - `frontend/src/proxy.ts` 把 `/agent/{short}/*` 反代到对应服务 `http://oaf-{short}-svc.agent-platform.svc.cluster.local:8100` 并注入 `X-User-Id`；
  - L4 用户技能区块不变，`ServiceDetail.skillsJson` 类型保留；backend 零改动。
- `/skills` 由 agent-framework 提供（`ToolController` → `SkillCatalogService.list()`），实时扫描 `/config/skills` ∪ frontmatter 声明，过滤禁用项，`source=local-dynamic`，返回 `name/description/displayName/version/source/required/dynamic/declaredButMissing/enabled`。
- 沙箱口径：`/skills` 是宿主 L2 目录视图，不含 L4；沙箱模式下的技能变更在下次沙箱启动/换代才生效；`SANDBOX_PROJECTION_ENABLED=false` 或 `SANDBOX_SKILLS_SHARED_STORE=off` 时可能出现假阳性；回写 L4 时同步技能属包基线，被 `SANDBOX_SYNC_SKIP_PACKAGE_BASELINE` 跳过。
- 部署验证：`platform-frontend:v10` 滚动升级；实测 `/agent/verify-agent/skills` 返回 170 条（含 `local-dynamic` / `teach-impeccable`），页面 chunk 命中新逻辑，`/login` 200；manifest chore `ec5874cc`。

## 6. 阶段五：多同步源 + 每源验证（分支 `nacos-skill-sync-multi-source`）

### 6.1 数据模型与迁移（`ac9c8443`）

- 新表 `nacos_skill_sync_source`：`id`、`sort_order`（即优先级，索引 `idx_source_sort`）、`proxy_base_url`、`namespace`、`username`、`password_cipher`、`proxy_timeout`、`created_at`、`updated_at`；页面支持 1–10 个源。
- 父表 `nacos_skill_sync_config`（`id=1`）保留 `version/updated_by/updated_at/target_services`，并镜像源[0]的旧 5 列以兼容旧同步器。
- 游标主键扩为 `(source_id, namespace, skill_name, target_service)`，`source_id` 默认 1；旧 174 行全部归 `source_id=1`。
- `backend/internal/store/migrate_skill_sync_source.go`：
  - `reshapeSkillSyncCursorKey` 在 `AutoMigrate` 前执行 7 步状态机（已有 `source_id` → 清理残留 legacy 表；仅 legacy 表 → 改回原名；两表并存 → 删 legacy；否则改名 legacy → sqlite 额外 `DROP INDEX IF EXISTS idx_cursor_state` → 按新模型建表 → `INSERT ... SELECT 1, ...` 拷贝 → 删 legacy 表），幂等且可从崩溃残留恢复；
  - `importLegacySkillSyncSource` 挂在 Backfill 末尾（既有历史回填之后）：源表为空且配置行 `id=1` 的 url / username / 密文均非空时，导入为 `id=1, sort_order=0` 的同步源。

### 6.2 管理端点契约（`0b1d4719`，均在 `/api/v1/admin/skill-sync`，`RequireAdmin`）

| 端点 | 变更 |
|---|---|
| `GET /config` | 返回 `configured`、`sources[]`（`id/proxyBaseUrl/namespace/username/passwordConfigured/proxyTimeout/sortOrder`）、兼容镜像字段（`proxyBaseUrl/namespace/username/passwordConfigured/proxyTimeout`）、`targetServices`、`version`、`updatedBy`、`updatedAt`；永不返回口令 |
| `PUT /config` | 支持 `sources[]` 整表替换：数组顺序 = 优先级（落 `sort_order`）、无 `id` 视为新增、缺失的旧源即删除、新源必填口令、旧源空口令沿用已存密文、`(proxyBaseUrl, namespace)` 去重；请求无 `sources` 且现有源 ≥2 → 400；请求无 `sources` 且现有源 ≤1 走旧单源兼容输入；`version` 冲突 409 |
| `GET /runtime` | 升 `schemaVersion: 3`：新增 `sources[]` 明文（`id/proxyBaseUrl/namespace/username/password/proxyTimeout`），`config` 保持为源[0]镜像以兼容旧客户端与旧后端；任一源密文不可读 → fail-closed（500） |
| `GET /targets` | 保持 `schemaVersion: 2`，仅返回 `syncEnabled=true` 的目标；`includeDisabled=1` 仍可见全部用于页面展示 |
| `GET /cursor` | `schemaVersion: 2`，行带 `source` 字段，支持 `?source=<非负整数>` 过滤（非法值 400） |
| `PUT /cursor` | 行带 `source`（缺省或 0 兜底第一源）、四列归并 upsert、行上限 200 → 500、`state` 白名单新增 `blocked_conflict` |
| `POST /verify` | 新增：真实校验单个同步源配置（见 §6.4） |

### 6.3 同步器多源循环与同名冲突（`c1e700e9`）

- 源解析优先级：页面 `sources[]` > 旧后端 `config` 单源（`id=1`） > env 兜底单源（`id=1`） > idle；不做逐字段混用。
- 非法源处理：单个源字段校验失败 → 跳过该源（`action=source_invalid`、`source_invalid_total{reason="config_invalid"}`、`cycle_total{result="partial"}`），其余源继续；全部源非法 → 整轮 fail-closed（不调代理、不写游标、不回落 env），`cycle_total{result="error"}`。
- 每源单独失败域：源轮内 `ErrProxyAuth` / `ErrProxyConfig` / 列表失败 / 列表不完整 / 轮超时只 abort 该源，该源本轮游标变更整体丢弃；每源结束独立 `PUT /cursor`（分片 500 行）；轮预算 `NACOS_SYNC_ROUND_TIMEOUT` 仍是整轮上限，每个后续源开始前剩余 < 10s 则该源跳过（`budget_exhausted`），已完成源游标已落盘。
- 客户端缓存按源指纹维护，runtime 消失的源同步清理缓存。
- 同名冲突（跨源、同 target）：
  - 按源顺序裁决，先声明者胜；抢占集是「该源本轮在自身 namespace 列表中发现的技能名」，与版本闸结论无关（先源同名技能即使 `disabled`/未上线，名字仍归先源）；
  - 后源游标写 `state=blocked_conflict`、`lastError=name_conflict: owned by source <N>`，不下载、不推送、不淘汰，日志 `action=blocked gateReason=name_conflict source=<id>`；
  - 稳态零写放大（状态与 `lastError` 未变不重写游标）；先源移除该技能后下一轮自愈；源重排后新胜出源接管；删除源不回收已下发技能，其游标行惰性残留；
  - 淘汰仅在当前源名下匹配游标（`key.source == 当前源` 且 namespace 一致），burst 保险丝按「源 + 目标」单轮计数。
- 指标扩至 15 项：新增 `nacos_skill_sync_sources`、`nacos_skill_sync_source_rounds_total{result}`（`ok/list_failed/round_aborted/budget_exhausted/cursor_upsert_failed/config_invalid`）、`nacos_skill_sync_source_invalid_total{reason}`、`nacos_skill_sync_conflict_total`；`cycle_total` 新增 `partial`（计入 `last_success`）；`upstream_total` 新增 `name_conflict`。
- 日志每行新增 `source=<id>`（单源 env/旧后端场景可缺省），`round_summary` 追加 `sources` / `sourcesInvalid` / `conflict`，所有源口令统一脱敏 `***`。

### 6.4 每源验证接口（`0b1d4719` 后端、`f1825f1b` 前端）

- `POST /api/v1/admin/skill-sync/verify`（`RequireAdmin`），输入 `sourceId?/proxyBaseUrl/namespace/username/password/proxyTimeout`：
  - 使用表单当前值发一次真实 `GET {baseUrl}/api/nacos/ai/skills/list?namespaceId=<ns>&pageNo=1&pageSize=1`，凭据仍只放在 multipart body；
  - 超时 `min(proxyTimeout, 10s)`（实现另有 2s 下限），无重试，不缓存；
  - 密码为空时仅允许 `sourceId` 对应已存源且 `baseUrl + username` 与存储逐字符相等，此时复用已存密文；
  - 结果字段 `ok/status/message/skillCount/durationMs/httpStatus/upstreamCode/checkedAt`，`status` 枚举 `ok/auth_failed/config_error/not_found/timeout/network_error/upstream_error`；`message` 脱敏并截断至 160 字符；
  - 仅参数非法返回 400；其余校验失败也以 HTTP 200 + `ok=false` + 枚举状态返回；该接口只是配置体检，不经同步器、不改变同步状态。
- 前端（`frontend/src/app/(admin)/admin/skill-sync/page.tsx`、`src/lib/skill-sync.ts`、`src/lib/api.ts`）：
  - 页面由单表单改为源卡片列表：每卡独立编辑 baseUrl / namespace / username / password / proxyTimeout，提供 `+ 添加同步源`（上限 10）与每源「验证」按钮，卡内显示验证结果条；
  - 新增纯函数：`SKILL_SYNC_SOURCE_LIMIT`、`blankSource`、`sourceKey`、`sourcesFromView`、`savedSourcesFromView`、`savedSourceFor`、`validateSource`、`sourcesUniqueError`、`buildVerifyPayload`、`canVerifySource`、`verifyPrecheckError`、`verifyStatusLabel`、`verifyBadge`、`verifyResultText`、`verifyStateText`、`verifyStateTone` 等；`skill-sync.test.mjs` 扩至 35 例；
  - 新 testid：`sync-source-card`、`sync-source-verify`、`sync-source-add`、`sync-source-verify-result`、`sync-cursor-source`（旧 `sync-proxy-base-url` 等已替换）；游标查询增加按源过滤。

### 6.5 兼容、发布顺序与回滚

- 推荐发布顺序：backend v7 → syncer 0.1.2 → frontend v11；实际部署使用 syncer **0.1.3**（在 0.1.2 基础上包含部署期修复 `c5e1cc5e`：`applySources` 后把缓存中的代理客户端回填到本轮 `sources[i].Proxy`，否则多源轮次源对象 `Proxy` 为空）。
- 旧同步器 0.1.1 跑在 v7 上只读 `/runtime.config`（源[0]镜像）→ 只同步最高优先级源；新同步器 0.1.2/0.1.3 可先于 v7 部署（`/runtime` 无 `sources` 时按单源 `id=1`，游标多带 `source:1` 被 v6 忽略，单源模式不会产出 `blocked_conflict`）。
- 回滚：同步器回 0.1.1 → `source_id>1` 与 `blocked_conflict` 游标行变惰性残留；后端回 v6 → 旧写路径仍用旧三元组主键，`source_id` 默认 1，不会产生重复行，回滚窗口内不要编辑同步源配置。

### 6.6 验证与后续项

- 已通过本机终端脚本（`.tmp/run-multisource-verify.sh`）完成三端定向验证：backend `gofmt`/`go build`、store / service / handler 定向与全包单测；同步器 `gofmt`/`go build`/`go vet`/`go test ./...`（含新增 `multi_source_test.go`）；前端 `node --test src/lib/skill-sync.test.mjs`、`npm test`、`tsc --noEmit` 与隔离构建/兼容检查；e2e 控制面 mock 已对齐多源契约。
- 部署与集群验证（2026-12-22 17:00，`c5e1cc5e` 后）：
  - 镜像：`platform-backend:v7`、`gaoyue1989/nacos-skill-sync:0.1.3`、`platform-frontend:v11` 均已滚动就绪（各 1/1 Running）；
  - MySQL：`nacos_skill_cursor` 174 行全部 `source_id=1`（`source_id>1` 为 0）；`nacos_skill_sync_source` 存在 `id=1, sort_order=0, namespace=public, username=nacos, timeout=30s`；`nacos_skill_sync_config` 行 `id=1, version=5, target_services=["oaf-verify-agent"]`；
  - 同步器首轮：`sources=1 discovered=174 pages=2 hits=168 failed=6 pushed=0`（日志 `action=round_summary`；6 个技能 `push_failed`，错误为 `proxy transient error code=30000 status=0 message=server error`，待上游/代理排查）；
  - 前端与接口：`/login` 200；无鉴权 `POST /api/v1/admin/skill-sync/verify` 返回 401；`platform-frontend:v11` 的 `.next/static/chunks` 与 SSR chunk 命中 `sync-source-verify`。
- 尚未完成：
  - 独立 QA 验收与多源 e2e 场景（设计为 S30–S39）因代理额度受限中断，e2e 脚本只补了 mock 夹具（`source()` 与游标 `source` 字段），场景本身未写入；当前脚本仍为 30 场景；
  - 分支 `nacos-skill-sync-multi-source` 当时尚未合并 master（现已并入统一 PR；当前集群运行的是该分支构建的镜像）；
  - 页面验证按钮与「+ 添加同步源」的人工点验；
  - 首轮 6 个 `code=30000` 失败技能的上游原因排查；
  - 已知 Low 项（未修）：verify 上游返回 HTTP 401/403 但响应体非 JSON 信封时归为 `upstream_error` 而非 `auth_failed`；verify 成功文案中 `namespace` 带反引号；多源 e2e 场景缺失（第六期已补 S30–S32，S33–S39 待补）。
- 已按默认值实现、待用户最终确认的取舍：源上限 10；不提供 0 源停用（0 源不可保存，需通过删除源/配置最小源数约束）；同名冲突先声明者胜；删除源不回收已下发技能；页面不提供上下移动按钮（顺序由数组保存顺序决定）；`partial` 计入 `last_success`。

## 7. 阶段六：同步源独立目标服务（2026-12-22，分支 `nacos-skill-sync-multi-source`）

需求：同步源配置中，每个同步源可绑定的目标服务单独配置，且一个目标服务只能绑定一个同步源。

### 7.1 数据模型与迁移

- `nacos_skill_sync_source` 新增 `target_services` 列（`gorm:"size:4096"`，JSON 数组文本，空为 `"[]"`），作为每源目标的事实源；父表 `nacos_skill_sync_config.target_services` 保留，语义改为所有源目标的并集（按源顺序去重），供旧前端/旧后端/旧同步器兼容。
- `migrate_skill_sync_source.go`：
  - `importLegacySkillSyncSource` 创建 legacy 源时同时写入 `TargetServices`（取父表值，空则 `"[]"`）；
  - 新增 `backfillSkillSyncSourceTargetServices`（`Backfill` 末尾，紧随 `importLegacySkillSyncSource`）：仅当源表存在 `target_services IS NULL` 行（AutoMigrate 加列遗留）时执行——读父表 `id=1` 目标列表，按 `sort_order asc, id asc` 给首源写父表目标、其余源写 `"[]"`，`UpdateColumn` 不改 `updated_at`，打印 `[migrate] skill-sync source target_services backfilled: first source id=... targets=... other sources=N`；无 NULL 行直接返回，严格幂等，不覆盖显式 `""`/`"[]"`。
- 存量多源库升级时原全局目标只归第一个源，其余源需在页面重新绑定目标（同步器会以 `no_targets` 跳过空目标源，不报错）。

### 7.2 管理端点契约

- `GET /config`：`sources[]` 每项新增 `targetServices`（非 nil 数组）；顶层 `targetServices` 为各源目标并集（兼容旧前端）。
- `PUT /config`：
  - 每源 `targetServices` 允许 0–20 个（本阶段页面曾要求每源 ≥1，第八期起页面与后端均允许 0 目标及全源空目标，且后端移除「并集至少 1 个」校验）；逐项 trim、非空、≤63 rune、源内去重；错误 `sources[%d]: targetServices[%d] ...`；
  - 跨源唯一：同一目标服务出现在多个源 → 400 `sources[<cur>]: targetServices[<j>] "<name>" is already bound to sources[<prev>]`；
  - 存在性校验：`sources[%d]: targetServices[%d]: service %q does not exist`；
  - 旧请求兼容：无 `sources` 的旧单源输入把顶层 `targetServices` 赋给该源；有 `sources` 且所有源均缺省 `targetServices` 且顶层 `targetServices` 非空时，顶层列表落到 `sources[0]`、其余为空；
  - 事务内持久化：源行写 `target_services`，父表写并集；删除源即释放其目标。
- `GET /runtime` 升 `schemaVersion: 4`：`sources[]` 每项新增 `targets: SkillSyncTarget[]`（仅该源 `targetServices` 中当前有效目标：`storageType=s3` 且 `running` 且 `baseUrl` 非空，按该源配置顺序）；顶层 `targets` 为各源目标按源顺序去重并集（旧同步器 0.1.3 兼容）；`config` 仍为源[0] 镜像（不含 targets）。
- `GET /targets` 保持 schemaVersion 2（选中目标并集）；`POST /verify`、`/cursor` 不变。
- 校验与保存仍在配置行 `FOR UPDATE` 事务内串行；跨源目标唯一不建数据库唯一索引。

### 7.3 同步器

- `control.go`：`RuntimeSource` 增加 `Targets []Target`，`Runtime()` 归一 nil 为 `[]Target{}`。
- `runtime_config.go`：`sourceRuntime` 增加 `Targets`；`resolveSources` 按 `schemaVersion >= 4` 取各源 `targets`，`<= 3`（旧后端）回退顶层 `runtime.Targets` 给所有源；旧 config/env 单源路径同样使用顶层 `targets`。
- `loop.go`：
  - `RunOnce` 按所有源 `Targets` 的服务名去重计 `targets` 指标与 `report.Targets`；唯一目标为 0 时走 `targets_empty` 结束；
  - 某源 `Targets` 为空时跳过：不 discover、不抢占、不写游标；`source_rounds_total{result="no_targets"}`、日志 `levelWarn action=source_skipped source=<id> gateReason=no_targets err="no target services bound to source"`，不计失败；`plan.go` 新增 `sourceReasonNoTargets = "no_targets"`；
  - `runSourceRound` 去掉全局 targets 参数，直接按 `source.Targets` 逐目标同步；`handleAbsent`/游标/淘汰逻辑不改（按 `(source, target, namespace)` 隔离，解绑/改绑不回收）；
  - 同名冲突改为目标服务维度：`claimTable` 记录 `owners[name][targetService]`，`claim(id, skills, targets)` 仅对该源覆盖的目标登记首个声明源，`owner(name, targetService)` 只返回覆盖该目标的先声明源；目标互不重叠的源同名技能不再互相 `blocked_conflict`，旧后端共享目标场景仍先声明者胜。
- 15 项指标数量不变；`source_rounds_total{result}` 新增取值 `no_targets`；`targets` gauge 语义为唯一目标服务数；README 已同步。

### 7.4 前端

- `frontend/src/lib/api.ts`：`SkillSyncSourceView` / `SkillSyncSourceInput` 增加 `targetServices: string[]`；顶层 `SkillSyncConfigInput.targetServices` 保留（并集兼容）。
- `frontend/src/lib/skill-sync.ts`：
  - `SyncSourceForm` 增加 `targetServices`，`SyncConfigForm` 去掉顶层 `targetServices`（`{ sources }`）；`blankSource` 初始空数组；`sourcesFromView` 按源映射，旧后端（全部源缺 `targetServices`）把顶层并集回退到源[0]，legacy 单源回退赋给该源；
  - 新增纯函数 `targetOwnerSource`（目标被哪个其他源绑定）、`allSourceTargets`（各源目标并集）、`sourcesTargetsUniqueError`（跨源重复文案）；
  - `validateSyncConfigForm` 按源校验：至少 1 个、最多 20 个、跨源重复；`buildConfigPayload` 每源带 `targetServices`，顶层带并集。（第八期起页面改用 `validateSingleSourceSave`：允许 0 目标与全源空目标；`validateSyncConfigForm` 仅保留兼容与旧单测。）
- `frontend/src/app/(admin)/admin/skill-sync/page.tsx`：
  - 移除全局目标服务区块；每张 `sync-source-card` 内嵌目标服务区块（新 testid：`sync-source-targets-hint`、`sync-source-targets-selected`、`sync-source-target-chip` / `-name` / `-remove`、`sync-source-target-search`、`sync-source-targets-picker`，均带 `data-source-index`；选项沿用 `sync-target-option` / `sync-target-option-checkbox`，被其他源绑定时禁用并标注「· 已绑定同步源 #N」、`data-bound-source-index`）；
  - 每源独立搜索词（按 sourceKey）；保存时用 `allSourceTargets` 做新增目标确认；
  - 生效目标表新增「同步源」列（`sync-target-owner`，按 `config.sources` 显示 `同步源 #N` 或 `—`），colSpan 改 4；
  - `skill-sync.test.mjs` 由 35 例扩至 40 例（每源目标校验、跨源重复、旧后端回退、payload 每源与顶层并集、`targetOwnerSource`、`allSourceTargets`、`sourcesTargetsUniqueError` 等）。

### 7.5 e2e、测试与验证

- `e2e/mock-skill-sync-control.py`：`/runtime` 支持 schemaVersion 4（每源 `targets` 优先取预设 `targets`，其次按源 `targetServices` 名称从 `STATE["targets"]` 过滤，所有源均未声明时沿用顶层；顶层为各源并集或预设 `targets`）；`/config` 读写每源 `targetServices`；PUT `/config` 校验与后端文案一致（含跨源重复 400）；`/__preset` 支持 `runtimeSchemaVersion: 4` 与源级 `targetServices`/`targets`。
- `e2e/nacos-skill-sync-e2e.sh`：新增 S30（schemaVersion 4 两源各自只推绑定目标）、S31（空目标源零调用跳过、`no_targets`、cycle ok）、S32（目标不重叠同名技能两边均推送无冲突），场景总数 33。
- 验证结果（本机）：
  - backend：`go test ./internal/service -run 'SkillSync' -count=1`、`go test ./internal/handler -run 'SkillSync' -count=1`、`go test ./internal/store -run 'SkillSync|Backfill' -count=1` 全绿（此前 `go vet` / `go build ./...` 通过）；
  - syncer：`cd nacos-skill-sync && go test -count=1 ./...` ok；
  - frontend：`node --test src/lib/skill-sync.test.mjs` 40/40、`npm run check:compat` PASS、`tsc --noEmit` 与 eslint 无报错；
  - e2e：`bash e2e/nacos-skill-sync-e2e.sh` PASS 33 / FAIL 0。
- 部署与后续项：2026-12-22 已按 `210ad05d` 更新镜像标签并构建部署 backend v8 / syncer 0.1.4 / frontend v12（集群三 Deployment 就绪）；多源 e2e 其余场景 S33–S39、独立 QA 与分支合并 master 待补。
- 默认取舍（待确认）：每源目标后端允许 0–20（第八期起页面亦允许 0 目标与全源空目标）、目标跨源互斥、解绑/改绑/删源不回收已下发技能、存量多源配置原全局目标归首源。

## 8. 阶段七：同步源自定义名称（2026-12-23，分支 `nacos-skill-sync-multi-source`）

需求：技能同步 → 同步源配置中，每个同步源的名称支持自定义修改（原仅显示 `同步源 #N`）。

### 8.1 数据模型与接口

- `nacos_skill_sync_source` 新增 `name` 列（`gorm:"size:128"`，Go 字段 `Name`）。AutoMigrate 自动加列，存量行空串表示未命名，无需数据迁移/回填；`importLegacySkillSyncSource` 导入的源不设名称。
- `SkillSyncSourceView` 新增 `Name string`（`json:"name"`，始终返回，空串表示未命名）；`SkillSyncSourceInput` 新增 `Name *string`（`json:"name"`）：nil（字段缺失或 null）表示已有源保留原名称、新源为空；显式空串表示清空；trim 后最多 64 个 Unicode 字符（`skillSyncSourceNameLimit = 64`，按 rune 计数）；非空名称在本次保存的所有源中必须唯一（空名不参与唯一性校验）。
- 校验错误（`ErrInvalidForm`，400）：超长 `sources[%d]: name must be at most 64 chars`；重名 `sources[%d]: name %q is duplicated with sources[%d]`（含先出现源下标）。名称校验与保存仍在配置行 `FOR UPDATE` 事务内执行。
- `GET /config`：`sources[]` 每项返回 `name`；顶层镜像不含名称字段。
- `PUT /config`：写入/更新源行 `name`；旧单源请求无 `sources` 且已有单源时保留原名称（缺省字段 + 既有 id），新 legacy 源名称为空。
- `/runtime` 保持 `schemaVersion: 4` 不变，`sources[]` 不输出 `name`（名称仅控制面展示，不影响同步器行为/日志/游标/冲突判定）；同步器、游标表不变。

### 8.2 前端

- `frontend/src/lib/api.ts`：`SkillSyncSourceView` / `SkillSyncSourceInput` 新增 `name: string`。
- `frontend/src/lib/skill-sync.ts`：`SyncSourceForm` 增加 `name`（`blankSource` 初始空串）；`sourcesFromView` 映射 `name`（旧后端缺省为空，legacy 单源为空）；`buildConfigPayload` 每源发送 trim 后的 `name`；新增纯函数 `sourceDisplayName`（自定义名或 `同步源 #N`）、`sourceReferenceLabel`（`同步源「名称」` 或 `同步源 #N`）、`validateSourceName`（64 字符上限，按 code point 计数）、`sourcesNameUniqueError`（trim 后非空重名）；`validateSyncConfigForm` 接入名称长度与重名校验。
- `frontend/src/app/(admin)/admin/skill-sync/page.tsx`：源卡片标题 `sync-source-title` 显示 `sourceDisplayName`；字段网格首行新增名称输入 `sync-source-name`（`data-source-index`，placeholder `可选，默认 同步源 #N`），改名走独立的 `updateSourceName` 不触发验证结果过期；目标选项被其他源绑定时文案显示「· 已绑定同步源「名称」」（无名回退 `同步源 #N`）；生效目标表「同步源」列同样显示名称归属；删除确认文案使用 `sourceReferenceLabel`。
- `skill-sync.test.mjs` 由 40 例增至 44 例（名称映射与缺省空串、`sourceDisplayName`/`sourceReferenceLabel`、64 字符边界、重名/空名、`validateSyncConfigForm` 名称校验、payload trim 等）。

### 8.3 e2e mock、测试与验证

- `e2e/mock-skill-sync-control.py`：`/config` GET 每源返回 `name`（缺省空串）；PUT 保存每源 `name`（缺失/null 保留已有源旧名、显式空串清空、新源缺省空串），校验超 64 字符/非空重名与后端同文案并返回 400 不落盘；`/runtime` 的 `sources[]` 不输出 `name`（与后端一致）；`/__preset` 源可带 `name`；顶部接口说明同步更新。
- 文档：设计文档 §3/§4/§7/§8/§9/§10/§11、归档索引、`e2e/AGENTS.md` 同步；`nacos-skill-sync/README.md` 无需改动（同步器与 runtime 契约未变）。
- 验证结果（本机）：
  - backend：`go test ./internal/service -run 'SkillSync' -count=1`、`go test ./internal/handler -run 'SkillSync' -count=1`、`go test ./internal/store -run 'SkillSync|Backfill' -count=1` 全绿；`go vet ./internal/service ./internal/store ./internal/handler`、`go build ./...` 通过；
  - syncer：`cd nacos-skill-sync && go test -count=1 ./...` 通过（未改代码）；
  - frontend：`node --test src/lib/skill-sync.test.mjs` 44/44、`npm run check:compat` PASS、`tsc --noEmit`、eslint 无报错；
  - e2e：`bash e2e/nacos-skill-sync-e2e.sh` PASS 33 / FAIL 0；mock 名称契约临时自测通过（GET/PUT 回显、缺失保留、空串清空、重名 400、超长 400、runtime 无 name）。
- 部署建议：backend v9 → frontend v13（syncer 0.1.4 无需重建）；名称为增量列与可选字段，旧前端/旧同步器兼容。

## 9. 阶段八：逐源保存、目标服务可空与移除确认（2026-12-23，分支 `nacos-skill-sync-multi-source`）

需求：`/admin/skill-sync` 的同步源配置由全局保存改为逐源保存；允许新建源、已绑定源及全部源都没有目标服务；移除同步源的目标服务时需确认。

### 9.1 前端逐源保存（`ed99c913`）

- `skill-sync.ts` 新增：
  - `savedFormSourcesFromView(view)`：从已保存视图构造基线源列表（未配置或空视图返回 `[]`）；
  - `planSingleSourceSave(formSources, targetIndex, persistedSources)`：已有 `id` 按基线位置替换（`isNew=false`），新源或未知 `id` 追加末尾（`isNew=true`）；其他源未保存草稿不进入请求；
  - `validateSingleSourceSave(plan, configured)`：只校验当前源（名称、字段、口令、目标数上限、与基线其他源的名称唯一 / `(url, namespace)` 去重 / 目标互斥、源总数 ≤10）。
- `page.tsx`：
  - 移除底部全局「保存」按钮，源卡片操作区新增「保存」按钮 `sync-source-save`（`data-source-index`），保存中显示「保存中…」，`busyKey` 保存期间禁用同页验证/保存/删除写操作；
  - `saveSource(index)` 以 `plan.sources` 构造 `PUT /config` 载荷；用返回视图按 id（新源按新 id 或 `(url, namespace)` 回退）回填该卡，刷新 `id`/`passwordConfigured`、清空口令框与该源验证状态，保留其他卡草稿；409 走配置冲突提示；
  - 删除：新源确认后仅移除本地卡片；已有源确认后以基线去掉该源并 `PUT /config` 持久化；已有源仅剩 1 个时删除按钮禁用，守卫提示「至少保留一个已保存的同步源，请先保存其他新同步源后再删除」。
- `components/ui.tsx`：`Btn` 透传 `dataSourceIndex` → `data-source-index`，支持源卡片测试定位。

### 9.2 目标服务可空（`a55911ac` `7cf72f7b` `dcec46ab`）

- 演进：先放宽「新建源可不选目标」（`a55911ac`），再放宽为任意源/全源可清空（`7cf72f7b`），最终移除全源并集至少 1 个约束（`dcec46ab`）。
- 后端 `SkillSyncPutConfig` 删除 `targetServices must contain at least 1 service` 校验：源行/父表 `target_services` 可为 `"[]"`，`/runtime` 对应源 `targets=[]`；同步器空目标源 `no_targets` 跳过，全空 `targets_empty` 结束本轮。`skillsync_config_test.go` 重写为允许空目标（单源/全源）并断言回环与 runtime；`skillsync_handler_test` 对应改为 200 用例。
- 前端 `validateSingleSourceSave` 允许任意源 0–20 个目标（含全空）；空目标提示统一为「可不选目标服务，保存后该源暂不同步」（`sync-source-targets-empty`）。
- e2e mock `mock-skill-sync-control.py` 删除并集非空 400，与后端契约一致。

### 9.3 移除目标服务确认（`cd12efbe`）

- `toggleSourceTarget` 在目标已选中时先 `confirm`：「确认从{同步源标识}移除目标服务「{服务名}」？保存后该源不再向该服务同步，已下发的技能不会被回收。」；取消则不改表单；chip `×` 与选择器取消勾选共用该路径。

### 9.4 验证与部署

- 前端：`npm test` 194/194（其中 `skill-sync.test.mjs` 49 例，新增 `savedFormSourcesFromView`、`planSingleSourceSave`、`validateSingleSourceSave` 的逐源替换/新增追加/空目标/冲突/上限等用例）、`tsc --noEmit`、`eslint` 0 error、`npm run build`；`check:compat` PASS。
- 后端：`go test ./internal/service ./internal/handler ./internal/store` 通过（含空目标保存与 runtime 回环）。
- e2e：`bash e2e/nacos-skill-sync-e2e.sh` PASS 33 / FAIL 0（mock 删除全空拒绝后回归）。
- 部署：`platform-frontend:v14`→`v15`→`v16`→`v17`→`v18` 依次部署；`platform-backend:v10`（`dcec46ab`）滚动成功；`platform-frontend:v18`（`cd12efbe`）滚动成功；`nacos-skill-sync` 保持 `0.1.4`；`/healthz`、`/login` 均 200。

## 10. 阶段九：控制台 Agent 技能列表分页（2026-12-23，分支 `nacos-skill-sync-multi-source`）

需求：控制台 Agent 详情「技能」tab 的包级技能列表（运行时 `GET /skills`，实测约 170+ 条）与用户级技能列表支持分页展示，避免长列表。

### 10.1 前端改动

- `frontend/src/lib/agent-skills.ts`：
  - 新增常量 `SKILLS_PAGE_SIZE_OPTIONS = [10, 20, 50]`、`DEFAULT_SKILLS_PAGE_SIZE = 20`；
  - 新增 `paginateSkills<T>(items, page, pageSize)` 纯函数：非法/非正 `pageSize` 回退默认 20，`page` 非法/越界自动收敛到 `[1, totalPages]`，空列表 `totalPages = 1`，返回 `{ items, page, pageSize, total, totalPages }`。
- `frontend/src/app/(console)/console/agents/[id]/page.tsx`：
  - 新增 `SkillPager` 组件：`共 N 条，第 X / Y 页` + 页大小下拉（10/20/50 条/页）+ 上一页/下一页，`total <= 0` 时不渲染；测试定位 `pkg-skills-*`（包级）与 `l4-skills-*`（用户级）的 `pagination` / `page-size` / `prev-page` / `next-page`；
  - `SkillsTab` 为两张表分别维护 `page` / `pageSize` 状态（默认 20），切换 Agent 时重置到第 1 页，切换页大小时重置到第 1 页；表格渲染当前页切片；删除 L4 技能后列表缩短时由 `paginateSkills` 自动收敛显示末页。
- 后端与同步器零改动：运行时 `GET /skills` 仍返回全量列表，分页在浏览器端完成。

### 10.2 验证与部署

- 前端：`node --test src/lib/agent-skills.test.mjs` 12/12（新增分页切片、越界/非法页码收敛、默认页大小与空列表、页大小选项 4 例）；`npm test` 全量 198/198；`tsc --noEmit`；`npm run lint` 0 error；`npm run build` 成功；`npm run check:compat` PASS（Chrome 90 基线）。
- 部署：仅 `platform-frontend:v18` → `v19` 滚动更新并导入 kind；`platform-backend:v10`、`nacos-skill-sync:0.1.4` 不变；`/healthz`、`/login` 均 200。
- 文档：设计文档 §7.2、§8.1/§8.2、§9、§11 与本文件同步更新。

## 11. 阶段十：控制台 Agent 技能列表检索（2026-12-23，分支 `nacos-skill-sync-multi-source`）

需求：控制台 Agent 详情「技能」tab 的包级技能（运行时 `/skills`，实测 170+ 条）与用户级技能列表，支持按技能名检索定位。

### 11.1 前端改动

- `frontend/src/lib/agent-skills.ts`：新增 `filterSkillsByName<T extends { name: string; displayName?: string }>(items, keyword)`：关键词 trim + 小写后包含匹配 `name`，存在 `displayName` 时一并匹配；空关键词返回全部条目（浅拷贝数组、不排序，条目引用保持原对象）。
- `frontend/src/app/(console)/console/agents/[id]/page.tsx` 的 `SkillsTab`：
  - 包级/用户级卡片顶部各增加 `按技能名检索` 输入框（`pkg-skills-search` / `l4-skills-search`），受控状态 `pkgKeyword` / `l4Keyword`；
  - 过滤在分页前执行：`filterSkillsByName` → `paginateSkills`，检索结果与页码联动，输入变化即回到第 1 页；切换 Agent 时清空关键词并回到第 1 页；
  - 关键词非空时显示 `匹配 N 条`（`pkg-skills-match-count` / `l4-skills-match-count`）；无匹配时表格内显示 `未找到匹配「关键词」的技能`（`pkg-skills-no-match` / `l4-skills-no-match`）；
  - 原空态（`当前无可用技能` / `暂无用户级技能…`）仅在原始数据为空时展示；页脚计数与分页页数按过滤后总数计算。
- 后端与同步器零改动，仍为纯前端筛选。

### 11.2 验证与部署

- 前端：`node --test src/lib/agent-skills.test.mjs` 14/14（新增 `filterSkillsByName` trim + 大小写、`displayName` 匹配与条目引用保真 2 例）；`npm test` 全量 200/200；`tsc --noEmit`；`npm run lint` 0 error；`npm run build` 成功；`npm run check:compat` PASS。
- 部署：仅 `platform-frontend:v19` → `v20` 滚动更新并导入 kind；`platform-backend:v10`、`nacos-skill-sync:0.1.4` 不变；`/healthz`、`/login` 均 200。
- 文档：设计文档 §7.2、§8.1/§8.2、§9、§11、`docs/implementation/05-agent-detail.md` 与本文件同步更新。

## 12. 运行排障：新增目标 `oaf-agent` 首轮不同步（2026-12-23，无镜像变更）

现象：运维侧新建「全流程验证」Agent（服务 `oaf-agent`，已配置 S3 技能存储）并在同步源 `public` 勾选为目标服务，数分钟后技能列表无新增、S3 前缀 `oaf-skills/oaf-agent/` 为空。

定位到两个叠加原因：

1. **同步器处于失败退避窗口**：`nacos-skill-sync` 在 02:59:46Z 与 03:09:59Z 两轮 `list_failed`（代理返回 `code=10001 message=access denied`，代理/Nacos 侧瞬态鉴权异常，约 03:20 直连代理复测已恢复），按指数退避进入 20 分钟等待（下一轮约 03:29:59Z）；而配置在 03:10:44Z 才保存，同步器只在轮次开始时拉取 `/runtime`，退避期间不会感知配置变化或目标变更。
2. **部署 env 白名单过窄**：集群 Deployment 实际为 `NACOS_SYNC_APPLY=true`、`NACOS_SYNC_ALLOWLIST=oaf-verify-agent/*`（仓库清单则是 `APPLY=false`、`ALLOWLIST=""`，长期漂移）；重启同步器后首轮日志 `oaf-agent` 全量 `would_push gateReason=not_allowlisted`，即新目标被写死的白名单拦截。

处置：将线上 `NACOS_SYNC_ALLOWLIST` 改为 `*`（目标改由控制面页面决定），同步修正 `manifests/nacos-skill-sync-deployment.yaml` 为 `NACOS_SYNC_APPLY=true` / `NACOS_SYNC_ALLOWLIST=*` 并加注释；删除同步器 Pod 触发新一轮。

结果：首轮 `targets=2 skills=348 hits=168 pushed=168 failed=12`（`durationMs=109136`），`oaf-agent` 写入 168 个技能；S3 `oaf-skills/oaf-agent/` 有 171 个条目（`_bundles`、`_manifest.json` + 169 个技能目录，含 1 个原本地技能），运行时 `GET /skills` 返回 169 条。剩余 6 个技能（`docx`、`pptx`、`xlsx`、`ui-ux-pro-max`、`web-artifacts-builder`、`writing-skills`）两目标均 `push_failed`，直连代理下载确认上游 Nacos 返回 `code=30000` / `Failed to create skill zip: Illegal base64 character 3c`，属 Nacos 侧技能打包数据问题，待上游修复后下一轮自动补齐。

运维提示：同步器 `Loop` 的失败退避（`failures` 递增，20m 封顶）与配置热更新相互独立；修改配置/新增目标后若日志显示正在 `backoff`，需等待退避结束或重启同步器 Pod 以立即触发一轮。

## 13. 同步器写闸默认值改为 APPLY=true / ALLOWLIST=*（2026-12-23）

需求：把 `NACOS_SYNC_APPLY=true` 与 `NACOS_SYNC_ALLOWLIST=*` 设为 `nacos-skill-sync` 的默认配置，避免新部署或未配 env 时默认落在 dry-run（且 allowlist 为空时即使 apply=true 也不推送），并防止页面新绑定的目标再次被旧白名单拦截。

改动：
- `nacos-skill-sync/main.go`：新增 `defaultApply = true`；`Config.Allowlist` 初始为 `["*"]`；`NACOS_SYNC_APPLY` 未设置时默认 `true`；`NACOS_SYNC_ALLOWLIST` 未设置或为空串时保留默认 `*`，非空才按原规则解析并校验。`NACOS_SYNC_EVICT` 保持默认 `false`。
- `nacos-skill-sync/main_test.go`：`TestLoadConfigDefaults` 断言改为 `Apply=true`、`Allowlist=["*"]`；其余解析用例保持。
- `charts/nacos-skill-sync/values.yaml`：`apply: true`、`allowlist: "*"`；`templates/deployment.yaml` 对 allowlist 使用 `default "*"`；`_helpers.tpl` 删除「apply=true 且 allowlist 为空仍 dry-run」告警（空值现回退 `*`）。
- `e2e/nacos-skill-sync-e2e.sh`：S1 dry-run 用例显式传 `NACOS_SYNC_APPLY=false`（不再依赖默认 false）。
- `nacos-skill-sync/README.md`：环境变量默认值表、上线 dry-run 步骤（显式 `APPLY=false`）、关写说明（`ALLOWLIST` 留空回退 `*`，不能用于关写）同步更新。`manifests/nacos-skill-sync-deployment.yaml` 已为 `APPLY=true` / `ALLOWLIST=*`（§12 已改）。
- 镜像：已重建 `gaoyue1989/nacos-skill-sync:0.1.5` 并导入 kind，更新部署清单标签与线上镜像；`platform-backend:v10`、`platform-frontend:v20` 不变。

验证：容器内 `gofmt` + `go test ./...` 通过；e2e `PASS 33 / FAIL 0`；`helm template` 渲染 `NACOS_SYNC_APPLY="true"`、`NACOS_SYNC_ALLOWLIST="*"`。

## 14. 阶段十一：勾选未配置 S3 的目标服务提示（2026-12-23，分支 `nacos-skill-sync-multi-source`）

需求：新建 Agent 默认 `SKILL_STORAGE_TYPE=local` 时仍会出现在同步源「目标服务」选择器（候选来自全量 `listServices`，后端保存仅校验服务存在），勾选并保存后同步器 `/runtime` 会因 `syncEnabled=false` 静默跳过；需在页面给出明确提示，避免误以为已生效。

改动：
- `frontend/src/lib/skill-sync.ts`：
  - `TargetServiceOption` 增加 `envJson?: string`；
  - 新增 `isS3SkillStorageEnv(envJson)`：解析 `envJson`，`SKILL_STORAGE_TYPE` trim + 小写等于 `s3` 才返回 `true`；空值、非法 JSON、非对象、非字符串值均返回 `false`（与后端 `k8s.S3SkillsEnabled` 语义一致）；
  - 新增 `nonS3SelectedTargets(selected, services)`：返回已选目标中存在于服务列表且未配置 S3 的服务名（去重，保持选中顺序；不存在的目标由既有 `missingTargetServices` 标红，不重复提示）。
- `frontend/src/app/(admin)/admin/skill-sync/page.tsx`：
  - 目标服务选择器选项行：服务未配置 S3 时追加琥珀标记「未配置 S3」（`sync-target-option-non-s3`，带 `data-source-index`）；
  - 已选 chips 下方：`nonS3Targets.length > 0` 时显示琥珀提示条（`sync-source-non-s3-hint`，`role="status"`，带 `data-source-index`），列出服务名并提示「已选目标服务未配置 S3 技能存储（SKILL_STORAGE_TYPE=s3），保存后不会同步：…。请先到「运维侧 → 服务 → 对应服务 → 环境变量」配置 S3 并保存、滚动重启，再回来同步。」；
  - 不阻止保存，后端契约与同步器零改动。
- 测试：`frontend/src/lib/skill-sync.test.mjs` 新增 2 例（S3 env 解析边界；`nonS3SelectedTargets` 过滤 S3/未配置/非法 env/缺失服务/去重），`skill-sync.test.mjs` 51/51、`npm test` 202/202。

验证与部署：
- 前端：`node --test src/lib/skill-sync.test.mjs` 51/51；`npm test` 202/202；`tsc --noEmit`；`npm run lint` 0 error（仅既有 warning）；`npm run build` 成功。
- 部署：仅构建并导入 `platform-frontend:v21`，滚动更新 `deploy/platform-frontend`；因节点内存 requests 已近 99%，默认 `maxSurge=25%` 下新 Pod 无法调度（Pending），本次将 `platform-frontend` 的 `rollingUpdate.maxSurge=0` / `maxUnavailable=1`（已写入 `manifests/frontend.yaml` 并加注释）后置换成功（`1/1 Running`），`/healthz`、`/login` 均 200；`platform-backend:v10`、`nacos-skill-sync:0.1.5` 不变。
- 文档：设计文档顶部状态行与 §7.1、本文件（本节与 §15 文件清单）同步更新。

## 15. 文件变更清单（按模块）

| 模块 | 文件 | 说明 |
|---|---|---|
| backend store | `internal/store/model.go`、`db.go`、`migrate.go`、`migrate_skill_sync_source.go`、`migrate_skill_sync_source_test.go`、`migrate_skillsync_test.go` | 技能同步 3 张表 + 旧绑定表；游标重塑状态机、目标服务回填、旧配置导入源[0]、源 `target_services` 回填、源 `name` 列 |
| backend service | `internal/service/skillsync.go`、`skillsync_config.go`、`skillsync_crypto.go`、`skillsync_verify.go` 及对应 `_test.go`、`testkit_test.go`、`publish.go` | 目标/游标服务、配置读写与加解密、运行时视图（schemaVersion 4）、源名称校验与持久化、verify 校验 |
| backend handler | `internal/handler/skillsync.go` 及 `_test.go`、`router.go`、`router_test.go`、`authhelpers_test.go`、`respond.go` | `/api/v1/admin/skill-sync` 端点与鉴权挂载 |
| backend cmd/config | `cmd/server/main.go`、`config/config.go` | 密钥回退链展开与配置项 |
| 同步器 | `nacos-skill-sync/*.go`（`main/loop/control/cursor/proxy_client/gate/plan/push/zipcheck/discover/runtime_config/metrics` 及测试，新增 `multi_source_test.go`）、`README.md`、`Dockerfile` | 全量发现、运行时配置热重建、多源循环、按源目标隔离、目标维度同名冲突、15 项指标（第七期无改动） |
| 前端 | `src/app/(admin)/admin/skill-sync/page.tsx`、`src/app/(console)/console/agents/[id]/page.tsx`、`src/app/(admin)/layout.tsx`、`src/components/ui.tsx`、`src/lib/api.ts`、`src/lib/skill-sync.ts`、`src/lib/skill-sync.test.mjs`、`src/lib/agent-skills.ts`、`src/lib/agent-skills.test.mjs`、`src/proxy.ts` | 管理页多源卡片 + 验证按钮 + 每源目标服务多选 + 同步源名称输入与展示 + 逐源保存/移除目标确认 + 未配置 S3 目标提示（选项标记 + 已选提示条）+ 游标表技能名检索与分页；控制台技能 tab 改调运行时 `/skills` 并支持分页（包级/用户级独立分页，10/20/50 可选）与技能名检索（`filterSkillsByName`，含匹配计数/无匹配提示） |
| 部署物 | `manifests/nacos-skill-sync-deployment.yaml`、`charts/nacos-skill-sync/**`、`Makefile`、`manifests/platform.yaml`、`manifests/frontend.yaml` | Deployment/chart/构建目标/镜像标签（当前已部署 backend v11 / syncer 0.1.5 / frontend v22，清单提交 `bc8f79fd`、`dcec46ab`、`cd12efbe`、`618d2d32`、`4a5ed991`、`707cd80b`、`1dfcb024` 及本期） |
| e2e | `e2e/mock-skill-proxy.py`、`e2e/mock-skill-sync-control.py`、`e2e/nacos-skill-sync-e2e.sh`、`e2e/AGENTS.md` | 双 mock 与场景脚本（33 场景，含 S30–S32；mock `/config` 支持源 `name`）；其余多源场景 S33–S39 待补 |
| 文档 | `README.md`、`nacos-skill-sync/README.md`、`docs/design/README.md`、`docs/nacos-skill-proxy-261223.md`、`docs/nacos-skill-proxy-api-261223.md`、`docs/nacos-skill-proxy-local-deploy-verify-261223.md`、本文件 | 根 README 注意事项、同步器运维手册、设计归档索引、nacos-skill-proxy 工程/接口/本地部署验证文档（§19） |

## 16. 平台修复：新建包预建 `skills/` 目录（2026-12-23，backend v11）

背景：新建 Agent 保存 `SKILL_STORAGE_TYPE=s3` 后滚动重启失败，连续影响 `oaf-skill-agent`（`packages/7`）与 `oaf-skill-a-test`（`packages/8`）：包目录缺少 `skills/`，S3 模式把 `/config` 只读 subPath 挂到包目录、同时把 emptyDir 挂到 `/config/skills`，runc 无法在只读 rootfs 创建挂载点，报 `error mounting .../skills-cache to rootfs at /config/skills: mkdirat .../rootfs/config/skills: read-only file system`（`RunContainerError`/`StartError` Exit 128，容器日志为空），Deployment 等 2 分钟就绪超时后服务转 `deploy_failed`。

改动：
- `backend/internal/store/fs.go`：`ExtractZipTo` 解包成功末尾预建 `<dest>/skills`（`os.MkdirAll(..., 0o755)`）；后端进程 UID 10001，目录属主与包目录一致。上传、生成（`registerZipCore`）、在线编辑派生（`package_version.go` `CreateVersion`）统一走该函数，覆盖全部建包路径；zip 本身含 `skills/` 内容时保持原样。
- 测试：`backend/internal/store/fs_test.go` 新增 `TestExtractZipToPrecreatesSkillsDir`（无 `skills` 条目的包落盘后生成 0755 空目录，带内容包不丢内容）；`backend/internal/service/package_test.go` 新增 `TestUploadPrecreatesSkillsDir`（上传链路 + 包树暴露 `skills` 目录）；`package_version_test.go` 新增 `TestCreateVersionPrecreatesSkillsDir`（编辑派生包同样预建）。
- 文档：`docs/design/s3-skill-storage-design-261202.md` §5 补记、`backend/AGENTS.md` 关键约定。

验证与部署：
- 后端单测（容器 `golang:1.26`，挂载整仓）：`go test ./internal/store ./internal/service ./internal/handler` 全通过。
- 部署：构建 `platform-backend:v11` 导入 kind；节点内存 requests 已 99%，先将 `deploy/platform-backend` 滚动策略设为 `maxSurge=0 / maxUnavailable=1`（写入 `manifests/platform.yaml` 并加注释）再更新镜像，rollout 完成 `/healthz` 200。
- 说明：本修复只对**新建/派生**的包生效，存量 `packages/7`、`packages/8` 仍缺 `skills/`，需手工补目录或重建包。

## 17. 阶段十二：技能同步页游标分页与按技能名检索（2026-12-23，frontend v22）

需求：`/admin/skill-sync` 的「游标」只读表此前一次性渲染 `GET /cursor` 返回的全部行，数据量大时不便查阅；需支持分页展示并按技能名检索，与先前控制台技能表的分页/检索交互保持一致。

改动：
- `frontend/src/lib/skill-sync.ts`：新增 `filterSyncCursorsBySkillName(rows, keyword)`：关键词 trim + 小写后对 `skillName` 做包含匹配；空关键词返回浅拷贝（不修改入参顺序）。
- `frontend/src/app/(admin)/admin/skill-sync/page.tsx`：
  - 游标区新增 `SyncCursorPager` 组件（沿用控制台 `SkillPager` 交互与样式；`total<=0` 不渲染），数据源复用 `agent-skills.ts` 的 `paginateSkills`、`DEFAULT_SKILLS_PAGE_SIZE`、`SKILLS_PAGE_SIZE_OPTIONS`（默认 20 条/页，可选 10/20/50）。
  - 状态：`cursorKeyword`、`cursorPage`、`cursorPageSize`；`filteredCursors = filterSyncCursorsBySkillName(cursors, cursorKeyword)`，`pagedCursors = paginateSkills(filteredCursors, cursorPage, cursorPageSize)`。
  - 搜索框 `sync-cursors-search`（placeholder「按技能名检索」）输入变化即过滤并重置第 1 页；关键词非空显示 `sync-cursors-match-count`「匹配 N 条」；有数据但过滤为空显示 `sync-cursors-no-match`「未找到匹配「关键词」的游标」；`cursors.length === 0` 仍显示「暂无游标」。
  - 页脚 `sync-cursors-pagination` 显示「共 N 条，第 X / Y 页」，含 `sync-cursors-page-size` / `sync-cursors-prev-page` / `sync-cursors-next-page`；切换页大小重置第 1 页；游标刷新（保存/删除源后 `loadCursors`）导致当前页越界时由 effect 收敛至 `totalPages`。
  - 表格仅渲染当前页 `pagedCursors.items`；后端 `GET /cursor`、同步器与契约零改动。
- 测试：`frontend/src/lib/skill-sync.test.mjs` 新增 1 例（trim/大小写/无匹配/空关键词浅拷贝），`skill-sync.test.mjs` 52/52、`npm test` 203/203。

验证与部署：
- 前端：`node --test src/lib/skill-sync.test.mjs` 52/52；`npm test` 203/203；`tsc --noEmit` 通过；`npm run lint` 0 error（12 条既有 warning）；`npm run check:compat` PASS；`npm run build` 成功（Docker 构建）。
- 部署：仅构建并导入 `platform-frontend:v22`，滚动更新 `deploy/platform-frontend`（`manifests/frontend.yaml` 已固定 `maxSurge=0 / maxUnavailable=1`）；`platform-backend:v11`、`nacos-skill-sync:0.1.5` 不变。
- 文档：设计文档状态行、§7.1、§8.1、§9、§11 与本文件同步更新。

## 18. 部署清理：移除 `NACOS_SYNC_PROXY_*` env 兜底（2026-12-23）

确认后续所有同步源统一在「技能同步 → 同步源」页面管理，部署不再保留 env 兜底配置，避免与页面配置出现两份不一致的代理地址/账号。

改动：
- `manifests/nacos-skill-sync-deployment.yaml`：删除 `NACOS_SYNC_PROXY_BASE_URL`、`NACOS_SYNC_NAMESPACE`、`NACOS_SYNC_PROXY_TIMEOUT` 与 Secret 注入的 `NACOS_SYNC_PROXY_USERNAME` / `NACOS_SYNC_PROXY_PASSWORD`；仅保留 `NACOS_SYNC_CONTROL_URL`、`NACOS_SYNC_CONTROL_TOKEN` 及轮次/写闸配置，并加注释说明同步源由页面经 `/runtime` 下发。
- 集群：从 `namespace/agent-platform` 的 Secret `nacos-skill-sync` 删除 `proxy-username`、`proxy-password` 两键（仅保留 `control-auth-token`），重放清单触发 `Recreate` 滚动。
- 同步器代码与 chart 保留 env 兜底语义（无页面配置时仍可用，兼容非页面部署场景），本次仅调整本环境部署配置。
- 文档：`docs/design/nacos-skill-sync-design-261222.md` §1 组件表与 §2.2、`nacos-skill-sync/README.md` 配置表补记。

验证：
- `kubectl rollout status deploy/nacos-skill-sync` 成功；启动日志 `proxyBase= hasProxyCreds=false proxyUserLen=0 control=http://platform-backend.agent-platform.svc.cluster.local:8080`。
- 首轮同步 `cycle=1`：`source=1`（public）与 `source=2`（skill_test）均 `action=config_applied ... gateReason=control revision=32`，随后 `oaf-skill-c-test` 技能持续 `hit` / `pushed`，证明读源完全来自控制面配置、idle 兜底未触发。

## 19. 文档归档：nacos-skill-proxy 本地部署与验证文档迁入 `docs/`（2026-12-23）

将 `nacos-skill-proxy` 项目的三份说明文档统一收入 `agent-manager/docs/` 并重命名，同时在技能源设计文档中附上入口：

- `nacos-skill-proxy/README.md` → `docs/nacos-skill-proxy-261223.md`（工程背景与实现说明）
- `nacos-skill-proxy/API.md` → `docs/nacos-skill-proxy-api-261223.md`（四个只读接口完整契约、参数、响应字段与错误码）
- `nacos-skill-proxy/LOCAL_DEPLOY_AND_VERIFY.md` → `docs/nacos-skill-proxy-local-deploy-verify-261223.md`（Nacos 3.2.2 启动、代理构建运行、实现说明、接口文档与接入 agent-manager 的端到端验证步骤）
- 三份文档内部互链同步改为新文件名；`docs/design/nacos-skill-sync-design-261222.md` §2.2 增加三份文档链接，文末新增 §12 附录摘要并附入口；已校验所有相对链接无断链。
- `nacos-skill-proxy/` 源码目录保持不变（仅迁出文档）。
- 后续评审修复（§20）按 AGENTS.md「文档名携带修改日期」将三份文档加上归档日期后缀 `-261223`，全仓引用同步更新。

## 20. PR #1184 Code Review 修复（2026-12-24）

按评审逐项修复（P0 1 项、P1 6 项、P2 8 项、P3 4 项），代码不加注释、不改变外部契约；本文件与设计文档、`docs/design/README.md` 同步。

安全与运行时：
- **非 root 运行**：`nacos-skill-sync/Dockerfile` 在 `FROM scratch` 后增加 `USER 65532:65532`；`manifests/nacos-skill-sync-deployment.yaml` 与 `charts/nacos-skill-sync`（`values.yaml` / `deployment.yaml`）securityContext 显式 `runAsUser: 65532` / `runAsGroup: 65532`，与 `runAsNonRoot: true` 一致。
- **SSRF 与重定向**：`nacos-skill-sync/proxy_client.go` 新建带校验的 `DialContext`（拒绝 link-local / unspecified / multicast 与 `metadata.google.internal`，保留 loopback 与集群内域名/私网，解析后逐 IP 校验防 DNS rebinding，不走 `HTTP_PROXY`），`CheckRedirect` 返回 `http.ErrUseLastResponse` 不再跟随重定向；`main.go` 的 `normalizeBaseURL` 与 `runtime_config.go` 的 `proxySettings.validate` 复用同一 host 校验；backend `skillsync_config.go` 的 `normalizeSkillSyncBaseURL`（含 `skillSyncMetadataHost`）与 `skillsync_verify.go` 的 HTTP client 采用同等防护并补单测。
- **Zip-bomb 溢出与伪造头**：`zipcheck.go` 声明解压总量改为 uint64 累加（`UncompressedSize64 > limit-declared` 判溢出）、条目上限 2000，并对非目录条目流式统计实际解压字节（`countZipEntryBytes`），超出或数据不一致一律拒绝；`zipcheck_test.go` 新增伪造中央目录 size 与超量条目用例。
- **脱敏**：`main.go` 新增 `redactConfigSecrets` 覆盖 `ControlToken`，`runWith` 启动/失败日志与 `loop.go` 的 `redactAll` 统一脱敏；`proxy_client_test.go` 增加 `TestSyncerRedactsControlToken`。
- **启动告警**：`backend/cmd/server/main.go` 未设 `SKILL_SYNC_SECRET_KEY` 而回退 `AUTH_TOKEN`/`JWT_SECRET` 时打印 WARN（不含密钥值）。
- **鉴权比较与访问**：`backend/internal/handler/jwt.go` 的 `RequireAdmin` 改用 `subtle.ConstantTimeCompare`；`/api/v1/admin/skill-sync/runtime` 仍经 `RequireAdmin` 仅管理员可访问（同步器独立 token 作为后续项）。
- **错误映射**：`backend/internal/handler/respond.go` 显式映射 `ErrSkillSyncConfigUnreadable` → 409、`ErrSkillSyncKeyUnavailable` → 503；`handler/skillsync_test.go` 补两例。

数据一致性与同步语义：
- **游标迁移崩溃恢复**：`store/migrate_skill_sync_source.go` 的 legacy 拷贝改为 `INSERT ... WHERE NOT EXISTS` 幂等；`reshapeSkillSyncCursorKey` 在 current 形态下改调 `finishLegacyNacosSkillCursorMigration`（先补拷贝再删 legacy 表）；新增中断恢复与幂等测试。
- **删除源清游标 / 校验 source**：`service/skillsync_config.go` 删除源时同步删除其游标（`source_id NOT IN`）；`service/skillsync.go` 的 `SkillSyncUpsertCursors` 事务内校验每个 `source_id` 存在，未知源返回 `ErrInvalidForm` 且不写幽灵行；对应旧测试改写。
- **并发首存与一致性读**：首次保存主键冲突映射为 `ErrSkillSyncConfigConflict`（409）；`SkillSyncRuntime` 改为单事务一致性读取配置/源/目标。
- **同名冲突 claim 语义**：`nacos-skill-sync/loop.go` 的 `claimTable.claim` 仅对启用且可在线（`Enable && (OnlineCnt > 0 || labels.latest != "")`）的技能声明所有权，前序源的禁用/离线技能不再阻塞后续源；`multi_source_test.go` 更新并新增多源用例。

部署与前端：
- **CI 覆盖**：`backend-ci.yml` 增加 `nacos-skill-sync/**` 路径过滤与 `test-nacos-skill-sync` job（`go vet` + `go test`）；`charts-ci.yml` 增加 `nacos-skill-sync-chart-check`（helm lint + template，断言 65532、0.1.5、proxy 条件渲染、duration 校验场景）。
- **Chart 对齐**：`charts/nacos-skill-sync` 描述改为「默认 APPLY=true + allowlist=*」，version/appVersion/image.tag 统一 `0.1.5`；proxy 未配置（无 `baseUrl` 且无 `existingSecret`）时不渲染 proxy Secret 键与 `NACOS_SYNC_PROXY_*` env；`proxy.timeout` 由 `nacos-skill-sync.durationSeconds` 按 Go duration 语义校验（`1m` 不告警、`500ms` 告警、非法格式 `fail`）。
- **清单回退**：`manifests/frontend.yaml`、`manifests/platform.yaml` 保留镜像版本升级（`frontend:v22`、`platform-backend:v11`），registry 前缀修正，回退仅属本地 kind 的 `strategy`（`maxSurge/maxUnavailable`）改动。
- **前端回归**：`lib/agent-skills.ts` 抽出 `clampSkillsPage`，控制台 Agent 技能 Tab 在删除末页末条后自动回退页码；`lib/skill-sync.ts` 抽出 `migrateTargetSearchKey`，管理页新建源首次保存后 `local-N` → `id-X` 迁移检索词/校验状态；补 `*.test.mjs` 单测。
- **文档**：`docs/implementation/05-agent-detail.md` 技能 Tab 说明改为实时 `GET /skills`（`normalizeRuntimeSkills`）；清理 PR 新增的模板/源码注释；`docs/nacos-skill-proxy*.md` 三份文档按 AGENTS.md 加 `-261223` 后缀并更新全仓引用；`docs/deployment.md` 镜像版本同步为 `platform-backend:v11` / `platform-frontend:v22`。

验证：`nacos-skill-sync` `gofmt -l` / `go vet ./...` / `go test ./...` 全通过；backend `go build ./...`、`go test ./internal/store ./internal/service ./internal/handler ./cmd/server` 全通过；helm lint/template 场景与 charts CI 断言一致；frontend `npm test`（206/206）、`npx tsc --noEmit`、`npm run lint`（0 error，12 条既有 warning）通过，`npm run build` 因当前沙箱 safe-delete 守卫拦截 `.next` 清理（需人工确认删除）未能执行；`git diff --check` 无告警。
