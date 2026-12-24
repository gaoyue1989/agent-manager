# 全局技能 S3 托管与多副本 MySQL 同步设计（策略 B）

> 状态：已实施 + 双副本 E2E 验证通过（2026-12-02）；2026-12-03 §5 补 chart 0.2.0 衔接注记（暂存目录可配、与 PVC 形态互斥）
> 范围：`agent-framework` + `charts/oaf-agent` + `backend`

## 1. 背景与目标

当前业务 Agent Pod 在 K8s 部署时依赖共享 PVC 挂载 `/config`（OAF 包）与 `/data/files`（上传/产出文件）。其中 `/data/files` 已通过 `FILE_STORAGE_TYPE=s3` 支持 S3，但 `/config/skills` 在无 PVC 或只读挂载下无法支持运行期管理接口（`POST /skills/upload`、`DELETE /skills/{name}`、`PUT /skills/{name}/content`）的多副本一致变更。

本设计实现：
1. **静动分离、业务 Pod 零 PVC**：`AGENTS.md`、`mcp-configs/`、`plugins/` 继续由 `initContainer` 注入只读 `/config`（`emptyDir`）；`/config/skills` 改为独立可写 `emptyDir`，以 S3 为事实真源。
2. **策略 B（保护运行期技能）发版合并**：通过 MySQL 行锁 + `package_version` 比对区分真发版与 Pod 重启/扩容；发新版时仅补充新增技能，不覆盖 S3 上运行期修改的技能，且通过墓碑列表不复活管理员已删技能。
3. **纯 MySQL 多副本同步（不依赖 Redis）**：写操作持 MySQL 行锁写 S3 并递增 `skill_revision`；各副本 `@Scheduled` 定时主键点查 `skill_revision` 并拉取同步；技能启停在 S3 模式下强制走 MySQL `skill_state` 表。
4. **默认 `local`（PVC 模式）零影响**：通过 `@ConditionalOnProperty(prefix = "agent.skills.storage", name = "type", havingValue = "s3")` 实现零装配隔离，Helm chart 与 `backend` K8s 构造均以显式开关门控。

## 2. 配置项

新增独立配置类 `SkillStorageProperties`（prefix: `agent.skills.storage`）：

| 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `SKILL_STORAGE_TYPE` | `local` | `local`（存量 PVC/本地目录）或 `s3` |
| `SKILL_STAGING_DIR` | `/oaf-skills-staging` | `initContainer` 拷贝的包内初始技能暂存目录 |
| `OAF_PACKAGE_VERSION` | 空 | 本次发布包版本（checksum / tag / subPath），用于区分真发版与重启/扩容 |
| `SKILL_STORAGE_S3_ENDPOINT` | 复用 `FILE_STORAGE_S3_ENDPOINT` | S3 端点 |
| `SKILL_STORAGE_S3_ACCESS_KEY` | 复用 `FILE_STORAGE_S3_ACCESS_KEY` | Access Key |
| `SKILL_STORAGE_S3_SECRET_KEY` | 复用 `FILE_STORAGE_S3_SECRET_KEY` | Secret Key |
| `SKILL_STORAGE_S3_BUCKET` | 复用 `FILE_STORAGE_S3_BUCKET` | Bucket 名 |
| `SKILL_STORAGE_S3_REGION` | 空（复用 `FILE_STORAGE_S3_REGION`） | S3 region（显式配置时写入客户端） |
| `SKILL_STORAGE_S3_PREFIX` | 无（`s3` 模式必填） | S3 对象前缀（按服务唯一隔离，如 `oaf-skills/{k8sName}`；为空时启动 fail-fast） |
| `SKILL_SYNC_INTERVAL_MS` | `5000` | MySQL `skill_revision` 轮询间隔（ms）；`<= 0` 时关闭后台轮询并记录 warn 日志 |
| `SKILL_UPGRADE_POLICY` | `merge` | `merge`（策略 B，默认）或 `overwrite`（策略 A） |

## 3. MySQL 表结构（Flyway `db/migration-common/V22__global_skill_sync.sql`）

```sql
CREATE TABLE IF NOT EXISTS ${table_prefix}global_skill_sync (
  sync_key            VARCHAR(255) NOT NULL PRIMARY KEY,
  package_version     VARCHAR(128) NOT NULL DEFAULT '',
  skill_revision      BIGINT       NOT NULL DEFAULT 0,
  deleted_skills_json MEDIUMTEXT   NULL,
  updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
```

`sync_key` 取规范化后的 `{bucket}/{prefix}`，并在 `DbTableNames` 注册 `global_skill_sync` 以支持 `AGENT_DB_TABLE_PREFIX`。

## 4. 核心链路

### 4.1 启动同步（`S3SkillSyncService.syncOnStartup`）
由 `AgentScopeConfig.oafConfig` 在 `OafConfigLoader.load()` 之前调用，且 Bean 标注 `@DependsOn("flywayInitializer")` 确保建表完成：
1. 在 MySQL 事务内 `INSERT INTO ... ON DUPLICATE KEY UPDATE sync_key = sync_key` 锚行并 `SELECT ... FOR UPDATE` 锁定 `sync_key`（避免 MySQL 8.0 REPEATABLE-READ 下 `INSERT IGNORE` 共享锁升级排他锁触发 `ERROR 1213` 死锁）。
2. 若 `stagingDir` 包含技能目录且 `OAF_PACKAGE_VERSION` 为空则 fail-fast 报错；若 `OAF_PACKAGE_VERSION` 非空且不等于库中 `package_version`：
   - 策略 B（`merge`）：遍历包内技能（按 `canonicalSkillName`），若 S3 已存在同名技能或技能名在 `deleted_skills_json` 中则跳过，否则上传至 S3（保留 POSIX `+x` 到 `x-amz-meta-executable: true`）。
   - 更新 `package_version`，若有上传则 `skill_revision + 1`。
   - 已知边界：首次大包 seed 在 MySQL `FOR UPDATE` 事务内上传 S3，受 `innodb_lock_wait_timeout`（默认 50s）约束，单次大包 seed 耗时超过该阈值时其他并发副本会等待超时并由探针重启恢复。
3. 释放锁后全副本从 S3 拉取 `{prefix}/` 到本地 `{configDir}/skills`：
   - 即使 S3 为空也预建空 `/config/skills` 目录，保证 `HarnessAgentFactory` 正常注册 `FileSystemSkillRepository`。
   - 落盘文件统一设置确定性时间戳 `mtime = skill_revision * 1000L`（既保证多副本同版本 `PackageSourceFingerprint` 恒等避免 `skills-syncd` 404，又确保等长编辑 `SKILL.md` 时指纹必然刷新）并还原 `+x` 权限位。
   - 记录本地水位 `appliedRevision`（持锁内做单调递增保护，防止并发同步导致水位倒退）。

### 4.2 运行期写操作（`SkillManageService`）
`SKILL_STORAGE_TYPE=s3` 时：
- `isReadOnly()` 返回 `false`；`loadDisabledSet()` / `toggleSkill()` 强制走 MySQL `skill_state` 表（绕过 `isSkillsDirWritable()`）。
- 临时解压目录落 `{workspaceBase}/tmp/skill-upload-*`（避开业务 Pod `/tmp` 不可写）。
- `uploadSkill` / `deleteSkill` / `writeSkillContent` 均在 MySQL `FOR UPDATE` 事务内完成 S3 写入/删除、`deleted_skills_json` 维护（删除加入墓碑，上传移出墓碑）、`skill_revision + 1`，提交后立即同步本副本本地目录并失效 `SkillBundleService` 版本缓存。

> **补记（2026-12-07 起）**：新增 `POST /skills/batch` 批量上传（一次性行锁 + revision、`_bundles/{sha256}.tar.gz` 确定性归档、原子 `_manifest.json` 发布）；toggle/delete 后 manifest 重发 fail-soft（失败标 dirty 由轮询对账）；`SKILL_STORAGE_S3_REGION` 可配；FILE/SKILL S3 前缀重叠启动 fail-fast（`S3StoragePrefixGuard`）；`_manifest.json` 契约见 `docs/buddy-service-integration.md` §5.4。

### 4.3 多副本轮询同步（`S3SkillSyncService` 独立单线程调度器）
由 `S3SkillSyncService` 内部独立 daemon 单线程 `ScheduledExecutorService`（不占用 Spring 2 线程 `@Scheduled` 池；`SKILL_SYNC_INTERVAL_MS <= 0` 时记录 warn 并关闭后台轮询；停机时 `shutdown()` + 5s `awaitTermination`）定时主键点查 `skill_revision`；若 `dbRevision > appliedRevision`，从 S3 拉取到 `skillsDir` 内同卷隐藏目录 `.sync-{rev}-{rand}`（确保与目标目录同挂载点、`ATOMIC_MOVE` 原子替换成立且不丢失 `mtime = dbRevision * 1000L`；`PackageSourceFingerprint` 与 `SkillZipSupport` 均跳过顶层 `.` 隐藏目录），还原 `+x` 后短写锁内原子替换非隐藏技能子目录，更新 `appliedRevision` 并失效 `SkillBundleService` 缓存。`MinioClient` 显式配置 connect=10s / write=30s / read=30s 超时；轮询捕获 `Throwable` 防止 `Error` 静默终止调度，异常 fail-soft 保留当前已生效目录。

## 5. 部署与控制面适配

- **`charts/oaf-agent`**：新增 `skillsStorage.type: local|s3`（默认 `local`，默认渲染逐行不变）。为 `s3` 时，`oaf-agent.validate` 要求 `env.SKILL_STORAGE_TYPE=s3`、`env.OAF_PACKAGE_VERSION` 与 `env.SKILL_STORAGE_S3_PREFIX` 均非空，`initContainer` 额外拷贝 `/oaf/skills` 到 `/oaf-skills-staging`，主容器挂可写 `emptyDir` 到 `/config/skills`、只读 `emptyDir` 到 `/oaf-skills-staging`。
  - 2026-12-03 补记（chart 0.2.0）：暂存目录经 `skillsStorage.stagingDir` 可配（导出 values 取自 env `SKILL_STAGING_DIR`，须与之一致）；S3 模式与 chart 0.2.0 的 PVC 形态 `persistence.existingClaim` **互斥**（S3 为技能事实源、业务 Pod 零 PVC，同开被渲染期校验拒绝），卷布局见 chart README「持久化」。
- **`backend/internal/service/exportvalues.go`**：导出 env 含 `SKILL_STORAGE_TYPE=s3` 时自动输出 `skillsStorage.type: s3` 并补齐 `OAF_PACKAGE_VERSION` 与 `SKILL_STORAGE_S3_PREFIX`。
- **`backend/internal/k8s` & `publish.go`**：`objects.go` 与 `template.go` 在 `SKILL_STORAGE_TYPE=s3` 时挂载可写 `skills-cache` 到 `/config/skills`、只读包目录到 `/oaf-package` 并注入可覆盖默认键 `SKILL_STAGING_DIR=/oaf-package/skills`、`OAF_PACKAGE_VERSION` 与 `SKILL_STORAGE_S3_PREFIX`；`FILE_STORAGE_TYPE=s3` 时 `/data/files` 改挂 `emptyDir`；`UpdateEnv` 检测到存储模式或 S3 staging 布局变更时仅调 `EnsureDeployment`（不重复 `RestartDeployment`）。未开启时与存量行为 100% 一致。
  - 2026-12-23 补记（新建包预建 `skills/`）：`store.ExtractZipTo` 在包解包成功末尾 `MkdirAll(packages/{id}/skills, 0755)`，上传/生成/在线编辑派生（`CreateVersion`/`RegisterGenerated*` 均走该落盘函数）统一保证包根存在空 `skills/` 目录。S3 技能模式下业务 Pod 的 `/config` 按 subPath 只读挂载 `packages/{id}`，再把 emptyDir 挂到 `/config/skills`，挂载点目录必须在只读包目录中预先存在，否则 runc 在 rootfs 上 `mkdirat .../rootfs/config/skills` 报 `read-only file system`，容器 `RunContainerError`/`StartError`（Exit 128）并导致服务 `deploy_failed`。存量已建包（`packages/7`、`packages/8`）不自动回填，需在 PVC 手工补目录或重新上传建包；包内原本带 `skills/` 内容时保持原样不被覆盖。
