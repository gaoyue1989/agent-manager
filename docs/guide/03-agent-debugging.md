# 03 · Agent 调试、验证与排错指南

Agent 发布为 `running` 状态后，可以通过**控制台内嵌调试**、**运行时独立 Debug Console**、**运行时 AG-UI 调试页** 与 **cURL 接口冒烟** 四种方式完成端到端验证与问题定位。

---

## 1. 三种可视化调试入口对比

| 维度 | 控制台内嵌调试（Agent 详情 → 调试 Tab） | 运行时独立 Debug Console（`{Endpoint}/debug/`） | 运行时 AG-UI 调试页（`{Endpoint}/debug-agui/`） |
|------|------------------------------------------|--------------------------------------------------|--------------------------------------------------|
| **访问路径** | 控制台 `/console/agents/{id}?tab=debug` | 直接访问 `{Agent Endpoint}/debug/`（末尾带斜杠） | 直接访问 `{Agent Endpoint}/debug-agui/`（末尾带斜杠；router 子路径 / host 域名两模式均直达业务面） |
| **用户身份** | 自动以当前登录用户注入 `X-User-Id: u-{uid}` | 顶部支持切换调试 User ID 与会话模型 Picker（网关开启鉴权时以网关身份为准） | 顶部可切换 User ID（默认 `debug-user`）、会话 Thread、Model 与 Skills/Tools 白名单（网关开启鉴权时以网关身份为准） |
| **定位与能力** | 业务使用方日常验证：多轮对话、HITL 确认卡、文件上传/下载、思维链与工具时间线 | 研发/运维全栈排障：提供 **11 大调试模块**（对话、工具、MCP、技能、模型、记忆、沙箱、工作区、配置、数据库、日志） | 研发对接自测：CopilotKit v2 真实客户端经 `/agui/runs` 对话，右侧「事件流 / 对等验证 / 多 Agent / 跨面检查」四页签，「一键对等验证」执行 P1–P8（AG-UI 与 `/threads/chat` 流式对等、会话协议绑定、断联续传、模型校验、附件 fileIds、Skills/Tools 白名单、HITL resume 预检、单轮停止联动）；页面由 `AGENT_DEBUG_AGUI_ENABLED`（默认 false）独立装配，与协议面开关解耦（协议面 `AGENT_AGUI_ENABLED` 已默认开启），页面开关未开启时 `/debug-agui/*` 路由不装配。区别于 `/debug/` Chat 模块内置的 AG-UI 协议开关（static/debug/js/agui.js，平台自写 AG-UI→原生词表翻译），本页用真实 CopilotKit SDK 验证标准客户端对接 |
| **运营监控** | 控制台「会话」/「记忆」Tab | 点击右上角跳转独立只读页 **`{Endpoint}/monitor/`**（跨用户概览与范围过滤、工具调用统计、异常会话筛选、全文正文检索、问答 CSV 导出与 Trace 入口） | 无（使用 `/monitor/`） |

> **提示**：三种入口均直连业务运行时，**不经过控制面后端**。

---

## 2. 独立 Debug Console 11 大模块详解

打开 `{Agent Endpoint}/debug/` 后，左侧导航栏提供以下 11 个核心模块：

| 模块 | 核心用途与排查点 |
|------|------------------|
| **Chat（对话）** | 完整体验 Durable SSE（默认推荐）或 A2A 模式对话：按到达顺序分段渲染思考块、文本气泡、工具组、阶段进度、结果直返、MCP Apps 交互卡片、HITL 确认卡片及远程子 Agent 委派嵌套面板；支持会话模型下拉切换、单轮 Stop、文件上传与产物下载 |
| **Tools（工具）** | 查看当前实际注册到 Toolkit 的全部工具（按 MCP / 自定义 / SDK 内置三段展示），核对 `directReturn`、`uiResourceUri`、`sessionControllable` 与权限规则 |
| **MCP** | 查看各 MCP Server 连接状态、暴露工具列表，验证 `config.yaml` 解析与断联自愈状态 |
| **Skills（技能）** | 查看 L2 包内公共技能目录与 L4 当前用户个人技能列表（含 `tombstones`/`adminOverride` 仲裁状态）。**L4 个人技能**（写入 agent_fs，不动包内文件）支持在线编辑、zip 上传（与包内公共技能重名的新建返回 409，基于公共技能定制走「从包内下发」）、启停、下载与从包内下发；**L2 系统技能**仅在技能目录可写时支持编辑/上传/删除——平台发布默认将 `/config` 只读挂载，这些操作返回 403 `read_only`（Debug 页显示「（只读挂载）」、隐藏编辑/删除并禁用上传）；L2 启停与下载不受只读影响，启停状态写入共享库 `skill_state` 表（跨副本一致） |
| **Models（模型）** | 管理运行时 `model_config` 托管模型：新增/编辑/启停/删除、设置全局默认对话模型与备用模型、**一键发送真实最小请求做连通性测试** |
| **Memory（记忆）** | 查看当前用户的 `MEMORY.md` 与 `memory/` 记忆文件内容（或核对 OpenViking 接管状态） |
| **Sandbox（沙箱）** | 查看沙箱开关、资源规格、当前会话容器状态与生命周期信息 |
| **Workspace（工作区）** | 浏览 Agent 生成的工作区目录结构与文件（`.agentscope/workspace/`） |
| **Config（配置）** | 只读查看当前生效的 OAF 配置、系统提示词、运行模式与协议开关状态 |
| **Database（数据库）** | 只读查看底层 Checkpoint 状态表（如 `agent_state`、`confirm_context`、`session_message`）用于定位状态机与 HITL 挂起问题 |
| **Logs（日志）** | 实时查看运行时日志；核对提示词、工具调用与 Token 消耗请结合 OTel 链路追踪、`MODEL_CALL_END` / `AGENT_END.usage` 帧与 `/debug/monitor/guard` |

---

## 3. 典型调试工作流实战

### 3.1 验证系统提示词、模型与基础问答

1. 打开 `{Endpoint}/debug/`，先在 **Models** 模块点击目标模型的「测试」按钮，确认上游 LLM 接口返回 `ok: true` 及正常延迟。
2. 切回 **Chat** 模块，发起对话；通过 OTel 链路追踪或 SSE `MODEL_CALL_END` / `AGENT_END` 帧核对：
   - 系统提示词是否与 `AGENTS.md` 一致；
   - 思维链（`THINKING_BLOCK_*`）与阶段进度（`stage_progress`）是否按预期输出；
   - 末帧 `AGENT_END` 的 `usage`（`input_tokens` / `cached_tokens` / `output_tokens`）与 `elapsed_ms`。

### 3.2 验证 MCP 工具与三态权限（HITL）

1. 在 **Tools** / **MCP** 模块确认目标 MCP Server 已连接且所需工具均已注册（未被 `ActiveMCP.json` 或 `deniedTools` 误排除）。
2. 在 **Chat** 中触发一个 `allow` 工具，确认工具行展示人可读摘要（`tool_call_summary`）与输出预览（`tool_result_preview`）。
3. 触发一个 `ask` 工具，确认：
   - 对话暂停并弹出确认卡片（展示工具名与完整入参）；
   - 点击「批准」后流无缝恢复并完成工具执行；点击「拒绝」后模型收到拒绝反馈并礼貌告知用户。
4. 如修改了 PVC 上的 `mcp-configs` 或 `AGENTS.md`，直接调用 `POST /admin/reload?scope=auto` 热加载，无需重启 Pod 即可在下一轮对话验证。

### 3.3 验证文件上传、产物交付与沙箱

1. 在 **Chat** 输入框上传测试文件（如 `.csv` / `.xlsx` / `.txt`），确认 `POST /files/upload` 返回 `file_id`。
2. 要求 Agent 分析文件并调用 `present_file` 输出汇总文件，确认流中收到 `file_ready` 卡片且点击下载无 404。
3. 若开启了 OpenSandbox 沙箱，要求 Agent 执行一段 Python/Shell 脚本，在 **Sandbox** 模块观察容器拉起与命令执行结果。

### 3.4 使用运营监控页（`/monitor/`）排查线上问题

访问 `{Agent Endpoint}/monitor/`（独立只读页，适合分享给运营与测试）：
- 顶部查询栏按 `user_id`（精确）与起止时间限定范围，未填用户 = 全部用户；顶栏提供 近 1 小时 / 今天 / 近 7 天 / 近 30 天 快捷范围切换按钮，默认选中**今天**（当天 00:00~23:59，自然日对齐）且刷新页面保留当前时间筛选（点「重置」恢复默认）；API 直连时服务端 `from` 缺省仍取 now-1 天；会话列表 / 对话日志 / 工具调用三个视图与顶部指标卡共用该范围。
- 顶部指标卡：用户数 / 会话数 / 新增会话 / 轮次 / 回答 / 消息 / 工具调用 / 异常会话（工具失败）/ 待确认会话（HITL，实时状态，只随 user 过滤、不受时间窗截断）/ 问题会话（前两者并集），随查询范围联动（`GET /debug/monitor/overview`）。
- 会话列表视图勾选「只看异常」（`onlyProblem=true`）快速定位出错对话，点击即可回放完整问答并复制每轮的 `trace_id` 去链路追踪平台（如 Jaeger）深度排障。
- 对话日志视图支持按关键词全文检索历史问答内容（`GET /debug/monitor/messages`）。
- 「导出问答 CSV」（`GET /debug/monitor/qa-export`）：按当前用户/时间范围导出提问与回答（对话日志视图下另按内容关键词过滤），UTF-8 BOM + RFC4180、Excel 可直接打开，单次上限 5000 轮（另含 20 万行扫描上限），触顶提示缩小范围。

---

## 4. 常用 cURL 冒烟验证脚本

假设环境变量已配置（如网关开启 `enforce` 鉴权，请附带 `Authorization: Bearer ak-...`）：

```bash
export AGENT_BASE="http://100.66.1.5:8911/agent/my-agent"
export API_KEY="ak-your-api-key"
export USER_ID="u-test-1"
```

### 4.1 健康检查、元数据与工具清单

```bash
# 1. 健康检查
curl -s "$AGENT_BASE/health" | jq .

# 2. 完整元数据（含技能、工具、模型、协议开关）
curl -s "$AGENT_BASE/metadata?includeDetails=true" | jq .

# 3. 查看全部工具（含 MCP + 自定义 + SDK 内置 + 会话可控清单）
curl -s "$AGENT_BASE/tools?includeInternal=true" | jq .
```

### 4.2 发起 SSE 对话与单轮停止

```bash
# 发起新会话（不传 sessionId 自动生成，首帧返回 session_created）
curl -N -X POST "$AGENT_BASE/threads/chat" \
  -H "Authorization: Bearer $API_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -H "X-User-Id: $USER_ID" \
  -d '{"message":"你好，请介绍一下你能做什么"}'

# 协作式停止正在运行的轮次（替换 {SID} 为实际 sessionId）
curl -s -X POST "$AGENT_BASE/threads/{SID}/stop" \
  -H "Authorization: Bearer $API_KEY" \
  -H "X-User-Id: $USER_ID" | jq .
```

### 4.3 查询状态、断连续传与 HITL 确认

```bash
# 查询当前轮次状态（working / waiting_confirm / completed / interrupted / idle / failed）
curl -s "$AGENT_BASE/threads/{SID}/status" \
  -H "Authorization: Bearer $API_KEY" \
  -H "X-User-Id: $USER_ID" | jq .

# 从游标 seq=10 续传 SSE 事件流
curl -N "$AGENT_BASE/threads/{SID}/subscribe?afterSeq=10" \
  -H "Authorization: Bearer $API_KEY" \
  -H "X-User-Id: $USER_ID"

# 批准 HITL 挂起工具并继续流式输出
curl -N -X POST "$AGENT_BASE/threads/{SID}/confirm-stream" \
  -H "Authorization: Bearer $API_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -H "X-User-Id: $USER_ID" \
  -d '{"results":[{"tool_call_id":"call-abc","confirmed":true,"accept_rule":false}]}'
```

### 4.4 热加载 OAF 配置

```bash
curl -s -X POST "$AGENT_BASE/admin/reload?scope=auto" \
  -H "Authorization: Bearer $API_KEY" | jq .
```

---

## 5. 高频故障与排错速查表

| 现象 / 报错 | 常见原因 | 排查与解决方法 |
|-------------|----------|----------------|
| **Pod 反复 `OOMKilled` 或启动失败** | 创建时误选了 `micro`（256Mi）规格；或 `LLM_*` / 协议 Token 必填环境变量缺失 | 在控制台改选 `small`（1核 2G）及以上规格重发布；查看详情页事件时间线与 Pod 日志确认缺失键 |
| **调用返回 `401` 或 `403`** | 网关开启 `ROUTER_AUTH_MODE=enforce` 时未带有效 `Authorization: Bearer`；或 API Key 绑定了其他 Agent 作用域/已吊销 | 在 Agent 详情 →「调用凭证」重新核对或签发作用域匹配的 API Key |
| **历史查询/删除/确认返回 `404`** | 请求的 `X-User-Id` 与创建该会话时的用户不一致（会话归属校验失败，故意返回 404 防越权探测） | 确认同一会话全程使用同一 `X-User-Id`（网关开启时以网关注入的 `u-{uid}` 为准，客户端自报头会被覆盖） |
| **MCP 工具列表为空或调用报错** | MCP Server 网络不可达（默认 fail-soft 不阻断启动）；或 `ActiveMCP.json` / `deniedTools` 排除了该工具；或 `userHeaders` 缺失必填头触发 `deny` | 查看 `/mcp` 与 `/admin/reload` 状态；检查 Pod 网络连通性与 `config.yaml` 的 `userHeaders.on-missing` 配置 |
| **会话发新消息报错 `turn_pending_confirm` / 挂起卡死** | 上一轮触发了 HITL `permission_ask` 尚未处理 | 先查 `GET /threads/{sid}/status` 和 `/history` 获取 `pendingConfirm`，调用 `/confirm-stream` 批准或拒绝后再发新消息 |
| **A2A 通道调用变更类工具失败** | A2A JSON-RPC 通道不支持 `ask` 权限工具（挂起态无法经 A2A 批准） | 含 `ask` 工具的交互必须走 Durable SSE（`/threads/chat` + `/confirm-stream`）或 AG-UI（`/agui/runs`） |
| **SSE 断连后 `/subscribe` 续传不到事件** | 集群内未正确配置 `AGENT_REDIS_URL`（默认指向 Pod 本地 `localhost:6379` 导致事件未落 Redis） | 在服务 env 中配置正确的集群 Redis 地址（如 `redis://oaf-redis.agent-platform.svc.cluster.local:6379`）并重发布 |
| **文件下载链接点击 404** | 子路径 router 模式下前端重复拼接了 `/agent/{short}` 前缀，或直连模式下未拼接 `AGENT_BASE` | 按统一判别式处理：`url.startsWith(AGENT_BASE) ? url : AGENT_BASE + url` |
| **沙箱执行返回 `409` / `user_quota_exhausted`** | 该用户在当前 Agent 下并发活跃沙箱数达到 `SANDBOX_USER_QUOTA` 上限（默认 5） | 等待空闲沙箱释放/超时，或在运维侧按需调大 `SANDBOX_USER_QUOTA` |
| **HTTP 明文 LLM 接口报 400 非法 JSON** | 旧版或第三方客户端发了 `Upgrade: h2c` 头；当前框架已固定 LLM HttpClient 为 HTTP/1.1 | 确认使用最新 `agent-framework` 镜像，并通过 **Models → 测试** 验证上游响应 |
