# Backend — AGENTS.md

## 模块概述

OAF 服务发布平台管理后端（Go + Gin + GORM + client-go）。同一 HTTP 进程暴露 REST(`/api/v1`) 与 MCP(streamableHttp `/mcp`) 两个协议门面，业务逻辑在 `internal/service.Core`（协议无关）。

核心链路：上传 OAF zip 包 → 校验解包落共享 PVC → 发布（Deployment+Service+Ingress，envFrom ConfigMap，包 subPath 只读挂 /config + 独立可写工作区卷 /workspace）→ 就绪后拉 `/.well-known/agent-card.json` 注册入库 → 列表/状态/重新发布/下线/删除。包支持在线预览（文件树/单文件/整包下载）与在线编辑（copy-on-write 生成新版本包 → republish 切换服务）。

## 控制面强约束（架构原则一：backend 重启/升级/扩缩容不影响业务 agent 服务）

backend 是控制面，业务服务数据面不经 backend 进程。以下为强制红线，改动触碰任意一条必须先评审：

- **启动零接触**：启动路径只做 `store.AutoMigrate`（平台自身表）+ 模板哑参干跑校验，**禁止**任何启动期创建/更新/删除业务 K8s 对象，禁止引入 Informer/reconcile/sync-all/后台批量迁移（存量服务收敛只经显式 Republish / StartAgain）
- **显式写唯一**：业务 Deployment/Service/Ingress/CM/Secret 的写操作只能发生在发布 API 链路内（Publish/Republish/StartAgain/UpdateEnv/Unpublish/Delete，REST 与 MCP 同一 Core 方法）；`asyncWaitAndRegister` 等后台推进只允许只读轮询 + HTTP 拉取 + 平台 DB 写；禁止 ticker/cron 定时改写业务资源
- **禁止生命周期绑定**：构造的业务对象不得设 ownerReferences/finalizer/PropagationPolicy——业务资源只靠命名约定 + label 关联，平台自身的 Deployment/CM 删除不得级联业务资源
- **Ingress 更新语义**：Ensure* 一律 get→Create/Update 同名对象，禁止 Delete+Create 组合（会闪断业务流量）
- **数据面直连**：业务 Pod 的 env（CM/Secret envFrom）、配置（PVC subPath 只读）、流量（Ingress→`{name}-svc`）三条链路必须保持不经 backend；不得引入"业务启动向 backend 注册/心跳才可用"之类的反向依赖
- **平台数据卷 PVC 名可配**（`PLATFORM_PVC_NAME`，默认 `platform-data`）：业务 Pod 与 backend 共用的共享 PVC 名由该 env 决定（Helm/清单部署指向环境已有 PVC，平台不创建）；空/未设 = 历史常量 `platform-data`（`internal/k8s/objects.go` `PVCName`，仅作默认值）。变更后需 republish 才刷到业务 Deployment（对象名在 apply 期确定）
- **单副本语义**：backend 按单副本设计（无 leader 选举、发布链路有查库-写库竞态窗口）；扩多副本前必须先解决发布一致性与 goroutine 推进幂等。已提交的架构约束见 [../AGENTS.md](../AGENTS.md)「架构强约束」
- 已知边界（不违反原则，运维须知）：发布等待期 backend 重启会丢 in-flight 的 `asyncWaitAndRegister`，服务停在 `deploying`（UpdateEnv/StartAgain 拒绝该状态），仅影响平台状态机、不影响已在跑的 Pod，经 Republish 解救

## 目录结构

```
backend/
├── cmd/server/main.go          # 入口：装配 REST + MCP + K8s + DB（含导出镜像构建器 imagebuilder 注入）
├── config/config.go            # 环境变量（MYSQL_DSN、JWT_SECRET 必填无默认）
├── Dockerfile                  # golang:1.26 多阶段构建
├── templates/                  # deployment-overlay.example.yaml / ingress-overlay.example.yaml（overlay 示例）
├── internal/
│   ├── handler/                # Gin 薄层（respond/middleware/router + auth/console/admin/export/workspaceconfig）
│   ├── mcpsrv/server.go        # MCP 工具门面（go-sdk v1.3.1 streamableHttp）
│   ├── service/                # 业务层：package/publish/register/status/env/envroute/platformconfig + console 域（identity/governance/modelconn/mcpconnector/skillcenter 等）+ 导出域（exportorder/exportpackage/exportvalues/workspaceruntime）
│   │   ├── platformconfig/     # 平台默认配置字段模板（全仓唯一字段定义源）
│   │   └── package_version.go  # 包在线预览/编辑派生（FileContent/Zip/CreateVersion）
│   ├── k8s/                    # client-go typed 封装 + 对象构造（纯函数可测）
│   │   ├── template.go         # DeploymentBuilder/IngressBuilder：内置构造 + overlay(SMP) + 不变量校验
│   │   └── k8sfake/            # 测试用 fake Client 实现
│   ├── imagebuilder/           # 导出配置镜像构建器（busybox 基底 + 包 tar 层挂 /oaf，go-containerregistry remote.Write 直推）
│   ├── store/                  # GORM 模型（packages/services/platform_config + 控制台 users/workspaces/技能/导出 export_orders 各域）+ PVC 文件操作
│   └── oaf/oaf.go              # OAF v0.8.0 frontmatter 解析校验（宽松模式 warnings）
```

## 启动

```bash
make test    # go vet + go test ./...
make image && make kind-load
kubectl apply -f manifests/platform.yaml manifests/platform-ingress.yaml manifests/frontend.yaml
```

本地开发：`KUBECONFIG=~/.kube/config DATA_ROOT=/tmp/oaf-data MYSQL_DSN=... go run ./cmd/server`

## 关键约定

- 平台保留键：AGENT_CONFIG_DIR / AGENT_WORKSPACE_DIR / SERVER_HOST / SERVER_PORT（用户 env 出现即 400；HOST_NAME 为日志注入保留键）
- env 全量覆盖语义（PATCH /services/:id/env），上限 64 键 × 32KB
- 服务状态机：created→deploying→running|register_failed|deploy_failed；stopped/error 可再 publish
- WaitReady 要求完整滚动更新完成（generation 对齐 + updatedReplicas 达标 + unavailable=0），防止注册打到旧 Pod
- 业务 Ingress 注入 proxy-read/send-timeout=3600（A2A blocking 长对话必需）
- zip 安全校验：20MB/2000 条目/100MB 解压上限、zip-slip 与符号链接拒绝、文件最低 0644（业务 Pod 非 root 需可读）；超限类错误（ErrZipTooLarge/ErrTooManyFiles/ErrExtractTooLarge）统一 400 JSON（issue #165）——入口链路（宿主机 nginx / ingress-nginx `proxy-body-size: 200m` / platform-router `client_max_body_size`）须宽于应用 20MB 上限，超限由 backend 出 JSON
- 新建包统一预建 `skills/` 目录（`store.ExtractZipTo` 末尾 `MkdirAll(filepath.Join(dest, "skills"), 0o755)`，上传/生成/编辑派生同口径）：S3 技能模式下业务 Pod `/config` 只读挂载包目录、同时把 emptyDir 挂到 `/config/skills`，挂载点目录须在只读包目录中预先存在，否则容器启动失败（`read-only file system`）；存量旧包不自动回填
- skills/ 目录合规检查（issue #163）：`service/skillcheck.go` `checkSkillDirs` 宽松模式——上传登记写包 `warningsJson`、`SpaceSkills` 产条目 `issues`；规则对齐运行时 OafConfigLoader 降级验证（SKILL.md 存在性 / frontmatter name/description / 名称正则与 64 长度 / 描述 1024），只提示不阻断
- 导入模式 env（issue #161）：`CreateAgentImport` 与 harness 同走 `buildPublishEnv`——平台默认恒合并、模型连接可选（勾选则校验+注入+下发登记）；派生副本发布失败回删，本空间已上传包保留
- 平台默认的 sandbox 分组键（`SANDBOX_*` / `OPENSANDBOX_SERVER_URL` / `OPENSANDBOX_API_KEY`）按表单沙箱开关整组过滤（issue #402/#489）：`platformDefaultEnv` 仅在 `sandbox.enabled=true` 时预填（表单显式值优先、平台默认补空）；关闭/未声明整组不注入（m10 B3 契约，管理面凭据不下发无沙箱 Pod），其余分组键不受影响
- S3 技能/文件存储布局不变量（见 `internal/k8s/objects.go`、`internal/service/publish.go`）：`SKILL_STORAGE_TYPE=s3` 时 `SKILL_STAGING_DIR`、`OAF_PACKAGE_VERSION`、`SKILL_STORAGE_S3_PREFIX`（默认 `oaf-skills/{k8sName}`）三个派生键仅补空、可被用户显式值覆盖；`FILE_STORAGE_TYPE=s3` 时 `/data/files` 改挂 `emptyDir` 不占共享 PVC 且默认补齐 `FILE_STORAGE_S3_PREFIX`（`oaf-files/{k8sName}`，可显式覆盖）；`UpdateEnv` 命中存储布局或上述派生键变更时仅走 `EnsureDeployment`（不重复 `RestartDeployment`）；默认 `local` 模式行为零变化
- 编辑保存 env 合并（issue #478）：`UpdateAgent` 仅用表单管辖键（`buildFormEnv`：LLM_* / MCP_TOKEN_* / 集成认证头 / 沙箱表单四键 / Memory 注入键）覆盖既有服务 env；表单显式关闭沙箱时 sandbox 分组键按需清理（issue #489/#570：非敏感键直接 `delete`，仅对 `oldSecret` 中实际存在的敏感键写空串走 `resolveEnvMerge` 三态删除，避免撑爆 64 键上限）；`buildFormEnv` 在 `sandbox.enabled=false` 时不注入沙箱表单四键（issue #578）；平台默认（`platformDefaultEnv`）只对 plain 与 secret 均缺失的键补位——用户经 UpdateEnv 显式自定义的 `CHECKPOINT_JDBC_URL` / `AGENT_REDIS_URL` / `SANDBOX_SKILLS_SHARED_STORE` 等不被覆盖、不触发共享库再派生（服务静默切库根因）；`buildPublishEnv`（平台默认全量预填 + 表单覆盖）仅保留创建态语义

## 控制台与跨集群导出（auth/console/admin + export/workspaceconfig + imagebuilder）

- **控制台三面**（2026-10 console-user-workspace-split）：`/api/v1/auth/*`（login/me/introspect）、`/api/v1/console/*`（JWT，用户侧工作空间：agents/assets/integrations/workspace-config/exports 等）、`/api/v1/admin/*`（JWT-admin 或 AUTH_TOKEN，治理面）；`JWT_SECRET` 必填（缺失启动 fail-fast），`ADMIN_INIT_USER/PASSWORD` 仅 users 空表时种子首个 admin；存量 `{services,packages,images,platform-config}` 与 `/mcp` 语义不变
- **跨集群导出发布 v1**（2026-10-30，设计 [../docs/design/cross-cluster-export-design.md](../docs/design/cross-cluster-export-design.md)、契约 [../docs/implementation/cross-cluster-export-contract.md](../docs/implementation/cross-cluster-export-contract.md)）：新表 `export_package_marks`/`export_orders`/`workspace_runtime_defaults`；**导出链路对业务 K8s 集群零写入**（不触碰控制面红线）
  - 发布标记冻结（`exportpackage.go`）：每服务至多一条 draft，打标记冻结为自包含快照（全文件 base64 + checksum，不回读源包——源包可能已被换版/删除），marker `{包版本}-e{N}` 复合唯一 (service_id, marker)；标记不可修改，是镜像构建唯一输入
  - 导出单（`exportorder.go`）：状态机 draft→building→built→approving→approved→deploying→deployed（非终态可入 failed/cancelled），v1 由运维人工推进（记录操作人 + ITSM 单号）；异步构建 goroutine 与 `asyncWaitAndRegister` 同属进程内后台推进——backend 重启丢 in-flight 停留 building，靠重建导出单解救（同 marker 幂等重推，内容寻址 digest 不变）
  - values/manifest 渲染（`exportvalues.go`）：四层合并 L0 chart 默认 < L1 工作空间运行时默认 < L2 用户导出覆盖（仅新增，撞 L1 已配置键/L3 保留键 400）< L3 平台生成；敏感键（platformconfig.SensitiveKeys() ∪ 请求 secretKeys）路由 values `secretEnv` 段（chart 渲染为服务 Secret）
  - OAF 配置镜像直推（`internal/imagebuilder`）：busybox 基底（`EXPORT_BASE_IMAGE`，默认 busybox:1.36）+ 包目录 tar 层挂 /oaf，go-containerregistry `remote.Write` 直推目标仓库（仓库名 `oaf-{short}`）——纯数据镜像、无 docker 依赖、无特权；`EXPORT_REGISTRY_USERNAME/PASSWORD` 为仓库凭据，仅作用于推送目标 registry（基底拉取对非推送 registry 一律匿名，凭证不送达第三方 token 端点，issue #227）；`core.Images` 未装配时创建导出单 400 不降级假成功
  - 交付物：charts/oaf-agent Helm chart + `values.yaml`/`manifest.json`（ValuesYAML 不进 JSON 响应，仅 `/console/exports/:id` 文件端点下载并写审计）；人工推进 `POST /console/exports/:id/status`（归属与 owner/admin 权限由 service 层裁决）
- **工作空间配置**（`workspaceconfig.go` + `workspaceruntime.go`）：`/console/workspaces/:ws/config/*`——runtime-defaults 读写（GET=成员，PUT=owner/admin）+ templates/:group、registry、mcp-connectors 骨架端点；runtime-defaults 键空间 = 33 模板键（KnownKeys − CHECKPOINT_JDBC_URL − PlatformOnly 键 SKILLSYNC_MODE/SKILLSYNC_HOST_ROOT/SANDBOX_TASK_EXECUTOR_IMAGE/SANDBOX_EXECD_IMAGE；含 `LLM_STRUCTURED_OUTPUT_MODE`、sandbox-pool 3 键、issue #392 SANDBOX_SKILLS_SHARED_STORE、#931 storage 组 4 键，77cffabd hostpath 2 键与 3c8dcc9e 池镜像 2 键入模板但 PlatformOnly 不入工作空间键空间，测试锁定 41）+ 8 导出键，三态语义对齐 UpdatePlatformConfig（非空=设置、空串=删除、缺失=不变）；`LLM_STRUCTURED_OUTPUT_MODE` 写入校验 `always | without_tools | off`

## 平台默认配置与敏感 env Secret 化（platformconfig + envroute）

**敏感键一律走 K8s Secret，不进 ConfigMap/env_json；平台默认配置仅作为发布/编辑 env 时的表单默认填入，不经运行时注入、不影响任何已发布服务**。设计见 [../docs/design/platform-default-config-secret-design.md](../docs/design/platform-default-config-secret-design.md)（R3 修订为最终形态）。

- **字段模板**（`internal/service/platformconfig/template.go`，全仓唯一字段定义源）：分组 llm/mysql/redis/sandbox/protocol/storage（storage 组为 2026-12-03 issue #943/#948 起新增的 S3 凭据四键 SKILL/FILE_STORAGE_S3_ACCESS_KEY/SECRET_KEY，均 Sensitive，随模板自动路由服务 Secret）；`Sensitive` 标记驱动服务 env 路由分类与页面掩码。`SANDBOX_ENABLED` 明确排除（保护 OAF 包 frontmatter 三层裁决）；`AGENT_PROTOCOL_ENABLED` 等按服务开关同样排除（防默认启用扩大 /tasks 暴露面），协议敏感键 `AGENT_PROTOCOL_AUTH_TOKEN`/`AGENT_REMOTE_HEADERS_JSON`/`AGENT_A2A_JOB_TOKEN`（幂等 Job 认证，PR #71 起 template.go 收录）路由 `{name}-env-secret`
- **envFrom 两源**：容器 envFrom = 服务 Secret `{name}-env-secret`（敏感，在前）+ 服务 CM `{name}-env`（非敏感，在后可覆盖）；无平台级注入
- **默认填入语义（R3）**：平台默认配置只存 DB（`platform_config` 表），`GET /platform-config` 展示视图敏感键掩码，`GET /platform-config/defaults` 返回含敏感明文的平面键值表专供表单预填；发布向导预填 defaults，详情页「填入平台默认」补缺失键（显式保存才生效）；改默认配置不影响存量服务
- **服务 env 路由**（`internal/service/envroute.go`）：发布/PATCH env 中命中模板 Sensitive 或 `secretKeys` 的键路由进 `services.env_secret_json` + 服务 Secret，绝不写 env_json/CM；敏感键三态——非空=设置、空串=删除、缺失=sticky 保持不变；旧 env_json 中的存量敏感键在任意写路径自动迁入 Secret（防丢失规则）
- **Agent Protocol 敏感键**（travel-fulfillment M1，PR #62；PR #71 起三键全部进 template.go 清单）：`AGENT_PROTOCOL_AUTH_TOKEN`（member 服务间认证）、`AGENT_REMOTE_HEADERS_JSON`（lead 远程声明 headers，内嵌 token）与 `AGENT_A2A_JOB_TOKEN`（幂等 Job 认证）经模板 Sensitive 标记自动敏感路由；`AGENT_PROTOCOL_ENABLED`/`AGENT_PROTOCOL_TASK_STORE`/`AGENT_PROTOCOL_TASK_RETENTION_DAYS` 为非敏感键走 ConfigMap
- **平台配置 API**：`GET/PUT /api/v1/platform-config`（PUT 部分更新：出现=设置、空串=删除、缺失=不变；未知键 400；清除必填键 400；展示视图敏感值永不回明文）、`GET /api/v1/platform-config/defaults`（预填数据源）
- **服务 Secret 生命周期**：publish 创建（无敏感键为空对象）；Delete 连带清理（RBAC secrets `get/list/create/update/delete`，delete 仅此路径使用）；Unpublish 保留
- **RBAC**：platform-backend Role 含 secrets `get/list/create/update/delete`（manifests/platform.yaml）；overlay 不变量：envFrom 两源引用必须保留（template.go）
- MCP：`publish_service`/`update_service_env` 自动继承路由（`UpdateEnvIn` 增 `secretKeys`）；`get_platform_defaults` 返回预填数据源（values 含敏感明文 + fields 元数据，供发布助手预填 env，敏感值不得回显进回复）；设置页通道 `get/update_platform_config` 工具仍为 P2

## 包在线预览与编辑（package_version.go + fs.go 扩展）

- **包不可变**：包目录经 subPath 只读挂载进业务 Pod，在线编辑永不原地写 —— `CreateVersion` 基于「基础包 + upserts − deletes」在内存合成 zip，走与 Upload 完全相同的校验落盘管线（InspectZip → ParseOAF/Validate → 事务入库 → ExtractZipTo），生成新 `OafPackage` 记录 + 新 PVC 目录 `packages/{newID}`
- REST：`GET /packages/:id/files?path=`（单文件预览，文本判定 = 扩展名白名单 + NUL 嗅探双保险，512KB 上限，二进制返回 `binary:true` 引导下载）、`GET /packages/:id/files/download`、`GET /packages/:id/download`（整包 zip 打包，产物可通过 InspectZip 复检）、`POST /packages/:id/versions`（生成新版本）
- CreateVersion 校验链：路径复用 `store.CleanSubPath`（`..`/`\`/绝对路径/超长统一包装 `ErrZipSlip`→400；一级路径为保留目录名 `skills`/`mcp-configs` 的文件 → 400，issue #174，上传 validateEntry 同口径）→ 单文件 256KB 上限 → 根级 `AGENTS.md` 删除保护 → 无有效变更 400（与基础包逐字节对比）→ frontmatter 重新 ParseOAF/Validate → 版本决策在事务内（issue #172）
- **(slug, version) 唯一**（issue #172）：`OafPackage` 模型 `uk_pkg_slug_version` 唯一索引；`store.Open` 在 AutoMigrate **之前**跑 `dedupPackageVersions`（存量重复行保留最早、后续加 `.fix{N}` 后缀，否则索引建不出来启动即挂）；`CreateVersion`/`registerZipCore`（派生链路）在事务内对同 slug 版本链 `FOR UPDATE` 锁后决策版本——自动 bump 基于锁下链尾，显式版本撞链 409（`ErrVersionConflict`/`translateStorageError`）；上传链路撞版 409（原「并存」语义废止，见 docs/design/REDESIGN.md §3.3.5 更新）
- 同名技能去重（issue #173）：`deriveFrontmatter`/`buildAgentFiles` 对 `form.Skills` 按 name 去重（首个勾选生效；frontmatter 声明与 skills/ 目录复制同口径），前端候选池同名互斥
- 乐观锁：请求带 `expectedBaseChecksum` 与当前基础包不符返回 409（`ErrChecksumMismatch`）
- `OafPackage.SourcePackageID` 记录派生溯源（0=上传原始包）；fileCount/totalSize 上传/派生时统计
- 错误映射：fs.ErrNotExist → 404（文件不存在），ErrZipSlip/ErrNoEffectiveChanges 等 → 400
- 列表过滤：`GET /packages?slug=`（版本历史）、`GET /services?packageId=`（引用服务）
- MCP 工具：`get_package_file`、`create_package_version`（与 REST 同语义，配合 `republish_service` 完成对话式改包→换版发布闭环）；`check_oaf_package` / `create_oaf_zip`（OAF 打包工具，2026-09 自 agent-framework 迁入：校验复用 `internal/oaf.CheckAgentsMD`（聚合契约），组包经 Upload 管线直建平台包并返回 packageId/download_url，供发布助手 `present_url` 交付，见 [../docs/design/oaf-tools-extraction-design.md](../docs/design/oaf-tools-extraction-design.md)）

## 业务 Deployment 模板（DEPLOYMENT_TEMPLATE）

- 业务 Deployment 由 `internal/k8s/template.go` 的 `DeploymentBuilder` 构造：**内置纯函数构造为基线**（`objects.go:Deployment`，平台演进自动带入）+ 可选 YAML overlay（环境策略）经 **Strategic Merge Patch** 合并 + **不变量校验**
- 环境变量 `DEPLOYMENT_TEMPLATE` 指向 overlay 文件路径（建议 ConfigMap 只读挂载）；**不设置 = 纯内置构造，行为与历史版本完全一致**
- overlay 生效时机：发布/重新发布/上下线的 apply 时合并落集群；存量服务需重新 apply（republish 或 rollout restart）才滚动到新形态
- fail-fast：启动时以哑参数试渲染，overlay 语法/类型/不变量错误直接 `log.Fatal` 拒绝启动；发布期再校验兜底（哑参数恰好通过、真实参数违规的 overlay 在 apply 时拒绝，服务转 error）
- 校验不变量（违规即拒）：禁改 metadata.name/namespace、spec.replicas、spec.selector（含 matchExpressions）；必含 agent 主容器、envFrom 两源引用（服务 Secret + 服务 CM，无平台级注入——R3 修订后形态，修 #57 low 文档残留）、/config 只读 subPath、/workspace、/data/files、/applog 可写挂载、保留键 env；volumeMount 引用的 volume 必须存在
- overlay 用法与可改项（PVC 名、imagePullSecrets、nodeSelector、tolerations、sidecar 等）见 `templates/deployment-overlay.example.yaml` 内注释

## 业务 Ingress 模板（INGRESS_TEMPLATE）

- 业务 Ingress 由 `internal/k8s/template.go` 的 `IngressBuilder` 构造，模式与 DeploymentBuilder 完全一致：**内置纯函数构造为基线**（`objects.go:Ingress`）+ 可选 YAML overlay 经 **Strategic Merge Patch** 合并 + **不变量校验**；SMP helper 为泛型 `applySMPOverlay[T]`（两种 builder 共用）
- 环境变量 `INGRESS_TEMPLATE` 指向 overlay 文件路径；**不设置 = 纯内置构造，行为与历史版本完全一致**。overlay 支持每服务占位符 `{{K8S_NAME}}`/`{{SHORT_NAME}}`（发布期替换，保证模板服务无关、启动探针可哑参渲染）
- 允许改 TLS/追加注解（host/path 均为模式不变量，见下节）；rules/tls 是普通列表（SMP **整体替换**），annotations/labels 是 map（按 key 合并）。校验不变量（违规即拒）：禁改 metadata.name/namespace、平台 labels、spec.ingressClassName；归属唯一（所有 backend 指向本服务 `{name}-svc:8100`）；每条 path 必须设置 pathType；spec.defaultBackend 恒空；proxy-read/send-timeout 必须保留。**模板仅对 host 模式有意义**（router 模式无 per-service Ingress，suffix 空 + 模板非空启动即拒）
- **Endpoint 随合并结果派生**：host 模式（`k8s.IngressEndpoint`）取规则 Host，形如 `http(s)://{K8sName}{suffix}/`（域名自带 80/443 不拼端口，spec.tls 非空则 https）；router 模式（`k8s.RouterEndpoint`）纯配置拼装不经 Ingress 对象。Publish 落库前 Build（host 模式，违规直接拒绝**不落库**，与 image 校验同级）；Republish 事务前派生随事务回写 endpoint；**StartAgain apply 成功后重算 endpoint 落库**（模式切换的存量服务在此收敛，写库失败只记日志不阻断）；UpdateEnv 不触 Ingress、不改 endpoint
- overlay 用法与完整 rules 抄改样例见 `templates/ingress-overlay.example.yaml`；设计见 [../docs/design/ingress-template-design.md](../docs/design/ingress-template-design.md)

## 业务路由双模式（INGRESS_HOST_SUFFIX：host 域名 / router 子路径）

- 环境变量 `INGRESS_HOST_SUFFIX`（默认空）是**路由模式唯一开关**（不新增第二开关），双模式并存；判定依据 `IngressHostSuffix != ""`（不从 path 尾缀嗅探）。**历史的 ingress-nginx 注解 rewrite path 模式已删除**（subpath-routing-design v2 决议：平台不再依赖 ingress controller 私有注解）
- | `INGRESS_HOST_SUFFIX` | 模式 | 形态 |
  |---|---|---|
  | 空（默认） | **router** | **不构造任何 per-service Ingress**——统一域名 `/agent/{short}` 子路径由集群内 platform-router nginx 承接（`manifests/platform-router.yaml` 一次性自举，nginx 原生 rewrite 剥前缀 + `X-Forwarded-Prefix` 注入）；Endpoint 纯配置拼装 `k8s.RouterEndpoint` = `http://{INGRESS_HOST}:{INGRESS_PORT}/agent/{short}/`（形状与原 path 模式一致，前端/DB/MCP 契约零变化）；发布/重发布对同名 Ingress「**存在即删除**」（NotFound 容忍）——存量 path 模式对象与共享 `/agent` Ingress 路径重叠，经显式发布 API 收敛 |
  | 非空（如 `.region-c86-test.test-kzx1.cncb`） | host | per-service Ingress：host=`{K8sName}{suffix}`、path `/`、pathType Prefix；**只保留** ssl-redirect=false 与 proxy-read/send-timeout=3600，无任何 rewrite 注解（根路径直出无前缀可剥） |
- 配置层 fail-fast（`config.Load()`）：后缀必须以 `.` 开头、去点后为合法 DNS-1123 subdomain（整体形态）**且逐段为合法 DNS label（各段 ≤63，`IsDNS1123Label`——`IsDNS1123Subdomain` 只查点分正则 + 整体 253，不含段长）**，且**叠加最长 K8sName（67 字符 = `oaf-` 前缀 + 63 截断，见 objects.go `DeriveK8sName`/`SanitizeK8sName`）后总长 ≤253**（即后缀 ≤186），非法直接 `log.Fatal` 拒绝启动。拼接后首段（`{K8sName}{后缀首段}`）可能超 63，不额外拒绝：K8s 对 `rules[].host` 只强校验 253 总量。**router 模式（suffix 空）+ `INGRESS_TEMPLATE` 非空 → 启动即拒**（router 无 per-service Ingress，模板无处生效）
- router 模式启动自检（`k8s.RequireRouter`，main.go 装配处）：`platform-router-svc` Service 必须已存在（只查对象不要求 Ready），缺失即 `log.Fatal`（CrashLoop 报错指向缺 manifest，与 INGRESS_TEMPLATE 探针同语义）——否则发布照常成功但 `/agent/*` 全部不可达
- host 模式不变量（`validateIngress`，公共项同上节）：每条 rule 的 host == `{K8sName}{suffix}`（空 host 也拒——放行会退化成共享入口 IP 承载根路径、流量串服务）、**path 恒为 `/`**（Endpoint 固定派生为根 URL，放开 path 会让落库地址与实际路由错位、前端链接 404）、**rewrite-target / use-regex / x-forwarded-prefix 三项必须为空**（不是"不校验"：x-forwarded-prefix 有下游消费者——agent-framework `DebugController` 读 `X-Forwarded-Prefix` 拼 302 Location，非空错值会让 `/debug` 跳 404；rewrite-target 可能被 ingress-nginx 用于改写 location。内置构造三项一个都不生成，收紧不影响任何合法 host 模式 overlay）
- 存量服务**不做后台批量迁移**：router 模式下 Republish/StartAgain 对同名 Ingress「存在即删除」+ `refreshEndpoint` 重算落库（host↔router 模式切换的存量服务在此收敛）；残留兜底按平台归属 label 手动批量删（selector 以 objects.go 实际 label 为准，排除 `platform-agent-router`）
- **命名不变量（跨 backend/manifests 同步）**：router nginx.conf 固化 `oaf-` 前缀、`-svc` 后缀、业务端口 8100、namespace `agent-platform`——backend 命名规则变更须同步 `manifests/platform-router.yaml`
- 设计见 [../docs/design/subpath-routing-design.md](../docs/design/subpath-routing-design.md)（path 模式删除与升级窗口 §4.6）与 [../docs/design/ingress-host-mode-design.md](../docs/design/ingress-host-mode-design.md)（历史 host 模式设计）
