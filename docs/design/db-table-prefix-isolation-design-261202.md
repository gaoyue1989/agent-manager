# agent-framework 多 Agent 同库隔离（表前缀方案）详细设计

- 文档状态：已实施（2026-12-02）
- 关联分支：`feat/db-table-prefix-isolation`
- 关联文档：`docs/design/db-migration-flyway-design.md`、`agent-framework/docs/redis-cluster-prefix-design.md`

## 1. 背景与目标

当前 `agent-framework` 共有 18 张物理表（2 张 AgentScope SDK 表 `agent_state`/`agent_fs` + 15 张业务表 + 1 张 Flyway 历史表 `flyway_schema_history`），除 `skill_state` 外均无 Agent 隔离维度。平台发布链路（`backend/internal/service/publishisolation.go`）通过为每个服务派生独立库名 `{基库}_{k8s名}`（`createDatabaseIfNotExist=true`）实现隔离，要求 MySQL 账号具备 `CREATE DATABASE` 与 `oaf_checkpoint_%` 建库权限。

在 DBA 权限管控严格的生产或政企环境中，运维通常只提供一个预建好的共享库（不授予业务账号建库权限）。本设计在**零破坏存量一库一 Agent 部署**的前提下，引入**表前缀隔离（`AGENT_DB_TABLE_PREFIX`）**，使多个 Agent 安全共用同一 MySQL 数据库而不相互影响，与现有 `AGENT_REDIS_PREFIX` 形成对称隔离模型。

## 2. 方案选型与结论

| 方案 | 隔离方式 | SDK 兼容性 | 维护成本 | 结论 |
| :--- | :--- | :--- | :--- | :--- |
| 方案一：表前缀隔离 | `AGENT_DB_TABLE_PREFIX={prefix}` 物理分表 | `MysqlAgentStateStore` 与 `JdbcStore` 原生支持自定义表名 | 低：手写 JDBC 统一走 `TableNames`，Flyway 三段式目录，下线 `DROP TABLE` 秒级释放 | **采纳** |
| 方案二：同表 + `agent_id` 列 | 全表加列，所有 SQL 补 `WHERE agent_id=?` | SDK 不支持额外列，需魔改 `session_id`/`namespace_path` | 高：无 ORM 租户拦截器，漏写即越权/误删；版本升级表结构强耦合 | 否决 |

## 3. 核心设计

### 3.1 配置契约与前缀校验

1. 环境变量：`AGENT_DB_TABLE_PREFIX`（Spring 配置键 `agent.checkpoint.table-prefix`，默认空串 `""`）。
2. 语义：
   - 空串（默认）：保持存量行为，所有表名无前缀，Flyway 走 `db/migration` + `db/migration-common`。
   - 非空：所有 18 张物理表统一拼接该前缀（例如 `oaf_demo_` → `oaf_demo_agent_state`、`oaf_demo_flyway_schema_history`）。
3. 启动期强校验（fail-fast）：
   - 仅允许 `[a-z0-9_]` 且必须以小写字母开头：`^[a-z][a-z0-9_]*$`，杜绝 SQL 标识符注入与大小写跨平台差异。
   - 长度上限 **40 字符**（MySQL 表名上限 64 字符，当前最长逻辑表名为 `flyway_schema_history` 21 字符、`remote_task_registry` 20 字符，40 + 21 = 61 ≤ 64）。
   - 不做静默截断或改写；若需由平台派生，由控制面保证合法格式。

### 3.2 统一表名解析器 `DbTableNames`

新增不可变强类型组件 `io.agentmanager.framework.config.DbTableNames`（单一真相源 SSOT），由 Spring 注册为单例 Bean，对外暴露全部 17 张业务/SDK 表及 Flyway 历史表名：

- SDK 表：`agentState()`、`agentFs()`
- 业务表：`sessionUser()`、`sessionMessage()`、`confirmContext()`、`turnLease()`、`toolAuditLog()`、`fileAsset()`、`modelConfig()`、`uiContext()`、`turnIntent()`、`turnStop()`、`sandboxUser()`、`sandboxBinding()`、`remoteTaskRegistry()`、`sessionContext()`、`skillState()`
- 元数据表：`flywaySchemaHistory()`
- 静态无前缀工厂：`DbTableNames.unprefixed()`（供单测与默认构造委托）
- 动态表名白名单校验：对 `ThreadController.deleteBySessionId`、`SessionCleanupService.deleteBefore`、`DebugApiController.STATS_TABLES` 提供基于逻辑表名映射真实物理表名的受控入口，彻底消除硬编码表名拼接。

### 3.3 Flyway 三段式迁移目录（零破坏存量 + 后续单份维护）

为同时满足“严禁修改已合并 `V1..V21` 避免存量库 checksum 失败”与“后续新增迁移只需维护一份 SQL”两个目标，采用三段式目录：

1. `classpath:db/migration`：现有 `V1..V21` **原样冻结**，仅供无前缀模式使用。
2. `classpath:db/migration-prefixed`：新增 `V1__baseline_v21.sql`，将 `V1..V21` 最终有效 schema（17 张活跃表，不含已退役的 `kv_sync_key` 和未使用的 `agui_interrupt`，精确还原各表列定义、索引与排序规则 `utf8mb4_unicode_ci`/`utf8mb4_0900_ai_ci`/`utf8mb4_bin`）合并为一份带 `${table_prefix}` 占位符的 `CREATE TABLE IF NOT EXISTS` 基线脚本。
3. `classpath:db/migration-common`：**从 `V22` 起所有新增迁移统一放此目录**，SQL 内一律写 `${table_prefix}<表名>`，无前缀与有前缀模式共享执行。

通过 `FlywayConfigurationCustomizer` Bean 动态装配：

| 配置项 | 无前缀模式（`prefix=""`） | 表前缀模式（`prefix="oaf_demo_"`） |
| :--- | :--- | :--- |
| `table` | `flyway_schema_history` | `${prefix}flyway_schema_history` |
| `locations` | `classpath:db/migration`, `classpath:db/migration-common` | `classpath:db/migration-prefixed`, `classpath:db/migration-common` |
| `placeholders` | `{"table_prefix": ""}` | `{"table_prefix": prefix}` |
| `baselineOnMigrate` | `true` | `true` |
| `baselineVersion` | `"5"`（存量库兼容） | `"0"`（关键：共享库非空时建独立历史表于 V0，确保 `V1__baseline_v21.sql` 必执行） |

### 3.4 SDK 与业务 Store 改造清单

1. **SDK 存储**（`AgentScopeConfig.distributedStore`）：
   - `MysqlAgentStateStore(dataSource, dbName, tableNames.agentState(), true)`
   - `JdbcStore.builder(dataSource).tableName(tableNames.agentFs()).initializeSchema(true).build()`
   - `VikingSessionCommitStateStore` 改注入 Spring 托管的 `SessionUserStore`（替换直接 `new SessionUserStore(dataSource)`）。
2. **Store 与服务类**（全部保留既有构造器委托 `DbTableNames.unprefixed()` 以零破坏存量单测，新增 `@Autowired` 接收 `DbTableNames` 的构造器）：
   - `AgentStateReader`、`ConfirmContextStore`、`FileAssetStore`、`ModelConfigStore`、`MySqlTaskStore`、`RemoteTaskRegistryStore`、`SandboxBindingStore`、`SessionContextStore`、`SessionMessageStore`、`SessionUserStore`、`SkillManageService`、`ToolAuditStore`、`TurnIntentStore`、`TurnLeaseStore`、`TurnStopStore`、`UiContextStore`、`UserSkillService`、`SessionCleanupService`
3. **Controller 与配置**：
   - `ThreadController`、`DebugApiController`、`A2AServerConfig`、`AgentScopeConfig`、`AgentManagerProperties`、`application.yml`

### 3.5 控制面（`backend`）隔离模式支持

在 `backend/internal/service/publishisolation.go` 增加可控的表前缀派生能力，**默认保持既有分库行为不变**：

1. 新增常量 `isolationDBTablePrefixKey = "AGENT_DB_TABLE_PREFIX"` 与环境变量开关 `CHECKPOINT_DB_ISOLATION_MODE`（默认 `database`，可选 `table_prefix`）。
2. 新增 `dbTablePrefixFor(k8sName string) string`：将 `-` 转为 `_` 并转小写，保留 `[a-z0-9_]`；若超过 39 字符则截断前 30 字符 + `_` + 8 位 SHA-256 短哈希，末尾补 `_`（总长 ≤ 40 字符，确保以字母开头）。
3. `applyIsolationEnv` 裁决规则：
   - 若服务 env 已显式配置 `AGENT_DB_TABLE_PREFIX`：视为用户显式选择共享库表前缀模式，**不再**对 `CHECKPOINT_JDBC_URL` 派生独立库名。
   - 否则若 `CHECKPOINT_DB_ISOLATION_MODE=table_prefix`：保留 `CHECKPOINT_JDBC_URL` 指向共享基库（不追加 `createDatabaseIfNotExist=true`），自动注入 `AGENT_DB_TABLE_PREFIX = dbTablePrefixFor(k8sName)`。
   - 否则（默认 `database` 模式）：保持既有 `{基库}_{k8s名}` 派生逻辑不变。

## 4. 验证与回归防线

1. **静态防回退单测（`DbTableNamesTest.noHardcodedSqlTableNamesInMainSources`）**：扫描 `src/main/java` 下所有 SQL 字符串，禁止绕过 `DbTableNames` 直接硬编码 17 张表名。
2. **表前缀单元测试（`DbTableNamesTest`）**：校验合法/非法前缀、64 字符上限、SQL 注入字符拦截、全部 18 个表名映射。
3. **同库双 Agent 隔离集成测试**：在同一 MySQL/H2 数据库中分别以 `agent_a_` 与 `agent_b_` 两个前缀跑完 Flyway 迁移，对两套 Store 并发读写/清理/统计，断言数据、配额、模型配置、清理操作完全互不影响，且 `V1__baseline_v21.sql` 与 `V1..V21` 最终表结构列/索引等价。
4. **Backend 单测**：覆盖 `table_prefix` 模式派生、长 `k8sName` 哈希截断、显式 `AGENT_DB_TABLE_PREFIX` 不改写库名、以及默认 `database` 模式零回归。
5. **Kind 集群部署验证**：使用新镜像在集群内拉起两个指向**同一 MySQL 数据库**但配置不同 `AGENT_DB_TABLE_PREFIX` 的 Agent 实例，验证建表、对话持久化、模型配置、历史查询与 `/debug/monitor` 互不干扰。
