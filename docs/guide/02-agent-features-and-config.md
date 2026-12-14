# 02 · Agent 各个功能详细介绍与配置手册

本文系统梳理 Agent 运行时（`agent-framework`，基于 AgentScope Java 2.0 HarnessAgent 与 OAF v0.8.0 规范）提供的全部核心能力，说明每一项能力的**工作机制、配置方式（控制台 / OAF 包 / 环境变量）与生效边界**。

---

## 1. OAF 配置包结构与热加载（Dynamic Reload）

Agent 的所有声明式配置都打包在一个 **OAF 配置包** 中，以只读方式挂载在业务容器的 `/config` 目录（`AGENT_CONFIG_DIR`）：

```text
my-agent/
├── AGENTS.md                        # 必填：YAML frontmatter 元数据/权限 + Markdown 系统提示词
├── skills/                          # 可选：包内 L2 技能目录（每技能一个子目录 + SKILL.md）
│   └── refund-sop/
│       ├── SKILL.md
│       └── scripts/
├── mcp-configs/                     # 可选：MCP 服务器连接与权限配置
│   └── weather/
│       ├── config.yaml              # 连接、认证、权限、多租户透传、直返、UI 声明
│       └── ActiveMCP.json           # 可选：按工具名裁剪注册子集
├── subagents/                       # 可选：本地子 Agent 定义（*.md）
└── plugins/                         # 可选：Java SPI 自定义工具插件 jar 及配置
```

### 免重启热加载（`POST /admin/reload`）

当 `/config` 下的 OAF 包内容发生变化时，可调用运维接口免重启热更新（对下一轮对话生效，不打断进行中的轮次；失败自动回滚保持旧配置）：

- `POST /admin/reload?scope=auto`（默认）：自动比对指纹——仅 MCP 配置变化时执行原地 MCP 重载；`AGENTS.md` 变化时整包重建 `HarnessAgent` 并原子切换引用。
- `POST /admin/reload?scope=mcp&server={name}`：精准重载单个 MCP Server。
- `POST /admin/reload?scope=agent`：强制整包重建。
- `GET /admin/reload`：只读查看当前已注册 MCP Server 的连接状态与工具数。

---

## 2. 多模型管理、会话切换与故障备用

运行时的模型体系分为两层：

1. **系统模型（环境变量 `LLM_*`）**：由 `LLM_API_KEY`、`LLM_MODEL_ID`、`LLM_BASE_URL`、`LLM_PROVIDER` 等定义。除作为默认对话模型外，还固定用于**会话标题生成**、**记忆整合（flush）**与**上下文压缩**。
2. **托管模型（`model_config` 表，`/models` REST API）**：通过控制台「模型连接」下发，或在运行时 Debug Console 的 Models 页面管理。

### 核心配置能力

| 能力 | 配置方式 | 生效机制 |
|------|----------|----------|
| **Provider 方言与采样参数** | 环境变量 `LLM_PROVIDER`（`openai`/`vllm`/`sglang`/`glm`/`deepseek`）、`LLM_TEMPERATURE`（默认 `0.3`）、`LLM_MAX_TOKENS`（默认 `16384`）、`LLM_CONTEXT_LENGTH`、`LLM_REASONING_EFFORT`、`LLM_FREQUENCY_PENALTY` | 自动按不同推理引擎方言将思考开关/推理强度下发至正确请求字段（如 `chat_template_kwargs` / `thinking.type` / 顶层字段） |
| **结构化输出模式** | 控制台模型连接 / Debug 页 / `/models` 字段 `structuredOutputMode` 或环境变量 `LLM_STRUCTURED_OUTPUT_MODE`（`without_tools` \| `always` \| `off`，默认 `without_tools`） | 按模型声明原生 JSON Schema 与工具调用同传能力，映射至 SDK `nativeStructuredOutput` / `nativeStructuredOutputWithTools`；详见 [模型结构化输出模式使用指南](model-structured-output-guide-261211.md) |
| **全局默认对话模型** | `PUT /models/{id}/default`（`id=system` 回落系统模型） | 未绑定模型的会话实时读库路由，多副本立即生效，无需 reload |
| **会话级动态切换** | `POST /threads/chat` 传 `model` 字段，或 `PATCH /threads/{sid}` 传 `{"model": "{id}"}` | 绑定到当前会话，传 `""` 或 `"system"` 恢复默认；禁用/不存在的模型返回 `model_disabled` / `unknown_model` |
| **故障自动备用切换** | `PUT /models/{id}/fallback`（DB 优先）或环境变量 `LLM_FALLBACK_MODEL_ID` | 主模型遇到 429/5xx/超时/网络故障且重试耗尽后，首个信号失败即自动无缝切至备用模型，无需 reload |

---

## 3. 工具体系、MCP 集成与 HITL 三态权限

### 3.1 四类工具来源

1. **内置工具（约 26 个，自动注册）**：
   - 文件：`read_file`, `write_file`, `edit_file`, `grep_files`, `glob_files`, `list_files`
   - 记忆：`memory_search`, `memory_get`, `memory_save`
   - 会话：`session_search`, `session_list`, `session_history`
   - 子 Agent：`agent_spawn`, `agent_send`, `agent_list`
   - 计划模式：`plan_enter`, `plan_write`, `plan_exit`
   - 技能：`propose_skill`, `skill_manage`, `load_skill_through_path`
   - 异步任务：`task_list`, `task_output`, `task_cancel`, `wait_async_results`
2. **框架自定义 `@Tool`**：`get_current_time`、`echo`、`present_file`（交付工作区文件）、`present_url`（交付外部链接）、`request_browser_takeover`（仅开启浏览器接管时注册）。
3. **Java SPI 工具插件**：将实现 `ToolPlugin` 的 `.jar` 放入 `{AGENT_CONFIG_DIR}/plugins`（可配 `{jar名}/config.yaml` 支持 `${ENV_VAR}`），启动时免重编译自动加载并共享权限与过滤体系（更新需重启）。
4. **MCP 外部工具**：通过 `mcp-configs/{server}/config.yaml` 注册，支持 `streamableHttp`、`sse`、`stdio` 三种传输协议。
   - **启动容错**：默认 fail-soft（MCP 不可达仅告警不阻断 Agent 启动）；关键依赖可配 `startup.required: true` 严格校验。
   - **断联自愈**：内置 `McpConnectionWatchdog`（`AGENT_MCP_HEALTH_INTERVAL_SECONDS`，默认 30s）定期探活并在连接失效时原地换芯恢复。
   - **工具子集裁剪**：可在同目录放 `ActiveMCP.json`，通过 `selectedTools.enabled: false` 屏蔽不需要暴露的工具。

### 3.2 工具过滤（包级禁用 & 请求级白名单）

- **包级禁用**：在 `AGENTS.md` frontmatter 中配置 `deniedTools: [...]` 永久排除指定工具（支持内置、自定义与 MCP 工具）。
- **请求级工具白名单**：调用 `POST /threads/chat` 时传入 `tools: ["get_weather", "mcp__crm__query"]`（支持裸名或 `mcp__{server}__{tool}` 全名）：
  - 仅对本轮生效、不落库；
  - 作用域限定为 **MCP 工具 + 自定义工具**（SDK 内置工具不受此白名单限制，查询可控清单请调 `GET /tools` 读取 `sessionTools`）；
  - 缺省 = 全部可用，`[]` = 仅保留内置工具。

### 3.3 三态权限与 HITL 人工确认

权限评估顺序：**`deny` → `ask` → `allow` → 全局 `mode` 兜底**。

| 工具类型 | 配置位置 | 默认策略 |
|----------|----------|----------|
| MCP 工具 | `mcp-configs/{server}/config.yaml` 的 `permissions.tools`（或控制台工具管理页） | 按 `permissions.read_only` / 全局模式判定 |
| 内置 / 自定义工具 | `AGENTS.md` frontmatter 的 `config.permission.tools` | 未声明默认 `allow` |

配置示例（`mcp-configs/order/config.yaml`）：

```yaml
server: order
connection:
  type: streamableHttp
  url: http://order-mcp.internal:8080/mcp
  timeout: 60
auth:
  type: bearer
  token: "${MCP_TOKEN_ORDER}"
permissions:
  read_only: false
  tools:
    query_order: allow
    cancel_order: ask
    drop_database: deny
```

当模型调用 `ask` 工具时，Agent 自动暂停、将上下文持久化到 `confirm_context` 表并向前端下发 `permission_ask` 事件；前端展示确认卡片，用户批准或拒绝后通过 `POST /threads/{sid}/confirm-stream` 恢复执行。

### 3.4 MCP 高级特性：多租户透传、结果直返与 MCP Apps

1. **多租户用户头与参数透传（`userHeaders`）**：
   - 支持两种取值源：`userId`（当前生效用户 ID）与 `reqHeader:<小写请求头名>`（前端请求 `/threads/chat` 或 `/confirm-stream` 时携带的自定义头，如业务 Token）。
   - 支持双通道注入：`headers`（写入下游 MCP HTTP 请求头，支持 `on-missing: deny|passthrough`，默认 `deny`）与 `arguments`（按工具 inputSchema 注入 `params.arguments`，有值时强制覆盖模型显式传参、缺值跳过）。
2. **工具结果直返（`direct_return.tools`）**：
   - 在 `config.yaml` 顶层声明 `direct_return.tools: ["generate_chart"]`（或在控制台工具页逐工具开关）。
   - 工具执行成功后，SDK 原生短路 ReAct 循环，将工具输出原样直返给前端并结束本轮，不再二次调用大模型总结（显著降低延迟与 Token 消耗）。失败、拒绝或与普通工具同批调用时自动回退正常流程。
3. **MCP Apps 交互式 UI 卡片**：
   - 在 `config.yaml` 中为工具配置 `ui.tools.{tool}.resource_uri: "ui://..."`（支持 `ui.app_only: true` 仅作卡片展示）。
   - SSE `TOOL_CALL_START` 会携带 `ui` 元数据，前端经 `GET /mcp/{server}/resources/ui` 拉取沙箱 HTML 渲染卡片，并通过 `POST /mcp/ui-context` 静默更新模型上下文。

---

## 4. 技能（Skill）体系

Agent 支持 **两层动态技能仓库** + **请求级灵活调度**：

1. **L2 包内公共技能（`/config/skills`）**：
   - 随 OAF 包发布（或在控制台创建时从 Skill 中心勾选已发布版本注入）。
   - 运行时每轮自动重扫目录，包内原位变化无需重启即可在下轮生效。
2. **L4 用户个人技能（`/skills/users/*`）**：
   - 按 `X-User-Id` 存储在 MySQL `agent_fs` 中，支持个人覆盖同名包内技能、在线编辑（`PUT /skills/users/{name}`）、zip 包上传（`POST /skills/users/upload`，自动兼容 UTF-8/GBK）、下载导出、启停（`PUT /skills/users/{name}/toggle`）、删除回落基线（`DELETE /skills/users/{name}`）及从包内下发副本（`POST /skills/users/{name}/sync-from-package`）。
   - 开启沙箱时，L4 技能会在 turn 开始时物化进容器 `/workspace/skills`，且支持 Agent 自学习（`skill_manage`）后在 turn 结束回写落库。
3. **`/Skill` 显式引用与请求级白名单**：
   - 用户可在对话中直接输入 `/技能名` 触发特定技能（前端可用 `GET /skills/available` 做自动补全，用 `GET /skills/parse-refs` 校验引用）。
   - 对话请求 `POST /threads/chat` 可传 `skills: ["skill-a"]` 限制本轮可见与可加载的技能范围（缺省=全部，`[]`=禁用全部技能；HITL 恢复轮自动继承挂起轮的 `skills` 白名单）。

---

## 5. 记忆管理、上下文压缩与历史归档

| 能力 | 关键环境变量 | 默认值与行为说明 |
|------|--------------|------------------|
| **记忆总开关** | `AGENT_MEMORY_ENABLED` | 默认 `true`；设为 `false` 完全关闭记忆工具与整合任务，沙箱不再注入/回写记忆文件 |
| **记忆后端** | `AGENT_MEMORY_PROVIDER` | `local`（默认，基于 `agent_fs` 的 `MEMORY.md` + `memory/`，10 分钟 flush 节流）或 `openviking`（OpenViking 语义记忆接管，配套 `OPENVIKING_URL`/`OPENVIKING_ACCOUNT`/`OVK_ADMIN_KEY`/`OVK_SESSION_COMMIT`/`OVK_MCP_SHARED_CONTEXT`） |
| **上下文自动压缩** | `AGENT_COMPACTION_SOFT_CAP_TOKENS`（默认 240000）/ `AGENT_COMPACTION_MODEL_ID` / `AGENT_COMPACTION_SUMMARY_PROMPT` | 由 AdaptiveCompactionMiddleware 按会话模型窗口（contextLength/maxTokens/enableThinking）动态推导 L2/L3 阈值并剥离历史思考块；`AGENT_COMPACTION_TRIGGER_MESSAGES`/`TOKENS` 仅余 SDK emergency 兜底、不再驱动压缩；保留 keep-messages=10。详见 docs/implementation/adaptive-compaction-optimization.md |
| **历史双源归档** | `AGENT_HISTORY_ARCHIVE_ENABLED` | 默认 `true`；每次状态落库同步归档至 `session_message` 表，保证上下文压缩后用户仍可在前端分页回溯完整历史（带 `role=compaction` 分隔条） |
| **工具输出历史截断** | `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` | 默认 `8000` 字符（`<=0` 不截断），防止超大工具结果拖慢历史加载 |

---

## 6. 会话上下文注入与预置问答轮次

面向业务前端常见的「携带页面参考资料」和「前端展示固定开场/引导问答」需求，框架提供两个零模型消耗的原语：

1. **会话上下文注入（`/threads/{sid}/context`）**：
   - 调用 `POST /threads/{sid}/context`（`{key, title?, content}`）按资料名覆盖写入参考资料；支持 `GET` 查询与 `DELETE /{key}` 移除。
   - **特点**：**不调用大模型**，从下一轮对话起自动追加进系统提示词；不进入 AgentState，因此**不会被上下文压缩丢弃，也不会混入记忆或 OpenViking 归档**。
   - 额度受 `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS`（默认 `30000` 字符，超限返回 `413`）与单会话条目数（默认 50 条）约束。
   - `GET /threads/{sid}/history` 会在顶层返回与 `messages` 平级的 `context[]` 数组供前端展示。
2. **预置一问一答轮次（`presetTurn`）**：
   - 调用 `POST /threads/chat` 时传 `presetTurn: {question, answer}`（与 `message`/`fileIds` 互斥）。
   - 走完整事件流、消息 ID 分配与历史归档链路，但内部替换本地模型直接返回预置文本，**不触达真实 LLM**，适合欢迎引导、快捷 FAQ 落盘等场景。

---

## 7. 沙箱执行环境（OpenSandbox）

开启 `SANDBOX_ENABLED=true`（或在 OAF `AGENTS.md` 中声明 `config.sandbox.enabled: true`，环境变量优先）后，文件操作与代码/Shell 命令将在隔离的 OpenSandbox 容器中执行：

- **基础资源**：`SANDBOX_IMAGE`（默认 `opensandbox/code-interpreter:v1.1.0`）、`SANDBOX_CPU_COUNT`（默认 `1`）、`SANDBOX_MEMORY_MB`（默认 `1024`）、`SANDBOX_TIMEOUT_MINUTES`（默认 `30` 分钟生命周期 TTL，随对话轮次自动续期）。
- **隔离与配额**：默认按会话隔离（`SANDBOX_SESSION_AGENT_ISOLATION=true`）；单用户沙箱配额由 `SANDBOX_USER_QUOTA`（默认 `5`，`0`=不限）控制，配额满且全忙时返回 `409` / `user_quota_exhausted`。
- **HITL 挂起保活**：触发人工确认后，沙箱默认保活 `SANDBOX_CONFIRM_HOLD_MINUTES`（20 分钟），防止审批期间容器被回收导致中间文件丢失。
- **技能同步与降级**：优先挂载共享只读技能存储（`SANDBOX_SKILLS_SHARED_STORE=/skills-store`），不可用时自动走 `push` 二进制流式推送降级（`SANDBOX_SKILLS_FALLBACK_MODE=push`）。
- **运行期注入敏感环境变量**：支持调用 `PUT /sandbox/env` 将临时的用户凭据写入指定会话沙箱的 execd 环境文件，值不落盘、不落日志。

---

## 8. 浏览器人工接管（Browser Takeover）

当 Agent 在沙箱内操作浏览器遇到登录验证码、二次认证或人工审核页面时，可启用人工接管能力（需配 `AGENT_BROWSER_ENABLED=true`）：

- **Agent 主动请求接管**：注册内置工具 `request_browser_takeover(reason)`，调用后将 Redis 控制权锁翻为 `HUMAN` 并暂停浏览器动作。
- **用户主动接管 / 交还**：
  - `GET /threads/{sid}/browser`：查询控制权状态、沙箱就绪状态与 VNC 路径。
  - `POST /threads/{sid}/browser/takeover`：手动接管控制权并协作式停止当前轮。
  - `POST /threads/{sid}/browser/vnc-ticket` + `GET /threads/{sid}/browser/vnc?ticket=`：签发一次性 60s ticket 建立 noVNC WebSocket 实时画面代理（WS 握手有 Origin 校验：页面 Origin 与服务端所见请求不同源时（TLS 在入口终止、前端经改写 Host 的代理接入）必须配置 `AGENT_BROWSER_ALLOWED_ORIGIN_PATTERNS`（页面 Origin，逗号分隔，禁止 `*`）。`AGENT_BROWSER_TRUSTED_PROXY_CIDRS`（逗号分隔 CIDR，默认空）是 #879 的防伪造加固：仅对端 IP 命中时才采信 X-Forwarded-Proto/Host/Port 参与同源判定，不能替代白名单）。
  - `POST /threads/{sid}/browser/release`（SSE）：人工操作完成后交还控制权给 Agent，自动发送续跑指令让 Agent 重新采样页面继续任务。

---

## 9. 文件上传与产物交付

- **用户上传**：`POST /files/upload`（`multipart/form-data`，单文件默认上限 20MB，支持白名单 MIME 含常见文档、图片、代码、HTML/MHTML 等），返回 `file_id`；对话时传入 `fileIds` 自动注入工作区与多模态消息块。
- **Agent 交付产物**：
  - `present_file` / `present_files` 与**沙箱 outputs 自动补发**：将工作区生成的文件（单文件或单次最多 20 个批量路径）登记为可下载资产，SSE 推送 `file_ready` 帧；沙箱模式下开启 `autoPresentOutputs`（默认开启）时，Turn 正常结束前自动扫描 `/workspace/outputs/` 增量产出并补发未显式登记的文件卡片。
  - `present_url` 与**外部 URL 自动捕获**：将外部系统的产物链接登记为下载卡片，通过 `/files/{fileId}` 服务端代理回源（需配置白名单 `FILE_EXTERNAL_URL_PREFIXES`，严禁未白名单地址防止 SSRF）。当配置白名单后，任意工具成功返回 `_deliverables` 或 `download_url`/`artifact_url`/`file_url` 命中白名单时，框架会自动登记并推送 `file_ready`（同轮按 `file_id` 去重，避免模型漏调 `present_url`）。
- **在线预览与打包下载**：`GET /files/{fileId}` 支持 RFC 9110 `Range`（`206`/`416`）与 `?inline=1`（含图片、文本、PDF、JSON、XML 内联，其中 HTML/XML/SVG 强制 `CSP: sandbox` 隔离）；`GET /threads/{sessionId}/files/archive`（可选 `?replyId=`）支持按会话或单轮流式打包 ZIP 下载（上限 50 文件 / 单文件 50MB / 总计 100MB）；前端对话页提供右侧 `ArtifactDrawer` 工作台（PDF/Markdown/代码高亮/CSV 表格/沙箱 HTML/图片多格式预览与一键打包下载）。
- **存储后端**：默认本地共享 PVC（`FILE_STORAGE_TYPE=local`），生产可切换 S3 对象存储（`FILE_STORAGE_TYPE=s3`）。

---

## 10. 多 Agent 协同与多协议面

| 协议 / 模式 | 开启配置 | 入口端点 | 典型用途 |
|-------------|----------|----------|----------|
| **Durable SSE（默认）** | 默认开启 | `POST /threads/chat` 等 | 面向业务前端的主对话协议，支持全部平台高级特性 |
| **AG-UI 协议面** | 默认开启（`AGENT_AGUI_ENABLED` 缺省 `true`，显式置 `false` 关闭） | `POST /agui/runs`、`GET /agui/threads/{id}/events`（`/debug-agui/` 调试页由 `AGENT_DEBUG_AGUI_ENABLED`（默认 false）单独装配，与本开关解耦） | 对接 CopilotKit 等标准 AG-UI 前端框架，与原生面共享平台能力；会话首次创建即锁定协议（`agui`/`native`），跨协议请求返回 409 `protocol_mismatch`（详见 04-frontend-integration「会话级协议锁定约束」） |
| **A2A v1.0.0** | 默认开启 | `GET /.well-known/agent-card.json`、`POST /`（JSON-RPC） | 标准 Agent-to-Agent 互联；*注意：A2A 通道不支持 `ask` 类 HITL 工具* |
| **A2A 幂等 Job** | `AGENT_A2A_JOB_ENABLED=true` + `AGENT_A2A_JOB_TOKEN` | `POST/GET /a2a/jobs` | 基于 Redis 原子状态机的幂等异步任务入口（认证头 `Agent-A2A-Job-Token`） |
| **Agent Protocol（远程子 Agent）** | `AGENT_PROTOCOL_ENABLED=true` + `AGENT_PROTOCOL_AUTH_TOKEN` | `POST/GET /tasks*` | 作为 Member 接受 Lead Agent 的远程 `agent_spawn` 委派与事件回流（认证头 `X-Agent-Protocol-Token`）；Lead 侧通过 `AGENT_REMOTE_HEADERS_JSON` 注入下游认证头 |

---

## 11. 阶段进度播报、单轮停止与可观测性

1. **阶段进度播报（`AGENT_STAGE_PROGRESS_ENABLED=true`，默认开启）**：
   - 工具密集型任务执行前，实时推送 `stage_progress` 阶段提示与 `turn_progress_summary` 本轮阶段总结；历史回放同步携带 `stages[]` 与 `turn_summary`。
2. **单轮协作式停止（`AGENT_TURN_STOP_ENABLED=true`，默认开启）**：
   - 调用 `POST /threads/{sid}/stop` 写入停止信号，属主副本在 `AGENT_TURN_STOP_POLL_MS`（默认 1s）内触发协作式中断，发出 `cancelled` 终态帧并在历史中标记 `stopped`。
3. **链路追踪与指标监控**：
   - **OpenTelemetry 链路追踪**：配置 `OTEL_EXPORTER_OTLP_ENDPOINT`（如 `http://jaeger-collector:4318`）即可自动上报全链路 Trace（含模型与工具输入输出 Span 属性）。
   - **Actuator / Prometheus**：独立管理端口 `MANAGEMENT_SERVER_PORT=9091` 暴露 `health`、`metrics`、`prometheus`。
   - **运营监控独立页**：访问 `{Agent Endpoint}/monitor/` 按 user_id / 时间范围过滤，查看跨用户会话数、轮次数、工具调用统计与工具失败/待确认异常会话，支持全文正文检索与问答 CSV 导出。
