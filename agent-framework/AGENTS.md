# Agent Framework — AGENTS.md

## 二级模块概述

Agent Framework 是基于 **AgentScope Java 2.0 HarnessAgent** 的独立可运行 Agent 服务框架。支持 **OAF v0.8.0** 配置规范 (`AGENTS.md` frontmatter)、**A2A v1.0.0** 通信协议 (JSON-RPC + SSE) 和 **A2UI v0.8** 声明式 UI 扩展。通过 MysqlDistributedStore 实现 AgentState + 工作区文件统一持久化，支持 MCP 工具原生集成、记忆管理、上下文压缩、技能自学习、Plan Mode、Channel SSE。

## 业务面强约束（架构原则二：服务间数据隔离 + 无状态多副本）

**每个业务 agent 服务的 Pod 必须无状态、可横向扩展多副本；不同业务 agent 服务之间数据必须隔离。** 以下为强制红线，改动触碰任意一条必须先评审：

- **正确性状态只存共享存储**：影响请求裁决的状态（会话历史 `agent_state`/`session_message`、HITL `confirm_context`、turn 互斥 `turn_lease`、单轮停止请求 `turn_stop`、事件流 `sess:*`/`proto:task:*`、幂等 Job `a2ajob:*`）只允许落 MySQL / Redis。Pod 本地（内存 Map、emptyDir `/workspace`、`/applog`）只允许可丢弃或可从共享存储重建的缓存/簿记（如 `SessionManager` 映射、`RemoteConfirmBridge.inFlight` 需可经 `remote_task_registry` 重建）
- **多副本协调只靠共享存储原子操作**：互斥/CAS 一律用 MySQL PK 冲突、version CAS、Redis `SET NX`/Lua，禁止本地文件锁/内存锁/单机 leader 假设；@Scheduled 任务天然每副本都会跑，必须幂等或 CAS 恰好一次
- **禁止会话粘性**：不得为 Service/Ingress 引入 `sessionAffinity` 或等价粘性路由；`/threads/{sid}/subscribe|status|confirm*` 必须在"本 Pod 未执行过该 session"时依旧正确（durable SSE 续传语义）。e2e-multi（R 组）与 e2e-protocol-multi（P 组）双副本门禁是本约束的回归保障，不得弱化拓扑（双副本 + 无粘性 LB）
- **服务间隔离靠部署配置（当前形态）**：表结构与 Redis key 均无 agent 维度，**多服务共享同一 MySQL/Redis 时必须各配独立 `CHECKPOINT_JDBC_URL` 库名与 `AGENT_REDIS_PREFIX`**——共库时 `session_user` 会按 user_id 跨服务串列、`/threads` 列表互相可见；共 Redis 空 prefix 时 `sbx:guard:user:{uid}` 跨服务互锁。平台 Publish 新建服务时已自动派生独立库与前缀（issue #142），**存量服务与显式配置仍是部署侧责任**（平台不校验显式配的共享值）
- **`/config` 只读不变量**：OAF 包挂载点只读（backend objects.go 构造 `ReadOnly: true`），框架代码禁止写 `{AGENT_CONFIG_DIR}` 下任何路径（旧 `SkillManageService` 写 `/config/skills` 属遗留，平台部署下 fail-soft 不可用；用户技能一律走 agent_fs L4）。已提交的架构约束见 [../AGENTS.md](../AGENTS.md)「架构强约束」

## 技术栈

| 层级 | 技术选型 |
|------|---------|
| Agent 引擎 | AgentScope Java 2.0 HarnessAgent (io.agentscope:agentscope-harness) |
| LLM 适配 | agentscope-extensions-model-openai (OpenAI 兼容 API) |
| 服务框架 | Spring Boot 3.3 + Tomcat (port 8100) |
| 配置解析 | SnakeYAML (frontmatter) + @ConfigurationProperties (env) |
| 状态持久化 | MysqlDistributedStore (MysqlAgentStateStore + JdbcStore → agent_state + agent_fs) |
| MCP 集成 | McpToolRegistrar (config.yaml → McpClientBuilder 原生注册) |
| A2A 协议 | AgentScopeA2aServer + HarnessAgentRunner (JSON-RPC) |
| A2UI | AgentScope 事件流驱动 |
| 数据库 | GreatSQL 8.0 (端口 3307, DB `agent_manager_test`) |
| DB schema 迁移 | Flyway 10.10 (flyway-core + flyway-mysql + spring-jdbc，`db/migration/V*.sql`，baseline-on-migrate) |
| 构建工具 | Maven 3.9+ |
| JDK | 21+ |

---

## 目录结构

> 注：以下为节选；SessionEventBus/SessionEventStore/SessionEventTailer/RedisEventLog（durable SSE）、SessionManager/SessionUserStore、SkillManageService/SkillManageController、storage/ 与 Tracing 中间件等后增类未逐一列出，完整清单以 src/main/java 实际为准。

```
agent-framework/
├── pom.xml                              # Maven 构建配置
├── src/
│   ├── main/
│   │   ├── java/io/agentmanager/framework/
│   │   │   ├── AgentFrameworkApplication.java  # Spring Boot 入口
│   │   │   ├── config/
│   │   │   │   ├── AgentManagerProperties.java  # 环境变量配置
│   │   │   │   ├── OafConfigLoader.java         # AGENTS.md 解析
│   │   │   │   ├── AgentScopeConfig.java        # Bean 装配 (HarnessAgent + MysqlDistributedStore)
│   │   │   │   ├── A2AServerConfig.java         # A2A Server 配置 (HarnessAgentRunner)
│   │   │   │   ├── AgentProtocolConfig.java     # Agent Protocol 服务端装配（协议默认关闭：TaskRepository agent_fs override + reload-safe AgentFactory + token fail-fast，含 service/protocol/AgentProtocolAuthFilter 注册）
│   │   │   │   └── ChannelConfig.java           # ChatUiChannel Bean
│   │   │   ├── model/
│   │   │   │   └── OafConfig.java               # OAF 配置模型 (含 deniedTools)
│   │   │   ├── service/
│   │   │   │   ├── AgentRuntimeService.java     # Agent 运行时封装 (invoke/invokeStream + HITL 恢复)
│   │   │   │   ├── WorkspaceInitializer.java    # OAF → Workspace 目录转换（skills 由 L2 仓库动态加载，不再复制）
│   │   │   │   ├── SkillCatalogService.java     # 动态技能目录（frontmatter 声明 ∪ /config/skills 目录事实，/skills、A2A 卡片数据源）
│   │   │   │   ├── UserSkillService.java        # 用户技能 L4 管理（agent_fs 读写/删除/从包内下发/zip 上传 + 用户索引）
│   │   │   │   ├── SkillZipSupport.java         # 技能 zip 解压/定位/命名工具（全局上传与 L4 zip 上传共用）
│   │   │   │   ├── McpToolRegistrar.java        # MCP 原生注册 (config.yaml → McpClientBuilder, 含 UI 元数据 + userHeaders 解析/装饰)
│   │   │   │   ├── McpManager.java              # MCP 配置加载
│   │   │   │   ├── mcp/                         # MCP 多租户按用户调用: ReconnectableMcpClientWrapper (可换芯连接句柄, issue #348 断联恢复) / UserScopedMcpClientWrapper (per-call header/参数注入 + reqHeader:* 出站剥离) / McpUserContextMiddleware (userId+reqHeader→McpMeta) / McpUserHeaderCustomizer / UserHeaderRule (headers+arguments 双通道) / ChatRequestHeaders (chat 请求透传头捕获) / DirectReturnMcpTool (direct_return 工具装饰器: 打开 SDK returnDirect, 执行与权限判定委托 McpTool)
│   │   │   │   ├── UiContextStore.java          # MCP Apps: ui_context 持久化 (静默更新模型上下文, 4.7)
│   │   │   │   ├── UiContextInjectionHook.java  # MCP Apps: PreCallEvent Hook 注入 UI 上下文 (appendSystemContent)
│   │   │   │   ├── SessionContextStore.java       # session_context 表 (会话注入上下文唯一写入口: 认领/归属/预算裁决单事务, 按资料名覆盖)
│   │   │   │   ├── SessionContextInjectionMiddleware.java # 每轮 onSystemPrompt 追加会话注入上下文 (order=0 落提示词尾部)
│   │   │   │   ├── PresetAnswerMiddleware.java     # 预置一问一答轮次: 上下文带 PresetAnswer 时把本轮模型换成返回预置文本的本地模型 (会话模型路由之内、LLM 记录之外)
│   │   │   │   ├── McpResourceProxy.java        # MCP Apps: 拉取/代理 MCP 服务器资源 (HtmlResource)
│   │   │   │   ├── HarnessAgentRunner.java      # A2A Server 适配器
│   │   │   │   ├── MySqlTaskStore.java          # A2A TaskStore 实现 (读 agent_state, save no-op)
│   │   │   │   ├── StateDataParser.java         # state_data JSON 公共解析 (context[] → 消息, 含工具状态/结果与敏感值遮掩)
│   │   │   │   ├── AgentStateReader.java        # AgentState 读取 (history 权威源 + HITL 挂起快照)
│   │   │   │   ├── TurnLeaseStore.java          # turn_lease 表 (单次流执行权互斥)
│   │   │   │   ├── TurnLeaseGuard.java          # turn 续租句柄 (close 幂等释放)
│   │   │   │   ├── ConfirmContextStore.java     # confirm_context 表 (HITL 确认上下文, CAS 防重复)
│   │   │   │   ├── ToolAuditStore.java          # tool_audit_log 异步批量审计写
│   │   │   │   ├── FileAssetStore.java          # file_asset 表 (上传/交付文件元数据)
│   │   │   │   ├── UploadWorkspaceInjector.java # 上传文件注入会话工作区 + 消息内容块构造
│   │   │   │   ├── SessionCleanupService.java   # 过期会话/附件联动清理
│   │   │   │   ├── storage/                     # 文件存储后端 (FileStorage: LocalFileStorage / S3FileStorage)
│   │   │   │   ├── A2uiService.java             # A2UI 协议
│   │   │   │   └── LLMLogger.java               # LLM 调用日志
│   │   │   ├── sandbox/opensandbox/             # OpenSandbox 沙箱集成 (OpenSandbox/Client/FilesystemSpec/WorkspaceSyncService：MEMORY.md+memory/ 与 skills/ 回写 KV)
│   │   │   ├── tool/
│   │   │   │   ├── BusinessTools.java           # @Tool 注解自定义工具 (get_current_time, echo)
│   │   │   │   ├── FileTools.java               # present_file / present_url 工具 (工作区产物与外部交付物注册)
│   │   │   │   ├── CustomTool.java              # 自定义工具标记接口（List 注入收集收窄，防循环依赖）
│   │   │   │   ├── ToolPlugin.java              # 工具插件 SPI（extends CustomTool，jar 内 META-INF/services 注册）
│   │   │   │   └── ToolPluginBootstrapper.java  # BFPP：plugins/ 目录扫描 + ServiceLoader 加载，工具实例并入 List<CustomTool> 注入源
│   │   │   └── controller/
│   │   │       ├── InfoController.java          # GET /、/metadata、/system-prompt
│   │   │       ├── HealthController.java        # GET /health
│   │   │       ├── ToolController.java          # GET /skills、/mcp、/tools
│   │   │       ├── AgentCardController.java     # GET /.well-known/agent-card.json
│   │   │       ├── UserSkillController.java     # /skills/users 系列（当前用户的读取/写入/zip 上传/下载/删除/从包内下发；身份取网关注入的 X-User-Id 头）
│   │   │       ├── DebugController.java         # GET /debug
│   │   │       ├── DebugApiController.java      # GET /debug/config、/debug/monitor（监控概览+跨用户会话）等（/debug 面纯只读；写钩子在独立条件注册类 SandboxCleanupHookController）
│   │   │       ├── MonitorPageController.java   # GET /monitor（运营监控独立页入口，从调试页独立出来）
│   │   │       ├── ThreadController.java        # GET /threads、/{sid}/history、/{sid}/llm-calls
│   │   │       ├── ChatStreamController.java    # POST /threads/chat (SSE 单次流, 唯一对话入口)
│   │   │       ├── SessionStreamController.java # GET /threads/{sid}/subscribe、/{sid}/status
│   │   │       ├── ConfirmController.java       # POST /threads/{sid}/confirm、/confirm-stream (HITL)
│   │   │       ├── FileController.java          # POST /files/upload、GET /files/{fileId}
│   │   │       ├── AgentEventSseSerializer.java # SSE 序列化共用工具 (ChatStreamController + SessionEventBus)
│   │   │       ├── McpProxyController.java      # MCP Apps: GET /mcp/{server}/resources/ui 等 (前端资源代理)
│   │   │       ├── UiContextController.java     # MCP Apps: POST /mcp/ui-context (4.7 静默更新)
│   │   │       ├── SessionContextController.java    # POST/GET /threads/{sid}/context、DELETE /threads/{sid}/context/{key} (会话上下文注入)
│   │   │       └── A2AController.java           # POST / (A2A JSON-RPC, 全量透传 SDK)
│   │   └── resources/
│   │       ├── application.yml                  # Spring Boot 配置
│   │       ├── db/migration/                    # Flyway 版本化迁移（V1 基线 e91d1f0 + V2..V21 冻结 + V25 默认模式专属：confirm_context.system_prompt，硬编码表名；通用新增迁移放 db/migration-common/（V22/V23/V24/V26，SQL 用 ${table_prefix} 占位，V26 是 V25 的前缀模式等价迁移），前缀隔离模式走 db/migration-prefixed/ 基线；表结构/数据演进一律新增 V 文件，禁止构造器手工 DDL）
│   │       ├── static/debug/                    # 调试页面 (拆分架构)
│   │       │   ├── index.html                   # 调试页入口
│   │       │   ├── css/                         # 样式 (base/components/layout)
│   │       │   ├── js/                          # 脚本 (api/app/router/state/utils), mcp-app-host.js (MCP App 卡片宿主)
│   │       │   └── modules/                     # 功能模块 (chat/tools/config/database/logs/mcp/memory/models/sandbox/skills/workspace)
│   │       └── static/monitor/                  # 运营监控独立页 (index.html + app.js 入口 + monitor.js 模块，复用 ../debug 的样式与 vendor)
│   └── test/                                  # 260 个 *Test/*IT 测试文件（*Test 246 + *IT 14；2026-11-03 实跑快照 162 类 / 1752 用例已过期，待重跑）
├── docs/                                     # 设计与改进方案文档 (57 份：56 篇 Markdown + schema-full.sql, 索引见 docs/README.md)
├── Dockerfile                                # 镜像构建 (多阶段: Maven 构建 → JRE 21 运行)
├── Dockerfile.dev                            # 离线开发镜像 (JDK 21 + Maven + 全量依赖缓存)
├── Makefile                                  # Maven 封装 (build/test/docker-build/offline 等)
├── docker/
│   └── offline-settings.xml                  # Maven 默认配置模板 (支持 Nexus 镜像)
└── .env.example                              # 环境变量模板
```

---

## 核心模块

### 1. AgentScopeConfig — Agent 装配

创建 `HarnessAgent` Bean，配置：
- **MysqlDistributedStore**: AgentState + 工作区文件统一持久化（AgentStateStore 装饰链自内向外：MysqlAgentStateStore → VikingSessionCommitStateStore【OpenViking 会话归档异步 append，OVK_SESSION_COMMIT + AGENT_MEMORY_ENABLED 双开关门控；delegate 落库先行 + 有界队列 500 异步提交，OV session 键 = slot 复合键 `userId:sessionId`，createSession 失败负缓存 30s——issue #418】→ SessionMessageArchiveStateStore【会话消息轨 write-through 归档 session_message，压缩后历史可查】→ AskingContentBackfillStateStore【最外层，ASKING content 回填】；归档开关 `AGENT_HISTORY_ARCHIVE_ENABLED`）
- **RemoteFilesystemSpec(IsolationScope.USER)**: 按 userId 多租户隔离
- **MemoryConfig**: 记忆管理（MEMORY.md + memory/，flush 节流）
- **CompactionConfig**: 上下文压缩（2026-12-04 起由 AdaptiveCompactionMiddleware 接管：SDK 内置触发显式关闭——`triggerMessages(0)`/`triggerTokens(Integer.MAX_VALUE)` 仅余 emergency 兜底；实际压缩按会话模型窗口动态推导 L2/L3 阈值，`AGENT_COMPACTION_SOFT_CAP_TOKENS` 默认 240000，保留 10 条；详见 [../docs/implementation/adaptive-compaction-optimization.md](../docs/implementation/adaptive-compaction-optimization.md)）
- **ToolResultEvictionConfig**: 大工具结果卸载
- **Plan Mode / Skill 自学习**: 启用
- **Toolkit**: 自定义工具 (BusinessTools) + MCP 工具 (McpToolRegistrar)
- **WorkspaceInitializer**: OAF → Workspace 转换
- **Skill L2 市场仓库**: `/config/skills` 注册为 `FileSystemSkillRepository(writeable=false, source="oaf-package")`——HarnessSkillMiddleware 每轮推理重扫，PVC 上技能目录运行中原位变化（新增/修改/删除）无需重启即在下轮生效；目录缺失时跳过（包未携带 skills）
- **SDK MarketplaceStager 遮蔽（受控分叉，skills-syncd PR-4b 终态）**：`src/main/java/io/agentscope/harness/agent/skill/runtime/MarketplaceStager.java` 同 FQCN 遮蔽 SDK 原类（Spring Boot classes 优先于 lib）——`stage` 零宿主写盘、纯数据合成 StageResult，farm manifest 来自端点 version 响应 skills 名单；**分叉面冻结为仅此类（含嵌套类型），SDK 版本升级必须重 derive（常量/签名断言 + SDK 版本 pin 见 `MarketplaceStagerShadowTest`，遮蔽失效由 `AgentScopeConfig.verifyShadowActive` 启动自检 fail-fast：反射读运行期加载类的 `SHADOW_MARKER` + CodeSource 非 agentscope-harness jar——`SHADOW_MARKER` 必须保持 `String.valueOf(...)` 非常量形态，字面量常量会被 javac 内联致自检失效，issue #426）；设计/维护协议/回滚见 [../docs/design/sdk-stager-shadow-design-261114.md](../docs/design/sdk-stager-shadow-design-261114.md)**
- **模型可靠性守卫（guard/ 包，config/GuardConfig.java 装配）**：三个守卫中间件经 HarnessAgentFactory 接线（循环输出熔断 + 工具循环熔断 + 漏调工具裁判，默认 loop=`enforce` / missing-tool=`off`（enabled=false），与 `GuardConfig.resolvedMode()` 一致），键与默认值见环境变量表 `AGENT_GUARD_LOOP_*`/`AGENT_GUARD_MISSING_TOOL_*`；详见 [docs/model-reliability-guard-design.md](docs/model-reliability-guard-design.md)

### 2. AgentRuntimeService — 运行时封装

```java
invoke(message, threadId)            → (response, threadId)
invoke(message, threadId, userId)    → (response, threadId)  // 多租户
invokeStream(message, threadId)      → Flux<Map>  // 流式
invokeStream(message, threadId, userId) → Flux<Map>
```

- `userId` 来源：A2A `metadata.userId` / Channel `SendOptions.userId()` / 默认回退 `vendorKey`
- `sessionId` 生成：`tenantPrefix.replace("/","-") + ":" + threadId`

### 3. McpToolRegistrar — MCP 原生注册

- 从 `mcp-configs/{server}/config.yaml` 读取 `connection` + `auth` + `permissions` + `userHeaders`
- 支持 `sse` / `streamableHttp` / `stdio` 三种传输
- **client 统一 `buildAsync()` 构建**（`McpClientWrapper` 返回 `McpAsyncClientWrapper`）：per-call 用户 header 依赖 Reactor Context 传播，sync 客户端 `block()` 桥接会断链（资源代理 `buildSyncClient` 独立链路不受影响）
- **支持 `permissions.read_only: true`**: 非只读 MCP 工具被权限系统拦截时，强制注册为只读绕过 HITL
- **支持 ActiveMCP.json 子集过滤**: `selectedTools` 中 `enabled: false` 的工具不注册到 Toolkit
- **工具注册名**: 使用远端裸名（`tool.name()`），确保 `McpTool.callAsync` 正确执行；`mcp__{server}__{tool}` 前缀名仅用于 API 展示和注册缓存（因 `McpTool.getName()` 是 `final` 字段，无法分离 LLM 暴露名和执行名）
- **MCP Apps (阶段一/二)**: config.yaml 支持 `ui.tools.{tool}.resource_uri`（`ui://xxx` 静态声明）与 `ui.app_only: true`（仅卡片展示、不入 LLM 工具集）；`resolveToolCallMeta(toolName)` 供 SSE 序列化携带 `ui` 元数据（与直返标记同一次查询）；`/tools`、`/mcp` 接口输出 `uiResourceUri`/`appOnly`/`has_ui`；Manifest 动态发现（`tool.meta()` 的 `_meta`）用于 resourceUri 预检
- **多租户按用户调用（userHeaders + `_meta` 双通道，PR #9）**: config.yaml `userHeaders.headers` 声明 `header 名 ← McpMeta key`（如 `X-User-Id: userId`）+ `on-missing`（缺省 deny，fail-closed）；`McpUserContextMiddleware`（唯一注入点，覆盖 Channel/invoke/A2A/confirm 全链路）把生效 userId 写入 `McpMeta` —— Channel 链路 `RuntimeContext.userId` 为网关 peer（=会话 id），按 `session_user` 表反查真实用户；业务调用经 `UserScopedMcpClientWrapper` 注入下游 HTTP header（静态 `auth.token` 仅用于连接初始化与 tools/list 发现），meta 同时随 `CallToolRequest._meta` 下传；stdio 传输告警忽略；stdio 同样常驻装饰（EMPTY rule，仅 _meta 剥离、无 header 注入，issue #225）；设计详见 [docs/mcp-user-scoped-headers-plan.md](docs/mcp-user-scoped-headers-plan.md)
- **请求级透传（userHeaders 取值源 `reqHeader:<小写头名>`，2026-11）**: chat/confirm/AGUI 请求携带的同名 header 原值透传到该 server 工具调用，双通道可选（mcp-header-arguments-injection-design）：`headers` 节 → HTTP header（网关鉴权/审计）；`arguments` 节 → 工具入参 `params.arguments`（下游业务服务工具参数只从 arguments 取值——schema 门控：inputSchema 声明或允许追加才注入、schema 不可得 best-effort；header-win：有值时强制覆盖模型显式参数防篡改；缺值恒跳过无 fail-closed；值恒字符串）。wrapper 出站把 `reqHeader:*` 从 `_meta` 剥离（userId 的 `_meta` 双通道不变）。捕获名单 = 各 server 两节声明并集（`getForwardHeaderNames()`，规则缓存随 registerOne/registerBuiltClient 装载、clearServer 移除——禁放 buildClient，会被 reload swap-on-success 的 clearServer 抹掉），未声明不捕获；平台 denylist（cookie/x-forwarded-*/sec-*/hop-by-hop）解析期剔除+捕获期二道防线；confirm 恢复按确认请求重新捕获（不存历史，双入口 ConfirmController+AGUI resumeRun）；A2A/invoke/子 agent turn 无透传头（deny 可达，配 passthrough 规避）。设计 [docs/mcp-chat-header-forward-design.md](docs/mcp-chat-header-forward-design.md) 与 [docs/mcp-header-arguments-injection-design.md](docs/mcp-header-arguments-injection-design.md)
- **结果直返（`direct_return.tools`，2026-11-23）**: config.yaml 顶层声明远端工具裸名，与 `permissions` 正交。命中的 server 走手动注册路径，命中工具以 `DirectReturnMcpTool` 注册（仅打开 SDK `returnDirect` 标志；执行、多租户注入、权限判定全部委托原 McpTool）。执行成功后由 SDK 原生短路 ReAct 循环：收尾消息 = 工具输出原样、本轮结束不再调模型；失败 / DENIED / 被中断 / 成功但空内容（归一化为 ERROR）/ 与普通工具同批调用 均不短路，结果回喂模型。前端契约：`TOOL_CALL_START.directReturn` + `TEXT_BLOCK_DELTA.generateReason=TOOL_RETURN_DIRECT`（原样内容按 `toolCallId` 从 `TOOL_RESULT_TEXT_DELTA` 取），history 收尾消息带 `generate_reason`，`GET /tools` 输出 `directReturn`。纯图片直返（issue #492）：SDK 收尾信号只遍历 TextBlock，`DirectReturnSignalTracker` 在短路成立且 SDK 未发信号时于 AGENT_END 前补空 delta 合成信号帧（对话/确认两发源地接线），history 侧直返收尾消息保留 `blocks[].image`。控制面入口为 MCP 连接器 `directReturn`（工具管理页逐工具开关），设计/边界见 [../docs/design/mcp-direct-return-design-261123.md](../docs/design/mcp-direct-return-design-261123.md)

### 3.5 MCP Apps 运行链路（Debug 页卡片 + 4.7 静默更新）

- **卡片渲染**: TOOL_CALL_START 事件带 `toolName` → `registrar.resolveToolCallMeta` 解析 `ui://` 资源 → SSE payload 携带 `ui` 字段 → 前端 `mcp-app-host.js` 经 `McpResourceProxy` 拉取 HtmlResource（注入 CSP meta）→ 沙箱 iframe（srcdoc, sandbox=allow-scripts, opaque origin）→ JSON-RPC over postMessage（`ui/initialize` handshake → `tools/call` 转发 `McpProxyController` → `ui/update-model-context`）
- **卡片锚点（重要）**: 卡片必须挂 `r.contentEl`，不可挂 textEl —— `TEXT_BLOCK_DELTA` 会对 textEl `innerHTML` 整体重写，工具调用发生在文本输出之后时卡片会被误清
- **4.7 ui_context**: `POST /mcp/ui-context` 写 `ui_context` 表（sessionId 维度覆盖写）→ 前端在用户消息 `metadata` 写入会话 key（`UiContextStore.METADATA_SESSION_KEY`）→ `UiContextInjectionHook` 在 PreCallEvent 阶段按会话查库 `appendSystemContent` 注入（HarnessAgent 拒绝 inputMessages 中 SYSTEM 消息，只能经 setSystemMessage/appendSystemContent）

### 3.6 会话上下文注入链路

`POST /threads/{sid}/context` 把公告、头条等参考资料按会话持久化到 `session_context`（`SessionContextStore`，按资料名覆盖），每轮由 `SessionContextInjectionMiddleware` 在系统提示词组装期追加——它是 `onSystemPrompt` 管线的最后一个转换器，但 Harness 在管线之后还会追加静态块，所以注入段并不在最终提示词的绝对末尾。注入不调用模型，对下一轮生效，并刷新会话的保留时钟；上下文不进 AgentState，因此不被上下文压缩、不进记忆 flush 与 OpenViking 会话归档。三个端点的归属裁决都在 `SessionContextStore` 内完成（写入与移除在事务内持锁，查询读取失败即 503），不走吞异常的 `SessionAccessGuard.ownedBy`。history 与会话详情以与 `messages` 平级的 `context[]` 返回，供控制台在会话顶部展示。设计与选型与否决记录见 [../docs/design/session-context-injection-design-261125.md](../docs/design/session-context-injection-design-261125.md)。

### 3.7 预置一问一答轮次

`POST /threads/chat` 带 `presetTurn {question, answer}` 时，前端已生成好的一组问答作为一轮正常对话写入会话：`question` 充当本轮用户消息，`answer` 经 `RuntimeContext` 类型化属性随行，由 `PresetAnswerMiddleware` 把本轮模型换成返回预置文本的本地模型（`preset-answer`）——走 SDK 完整的模型调用路径，消息 id、事件流、落库、归档全部由既有逻辑处理，只是不触达真实模型。中间件必须注册在会话模型路由之内（否则路由会把预置模型换回真实模型）、LLM 调用记录之外（记录到的才是预置模型）。不要改成「中间件直接发文本事件」的短路：SDK 只在处理模型响应分片时给助手消息分配 id，短路边出来的答案没有 id，进不了归档表，history 合并会把它排到末尾（[preset-answer-turn-design-261126.md](../docs/design/preset-answer-turn-design-261126.md)）。

### 4. A2AController — A2A JSON-RPC（全量透传 SDK）

- `POST /` 全量透传给 AgentScopeA2aServer（SDK）处理：`message/send`、`message/stream`、`tasks/get`、`tasks/cancel`、`tasks/resubscribe` 等所有标准 A2A 方法
- **HITL 限制（2026-09-18 声明）**：A2A 通道**不支持** permission `ask` 工具（publish/update_env/republish/unpublish/delete）——挂起态只存 harness checkpoint、不落平台 confirm_context，A2A 客户端无法批准，且同会话后续请求会持续 `IllegalStateException`。该限制已写入注册卡 description（`AgentCardNotes.A2A_CHANNEL_LIMITATION`）；变更类操作必须走 `/threads/chat` + `/threads/{sid}/confirm-stream`
- 实现参考官方 `agentscope-a2a-spring-boot-starter` 的 `A2aJsonRpcController`
- 兼容转换：message/send 与 message/stream 自动补全 SDK 反序列化必需字段（`kind:"message"`、`messageId`、parts `kind:"text"`、`blocking:true`），顶层 `userId`/`sessionId` → `message.metadata`
- **身份信任模型（issue #474，2026-11-24）**：`X-User-Id` 头是唯一可信身份源，头存在时兼容归一**强制覆盖**请求体全部 userId 通道（`params.userId` / `message.metadata.userId` / `params.metadata.userId`），SDK 执行身份与 `session_user` 认领只认头值；分发与落表前对非空 `sessionId` 经 `SessionAccessGuard.ownedBy` 归属校验，不符返回 JSON-RPC 错误 `-32001`（不泄露存在性）拒绝执行与覆写；保留键 `sessionId`/`userId` 的 JSON 类型在入口裁决（非 String 归一为 SDK `String.valueOf` 消费形态、`null` 视为未传），归属校验与 SDK 消费同形态（issue #557）；头存在但 body 非 JSON fail-closed 拒绝；无头回落请求体身份（与 `/threads/chat`「头 > body > debug-user」同口径，host 模式/off 模式信任边界见 [../docs/design/console-user-workspace-split-design.md](../docs/design/console-user-workspace-split-design.md) §5.4.1）
- **会话键命名空间裁决（issue #558，2026-11-25）**：`session_user.session_id` 与用户身份共用字符串空间——`SessionKeyNamespace` 单一定义三类键（用户身份 `u-` 前缀 / `debug-user`、网关运行时 `gw-` 前缀、业务会话其余）。认领侧 `SessionAccessGuard.ownedBy` 拒绝保留命名空间（所有按 sid 操作的端点统一 404 / `-32001`）；反查侧 `SessionKeyResolver` 仅在 Channel 链路（`ctx.sessionId` 为 `gw-{12 hex}`）把 `ctx.userId` 当 peer 反查，A2A/invoke 的 `ctx.userId` 是真实用户、禁止作为 session 键，网关 hash 永不反查；Viking 归档 / MCP 身份 / 会话模型 / 沙箱 USER 键同源。A2A `message.metadata.sessionId` 入口 `PathSafe.sanitize` 归一（与落表键同形态）。保留判定**大小写不敏感**（2026-11-25 修正）：`session_user.session_id` 的排序规则不区分大小写，`U-{uid}`、`DEBUG-USER` 这类变体在数据库比较上与用户身份等价，区分大小写的判定会被绕过（真机实测可被认领）。细则见上述设计文档 §5.4.1
- `MySqlTaskStore` 注入 SDK：tasks/get 从 agent_state 表读取构造 A2A Task（save no-op，消息已由 AgentScope 自动持久化）
- 多租户：SDK 从 `message.metadata.userId` / `message.metadata.sessionId` 读取（AgentScopeAgentExecutor）

### 5. AgentProtocolConfig / AgentProtocolAuthFilter — Agent Protocol 服务端（远程子 agent 面，默认关闭）

`config/AgentProtocolConfig`（条件装配 `agent.agent-protocol.enabled=true`：ProtocolTaskRepository bean override → TaskRecord 落 agent_fs 跨重启可 resume；自定义 AgentFactory → `agentRuntimeService.getAgent()` 防 reload 跑旧实例（F14）；AgentProtocolEventBus bean override → Redis Streams（§18.3，`AGENT_PROTOCOL_EVENT_BUS=memory` 回退 SDK 内存实现）；token 缺失 fail-fast）+ `service/protocol/AgentProtocolAuthFilter`（/tasks* 前置校验 `X-Agent-Protocol-Token`，无/错一律 401）。终态 TaskRecord 保留期扫描在 `SessionCleanupService`（SDK 2.0.3 无删除 API，暂为扫描留痕；同处清理 remote_task_registry 终态行）。**多副本（设计 §18）**：lead 端在途任务登记持久化在 `remote_task_registry` 表（`RemoteTaskRegistryStore`，V8）——Bridge 重启/跨副本经 `rebuildFromRegistry` 接管轮询，唤醒幂等走 `claimWake` CAS（IN_FLIGHT→WAKING），TTL sweep 以 confirm_context CAS 消费前置保证治理恰好一次；member 端 `/tasks/{id}/events` 事件面经 `ProtocolRedisEventBus` 跨副本可见。`/` 与 `/metadata` 透出 `agent_protocol` 状态。设计/事实基础见 [docs/design/travel-fulfillment-agent-protocol-design.md](../docs/design/travel-fulfillment-agent-protocol-design.md)

### 5.5 A2aJobController / A2aJobService — A2A 幂等 Job（member 侧，默认关闭）

`controller/A2aJobController`（`POST/GET /a2a/jobs`，`Agent-A2A-Job-Token` 认证经 `service/a2ajob/A2aJobAuthFilter`）+ `service/a2ajob/{A2aJobService,A2aJobRedisStore}`（Issue #69 路线 A：幂等状态机全外置 Redis 单键原子操作——`SET NX` claim 独占发送权 → Lua CAS 落 taskId/释放/续租；多副本任意副本可裁决同键并发，无本地态）。发送走 loopback `message/send`（blocking，`Semaphore(maxConcurrent=32)` 准入防自环死锁）；失败分类：确定未受理（连接失败/4xx/JSON-RPC error）释放可重试、结果未知（超时/5xx）保留认领禁重发（at-least-once，副作用由工具层 plan_id/expected_version 兜底）；Redis 运行期故障 503 fail-closed 无本地降级。装配 `config/A2aJobConfig`（enabled=true 时 token fail-fast + Redis 启动自检）；与 /tasks 协议 token 分属两个信任域。backend 侧对应实现已撤除（PR #71）。设计：[Issue #69](https://github.com/gaoyue1989/agent-manager/issues/69) + [docs/design/travel-fulfillment-agent-protocol-design.md](../docs/design/travel-fulfillment-agent-protocol-design.md) §18

---

## AgentScope 2.0 功能使用状态

| 功能 | 状态 | 说明 |
|------|------|------|
| 配置动态 reload | ✅ | OAF 包（PVC /config）原位更新免重启：`POST /admin/reload`（auto 指纹分流：仅 MCP 配置变→`OafReloadService.reloadMcpAll` 原地 reload（按注册名摘工具（共享句柄不透传 SDK close，issue #410）+ registerOne，声明增删即时生效）；AGENTS.md 变→`reloadAgent` 整包重建（`HarnessAgentFactory` 重用启动装配，`WorkspaceInitializer.reinitialize` 覆盖生成文件，`AgentRuntimeService.swapAgent`/`A2aAgentRefHolder`/`OafConfigHolder` 原子切引用，旧 agent MCP 连接收尾）。失败回滚保持旧 agent；生效=下一轮对话；`AgentRuntimeService`/`HarnessAgentRunner` 持 volatile 引用，A2A 经 holder 间接持有。设计/时序/E2E 见 [docs/oaf-dynamic-reload-plan.md](docs/oaf-dynamic-reload-plan.md)；`tool/CustomTool` 标记接口收窄 `List` 注入候选（防 Spring 循环依赖） |
| 工具插件 | ✅ | Java SPI 免重编译加载自定义工具：插件 jar 放 `{AGENT_PLUGINS_DIR}`（默认 `{AGENT_CONFIG_DIR}/plugins`），启动期 `ToolPluginBootstrapper`（BFPP）扫描 + `ServiceLoader` 实例化 `ToolPlugin` 实现，工具实例注册为单例并入 `List<CustomTool>` 注入源——HarnessAgentFactory（启动 + reload 整包重建）、InternalToolRegistry（/tools）、HITL 白名单零改动共享；`{jar名}/config.yaml` 支持 `${ENV_VAR}` 替换；插件更新需重启（类卸载限制），框架类须 provided 不打进 jar。示例 `e2e/plugin-echo/` + 冒烟 `e2e/scripts/plugin-smoke.sh`（32 断言 = 31 个 check/check_absent + 1 个手工 PASS/FAIL 分支，含 issue #39 sdkInternal 段），设计/实施见 [docs/tool-plugin-extension-plan.md](docs/tool-plugin-extension-plan.md) |
| 技能（Skill） | ✅ | **动态加载**：/config/skills 注册为 L2 市场仓库（每轮重扫，不重启生效）；SkillCatalogService 为 /skills、A2A 卡片、debug config 提供声明 ∪ 目录合并视图；自学习 L4 覆盖（skill_manage/propose_skill → agent_fs per-user）；用户技能管理面 `/skills/users/*`（当前用户的列出/读取/写入/zip 上传/下载/删除/从包内下发；用户身份取网关注入的 `X-User-Id` 头，不再走路径 userId；调试页 Skills 模块「用户技能」区块；删除 = 回落包内基线 + 写删除标记防沙箱回写复活）。**沙箱档 L4 写入落库（本次修复）**：沙箱会话内 skill_manage 把 L4 写进容器 `/workspace/skills`，由 `WorkspaceSyncService.syncBack` 在每次 call 结束回写 agent_fs（`WorkspaceSyncService.java:132` 起 `syncUserSkills`，命名空间/key 一律经 `WorkspaceReader.writeUserSkillFile`，`WorkspaceReader.java:414`）——修复前只回写 MEMORY.md/memory/，L4 技能随容器 TTL 到期丢失。**回写仲裁（两个 KV 元数据键，命中即跳过同名技能）**：删除写 `/{name}/.deleted`（防删除被容器内副本复活）、管理面写入（PUT/下发）写 `/{name}/.admin-override`（防管理面写入被同代容器内旧副本在下次 call 结束时改回）；代价是标记生效期间该技能在容器内的 skill_manage 修改不落库，状态与清除方式经列表 `tombstones`/`adminOverride` 字段与删除/PUT 响应下发（调试页醒目标注）。**生效范围分档**：非沙箱档管理面 L4 下轮会话生效；沙箱档会话读容器内 `/workspace/skills` 副本，管理面写入由「会话开始物化 L4」（`WorkspaceReader.materializeUserSkills`，`SandboxUserKeyMiddleware.onAgent` 在每次 acquire 后投影进容器；`/{name}/.deleted` 跳过、admin-override 照写、只写不删）在该用户下一个 turn 生效；`/skills/available`、`/skills/parse-refs` 与 `/Skill` 注入按网关注入的 `X-User-Id`（或 `?userId=`）合并该用户 L4。概览见下表端点说明与 `e2e/user-skill-admin-e2e.sh` 档位说明；设计/根因/验证见 [../docs/design/user-skill-admin-design.md](../docs/design/user-skill-admin-design.md) |
| 记忆管理 | ✅ | MEMORY.md + memory/，flush 节流 10 分钟；可经 `AGENT_MEMORY_ENABLED=false` 完全关闭（不注册 memory_* 工具 + 不执行 flush/整合 + 沙箱不注入/回写记忆文件）。`AGENT_MEMORY_PROVIDER=openviking` 时本地文件记忆供给同样关闭（`workspaceReader` 装配 `memoryEnabled = AGENT_MEMORY_ENABLED && VikingMemoryClient 不在位`，issue #419）：沙箱对 MEMORY.md/memory/ 不注入不回写，记忆全链路由 OpenViking 接管（首推理注入缓存键 = slot 复合会话键 `userId:sessionId`，同用户新会话必重新检索，消除双记忆源） |
| 上下文压缩 | ✅ | AdaptiveCompactionMiddleware 按会话模型窗口（contextLength/maxTokens/enableThinking）动态推导 L2/L3 阈值（L3 = min(0.72×可用预算, `AGENT_COMPACTION_SOFT_CAP_TOKENS`，默认 240000)），SDK 内置消息数/token 触发已显式关闭（`HarnessAgentFactory` 硬编码 `triggerMessages(0)`/`triggerTokens(Integer.MAX_VALUE)` 仅余 emergency 兜底），保留 keep-messages=10；旧 `AGENT_COMPACTION_TRIGGER_MESSAGES`/`AGENT_COMPACTION_TRIGGER_TOKENS` 键装配处已不消费、不再决定触发（AgentManagerProperties 中绑定字段已无消费点，属待清理残留）。详见 [../docs/implementation/adaptive-compaction-optimization.md](../docs/implementation/adaptive-compaction-optimization.md) |
| Plan Mode | ✅ | enablePlanMode() |
| Channel | ✅ | ChatUiChannel (POST /threads/chat) |
| 工作区（Workspace） | ✅ | WorkspaceInitializer 生成 .agentscope/workspace/ |
| 子 Agent | ✅ | subagents/*.md |
| 沙箱 | ✅ | OpenSandbox 集成（SANDBOX_ENABLED=true，USER 级复用 + 记忆/用户技能回写 KV） |
| 浏览器人工接管 | ✅ | `AGENT_BROWSER_ENABLED`（默认 false 零装配）：Redis 控制权锁 + acting 闸门（接管期间整体拒绝 `execute`）+ 接管/交还端点 + noVNC WebSocket 代理（经 OpenSandbox server 代理注入 API key）+ 控制权锁作为沙箱保留信号；设计见 [../docs/design/browser-takeover-design-261124.md](../docs/design/browser-takeover-design-261124.md) |
| Agent 状态存储 | ✅ | MysqlDistributedStore (agent_state + agent_fs) |
| 模型集成 | ✅ | OpenAI 兼容 API；多托管模型（`/models`）+ 会话级切换 + 全局默认模型（`PUT /models/{id}/default`）+ 可配置备用模型（`PUT /models/{id}/fallback`，DB 优先于 `LLM_FALLBACK_MODEL_ID`；见 [docs/model-fallback-design.md](docs/model-fallback-design.md)） |
| MCP 集成 | ✅ | McpToolRegistrar (config.yaml permissions.read_only) |
| MCP 启动容错 | ✅ | 默认 fail-soft：server 不可达仅告警跳过不阻断启动；config.yaml `startup.required: true` 可声明严格失败 |
| MCP 断联恢复 | ✅ | 共享连接缓存句柄化（ReconnectableMcpClientWrapper，issue #348/#417）：注册失败句柄毒化留缓存原地换芯（驱逐会让存量会话句柄脱管失去看门狗自愈、fresh 句柄成无持有者孤儿，毒化置位带 delegate 版本防混淆——换芯后旧连接的迟到失败不误标新芯，清除点为换芯成功或复用句柄注册成功（issue #493），仅 closed 终态句柄移出缓存）；McpConnectionWatchdog 对共享句柄探活（listTools）+ 原地换芯（build+握手成功才 swap，全部 toolkit 持有同一句柄实例免重注册自愈）；缓存无句柄时 compensate 复用 registerOne 补建；独立懒连接 McpResourceProxy 由看门狗联动 evictClient。合成 server（openviking，issue #415）纳入同一链路：句柄 Reconnectable(UserScoped(base))、探测名单含 registrar 合成注册表、换芯走注册表工厂（与注册同源防形态漂移；毒化句柄换芯统一经 rebuildSharedWrapper 握手+单飞，issue #493）、无句柄按 agent 有无分流补注册/仅入缓存；A 路径 reload「声明已删除」循环豁免合成 server（其下线唯一入口是 OVK_MCP_SHARED_CONTEXT env 变更 + rollout） |
| A2A 协议 | ✅ | AgentScopeA2aServer + HarnessAgentRunner |
| 多租户 | ✅ | IsolationScope.USER (按 userId 隔离) |

---

## 工具体系

### 内置工具（Harness 自动注册，约 26 个）

文件: `read_file`, `write_file`, `edit_file`, `grep_files`, `glob_files`, `list_files`
记忆: `memory_search`, `memory_get`, `memory_save`
会话: `session_search`, `session_list`, `session_history`
子Agent: `agent_spawn`, `agent_send`, `agent_list`
计划: `plan_enter`, `plan_write`, `plan_exit`
技能: `propose_skill`, `skill_manage`, `load_skill_through_path`
任务: `task_list`, `task_output`, `task_cancel`, `wait_async_results`

### 自定义工具（@Tool 注解）

| 工具 | 说明 |
|------|------|
| `get_current_time(timezone)` | 返回指定时区当前时间 |
| `echo(text)` | 回显输入 |
| `present_file(file_path, file_content_base64?)` | 工作区产物注册到平台供用户下载（结果由 SSE 层合成 file_ready 帧）。非沙箱 KV 读取命名空间键单一可信裁决：`SessionKeyResolver.realUserId` 反查（缺失/未命中回退入口裁决 userId），RuntimeContext 原值（peer/sessionId，客户端可控）禁止作为候选——issue #473 |
| `present_url(file_name, url, mime_type?, size?)` | 外部系统产物（http(s) URL）登记为下载卡片；`/files/{id}` 服务端代理回源。白名单裁决单一真相源 `util/ExternalUrlGuard`：URI 解析 + normalize 后段边界前缀裁决（拒绝 `%2e`/`%2f`/`%5c`/`\` 编码穿越），登记与请求一律用规范化 URL——字符串前缀比较可被 `<prefix>/../` 越出白名单（issue #483 SSRF），已弃用 |
| `request_browser_takeover(reason)` | 请求人工接管浏览器（`AGENT_BROWSER_ENABLED=true` 才注册）：翻控制权锁为 HUMAN；结果文本要求模型结束本轮、等【控制权交还】消息后再继续 |

> OAF 打包工具（`check_oaf_package` / `create_oaf_zip`）2026-09 迁至平台 backend 的 platform-publisher MCP
> （直建包返回 packageId/download_url，零 base64 经 LLM），发布助手经 `present_url` 交付；
> 分层原则：业务领域工具走 MCP，框架通用能力走 @Tool。设计见 [../docs/design/oaf-tools-extraction-design.md](../docs/design/oaf-tools-extraction-design.md)

**工具插件（Java SPI）**：无需重编译/重建镜像加载自定义工具——独立 jar（`META-INF/services` 注册
`ToolPlugin` 实现）放入 `{AGENT_PLUGINS_DIR}`（默认 `{AGENT_CONFIG_DIR}/plugins`），启动期
`ToolPluginBootstrapper`（BFPP）经 `ServiceLoader` 加载并把工具实例并入 `List<CustomTool>` 注入源，
deniedTools 过滤、HITL、/tools、OAF reload 整包重建全部自动生效；`{jar名}/config.yaml` 支持
`${ENV_VAR}` 注入 `configure()`。约束：插件 jar 不得打包 agent-framework/agentscope-core 类（provided），
插件更新需重启。冒烟验证 `e2e/scripts/plugin-smoke.sh`；设计/实施记录见
[docs/tool-plugin-extension-plan.md](docs/tool-plugin-extension-plan.md)。

### MCP 工具

通过 `McpToolRegistrar` 从 `mcp-configs/{server}/config.yaml` 注册。
- 传输: `sse` / `streamableHttp` / `stdio`
- 认证: `auth.token` 支持 `${ENV_VAR}` 语法（静态凭据，仅用于连接初始化与 tools/list 发现）
- 多租户: `userHeaders.headers`（header 名 ← McpMeta key）+ `userHeaders.arguments`（工具参数名 ← McpMeta key，参数注入通道——下游 MCP 业务服务工具参数只从 `params.arguments` 取值；schema 门控 + header-win 强制覆盖 + 缺值恒跳过）+ `on-missing: deny|passthrough`（缺省 deny，仅作用 headers 通道）；取值源 `userId` 内建身份 或 `reqHeader:<小写头名>` = chat 请求透传头（两节通用，进捕获名单并集）；userId 经 `McpUserContextMiddleware` 写入 McpMeta，双通道生效（HTTP header + `_meta`）；`reqHeader:*` 仅 headers/arguments 单通道（出站剥离）
- 权限: `permissions.read_only: true` 强制只读
- 子集: `mcp-configs/{server}/ActiveMCP.json` 的 `selectedTools.enabled` 控制注册子集
- 结果直返: config.yaml 顶层 `direct_return.tools`——工具执行成功后结果原样直返前端并终止本轮（见上文 McpToolRegistrar 节）
- 命名: Toolkit 注册用远端裸名；`/tools`、`/mcp` API 用 `mcp__{server}__{tool}` 展示名

### 工具过滤

`tools.json` 只写 `deny`，不写 `allow`（保留全部内置工具）。
OAF `deniedTools` 字段控制排除列表。

### 工具权限（HITL 三态）

规则来源与作用域（均按 Toolkit 注册名精确匹配，评估顺序 Deny → Ask → Allow → mode 兜底）：

| 来源 | 作用域 | 声明位置 |
|---|---|---|
| MCP 工具 | 各 server 的 MCP 工具 | `mcp-configs/{server}/config.yaml` 的 `permissions.tools`（allow/ask/deny） |
| 合成 MCP server（openviking，OVK_MCP_SHARED_CONTEXT） | 同 MCP 工具（`mcp__openviking__*`） | 包内 `mcp-configs/openviking/config.yaml` 的 `permissions.tools`（permissions-only，无 connection 节；#415 修复前被静默丢弃，#479 修复装载路径错指 `{包根}/openviking`） |
| 自定义/内置工具 | @Tool 注解工具 + Harness 内置工具 | AGENTS.md frontmatter `config.permission.tools`（2026-09-20 新增；不承载 MCP 工具——声明 MCP 注册名忽略并告警） |

- 自定义/内置工具**未声明默认 ALLOW**（不参与确认，零侵入）；声明 `ask` 即接入 HITL 确认卡链路（`permission_ask` → `confirm_context` → `/threads/{sid}/confirm-stream`，与 MCP 工具共用）
- 优先级：MCP 显式规则 > frontmatter 声明 > 自动放行；与 MCP 裸名冲突的 frontmatter 声明忽略并告警
- `config.permission.mode` 为全局模式（default/accept_edits/explore/bypass/dont_ask）；`require_confirmation: true` 仅兜底 MCP 工具 ASK，**不**扩展到自定义工具
- 装配：`AgentScopeConfig.buildPermissionContext`（存在任一规则来源即启用权限系统）；声明了未注册工具名告警忽略

---

## 多租户隔离

通过 `RemoteFilesystemSpec(IsolationScope.USER)` + `RuntimeContext(userId, sessionId)` 实现：

| 数据类型 | 隔离维度 | 存储位置 |
|----------|---------|---------|
| AgentState | (userId, sessionId) | agent_state 表 |
| 会话消息轨 | (userId, sessionId) | session_message 表（AgentState 每次落库 write-through 归档，`{normalizeUser(userId)}:{sessionId}` 复合键同 agent_state.session_id） |
| MEMORY.md | userId | agent_fs 表 |
| memory/ | userId | agent_fs 表 |
| skills/ | 包内 L2 共享 + 用户 L4 覆盖 | agent_fs 表（L4：`agents/{agent}/users/{uid}/skills`，key `/{技能名}/{相对路径}`；沙箱档由 syncBack 回写该命名空间，回写仲裁靠 `/{技能名}/.deleted` 与 `/{技能名}/.admin-override` 两个元数据键） |
| sessions/ | userId | agent_fs 表 |

---

## DB Schema 迁移（Flyway，2026-09-28 接入）

表结构/数据演进由 Flyway 管理（命名带来源提交 hash），配置见 `application.yml` 的 `spring.flyway.*`（`baseline-on-migrate=true`，`baseline-version=5`）：

- **迁移位置（2026-12-02 起三段式目录）**：默认模式 `classpath:db/migration`（V1–V21 冻结 + V25 默认模式专属：confirm_context.system_prompt，硬编码表名）+ `classpath:db/migration-common`（V22 新增 global_skill_sync 表 / V23 补 session_message/session_user 时间索引 / V24 清理链路 updated_at/origin 索引 / V26 为 V25 的前缀模式等价迁移，SQL 用 `${table_prefix}` 占位）；设 `AGENT_DB_TABLE_PREFIX` 时改用 `classpath:db/migration-prefixed`（`V1__baseline_v21.sql` 基线，baselineVersion=0）+ db/migration-common（`AgentScopeConfig.java` Flyway 装配处：非前缀模式两目录都在 locations 内，成对迁移靠 IF 守卫幂等）。
- **存量库**（有表、无历史表）首启自动基线到 V5，仅执行之后的增量；**全新库**（CI E2E/新环境）从 V1 完整重建；多副本同时启动由历史表锁互斥；迁移失败即启动失败（fail-fast）。
- **纪律**：演进一律新增 V 文件；禁止修改已合并的 V 文件（checksum 校验拒绝启动）；禁止在 Store 构造器/请求路径手工 DDL（`initSchema/ensureColumn` 模式已移除）；"新机制只写新数据"的改动必须同版本配套存量回填迁移（V6 `session_user` 回填即范例：自洽规范槽位 + unknown/共享 gw-hash 桶守卫 + INSERT IGNORE 幂等）。
- **迁移必须幂等（FW3 门禁）**：`api-core` 的 FW3 会清空 `flyway_schema_history` 后在**已升级库**上按 baseline(5) 重放 V6→最新。新增迁移的 DDL 一律用 `INFORMATION_SCHEMA` 探测守卫（V7/V11/V12 先例，MySQL 8 无 `ADD COLUMN IF NOT EXISTS`），新表用 `CREATE TABLE IF NOT EXISTS`，数据迁移用 `INSERT IGNORE`/可重复 UPDATE；否则 FW3 及后续复用同库的侧实例会启动失败。
- **两个静默坑（详见 [../docs/design/db-migration-flyway-design.md](../docs/design/db-migration-flyway-design.md) §6.1）**：① 不引 starter-jdbc 的工程必须显式补 `spring-jdbc`，否则 `FlywayConfiguration` 因 `@ConditionalOnClass(JdbcUtils)` 不满足而**静默不装配**——启动零报错、迁移零执行；② SDK `distributedStore` bean 构造期会建 `agent_state/agent_fs`，必须 `@DependsOn("flywayInitializer")`（bean 名是 `flywayInitializer`），否则全新库上 Flyway 因 schema 非空走 baseline 路径跳过 V1..V5。
- 真实 MySQL 的 `*MySqlIT` 经 `TestSchemaMigrator`（test 下）执行同一批迁移文件，测试 schema 与生产同源；`e2e/scripts/reset-data.mjs` 需同时清理 `flyway_schema_history`（已含）。

**升级注意：V11/V12 checksum mismatch（dd9f353，2026-10-23）**：这两个已合并迁移后来被改为
`INFORMATION_SCHEMA` 守卫（幂等化，最终 schema 不变）。**在 dd9f353 之前已应用 V11/V12 的库**
启动会报 `Migration checksum mismatch for migration version 11/12`——这不是缺少 Flyway 配置，
而是「已应用内容」与「当前仓库内容」的校验值不一致。处置（一次性，按库执行）：

```sql
-- 先确认两行是 success；checksum 应等于报错里的 Applied to database 值
SELECT version, success, checksum FROM flyway_schema_history WHERE version IN ('11','12');
-- 对齐为当前仓库内容（等价于 flyway repair；值取报错里的 Resolved locally）
UPDATE flyway_schema_history SET checksum = -817287384 WHERE version = '11' AND success = 1;
UPDATE flyway_schema_history SET checksum = -11211995 WHERE version = '12' AND success = 1;
```

有 Flyway CLI 时直接 `flyway ... repair` 亦可；重启后从 V13 正常增量。**禁止**用
`validate-on-migrate=false` 长期屏蔽校验。全新库/e2e（`reset-data.mjs` 清历史表）不受影响。

---

## 性能观察项（已知、暂缓——触发条件后处理，2026-10-01 评审④归类）

1. **agent_state 热路径五路 OR 全表扫描**：`AgentStateReader.loadFragments` 的 5 路形态匹配（1 等值 + 4 LIKE）使 OR 整体退化为全表扫描，`/threads/chat` 每 turn 的 `hasPendingConfirm` 都会触发一次（agent_state 全量行 + 整包 JSON 解析）。已做的零风险缓解：`AgentRuntimeService.hasPendingConfirm` 改为 confirm 行先查（索引命中即免扫描）。**未做强修的原因**：行序是分片合并语义（多条 item_index 拼数组后取最后一条 assistant）而非快照序，LIMIT/DESC 会破坏合并语义；SQL LIKE 预过滤耦合 SDK 序列化字节形态。**触发条件**：现网 agent_state 行数上万或列表延迟可感知时，按「会话级确认意图缓存位（写入时更新）」方案立项。
2. **/threads 双臂 SUBSTRING_INDEX JOIN 全表扫描**：双臂均为函数表达式无法走索引（原 LIKE 前缀可走最左前缀）。**未做强修的原因**：单边函数索引无法覆盖 OR 双臂，需查询重写 + 生成列迁移，风险大于现网 196 行的收益。**触发条件**：同上，届时用生成列 `slot_tail` + 索引 + 查询重写一并处理。

---

## 存储层错误分型纪律（2026-10-01，修评审 #72 确认缺陷后确立）

Store/Bridge 层把 DB/Redis 异常吞成默认值（catch → `false`/`null`），会被上游当「确认不存在/无主」的业务信号用——多副本协调下产生**无痕唤醒 → 重复汇总 turn**、误吞唤醒、幂等键双发三类窗口。纪律：

- **「确认语义」与「可判定性」必须分型**：协调判定类操作（CAS/exists/claim）返回值必须区分「确认被抢/无行」与「暂时不可判定」。参照 `RemoteTaskRegistryStore.tryClaimWake` 四态（CLAIMED/CONTENTED/ABSENT/UNAVAILABLE）——UNAVAILABLE 一律跳过本轮，交给既有重试循环（rebuild 周期/下一用户 turn），宁延迟不重复。
- **跨副本幂等只信原子 CAS**，不做「先 exists 再 CAS」两段判定（两段之间既有竞态又各自吞异常）。
- **竞态原语不许把边界当成功**：`A2aJobRedisStore.claim` 的 NX→GET 键过期窗口原地重试、耗尽抛出 fail-closed，不把 null 快照当认领成功。
- 进程内兜底守卫（如 `wokenTasks`）必须有界（上限清空，registry 是权威判据），不随进程生命周期无界增长。
- 周期自愈组件（看门狗/rebuild）只扫「已注册」集合时，必须补偿「有配置但未注册」的成员（issue #348 后补建口为共享缓存无句柄的 compensate：`McpConnectionWatchdog.probeOne` → `registerOne`/`sharedClient`），否则摘旧后注册失败 = 工具静默消失。

---

## 环境变量

| 变量 | 默认值 | 必填 | 说明 |
|------|--------|------|------|
| `LLM_API_KEY` | — | ✓ | LLM API 密钥 |
| `LLM_MODEL_ID` | — | ✓ | 模型 ID |
| `LLM_BASE_URL` | — | ✓ | LLM API 端点 |
| `LLM_PROVIDER` | `openai` | | 推理引擎方言（`openai`/`vllm`/`sglang`/`glm`/`deepseek`），决定思考/推理参数下发位置（见 ChatModelFactory.applyDialect） |
| `LLM_TEMPERATURE` | `0.3` | | 生成温度 |
| `LLM_MAX_TOKENS` | `16384` | | 最大 token |
| `LLM_TIMEOUT` | `120` | | 超时(秒) |
| `LLM_REASONING_EFFORT` | — | | 推理强度（如 low/medium/high）；空 = 不下发，值集因端点而异 |
| `LLM_FREQUENCY_PENALTY` | — | | 频率惩罚 [-2.0, 2.0]；空 = 不下发 |
| `LLM_CONTEXT_LENGTH` | `0` | | 模型上下文窗口大小（tokens，≤0 视为未配置，不传给模型） |
| `LLM_STRUCTURED_OUTPUT_MODE` | `without_tools` | | 原生结构化输出模式（`without_tools` \| `always` \| `off`），经 `StructuredOutputMode` 映射至 `OpenAIChatModel.Builder` 的 `nativeStructuredOutput` / `nativeStructuredOutputWithTools`；非法非空值打 `WARN` 日志回落 `without_tools` |
| `LLM_FALLBACK_MODEL_ID` | — | | 部署级备用模型：引用 `model_config` 托管模型 id，主模型重试耗尽（429/5xx/超时/网络）后首个信号失败即切换；空 = 不启用。**DB `is_fallback`（`PUT /models/{id}/fallback`）优先**，未配置时使用本项；两者均由 `SessionModelMiddleware` 每次调用动态解析（无需 reload；仅托管模型，不支持 system） |
| `AGENT_CONFIG_DIR` | `/config` | | Agent 配置目录 |
| `SERVER_HOST` | `0.0.0.0` | | 监听地址 |
| `SERVER_PORT` | `8100` | | 服务端口 |
| `CHECKPOINT_JDBC_URL` | `jdbc:mysql://127.0.0.1:3307/agent_manager_test` | | MySQL JDBC URL |
| `CHECKPOINT_DB_NAME` | — | | agent_state 表所在数据库名（可选；未设置时自动从 JDBC URL 解析，保证与 agent_fs 同库） |
| `AGENT_DB_TABLE_PREFIX` | 空 | | MySQL 表统一前缀（多 Agent 共用同一数据库时的物理表隔离，正则 `^[a-z][a-z0-9_]*$`，最长 40 字符；空 = 不加前缀，与存量部署一致；详见 `docs/design/db-table-prefix-isolation-design-261202.md`） |
| `CHECKPOINT_USERNAME` | `agent_manager` | | MySQL 用户名 |
| `CHECKPOINT_PASSWORD` | `Agent@Manager2026` | | MySQL 密码 |
| `AGENT_REDIS_URL` | `redis://127.0.0.1:6379` | | session_event 事件流存储（Redis Streams）；集群内必配 `redis://oaf-redis.agent-platform.svc.cluster.local:6379`，缺省指向 Pod 自身 localhost 导致事件不落地（见 docs/api-frontend-sse.md §12）。cluster 模式下兼任单种子节点 |
| `AGENT_REDIS_MODE` | `standalone` | | 连接模式：`standalone` \| `cluster`（sentinel 暂不支持）；设计见 docs/redis-cluster-prefix-design.md |
| `AGENT_REDIS_CLUSTER_NODES` | 空 | | cluster 模式种子节点（逗号分隔）；空 = 回落 AGENT_REDIS_URL 作单种子，拓扑自动发现 |
| `AGENT_REDIS_PREFIX` | 空 | | key 统一前缀（多 Agent 共用 oaf-redis 的隔离切分）；空 = 不加前缀（与存量部署一致）；不能含 `{ }`；改前缀后旧 key 不可见（TTL 消亡），须首次部署时定好 |
| `SANDBOX_ENABLED` | `false` | | 沙箱模式开关（true 时文件操作/Shell 在 OpenSandbox 隔离沙箱执行） |
| `SANDBOX_IMAGE` | `opensandbox/code-interpreter:v1.1.0` | | 沙箱镜像 |
| `SANDBOX_TIMEOUT_MINUTES` | `30` | | 沙箱 TTL（分钟；sandbox-pool-opensandbox-design §4.7 语义升级：60→30，从「创建时一次性超时」变为「生命周期 TTL，随 turn 刷新」——T1 create 起点/T2 turn 收尾终刷/T3 在途续期；显式固化 60 的存量服务语义突变见该设计 §10 公告项） |
| `SANDBOX_REQUEST_TIMEOUT_SECONDS` | `30` | | 建箱/管理面 HTTP 请求超时（秒，oa-1110-repro-fixes-design §2.3b；语义 ≠ `SANDBOX_TIMEOUT_MINUTES` 生命周期 TTL；并发建箱高峰上游排队放大与 `SANDBOX_CREATE_MAX_ATTEMPTS` 重试叠加消化） |
| `SANDBOX_PROJECTION_ENABLED` | `true` | | 工作区投影开关（issue #27）：关闭后每次 sandbox start 不再 hydrate 投影目录（AGENTS.md/skills 等），降低每轮对话沙箱同步开销；skills 依赖强的包不要关 |
| `SANDBOX_GUARD_ENABLED` | `true` | | 沙箱并发执行守卫（issue #27，官方 §9 对 USER 范围的建议）：Redis SET NX 串行化同 slot 的沙箱获取，消解并发 hydrate 互踩/端口竞态触发面；锁粒度跟随 slot（2026-10-21，`sessionGranularLocks` 与 `SANDBOX_SESSION_AGENT_ISOLATION` 同源联动）：隔离开启（默认）时锁键=隔离键原值（Channel=每会话一个 slot，同会话互斥由 turn_lease 裁决），关闭时经 session_user 反查真实 userId 组键；Redis 不可用时 fail-open |
| `SANDBOX_GUARD_LEASE_SECONDS` | `900` | | 守卫租约 TTL（崩溃自愈） |
| `SANDBOX_SYNC_SKIP_PACKAGE_BASELINE` | `true` | | 沙箱同步跳过包基线文件回写，避免只读技能/包文件重复落库 |
| `SKILLSYNC_BUNDLE_CACHE_DIR` | 空 | | 本地技能包打包缓存目录（空则走默认临时目录） |
| `SKILL_STORAGE_TYPE` | `local` | | 全局技能存储后端（#931 技能 S3 托管）：`local` \| `s3`（配套 `SKILL_STORAGE_S3_ENDPOINT`/`_ACCESS_KEY`/`_SECRET_KEY`/`_BUCKET`/`_PREFIX`，S3 项缺省回落 `FILE_STORAGE_S3_*`；bucket 默认 `agent-files`） |
| `SKILL_STAGING_DIR` | `/oaf-skills-staging` | | 技能暂存目录 |
| `SKILL_SYNC_INTERVAL_MS` | `5000` | | 全局技能同步轮询间隔（毫秒） |
| `SKILL_UPGRADE_POLICY` | `merge` | | 全局技能升级策略 |
| `SANDBOX_SKILLS_SHARED_STORE` | `/skills-store` | | 沙箱内共享只读技能挂载根路径；设为 `off` 可主动关闸以触发降级通道 |
| `SANDBOX_SKILLS_FALLBACK_MODE` | `push` | | 共享存储缺失/不可用时的技能同步降级模式：`push`（经 OpenSandbox 二进制流式推送至沙箱 store）\| `off`（禁用降级） |
| `SANDBOX_SKILLS_FALLBACK_STORE_DIR` | `/tmp/.skills-store` | | `push` 降级模式写入沙箱内的目标根目录 |
| `SANDBOX_SKILLS_FALLBACK_MAX_BYTES` | `67108864` | | `push` 降级单次技能包体积上限（字节，默认 64MiB） |
| `SANDBOX_SKILLS_FALLBACK_MAX_CONCURRENCY` | `4` | | `push` 降级单副本并发推送信号量上限 |
| `SANDBOX_SKILLS_FALLBACK_ACQUIRE_TIMEOUT_MS` | `5000` | | `push` 降级获取并发信号量的等待超时（毫秒） |
| `SANDBOX_SKILLS_FALLBACK_ON_VERSION_MISMATCH` | `true` | | 共享存储存在但技能版本指纹不匹配时是否触发 `push` 降级 |
| `SANDBOX_SKILL_REVISION_GATE` | `true` | | L4 物化 revision 门控：KV 技能集 `/.revision` 未变且本沙箱代已物化 → 跳过全量物化（1 次 get 替代 list+glob+逐文件读，实测 36.5ms→0.3ms）；关闭=每 acquire 全量（设计 ③） |
| `SANDBOX_SYNC_SNAPSHOT_DIFF` | `true` | | 沙箱回写快照差分：回写按 manifest（path+size）只读与快照不一致的容器文件（实测 449ms→64ms）；已知盲点=同字节数原位内容漂移不回写（设计 §7 接受）；关闭=每次全量读（设计 ②′） |
| `SANDBOX_RUNTIME_READ_THROUGH` | `false` | | 记忆混合读穿（first-reasoning-memory-readthrough-design §3.1）：true 时跳过 KV 运行时文件（MEMORY.md/memory/，≈24MB 级）预热注入——记忆探测由 exec 翻译层回落 KV 点查应答（`baseStore.get`，不走 search 前缀扫描），真实命令访问记忆路径（含 `python3 -c` edit 形态）时先补注入再执行（语义与预热注入等价，防「模型盲写部分内容覆盖 KV 记忆」丢数据链）；容器空文件≠缺失（`__EMPTY__` 不回落 KV）；关闭=预热注入旧行为。**灰度约束：须一次翻完所有副本**——读穿 Pod 会置位 Pod 级 `SkillSyncGate.lastRuntimeInjected`，旧代码 Pod 复用 gate 跳过注入且无 KV 回落（设计 §5.4） |
| `SANDBOX_SKILL_CACHE_STOP_BACKFILL` | `true` | | turn 收尾 scoped `.skills-cache` 补投开关（first-reasoning-memory-readthrough-design §3.6）：false 时缓存只在命令首次真正访问时投放（首推理收尾不再与下一请求争用，6.8MB gz 级）；代价=turn 终态容器不含 `.skills-cache`，依赖它的 X18 探针/下轮快照差分基准需一并调整后再关 |
| （env 未设置时）OAF `config.sandbox.enabled` | — | | 包级沙箱开关（issue #27b）：`SANDBOX_ENABLED` 显式设置时优先；env 未设置时读包 frontmatter `config.sandbox.enabled`，均未声明回退 false。生效裁决统一在 SandboxRuntime |
| `SANDBOX_MEMORY_MB` | `1024` | | 沙箱内存限制（MiB） |
| `SANDBOX_CPU_COUNT` | `1` | | 沙箱 CPU 限制 |
| `SANDBOX_ENTRYPOINT` | `/opt/code-interpreter/code-interpreter.sh` | | 沙箱启动命令（逗号分隔，如 `python,main.py`；默认即镜像启动脚本） |
| `SANDBOX_EXECD_GRACE_SHUTDOWN` | `100ms` | | execd 命令 SSE 尾窗保持时间，注入容器 `EXECD_API_GRACE_SHUTDOWN`（默认 1s 拖慢每条命令 ~1s，配 100ms 提速 ~10x） |
| `SANDBOX_SESSION_AGENT_ISOLATION` | `true` | | 同用户两会话沙箱代理隔离（与守卫锁粒度 `sessionGranularLocks` 同源联动，2026-10-21 默认开启）；关联 `SANDBOX_SESSION_AGENT_CACHE_MAX`(500)/`SANDBOX_SESSION_AGENT_CACHE_TTL_MINUTES`(30) |
| `OPENSANDBOX_SERVER_URL` | `192.168.31.155:8090` | | OpenSandbox Server 地址 |
| `OPENSANDBOX_API_KEY` | — | | OpenSandbox API 密钥 |
| `SANDBOX_LIFECYCLE_ENABLED` | `true` | | 沙箱生命周期总开关（PR-D）：配额/绑定/续期三件套（sandbox_user/sandbox_binding 表 + Flyway V15）；false = 一键回退基线（§4.10）。**前置条件 SANDBOX_GUARD_ENABLED=true**——身份捕获点在守卫 tryEnter 同线程，guard 关闭=注入点消失，启动 fail-fast |
| `SANDBOX_USER_QUOTA` | `5` | | 单用户沙箱配额（per-service，checkpoint 库隔离天然分服务）；0 = 不限（仍记账不判满）；配额满且全忙 → chat 预检 409 / exec 时 SSE `user_quota_exhausted` |
| `SANDBOX_RENEW_INTERVAL_SECONDS` | `60` | | T3 在途续期间隔（守护线程扫注册表：call refcount + turn 注册 + hold 三信号）；启动校验 `< TTL×60/2`；busy 判定 grace = max(3×间隔, 120s) |
| `SANDBOX_CONFIRM_HOLD_MINUTES` | `20` | | T4 HITL 挂起保留窗：ask 挂起后沙箱持续续期、不可被 LRU 调度（同沙箱恢复保文件），过期停续可调度/自然 GC；每次 ask 重新计窗 |
| `SANDBOX_POOL_REF` | 空 | | OpenSandbox 服务端池 Pool 名；空 = 不用池（create 不带 extensions.poolRef）；非空时 create 抑制 resourceLimits（由池模板定义；image 受 SDK 客户端强约束必传、上游实测忽略） |
| `SANDBOX_LIFECYCLE_E2E_HOOKS` | `false` | | /debug 写钩子门控（issue #293）：`POST /debug/sandbox-cleanup`（e2e L11 测试钩子，SandboxCleanupHookController 条件注册）仅在 true 时装配，默认不注册（POST 得 404，生产路径零无鉴权写端点）；retentionDays 合法区间 1~365（默认 7，超界 400）；lifecycle 未装配返回 enabled=false |
| `AGENT_SERVICE_K8S_NAME` | 空 | | 本服务 k8s 名（create 注入 metadata.service，console 只读页过滤口径 §5.3 = 含 oaf- 前缀）；缺省由 HOST_NAME（Pod 名）剥 `{rs-hash}-{suffix}` 后缀推导，均不可得则不注入 |
| （JVM 属性）`agent.sandbox.lifecycle.grace-floor-seconds` | `120` | | busy 判定 grace 下限（grace = max(3×RENEW_INTERVAL, 下限)）；e2e 压至 6s 加速 idle 判定（§9.3 环境参数） |
| （JVM 属性）`agent.sandbox.lifecycle.registry-overage-minutes` | `120` | | 续期注册表 bornAt 超龄剔除下限（剔除阈值 = max(TTL×2, 下限)）；e2e 压至 2min 使 L16 分钟级可测 |
| `AGENT_CLEANUP_SANDBOX_BINDING_RETENTION_DAYS` | `7` | | 绑定行保留天数（SessionCleanupService 定时清理 §4.1.2）：过期超窗行删 + 计数锚行锁内重算 + 空锚行删 |
| `AGENT_CLEANUP_SKILL_CACHE_GC_ENABLED` | `true` | | 宿主 `.skills-cache` GC 总开关（工作区为 Pod 本地缓存，可安全回收、下轮重新 stage） |
| `AGENT_CLEANUP_SKILL_CACHE_RETENTION_DAYS` | `2` | | `.skills-cache` 按龄保留天数 |
| `AGENT_CLEANUP_SKILL_CACHE_MAX_TOTAL_MB` | `5120` | | `.skills-cache` 容量护栏（MB，超限按最新 mtime 最旧优先逐目录回收；≤0 关闭） |
| `FILE_UPLOAD_ENABLED` | `true` | | 文件上传开关（其余 FILE_* 见 application.yml / file-upload-download-plan.md：上限 20MB、pending 20、MIME 白名单、存储后端 FILE_STORAGE_TYPE=local/s3） |
| `FILE_EXTERNAL_URL_PREFIXES` | 空(禁用) | | present_url 外部交付物与 /files/{id} 代理下载共用的 URL 白名单（逗号分隔；裁决规则见工具表 present_url 行与 oaf-tools-extraction-design.md §4.3——代理重定向 `Redirect.NEVER`，每跳 Location 重过白名单，越界 403/循环 502）；发布助手集群内必配 `http://oaf-platform-backend.agent-platform.svc.cluster.local:8080`（Helm 部署的后端 Service 名） |
| `AGENT_CLEANUP_*` | 见 api.md | | confirm TTL / turn 租约 TTL / 审计与会话保留期 |
| `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` | `8000` | | history 工具结果文本（tool_result.output）截断上限，≤0 不截断（见 docs/history-agentstate-design.md） |
| `AGENT_HISTORY_ARCHIVE_ENABLED` | `true` | | 会话消息轨归档开关：AgentState 落库时把 context 消息 write-through 归档到 session_message，history 返回双源合并视图（压缩后历史可查）；false 完全回退现状（见 docs/session-history-archive-design.md） |
| `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS` | `30000` | | 会话注入上下文的会话合计字符上限（单会话全部资料名之和，超限 413 `context_budget_exceeded`）。系统提示词的增长不计入压缩触发条件，模型窗口较小的服务应同步下调。没有启用开关：调用 `POST /threads/{sid}/context` 即对该会话生效，未注入的会话行为不变 |
| `AGENT_TURN_STOP_ENABLED` | `true` | | 单轮停止总开关（`POST /threads/{sid}/stop`，docs/turn-stop-design.md）：false = 端点 503、属主不轮询，行为回退「只能断流」 |
| `AGENT_STAGE_PROGRESS_ENABLED` | `true` | 是否启用工具执行阶段进度播报（`<stage>`/`<summary>` 与兜底阶段时间线）；设为 `false` 可彻底回退实时流、历史回放与记忆归档 |
| `AGENT_TURN_STOP_POLL_MS` | `1000` | | 属主副本停止派发轮询周期（ms，下限 100）：所有活跃 turn 共用一次 `turn_stop` 查询，成本与并发 turn 数解耦 |
| `AGENT_TURN_STOP_GRACE_MS` | `15000` | | 协作式停止告警阈值（ms）：超时仍无终态只打 WARN（通常是阻塞中的工具调用，SDK 检查点在步骤之间），不做破坏性收尾 |
| `AGENT_TURN_SYSTEM_PROMPT_ENABLED` | `false` | | 每轮 systemPrompt 请求字段总开关（TurnSystemPromptMiddleware，order=2）；false 时 `/threads/chat` 忽略 body.systemPrompt（仅 WARN）。application.yml 侧键为 `agent.turn.system-prompt-enabled`（本键仅 @Value 直读 env，yml 未透出） |
| `AGENT_MEMORY_ENABLED` | `true` | | 记忆总开关：`false` = 完全关闭记忆——不注册 `memory_*` 工具 + 不执行 flush/整合（`disableMemoryHooks` + `disableMemoryTools`）；沙箱不再注入/回写记忆文件（技能回写不受影响） |
| `AGENT_PROTOCOL_ENABLED` | `false` | | Agent Protocol（远程子 agent 服务端）总开关：true 时注册 `/tasks*` 端点 + 认证 filter + TaskRepository agent_fs bean override；false 存量零影响（/tasks 404）。设计见 docs/design/travel-fulfillment-agent-protocol-design.md |
| `AGENT_PROTOCOL_AUTH_TOKEN` | — | ✓（协议启用时） | 服务间认证 token（Header `X-Agent-Protocol-Token`）：`AGENT_PROTOCOL_ENABLED=true` 时**必填**，缺失启动即失败（fail-fast）；无/错 token 一律 401（AgentProtocolAuthFilter）。敏感值经平台 Secret 路由，不落 ConfigMap |
| `AGENT_PROTOCOL_TASK_STORE` | 空 | | TaskRecord 本地 FS 退化路径（§7）：agent_fs bean override 生效时不使用；**禁止指向 `/config`**（PVC subPath 只读）。同值双落点：`agent.agent-protocol.task-store` 与 SDK `agentscope.agent-protocol.task-store-path` |
| `AGENT_PROTOCOL_TASK_RETENTION_DAYS` | `7` | | 终态 TaskRecord 保留天数（SessionCleanupService 每日扫描；SDK 2.0.3 无删除 API，当前扫描计数留痕、物理清理待 SDK 提供 delete） |
| `AGENT_PROTOCOL_HITL_ENABLED` | `true` | | SDK 扩展 `agentscope.agent-protocol.hitl-enabled`：关闭即 resume 抛 "HITL is disabled"（远程确认链路断裂），member 服务端固定开启；SDK 原始默认 false |
| `AGENT_PROTOCOL_STREAMING_ENABLED` | `true` | | SDK 扩展 `agentscope.agent-protocol.streaming-enabled`：关闭即 `/tasks/{id}/events` SSE 抛 "streaming is disabled"（lead 侧 remoteStreaming 无法消费），member 服务端固定开启；SDK 原始默认 false |
| `AGENT_REMOTE_CONFIRM_TTL_HOURS` | `24` | | 远程确认挂起独立 TTL 小时数（lead 端 RemoteConfirmBridge 用，confirm_context 远程行超时自动 DENY + 审计）；member 侧仅透出 |
| `AGENT_REMOTE_POLL_SECONDS` | `5` | | 远程任务快照轮询周期秒（lead 端 Bridge 唯一确认源 `GET /tasks/{id}`，F15）；member 侧仅透出 |
| `AGENT_REMOTE_HEADERS_JSON` | 空 | | lead 端远程子 agent 声明 headers JSON（注入 `X-Agent-Protocol-Token` 等，值走 env 不进包）；member 侧不消费。敏感键，平台路由进 `{name}-env-secret` |
| `AGENT_REMOTE_SPAWN_SYNC_WAIT` | `true` | | 远程 spawn 强制同步等待（lead 端，设计 §16 实测）：注入 SDK `force_sync` 属性让 spawn 阻塞等子任务完成、结果确定性回流（SDK 远程 spawn 恒异步受理，收割靠模型自觉不可靠）。仅作用于纯 spawn 轮次；无远程声明的服务无消费方、无副作用 |
| `AGENT_REMOTE_SPAWN_SYNC_WAIT_SECONDS` | `120` | | 强制同步等待秒数（配合上一键），超时后按 SDK 既有升格语义转后台 |
| `AGENT_PROTOCOL_EVENT_BUS` | `redis` | | 协议事件总线实现（多副本设计 §18.3）：`redis` = ProtocolRedisEventBus（Redis Streams，`proto:task:{id}:*` 键族经 `agent.redis.prefix` 隔离；显式 seq 发号 + done 标记收流，`/tasks/{id}/events` 跨副本可订阅/跨重启可重放）；`memory` = SDK 内置内存实现（v1.4 行为）。Redis 缺失/异常 fail-soft 降级内存，不劣化 |
| `AGENT_A2A_JOB_ENABLED` | `false` | | A2A 幂等 Job（member `/a2a/jobs`，Issue #69）总开关：true 时 `AGENT_A2A_JOB_TOKEN` 必填（缺失启动即失败）+ Redis 启动自检（硬依赖，连不上拒绝启动）；false 存量零影响（端点与 filter 均不装配） |
| `AGENT_A2A_JOB_TOKEN` | — | ✓（Job 启用时） | /a2a/jobs 入口认证 token（Header `Agent-A2A-Job-Token`）：无/错一律 401。敏感值经平台 Secret 路由；**与 /tasks 协议 token 分属两个信任域，不复用** |
| `AGENT_A2A_JOB_SEND_TIMEOUT_SECONDS` | `300` | | loopback message/send blocking 发送超时秒；租期 = 2×该值+60s（认领残留的接管窗口） |
| `AGENT_A2A_JOB_RETENTION_HOURS` | `24` | | 完成态幂等映射保留小时（Redis TTL）；窗口外同键重试 = 新任务（标准幂等窗口语义） |
| `AGENT_A2A_JOB_MAX_CONCURRENT` | `32` | | 并发准入（Semaphore tryAcquire(0)）：loopback 自环每 Job 占 2 Tomcat 线程，防自环死锁（Issue §2.5）；饱和返回 503 + Retry-After |
| `AGENT_BROWSER_ENABLED` | `false` | | 浏览器人工接管总开关：true 时装配控制权锁/闸门/接管端点/VNC WS 代理与 `request_browser_takeover` 工具；false 时零装配、端点 404 |
| `AGENT_BROWSER_TAKEOVER_TTL_MINUTES` | `60` | | 人工接管控制权锁 TTL（Redis key `brw:ctrl:{sid}`，经 `AGENT_REDIS_PREFIX` 前缀），过期即回落 AGENT；接管期间该锁同时作为沙箱续期保留信号 |
| `AGENT_BROWSER_VIEW_PORT` | `6080` | | 沙箱内实时画面端口（websockify） |
| `AGENT_BROWSER_VIEW_PATH` | `/websockify` | | 沙箱内实时画面 WS 路径（VNC 代理上游 `ws://{沙箱端点}{view-path}`） |
| `AGENT_BROWSER_VNC_TICKET_TTL_SECONDS` | `60` | | 一次性 VNC WS ticket 有效期（Redis key `brw:vnc:{ticket}`，握手 GETDEL 消费即销毁） |
| `AGENT_BROWSER_ALLOWED_ORIGIN_PATTERNS` | 空 | | VNC WS 握手 Origin 白名单（逗号分隔，Spring `OriginPattern` 语法）；空 = 同源放行。禁止无主机约束通配符（如 `*`、`https://*`、`https://*.*`）；TLS 入口终止或演示前端经代理跨源时必须显式配置 |
| `AGENT_BROWSER_TRUSTED_PROXY_CIDRS` | 空 | | VNC WS 同源判定的可信代理网段（逗号分隔 CIDR）；仅 TCP 对端命中时才采信 `X-Forwarded-Proto/Host/Port` 改写比对基准（#879 防伪造加固），为空一律按原始请求比对；不替代白名单（注册层 `OriginHandshakeInterceptor` 只看原始请求） |
| `AGENT_AGUI_*` / `AGENT_DEBUG_AGUI_ENABLED` | 见左 | | AG-UI 协议面（`/agui/runs` + 续传端点，`@ConditionalOnProperty` 装配）：`AGENT_AGUI_ENABLED`=`true`（默认开启）总开关 / `AGENT_DEBUG_AGUI_ENABLED`=`false`（`/debug-agui` 调试页独立开关，与协议面解耦） / `AGENT_AGUI_EMIT_TOKEN_USAGE`=`true` / `AGENT_AGUI_EMIT_TOOL_CALL_ARGS`=`true` / `AGENT_AGUI_ENABLE_REASONING`=`true` / `AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE`=`false`（application.yml `agent.agui` 段） |
| `AGENT_GUARD_LOOP_*` | 见左（15 键） | | 循环输出熔断守卫（ModelOutputLoopGuardMiddleware + ToolCallLoopGuardMiddleware，guard/ 包，docs/model-reliability-guard-design.md）：`AGENT_GUARD_LOOP_ENABLED`=`true` / `MODE`=`enforce`（shadow\|enforce）/ `WINDOW_CHARS`=`2048` / `CHECK_INTERVAL_CHARS`=`24` / `MIN_WINDOW_CHARS`=`128` / `MIN_SUBSTRING_LEN`=`16` / `MAX_SUBSTRING_LEN`=`128` / `SUBSTRING_REPEAT_THRESHOLD`=`3` / `SENTENCE_REPEAT_THRESHOLD`=`5` / `MAX_REPETITION_RETRIES`=`1` / `TOOL_SAME_ARGS_CONSECUTIVE_LIMIT`=`3` / `TOOL_SAME_ARGS_TOTAL_LIMIT`=`4` / `TOOL_CONSECUTIVE_ERROR_LIMIT`=`3` / `MAX_TOOL_LOOP_INTERVENTIONS`=`2` / `EXEMPT_TOOLS`=`browser_snapshot,*_status,get_*_status`（application.yml `agent.guard.loop` 段 / GuardConfig @DefaultValue） |
| `AGENT_GUARD_MISSING_TOOL_*` | 见左（13 键） | | 漏调工具裁判守卫（MissingToolCallGuardMiddleware + `JevMissingToolJudgeClient` 直调 SiliconFlow `/v1/systemone`，已移除 OpenAI LLM provider；结果持久化至 `guard_judge_log`，详见 [../docs/design/jev-missing-tool-guard-261211.md](../docs/design/jev-missing-tool-guard-261211.md)）：`AGENT_GUARD_MISSING_TOOL_ENABLED`=`false`（默认关）/ `MODE`=`shadow`（shadow\|enforce）/ `ENDPOINT`=`https://api.siliconflow.cn/v1/systemone` / `API_KEY`=空 / `MODEL_ID`=`Kev-4b` / `TIMEOUT_MS`=`5000` / `MIN_CONFIDENCE`=`0.75` / `CLARIFY_SUPPRESS_THRESHOLD`=`0.65` / `CHOICE_MIN_CONFIDENCE`=`0.30` / `MAX_NUDGES`=`2` / `JUDGE_ALL`=`false` / `SHORT_REPLY_MAX_CHARS`=`400` / `MAX_CONCURRENT_JUDGES`=`16`（application.yml `agent.guard.missing-tool` 段；清理保留期 `AGENT_CLEANUP_GUARD_JUDGE_LOG_RETENTION_DAYS`=`14`） |
| `AGENT_COMPACTION_SOFT_CAP_TOKENS` | `240000` | | 自适应压缩 L3 软上限（L3 = min(0.72×可用预算, 本值)；AdaptiveCompactionMiddleware 按会话模型窗口动态推导 L2/L3 阈值，详见 [../docs/implementation/adaptive-compaction-optimization.md](../docs/implementation/adaptive-compaction-optimization.md)） |
| `AGENT_COMPACTION_MODEL_ID` | 空 | | 压缩摘要模型 id（空 = 回落主模型）；配合 `AGENT_COMPACTION_SUMMARY_PROMPT`（空 = SDK 默认摘要 prompt） |
| `AGENT_TOOL_EVICTION_ENABLED` / `_MAX_CHARS` / `_PREVIEW_CHARS` | `true` / `80000` / `2000` | | 大工具结果卸载开关/卸载阈值（字符）/卸载后保留预览长度（application.yml `agent.tool-eviction-*`） |
| `AGENT_PLAN_MODE_ENABLED` | `true` | | Plan Mode 开关（HarnessAgentFactory `enablePlanMode`） |
| `AGENT_SKILL_MANAGE_ENABLED` | `true` | | skill_manage 工具启用开关（`harness.skillManageEnabled()` → `enableSkillManageTool`） |
| `AGENT_WEB_SEARCH_ENABLED` | `false` | | 内置 `web_search` 工具启用开关（默认关闭；`false` 时从运行期 Toolkit 移除 `web_search`，保留 `web_fetch`） |
| `AGENT_MCP_HEALTH_INTERVAL_SECONDS` | `30` | | MCP 连接看门狗探测周期秒（McpConnectionWatchdog）：listTools 短超时探活共享缓存句柄，失联对句柄原地换芯（build+握手成功才 swap，存量会话免重注册自愈，issue #348）；缓存无句柄 compensate 补建；≤0 关闭；OAF reload 进行中让位 |
| `AGENT_MCP_HEALTH_TIMEOUT_SECONDS` | `5` | | 单次 listTools 探活超时秒 |
| `AGENT_MEMORY_PROVIDER` | `local` | | 记忆后端提供方：`local`（本地/MySQL）\| `openviking`（OpenViking 语义记忆） |
| `OPENVIKING_URL` | 空 | | OpenViking 服务地址（`AGENT_MEMORY_PROVIDER=openviking` 时配置） |
| `OPENVIKING_ACCOUNT` | 空 | | OpenViking 租户/账号名 |
| `OVK_ADMIN_KEY` | 空 | | OpenViking 管理员密钥（敏感键，走 Secret） |
| `OVK_USER_SEED` | 空 | | OpenViking 用户 ID 派生种子 |
| `OVK_SESSION_COMMIT` | `false` | | 是否异步归档会话消息到 OpenViking（与 `AGENT_MEMORY_ENABLED` 双开关门控） |
| `OVK_MCP_SHARED_CONTEXT` | `false` | | 是否装配合成 `openviking` MCP 共享上下文工具 |
| `OVK_SEARCH_TIMEOUT_MS` | `2000` | | OpenViking 检索超时（毫秒） |
| `OVK_INJECT_CACHE_TTL_SECONDS` | `300` | | OpenViking 检索结果注入缓存 TTL（秒） |
| `MANAGEMENT_SERVER_PORT` | `9091` | | Spring Boot Actuator 独立管理端口（暴露 `health,metrics,prometheus`） |

> **`LLM_*` 的语义 = 系统模型（会话模型切换，2026-09-24；默认模型可配置，2026-10-22）**：`LLM_*` 是**系统模型**——
> 未显式选择模型且未配置默认对话模型时的会话模型，同时固定用于**会话标题生成**与**记忆 flush/整合、上下文压缩**
> （后两者直调 model.stream 不经 onModelCall 链，不受会话切换/默认模型影响）。
> 托管模型存 `model_config` 表（`/models` REST CRUD，debug 页「Models」模块可管理），会话经 `model` 字段按会话选择，
> 仅影响该会话的对话调用。`model_config.is_default=1` 的托管模型是全局**默认对话模型**
> （`PUT /models/{id}/default`，id=system 回落系统模型）——未绑定模型的会话经 `SessionModelMiddleware`
> 实时读库路由（多副本立即生效，读库失败 fail-soft 回落系统模型）；详见
> [docs/session-model-switch-design.md](docs/session-model-switch-design.md) §8.1。
> **HTTP 传输口径（2026-10-11，issue #114）**：LLM 专用 HttpClient 固定 **HTTP/1.1**（`ChatModelFactory.buildHttpClient`，
> 系统模型/托管模型/标题生成全部装配的单一收口）——JDK 默认 HTTP_2 协商对 http:// 明文端点会发 `Upgrade: h2c` 升级头，
> 不处理 h2c 的 OpenAI 兼容网关把请求体判非法（实测 400「请求体不是合法 JSON」）；https 端点走 ALPN 不受影响。
> **模型备用切换（2026-09-28；运行期可配 2026-10-22）**：主模型重试耗尽（429/5xx/超时/网络）后
> 首个信号失败即切换备用。来源优先级 **DB `model_config.is_fallback`（`PUT /models/{id}/fallback`）>
> `LLM_FALLBACK_MODEL_ID`**；`PUT /models/system/fallback` 清除 DB 覆盖（回落 env）。
> 主模型/备用模型统一由 `SessionModelMiddleware` + `FallbackModelWrapper` 每次调用动态解析包裹，
> **无需 `/admin/reload`**，多副本实时生效；agent 构建期不再使用 SDK 原生 `.fallbackModel()`
> （避免双重包裹）。详见 [docs/model-fallback-design.md](docs/model-fallback-design.md)。
> **采样参数方言（2026-09-27）**：思考开关/推理强度的下发位置由 `provider` 方言决定（`openai` 顶层 effort；
> `vllm`/`sglang` 合并走 `chat_template_kwargs`；`glm` 走 `thinking.type`+顶层；`deepseek` 不下发），
> NULL/空 = 不下发；详见 [docs/model-params-design.md](docs/model-params-design.md)。
> **debug 页会话模型 picker（2026-09-27）**：调试页 header（User 右侧）新增模型下拉框，与「Models」管理面配套——
> 管理面管模型、picker 切模型。Channel 模式随 `POST /threads/chat` 的 `model` 字段下发；
> **A2A 模式无 `model` 入参**（`ChatRequest.model` 仅存在于 `/threads/chat`），改为发送前 `PATCH /threads/{sid}`
> 落 `session_user.model`，由 `SessionModelMiddleware` 实时查库路由。切换会话按 `GET /threads` 的 `model` 回显，
> 新建会话回落 system，绑定模型被删除后同样回落；PATCH 失败（如 `model_disabled`）toast 报错并回滚下拉框。
> 见 [docs/session-model-switch-design.md](docs/session-model-switch-design.md) §9 C / §14。
> **debug 页消息按到达顺序分段渲染（2026-09-29）**：回复内段落（思考块/文本气泡/工具组/卡片）一律按事件
> 到达顺序排列，连续同类段落合并——模型的开场白留在它那批工具步骤上方，不再整体置底。
> 实现要点：`chat.js` 以 `tailTextEl`/`tailTools` 维护段落尾指针（思考/文本/工具互为失效点，光标随段终结移除），
> 工具行经 `tc.group` 记归属组（结果/摘要晚于下一段文本时仍写回正确的组）；
> 历史回放依据 `GET /threads/{sid}/history` assistant 消息的 `blocks` 有序数组（`StateDataParser.extractOrderedBlocks`，
> 只增不改字段，旧数据无 blocks 时退回「工具组在上、文本在下」旧布局）。见 [docs/api.md](docs/api.md) blocks 字段说明。
> **debug 页远程子 agent 调用面板 + 转发事件收尾 guard（2026-09-30）**：远程委派（Agent Protocol `agent_spawn`
> → 远端 `/tasks`）全过程可视化 + 三处收尾缺陷修复——
> ① **SSE 词表带来源标注**：`AgentEventSseSerializer` 对 SDK `tagRemoteForwardedEvent` 打标的转发事件输出
> `source`（`{parentSessionId}/{agentId}`）与 `taskId`/`parentSessionId` 元数据，并新增 `subagent_exposed`
> snake_case 帧（SubagentExposedEvent 四字段）；lead 自身事件 source 恒为 null，`isRemoteForwarded()` 为唯一判据。
> ② **AGENT_END 收尾 guard**（ChatStream/Confirm/AgentRuntimeService.forwardEvent 三处）：远端转发的 AGENT_END
> 是 spawn 调用进行中的「子任务终点」，此前被当作 turn 终点提前释放租约并 closeSession——SSE 在 spawn 结果返回前
> 截断（2026-09-30 order-fulfillment demo 实测，序 223 帧后全失）；guard 后 lead 自身 AGENT_END 才收尾，整流完整。
> ③ **前端远程调用面板**（`chat.js` + components.css `.remote-call`）：`agent_spawn` 工具行开始即开面板（🛰 + agent 名
> + 状态徽章 调用中/子任务运行中/已完成 + 任务文本），带 source 的转发事件按 `activeRemotePanel` 路由进面板嵌套渲染
> （复用 reply 渲染助手的 duck-type view），远端工具的 `tool_call_summary`/`tool_result_preview` 合成帧无 source、
> 按 `remoteToolOwner[tcId]` 归属路由；转发的 AGENT_START/AGENT_END 不触碰主回复生命周期（否则撕裂气泡/提前 Stop）。
> spawn 结果预览解析（`ToolSummaryGenerator.spawnResultPreview`）：JSON 字符串字面量解包后按行取
> agent_id/status/task_id/reply →「<agent> 返回：<首行>」/「已受理后台任务 …」/终态文案。
> **注意 A2A 模式（默认）走 JSON-RPC `message/stream` 标准帧，无子 agent 事件**——完整事件流在 Channel 模式
> （`/threads/chat` 平台词表）。演示截图见 demo/order-fulfillment/docs/img/06~09。

---

## 服务端点

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/` | 服务信息 + 协议声明 |
| GET | `/metadata` | 完整 Agent 元数据（skills 对象数组，?includeDetails=true 含 tools/subAgents/model） |
| GET | `/health` | 健康检查 |
| GET | `/.well-known/agent-card.json` | Agent Card |
| GET | `/skills` | 技能列表（动态：frontmatter 声明 ∪ /config/skills 目录事实，冲突以目录为准；字段含 dynamic/declaredButMissing 标记）。可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212） |
| GET | `/skills/available` | 可用技能摘要（name+description+displayName，供 /Skill 提示；displayName 取 SKILL.md frontmatter 中文显示名，缺省空串）。**按用户合并 L4**：`X-User-Id`（网关注入）或 `?userId=` 时并集该用户个人技能（同名以 L4 的 description/displayName 为准），无则仅全局目录。可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212） |
| GET | `/skills/parse-refs` | 解析消息中的 /Skill 引用（`?message=`；同样按 `X-User-Id`/`?userId=` 合并 L4 校验）。可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212） |
| GET | `/skills/users` | **当前用户**（`X-User-Id` 头，缺失 400 `missing_user_id` / 非法 400 `invalid_user_id`）的个人技能列表：每项含 `description`（SKILL.md frontmatter）、`enabled`（启停状态）、`updatedAt`（该技能最晚 KV 写入时间，即更新时间）、`hasPackageBaseline`（删除后回落该包内技能）、`adminOverride`（带管理面写入栅栏）；另含 `tombstones`（已删除但标记仍在的技能）；枚举/标记读取失败 500，不降级为空 |
| GET | `/skills/users/{name}` | 技能文件内容（?file= 相对路径，默认 SKILL.md；L4 优先，无覆盖回落包内基线，source=user/package；`files`/`version`/`hasUserOverride` 与 source 同源，`userOverrideExists` 表示该用户另有个人覆盖） |
| GET | `/skills/users/{name}/download` | 下载该技能整目录为 zip（`{name}.zip`，Content-Disposition filename* 支持中文；有 L4 覆盖导 L4，否则回落包内基线；两侧都无 → 404） |
| PUT | `/skills/users/{name}` | 新建/覆盖当前用户 SKILL.md（个人覆盖；单文件 ≤1MB）。**生效范围分档（务必看）**：非沙箱档（SANDBOX_ENABLED=false）下轮会话生效；沙箱档写 agent_fs KV 并由「会话开始物化 L4」在该用户下一个 turn 投影进容器 `/workspace/skills` 生效。写入同时置写侧栅栏 `/{name}/.admin-override`：同代容器内旧副本在下次 call 结束时**不会**把该 KV 写入改回容器版本；代价是该技能在容器内用 skill_manage 的后续修改也不再回写落库（删除该技能可清除栅栏）。重新写入/下发自动清除禁用标记（恢复启用） |
| PUT | `/skills/users/{name}/toggle` | **启停个人技能**（仅对有 L4 个人覆盖的技能可用，无覆盖 → 404）：禁用写 `/{name}/.disabled` 元数据标记，启用清除之；返回 `{userId, name, enabled, message}`。禁用后该技能对外不可用：`/skills/available`、`/Skill` 合并视图排除（连同包内同名基线）、沙箱物化与回写跳过；**模型侧 SDK 自动技能清单**（`<available_skills>`）与 `load_skill_through_path` 亦排除——`SkillDisabledFilterMiddleware` 把 L2 包内 + L4 个人禁用名以 per-call `SkillFilter` overlay 注入 RuntimeContext（SDK `effectiveFilter = builderFilter.overlay(ctx.filter)`） |
| POST | `/skills/users/upload` | **zip 上传个人技能**（multipart `file`，≤10MB；文本单文件 ≤1MB、单技能总大小 ≤20MB（含资源文件）、文件数 ≤200；图片等资源文件不参与单文件上限）：解压→定位 SKILL.md（支持扁平或**多层包裹目录**，用户常对整个文件夹压缩；条目名 UTF-8 失败自动回退 GBK，兼容 Windows 中文文件名）→技能名取 frontmatter `name`（回落包裹目录名/文件名）→同名**覆盖**（全量替换 + 失败回滚）；文本编码 **UTF-8 优先、GBK 自动转码**（SKILL.md/脚本 ANSI 保存可直接上传）；真正的二进制（图片等）**跳过并列入响应 `skipped`**（KV 只存字符串；UTF-8/GBK 都解不出才 400 拒绝）；**与包内公共技能重名的新建上传 409 `name_conflicts_with_package`**（改名后重传；已有同名 L4 覆盖时按更新放行）；响应 `{name, action, files, skipped, version}`；同样置写侧栅栏 |
| POST | `/skills/users/validate` | **Skill 安装包预校验**（multipart `file`，≤10MB；只读）：与 upload 共用同一解析/扫描实现（解压、定位 SKILL.md、命名、包内重名、逐文件规则），不写 agent_fs；**校验结论路径恒 200** + `valid/errors`（`errors[{code,path,message,fix}]` 给出失败原因与改法），空文件、身份非法仍 400，内部异常 500；`warnings[]` 为可安装提示，`files[]` 标注 `ok/skipped/ignored/invalid`；`action=updated` 表示将覆盖已有个人技能 |
| DELETE | `/skills/users/{name}` | 删除当前用户个人覆盖（全部文件，写 KV 删除标记 `/{name}/.deleted` 防回写复活，并清除写侧栅栏；响应带 `tombstone`=标记名+清除方式）→ 有包内同名技能则回落基线，否则该技能消失。**标记无 TTL**：该用户此后在同代（及后续）容器内用 skill_manage 重建同名技能不会被回写落库，需管理面重新写入或从包内下发才清除标记。沙箱档下删除作用于 KV + tombstone：会话开始物化时不再写回容器，但容器内旧副本在容器换代前仍可能对该用户可见 |
| POST | `/skills/users/{name}/sync-from-package` | 把包内同名技能以包内清单为准**全量替换**为当前用户个人版本（含 scripts/ 等资源；差集清理多余旧文件、失败回滚）；文本 UTF-8/GBK 自动转码，非文本文件显式跳过并列入响应 `skipped`；同样置写侧栅栏 `/{name}/.admin-override` |
| GET | `/debug/user-skills` | **全量用户索引**（运维/调试用途，仅此入口；与 `UserSkillService.listUsers` 同源；触顶截断带 `truncated=true`；索引查询失败 500） |
| GET | `/debug/monitor/overview` | **运营监控概览**（跨用户汇总，供 Monitor 页指标卡）：`total_users`/`total_sessions`/`new_sessions`/**`total_turns`**（`session_message` 中 `role='USER'` 条数，一条 USER 消息 = 一轮）/`total_answers`/`total_messages`/`tool_calls`，另含异常会话 `sessions_with_error`（工具失败）、`sessions_pending_confirm`（HITL 待确认）与并集 `sessions_with_problem`。**范围口径**：可选 `userId`/`from`/`to`，未填 = 全部用户 / 全部时间——会话类按 `session_user.updated_at`（`new_sessions` 按 `created_at`）、消息类按 `session_message.created_at`、工具调用按 `tool_audit_log.created_at` 截断；`sessions_pending_confirm` 是实时状态不做时间截断、仅按 `userId` 限定。会话用户维度取 `session_user`，消息/工具按 slot 双形态归属用户，异常判定见下；归档关闭时消息类指标为 0（归档 role 存 `MsgRole` 枚举名大写） |
| GET | `/debug/monitor/tools` | **运营监控工具调用统计**：每工具聚合（`calls` = `tool_audit_log` 的 `TOOL_CALL_START` 行数、`errors` = 同工具 `TOOL_RESULT_END` 的 `result_state='error'` 行数、`last_call`）+ 最近调用明细（`recent`，`limit` 默认 50，钳制 [1, 200]）。可选 `userId`/`from`/`to`（未填 = 全部）按 `session_id` slot 双形态与 `created_at` 过滤；结果行状态匹配限定同会话且 START 之后最早 END（供应商短 id 复用不串扰） |
| GET | `/debug/monitor/sessions` | **运营监控会话列表**（跨全部用户，可按 `userId` 精确 / `keyword`（标题或会话 id）/ `from`+`to` 时间范围 / `onlyProblem=true`（仅工具失败或 HITL 待确认）/ `limit`(≤500)+`offset` 过滤）：`session_user` 驱动 + `agent_state` 双形态 slot 关联取活跃时间，附 `turn_count`（轮次数 = `role='USER'` 消息数）、`message_count` 与问题标记 `error_count`/`has_error`/`pending_confirm`（工具失败判据 = `session_message` 中 `tool_result` 终态 error/denied/interrupted；待确认判据 = `confirm_context` 未消费且未过期，TTL 分档同 `ConfirmContextStore`）；归档聚合按 session_id **slot 双形态**（前缀=Channel 形态业务会话、后缀=规范形态业务会话）归属到 `session_user` 已登记会话，非登记键（网关键/已清理）跳过，避免「概览有、列表无」幽灵计数；`onlyProblem` 时扫描上限 2000 后内存过滤分页。调试页 Monitor 面板数据源，选中会话经 `GET /threads/{sid}/history` 回放问答（回放消息按轮带 `trace_id`——归档时首个非空盖戳，供 Monitor 展示 trace 入口） |
| GET | `/debug/monitor/qa-export` | **运营监控问答 CSV 导出**（供用户分析）：可选 `userId`/`from`/`to`/`keyword`；以归档轨 USER 消息切轮，合并该轮全部 ASSISTANT 正文为回答，时间窗只约束提问时间（回答晚于 `to` 一并导出），`keyword` 轮级匹配提问或回答；`from`/`to` 按展示时区解析后转 UTC 比较（与其余 monitor 端点同口径，见 `TimeDisplay`；无法解析的 `to` 忽略上界）。返回 `text/csv`（UTF-8 BOM + RFC4180），列见 docs/api.md；单次上限 5000 轮 + 扫描行上限 20 万，触顶响应头 `X-Export-Truncated:true` / `X-Export-Turns`；DB 不可用 500 JSON |
| GET | `/debug/monitor/messages` | **运营监控正文检索**（跨全部用户检索 `session_message` 归档轨 USER/ASSISTANT 消息正文，供 Monitor 页按内容定位会话）：`keyword`（正文包含判定，命中用户提问或助手回答）/ `userId` / `from`+`to` / `limit`(≤500)+`offset`；带关键词时扫描窗口封顶 1000 行（超出 `scan_capped=true` 提示缩小时间范围），无关键词按 id 倒序分页；每条返回 `session_id`/`role`/`created_at`/`content`（命中 ±60 字片段）/`content_truncated`/`trace_id` |
| GET | `/debug/api/monitor/guard`（兼容 `/debug/monitor/guard`） | **漏调工具守卫观测台**（直查 `guard_judge_log`）：可选 `from`/`to`（默认近 7 天、最大跨度钳制 30 天并回传 `window_clamped`）、`model`/`mode`/`verdict`/`sessionId`/`userId`/`beforeId`/`limit`（`[1,100]` 默认 50）/`includeSummary`（默认 true）/`includeRequest`（默认 false）。汇总与 `by_model` 走覆盖索引（`idx_created_cover`/`idx_model_created_cover`）+ 4 档延迟分桶，明细走 keyset 分页（`id < beforeId ORDER BY id DESC`） |

> 个人技能管理面用户身份一律取网关注入的 `X-User-Id` 头（不再走 URL 路径 userId）；跨用户越权由网关层负责。名称恰为 `content`/`toggle` 的窄边界见 `UserSkillController` 类注释。
| GET | `/mcp` | MCP 服务器列表 |
| GET | `/tools` | 工具列表（默认仅 MCP 段，`?includeInternal=true` 展开 internal 自定义段 + sdkInternal SDK 内置段，issue #39 口径）。会话级工具查询（session-tool-list-design §5）：MCP 条目补 `fullName`（`mcp__{server}__{tool}`，可传入 chat/A2A `tools` 字段的全名别名）与 `sessionControllable=true`（internal 段同为 true；sdkInternal 段恒 false——内置不受会话级 tools 控制，关闭走包级 deniedTools）；顶层 `sessionTools` 汇总可传清单（MCP 可控集 ∪ 自定义集，与 ToolFilterMiddleware 收敛同源 SessionToolScopeService——查询即所得）；可选 `?tools=`（逗号分隔，裸名/全名均可）：白名单预览只裁剪 MCP+自定义段，SDK 内置段不变，缺省/空=不过滤；直返工具条目补 `directReturn=true` |
| POST | `/admin/reload?scope=auto\|mcp\|agent` | **OAF 配置动态 reload**（[docs/oaf-dynamic-reload-plan.md](docs/oaf-dynamic-reload-plan.md)）：auto=指纹比对自动分流（仅 MCP 配置变→原地 reload；AGENTS.md 变→整包重建 HarnessAgent）；mcp=仅 MCP 原地 reload（重解析 frontmatter，声明增删即时生效）；agent=强制整包重建。失败保持旧配置服务（500 + 结构化错误），生效语义=下一轮对话，进行中 turn 不打断 |
| GET | `/admin/reload` | reload 只读状态：当前已注册 MCP server（connected/tool_count） |
| GET | `/debug` | 调试页面（静态资源） |
| GET | `/debug-agui` | AG-UI 调试页面（`DebugAguiController` 受 `AGENT_DEBUG_AGUI_ENABLED=true` 独立控制，**默认关闭**，302 → `/debug-agui/` 并识别 `X-Forwarded-Prefix`）：CopilotKit v2 真实客户端经 `/agui/runs` 对话，含事件流 / 一键对等验证 / 多 Agent 页签 |
| GET | `/monitor` | **运营监控独立页**（从调试页独立出来的只读页面，仅挂载 Monitor 模块，不暴露 Chat/Config/Database 等调试功能；`/monitor/` 入口由 MonitorPageController 托管，静态资源复用 `/debug` 的样式与 vendor） |
| GET | `/system-prompt` | 系统提示词 |
| GET | `/threads` | Thread 列表（含 `title`、`model`=会话绑定模型与 `protocol`=`native`\|`agui` 会话协议标识） |
| GET | `/threads/{sid}/history` | 历史消息 + pendingConfirm（含文件下载卡片补齐；顶层 `files[]` 与 SSE `file_ready` 同构：`type/file_id/file_name/mime_type/size/download_url` + 挂载键 `reply_id`，`download_url` 同口径带 `X-Forwarded-Prefix`；用户上传卡片另带 `origin=upload`）；归档开启时为双源合并视图（压缩前历史 + `role=compaction` 分隔条），参数 includeArchived/limit/beforeId，响应附 hasMore/nextBeforeId；顶层 `context[]` 为与 `messages` 平级的已注入会话上下文（控制台展示用，见下「会话上下文注入」） |
| GET | `/threads/{sid}/llm-calls` | LLM 调用记录（记录键 = 规范 sid，由 `SessionKeyResolver` 从 RuntimeContext 反查——Channel 链路的 ctx.sessionId 是全进程共享的网关 gw-hash，见 issue #44） |
| POST | `/threads/{sid}/context` | **会话上下文注入**（[../docs/design/session-context-injection-design-261125.md](../docs/design/session-context-injection-design-261125.md)）：body `{key, title?, content}`，按资料名 `key` 覆盖（新建 201 / 覆盖 200）；**不调用模型**，对下一轮生效——每轮组装系统提示词时追加，不进 AgentState，因此不被上下文压缩、不进记忆 flush 与 OpenViking 会话归档；全新会话由首次注入认领，注入刷新会话的保留时钟（视为会话活跃）；他人会话 404、单会话条目超限（默认 50 条）413 `context_entry_limit_exceeded`、会话合计超限 413 `context_budget_exceeded`、存储不可用 503 `storage_unavailable`；`title` 必须单行 |
| GET | `/threads/{sid}/context` | 列出会话已注入的上下文（默认不带正文，`?includeContent=true` 附带）；他人会话 404，归属读取失败 503 不放行 |
| DELETE | `/threads/{sid}/context/{key}` | 移除指定资料名的上下文（未知 key 404 `context_not_found`）；归属在事务内持锁裁决 |
| GET | `/threads/{sid}/subscribe` | SSE 断连续传：`afterSeq` 回放 + 按需拉取实时追赶（`Flux.generate`），支持 `replyId`（turn 信封 id）过滤；终态补 `done`、被抢占补 `interrupted`；排队 turn 由 `turn_intent` 暴露 turn id；索引丢失时单次重建 ZSET |
| GET | `/threads/{sid}/status` | Turn 状态：`working` / `waiting_confirm` / `completed`（AGENT_END / error / cancelled）/ `interrupted` / `idle` / `failed`（排队超时或建立失败，附 `error`）；排队中返回意图行的 `reply_id`，使刷新可续传 |
| POST | `/threads/{sid}/stop` | **单轮停止**（协作式中断，[docs/turn-stop-design.md](docs/turn-stop-design.md)）：写 `turn_stop`（reply_id 栅栏）→ 属主副本 1s 轮询 → `agent.interrupt(effectiveUserId, effectiveSessionId)`；202 已受理 / 404 无运行中 turn / 409 HITL 挂起或尚无事件（retryable）/ 503 关闭或存储不可用。终态帧 `cancelled`（排在 AGENT_END 前），history 标注 `stopped`；不撤销工具副作用、不强杀阻塞中的工具 |
| PATCH | `/threads/{sid}` | 更新会话：`title` 重命名 + `model` 会话模型切换（""/system=回默认；未知/禁用 400） |
| POST | `/threads/chat` | 无状态单次流 SSE 对话（唯一对话入口，{message?, userId?, sessionId?, fileIds?, model?, skills?, tools?, presetTurn?, systemPrompt?}；不传 sessionId 自动生成 UUID 并首发 `session_created`；Turn 租约排队 waiting 帧；model 传值即绑定本会话并本 turn 生效；skills=本轮技能白名单（缺省=全部、`[]`=无技能、未知名忽略，仅本轮生效，per-call SkillFilter overlay；HITL 挂起时暂存 `confirm_context.skills_json`、confirm 恢复轮继承（issue #264）；A2A `message.metadata.skills` 同口径，旧客户端 `"a,b"` 逗号串归一为 List（issue #266））；tools=本轮工具白名单（session-tool-list-design §2：作用域限 MCP+自定义、内置恒可见，缺省=全部、`[]`=仅内置、未知名忽略、内置名 WARN 不生效，仅本轮生效不落库，ToolFilterMiddleware onReasoning 收敛 + onActing 兜底 DENY；裸名/全名 `mcp__{server}__{tool}` 皆可，可传清单见 `GET /tools` 的 `sessionTools`；A2A `message.metadata.tools` 同口径）；presetTurn={question, answer} 预置一问一答轮次（不触达真实模型，与 message/fileIds 互斥，见 3.7）；systemPrompt=本轮动态系统提示词（≤65536，`AGENT_TURN_SYSTEM_PROMPT_ENABLED=false` 时忽略并 WARN；挂起时快照进 confirm_context.system_prompt，Flyway V25）） |
| GET | `/models` | 会话可选模型列表（系统模型 + 托管模型；?all=true 含禁用以供管理页恢复；`default_model`=默认对话模型 id，`fallback_model`/`fallback_source`=有效备用模型与来源 db/env/none） |
| GET | `/models/{id}` | 模型详情（托管模型 key 掩码；系统模型只读视图） |
| POST | `/models` | 新增托管模型（name/modelId/baseUrl 必填；采样参数可空：`reasoningEffort` 格式 `^[a-z0-9_]{1,16}$`、`frequencyPenalty` ∈[-2,2]、`provider` ∈方言枚举、`structuredOutputMode` ∈`always\|without_tools\|off` 缺省 `without_tools`；重复 name 400） |
| PATCH | `/models/{id}` | 更新托管模型（字段缺省=不变；`apiKey=""`=清空回落系统密钥；`reasoningEffort=""`=清除不下发；`structuredOutputMode` 写入严格校验三态枚举） |
| DELETE | `/models/{id}` | 删除托管模型（引用会话自动回落默认模型） |
| PUT | `/models/{id}/default` | 设置全局默认对话模型（id=system 回落系统模型；禁用模型 400 `model_disabled`；未绑定模型的会话实时生效） |
| PUT | `/models/{id}/fallback` | 设置备用模型（id=system 清除 DB 覆盖回落 `LLM_FALLBACK_MODEL_ID`；禁用模型 400；下一次模型调用生效） |
| POST | `/models/{id}/test` | 模型连接测试（真实发一次最小 completion，返回 ok/latency_ms/reply） |
| POST | `/threads/{sid}/confirm` | HITL 同步确认 |
| POST | `/threads/{sid}/confirm-stream` | HITL 流式确认（新执行段重新 acquire 租约；恢复轮继承挂起轮 skills 白名单，issue #264） |
| GET | `/threads/{sid}/browser` | 浏览器人工接管状态：控制权锁 + 沙箱就绪（只读探测，不连接不占位）+ `vnc_path`；`AGENT_BROWSER_ENABLED=false` 时 404 |
| POST | `/threads/{sid}/browser/takeover` | 人工接管（body `{reason?}`）：先翻锁为 HUMAN，再复用协作式停止结束当前轮；返回 `{control, stop_outcome}` |
| POST | `/threads/{sid}/browser/release` | 交还控制权（SSE）：翻锁为 AGENT 后经 `ChatStreamController.chat` 送固定续跑消息（要求先 `list_pages`/`take_snapshot` 重采样）；非 HUMAN 持有 → `not_taken_over` 错误帧 |
| POST | `/threads/{sid}/browser/vnc-ticket` | 为会话所有者签发一次性 WS ticket（Redis TTL 缺省 60s，消费即销毁）；无归属 404、Redis 不可用 503 |
| GET | `/threads/{sid}/browser/vnc?ticket=` | WebSocket 实时画面代理：握手只认一次性 ticket（`sid` 必须与路径一致且 claim 用户仍是归属者，冲突的 `X-User-Id` 拒绝；URL `?userId=` 不参与身份，issue #560）；Origin 缺省同源（经 `X-Forwarded-Proto`/`X-Forwarded-Host` 还原外部源）、可配白名单、禁止无主机约束通配符（如 `*`/`https://*`）；上游=沙箱固定端口经 OpenSandbox server 代理（注入 `OPEN-SANDBOX-API-KEY`），双向透传 binary/text（4MB 上限、分片聚合、发送串行化） |
| POST | `/files/upload` | 文件上传（multipart，MIME/大小/pending 上限校验） |
| GET | `/files/{fileId}` | 文件下载/预览（?inline=1 内联） |
| GET | `/mcp/{server}/resources/ui` | MCP Apps: 拉取工具 UI 资源（HtmlResource，经 CSP 注入返回） |
| GET | `/mcp/{server}/resources` | MCP Apps: 列出服务器资源 |
| POST | `/mcp/{server}/tools/{tool}` | MCP Apps: 卡片工具调用代理（ask 工具 403 + needsConfirm 走确认流） |
| POST | `/mcp/ui-context` | MCP Apps (4.7): 静默更新模型上下文（ui_context 表持久化，Hook 下次调用注入） |
| POST | `/` | A2A JSON-RPC (message/send, message/stream, tasks/get, tasks/cancel, tasks/resubscribe) |
| POST/GET | `/tasks*` | **Agent Protocol 远程子 agent 服务端（默认关闭）**：`AGENT_PROTOCOL_ENABLED=true` 才由 SDK 扩展注册——`POST /tasks` 提交、`GET /tasks/{id}` 快照（确认源，F15）、`/{id}/wait`、`/{id}/cancel`、`/{id}/events`(SSE)、`/{id}/resume`；全部经 AgentProtocolAuthFilter 前置校验 `X-Agent-Protocol-Token`，无/错 token 一律 401。关闭时 404、行为与现状完全一致 |
| PUT | `/sandbox/env` | **沙箱环境变量设置**（[docs/sandbox-env-update-design.md](docs/sandbox-env-update-design.md)）：按 `userId+sessionId` 定位当前沙箱容器，把 env 合并写入 execd `EXECD_ENVS` 指向的文件（bootstrap 默认 `/opt/opensandbox/.env`），后续命令由 execd 自动加载；未开沙箱 409、容器不存在直接报错不兜底；鉴权与 `/admin/*` 同级，值不落盘、不落日志、不出现在响应。写入以 publish→writeManaged 顺序（发布失败重试可收敛，issue #230）；并发 PUT 为 last-writer-wins（低频人工敏感输入，调用方不应并发提交同一沙箱的 env） |
| POST/GET | `/agui/*` | **AG-UI 官方协议输出面（默认开启）**：`AGENT_AGUI_ENABLED=true`（默认开启，显式设 `false` 关闭返回 404）——`POST /agui/runs`（RunAgentInput 投影 → SSE AguiEvent 流，支持 `forwardedProps.systemPrompt` 与 `resume[]` HITL 恢复）+ `GET /agui/threads/{threadId}/events?afterSeq=&runId=`（平台扩展续传端点，SessionEventTailer 骨架 + AguiTailRenderer）；Flyway `V29` 为 `session_user` 增 `protocol` 列实现会话级协议锁定（跨协议调用返回 `409 protocol_mismatch`）与 Redis 单编码存储，身份只认 `X-User-Id` 头 |

### 子路径部署的前缀感知（X-Forwarded-Prefix 契约，2026-10-10）

服务本身不感知部署形态：经统一域名子路径（router 模式，platform-router nginx；或任何
设置下列头的代理层）访问时，代理剥前缀转发并注入 `X-Forwarded-Prefix`（配套
`X-Forwarded-Proto`/`X-Forwarded-Host`），对外下发的自引用 URL 随之带前缀（
`util/ExternalUrlSupport`，subpath-routing-design §3.1）：

| 下发点 | 有前缀头 | 直连/集群内（无头，注册链路 ClusterURL 即此形态） |
|---|---|---|
| agent-card `url` | `{scheme}://{host}{prefix}/` | 空串（落库内容不变） |
| SSE `file_ready.download_url` | `{prefix}/files/{id}`（从域名根解析的完整路径，客户端免拼前缀） | `/files/{id}`（服务根相对路径，前端拼 AGENT_BASE） |
| `GET /`、`/metadata` 的 `endpoints` | 逐项加前缀 + additive 字段 `base_url` | 根路径，无 `base_url` 键（响应体逐字节不变） |

前端判别式（debug UI chat.js 与平台前端一致）：`url.startsWith(BASE) ? url : BASE + url`。
门禁：单测（ExternalUrlSupport/AgentCard/Info/ChatStream 前缀维度）+ e2e 核心 X 组
（LB 透传客户端头注入）+ e2e-router RT 组（nginx router 全链路，fixtures/nginx-router.conf.template）。

**路由语义出口的前缀信任边界（2026-10-11，issue #116）**：302 Location（`/debug`、`/monitor`
无尾斜杠入口）的前缀必须经 `ExternalUrlSupport.safeLocationPrefix`——`forwardedPrefix` 规范化
之上校验「以单个 `/` 开头」，拒绝协议相对（`//evil.com`，浏览器按跨域 URL 解析 → 开放重定向）
与绝对 URL 形态；不合法视为无前缀，回落相对跳转。响应体 URL 拼接（上表三处）仍走
`forwardedPrefix`（Jackson 转义、无路由语义）。

---

## 启动

```bash
cd agent-framework
mvn clean package -DskipTests            # Maven 直接构建
make package                             # 或通过 Makefile
LLM_API_KEY=... LLM_MODEL_ID=... LLM_BASE_URL=... \
  AGENT_CONFIG_DIR=/path/to/config \
  java -jar target/agent-framework-*.jar
```

Docker 部署（多阶段构建，运行时非 root 用户，JAVA_OPTS 可覆盖 JVM 参数）：

```bash
make docker-build                         # 构建 docker.io/agent-framework:latest (自动下载 OTel agent jar)
docker run -d --name agent-framework -p 8100:8100 \
  -e LLM_API_KEY=... -e LLM_MODEL_ID=... -e LLM_BASE_URL=... \
  -e AGENT_CONFIG_DIR=/config -v ./config:/config \
  agent-framework:latest
```

链路追踪（OTel Java Agent 方案，详见 [docs/tracing-design.md](docs/tracing-design.md)）：设 `OTEL_EXPORTER_OTLP_ENDPOINT` 即自动启用（ENTRYPOINT 注入 `-javaagent`），**不可**设 `OTEL_TRACES_EXPORTER=none`（会连 Agent 导出一起禁用）；`ModelIoTracingMiddleware`/`ToolCallTracingMiddleware` 额外把模型与工具调用的实际输入输出补录到 chat/execute_tool span（`gen_ai.*.messages` / `gen_ai.tool.call.*`，超长截断）：

```bash
docker run -d --name agent-framework -p 8100:8100 \
  -e LLM_API_KEY=... -e LLM_MODEL_ID=... -e LLM_BASE_URL=... \
  -e AGENT_CONFIG_DIR=/config -v ./config:/config \
  -e OTEL_EXPORTER_OTLP_ENDPOINT=http://jaeger-collector:4318 \
  agent-framework:latest
```

内网离线开发镜像（JDK 21 + Maven + 全量依赖缓存）：

```bash
make docker-build-dev  # 或 docker build -f Dockerfile.dev -t gaoyue1989/agent-framework:java-dev .
make docker-save       # 导出 tar.gz 传输到内网机器
make offline           # 进入离线容器 (挂载当前工作目录)
mvn -o test            # 容器内离线测试 (2026-11-03 实跑 1752 用例 / 跳过 9)
```

Nexus 私有源接入、离线开发完整说明见 [docs/offline-dev-image.md](docs/offline-dev-image.md)。

---

## 测试

```bash
mvn test     # 2026-11-03 实跑：1752 用例、0 失败、0 错误、9 跳过、BUILD SUCCESS（~2min，JDK 21）
             # ——该实跑数为 2026-11-03 旧快照，窗口内新增大量测试类，待重跑刷新
             # （静态注解清点 2026-12-06，HEAD 091906a0：3063 个 @Test / 255 个含 @Test 文件，差额来自
             # 14 支按命名不参与 surefire 的 *IT 共 51 注解，需 -Dtest= 显式跑：RedisEventLogIT 10 /
             # SessionContextStoreMySqlIT 11 / SandboxBindingStoreMySqlIT 8 / SessionEventStoreCrossReplicaIT 6 /
             # S3FileStorageIT 3 / ModelConfigStoreMySqlIT 2 / A2aJobRedisStoreIT 2 / ProtocolRedisEventBusIT 2 /
             # MonitorToolsJoinIT 2 / BrowserControlStoreRedisIT 1 / BrowserViewTicketStoreRedisIT 1 /
             # ThreadHistoryConfirmIT 1 / SessionUserStoreMySqlIT 1 / TurnStopStoreMySqlIT 1）
             # 跳过的 9 例 = OpenSandboxApiIntegrationTest 4（需真实 OpenSandbox Server 可达）+
             #   RedisSandboxExecutionGuardConcurrencyVerifyTest 4（e2e-redis :16379 不可达时跳过）+
             #   SkillManageServiceTest 1（root 绕过 POSIX 权限，无法模拟不可删除目录）
mvn -o test  # 离线模式 (离线开发镜像内；2026-11-03 实跑同为 1752 用例 / 跳过 9)
```

### E2E（GitHub Actions 实测 + 本地可复现）

`e2e/` 目录承载 CI 级黑盒 E2E（Playwright，设计文档 [docs/e2e-ci-plan.md](docs/e2e-ci-plan.md)），随 agent-framework-ci 触发，九个 E2E job 并行（其中 e2e-sandbox-lifecycle 按 matrix 拆「借出/续期」+「复用/HITL」两分支并行，agent-framework-ci.yml:350-357，fail-fast: false；API/UI 组经 `./scripts/run.sh <组>` 分派）：

| job | 内容 |
|-----|------|
| e2e-core | api-core + api-models + api-reload + ui：S 基础 / SEC 会话隔离 / F 文件上传下载 / H HITL / M MCP Apps / DR 结果直返 / A A2A / SKL 会话技能白名单 / SK 用户技能 / FW 槽位 + MOD 模型管理 + RL OAF reload + U Debug 页 UI + CX 会话上下文注入 + PA 预置一问一答轮次（必需检查） |
| e2e-multi | R 组多副本（api-multi + ui-multi + api-multi-kill：双实例 + nginx 轮询，断连续传/kill 接管/并发 confirm 互斥/事件对账/跨副本会话上下文 R7/跨副本预置轮 R8）+ U9（必需检查） |
| e2e-sandbox | X 组沙箱（api-sandbox，mock OpenSandbox Server：Shell/文件/USER 隔离/GC 降级/pending 限流）（必需检查） |
| e2e-sandbox-lifecycle | L 组沙箱生命周期 L1~L21（matrix 两分支分别跑 playwright project api-sandbox-lifecycle / api-sandbox-lifecycle-reuse，见 e2e/scripts/run.sh:23-24：借出/续期=配额认领、LRU 复用、TTL 在途续期、停止/抢占、死绑定 GC、lifecycle-off 基线对照 L8；复用/HITL=保留窗 HITL、换代 sandbox_rebuilt 帧等；非必需，观察期后由管理员转必需，见 sandbox-pool-opensandbox-design §9.5 与根 AGENTS.md「九项必需检查」） |
| e2e-protocol-multi | P 组协议多副本（api-protocol-multi：lead×2 + member×2 共享 MySQL/Redis，委派链路跨副本正确性 + EventBus 跨副本对账 + A2A Job 同键收敛）（必需检查） |
| e2e-agui | AG 组 AG-UI 协议面（api-agui，单实例 `AGENT_AGUI_ENABLED=true`：帧序/跨面可见/HITL interrupt+resume/断联续传；非必需） |
| e2e-router | RT 组路由模式（api-router，nginx 子路径 router 全链路：前缀剥除 + X-Forwarded-Prefix 端到端/SSE 续传/上传/Debug Console 302 与负向语义，纯 HTTP 断言；非必需） |
| e2e-protocol | T 组先行（api-protocol，双实例=存量+协议开启：`/tasks` 强制 token/存量零影响/卡片 agent_protocol 透出 + J 组 A2A Job，纯 HTTP 断言；非必需） |
| e2e-plugin | 工具插件部署冒烟（`scripts/plugin-smoke.sh`，非 Playwright：现场编译插件 jar + 自起进程，断言 SPI 注册链路 / `/tools?includeInternal` 运行时注册集 / OAF reload 存活 / deniedTools 剔除 / 自定义工具三态权限；非必需） |

另有 `eval-selftest`（`bench/eval/flywheel.py selftest`，零网络零 LLM）与 `eval-replay-offline`（`bench/eval/tests/e2e_offline_loop.py --offline`）两个评测 job——联机 `run/verify` 需真实 LLM 与共享实例，仍不进门禁。

- **mock 架构 = 真实服务录制回放**：LLM 响应来自真实 LLM 录制件（`e2e/mock/fixtures/llm/`），沙箱协议来自本机真实 OpenSandbox Server 录制件（`e2e/mock/fixtures/sandbox/`）；场景标记 `[E2E:*]` 只做路由。录制脚本 `scripts/record-*.mjs` 仅开发机使用（密钥走 .env.secrets），CI 纯回放零密钥
- 环境编排 `scripts/env-up.sh / env-down.sh / run.sh`，CI 与本地同路径；`npm run check:fixtures` 校验录制件覆盖与脱敏。`plugin-smoke.sh` 自带编排，基础设施端口由 `MYSQL_URL`/`REDIS_URL` 推导（CI 3306/6379、本地 3307/16379 同路径）
- 已知框架语义缺陷（e2e 实测定位，详见 e2e-ci-plan.md §11.3）：
  ① **HITL 批准后恢复执行时工具参数丢失**——`agent_state` 里 SDK 持久化的 `tool_use.input` 为空 `{}`，而恢复路径优先从 state 重建（覆盖了 `confirm_context` 表里完好的参数）；
  ② **非沙箱模式 write_file→present_file 断裂**——KV 同步判定用 `ToolCallDeltaEvent.getToolCallName()`，而该字段实测返回占位符 `"__fragment__"`（工具名只在 `ToolCallStartEvent` 上），故同步永不执行、present_file 读不到文件；
  ③ **`ui.app_only` 与 `permissions.tools.ask` 不能同 server 共存**——app_only 触发 registerReadOnly 路径，只读语义短路 HITL；
  ④ **ASKING 态下新 turn 被 SDK 拒绝**（与 api-thread-spec 描述不符）。
  相关用例以 test.fixme 标记或按真实行为断言
