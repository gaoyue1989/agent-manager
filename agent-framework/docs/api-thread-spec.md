# 会话管理 API 对接规范

> 版本：v1.4 | 更新：2026-12-14
>
> **现状核对（2026-12-14，V29/655cc52a 后）**：本版增量——§2.4 新增会话协议锁定（V29
> `session_user.protocol`，跨协议两种拒绝形态：HTTP 409 JSON / AGUI run 的 SSE RUN_ERROR 帧）；
> §3.6 响应示例与字段注补 `protocol`；错误码表补 `protocol_mismatch` 行。
>
> **现状核对（2026-10-01，master `4a4dea8`）**：本版增量——ASKING 拒绝机制更新为 `/chat` 入口
> 预检 `turn_pending_confirm`（2026-09-27 起）；`/subscribe` 明确不读 `Last-Event-ID`；
> §3.1 示例去除 `/chat` 不发的 `done` 帧；补 `subagent_exposed` 事件与远程转发标注
> （`source`/`taskId`/`parentSessionId`）；`/status` 的 `pending_confirm` 补远程确认行口径。
>
> **上一版核对（2026-09-26，master `a263b92`）**：补入 `interrupted` 态、
> `tool_call_summary` / `tool_result_preview` 两个合成帧、`/status` 的 503 分支，
> 以及 §二「ASKING 挂起期限制」（此前 e2e-ci-plan §11 缺陷 D4 标为「`api-thread-spec` 描述待更新」，本版已补）。
> 范围限定为**会话域契约**；`/skills/*`、`/models` CRUD 等非会话端点见 [api.md](api.md)。
> 面向使用者的上手流程见 [agent-creation-guide.md](agent-creation-guide.md)。

## 一、接口总览

| 方法 | 路径 | 说明 | Content-Type |
|------|------|------|-------------|
| POST | `/threads/chat` | 发送对话消息（SSE 流式响应，sessionId 在请求体） | `text/event-stream` |
| POST | `/threads/{sessionId}/confirm-stream` | HITL 确认恢复（SSE 流式响应） | `text/event-stream` |
| POST | `/threads/{sessionId}/confirm` | HITL 确认恢复（同步 JSON 响应） | `application/json` |
| GET | `/threads/{sessionId}/subscribe` | SSE 断连续传 | `text/event-stream` |
| GET | `/threads/{sessionId}/status` | 查询 turn 状态 | `application/json` |
| GET | `/threads/{sessionId}` | 会话详情（元信息+消息历史） | `application/json` |
| GET | `/threads/{sessionId}/history` | 历史消息 | `application/json` |
| GET | `/threads/{sessionId}/llm-calls` | LLM 调用记录 | `application/json` |
| GET | `/threads` | 会话列表 | `application/json` |
| DELETE | `/threads/{sessionId}` | 删除会话（级联清理所有关联数据） | `application/json` |
| PATCH | `/threads/{sessionId}` | 更新会话（重命名 + 会话模型切换，见 §3.8） | `application/json` |
| GET | `/models` | 可选模型列表（会话模型选择器数据源，见 §3.8） | `application/json` |

---

## 二、公共约定

### 2.1 用户身份

优先级：`X-User-Id` 请求头 > 请求体 `userId` 字段 > 默认值 `debug-user`

```
X-User-Id: user-123
```

工作伙伴场景支持复合身份 `u-{uid}__{buddyKey}`（正则 `^u-\d+(__[a-z0-9][a-z0-9_-]{0,63})?$`），框架以完整值隔离会话、L4 技能、记忆与沙箱工作区，并原样透传给下游 MCP Server（详见 `docs/buddy-service-integration.md`）。

### 2.1.1 会话归属校验（2026-10-18 起，issue #158）

所有按 `sessionId` 操作的端点（history / 详情 / 删除 / PATCH / llm-calls / subscribe /
status / confirm / confirm-stream / chat 续聊）先查 `session_user` 归属：

- 请求者身份解析与 §2.1 同口径（`X-User-Id` 头 > body `userId` > `debug-user`）；
- 会话无归属行（存量会话）放行；有归属行且 ≠ 请求者 → **404** `thread_not_found`
  （不泄露会话存在性）；无头请求视作 `debug-user`，不能访问真实用户会话（fail-closed）；
  2026-10-18 修订：模型绑定/标题 PATCH 先于首聊时由单列 upsert 补建的**占位行**
  （`user_id='unknown'`）不构成归属主张，同样放行——首个真实身份的 chat 认领该行
  （MOD6 场景回归钉）；SSE 端点（subscribe/confirm-stream）的 404 以**同步
  ResponseStatusException** 表达（先于流式响应提交；错误信号形态会因响应已提交落 500，
  且全局兜底异常处理器须对 `ResponseStatusException` 透传状态码）；
- `/chat` 续聊他人会话同样拒绝（error 帧 `thread_not_found`），且**不会**改写会话归属
  （旧实现的 upsert ON DUPLICATE KEY 会把他人会话夺到请求者名下）。

接入方（网关/前端）应始终透传 `X-User-Id`；调试页以选中 userId 填充该头。

### 2.2 sessionId 规则

- 由前端生成（建议 `crypto.randomUUID()`）
- 同一 `sessionId` 反复调 `/chat` = 继续同一会话（自动带记忆）
- 换 `sessionId` = 新会话（无历史）
- 路径中不允许包含 `/`、`\`、`:`（后端自动 sanitize）

### 2.3 Turn 串行保证

同一 `sessionId` 同时只能有一个 turn 在执行。如果上一次还没完成就发新消息，SSE 会返回：

```json
{"type":"error","error":"turn_in_progress: session 'xxx' has an active turn and queue timeout reached"}
```

**前端必须等本轮终态后再发下一条消息。**（终态是 `AGENT_END` / `error` / `permission_ask` / `cancelled`；
`POST /threads/chat` 收到 `AGENT_END`（携带本 turn 的 usage 求和与 elapsed_ms）后流直接关闭，
**不发 `done` 帧**，`done` 只由 `/subscribe` 补发。）

**ASKING 挂起期限制（e2e 缺陷 D4 的契约澄清）：**

`permission_ask` 挂起时，**Turn 租约已释放但 SDK 会话处于 ASKING 状态**。此时对新 turn 发消息，
会被 `/chat` 入口的 **ASKING 预检**拒绝（error 帧 `turn_pending_confirm`，文案含 `ASKING` 字样；
此前为 SDK 会话级守卫拒绝，入口预检后 SDK 路径不再触达），而不是进入排队。

这不是 Turn 租约能覆盖的范围——租约模型假设「执行中不可打断」，而 HITL 是「主动让出执行权等待外部输入」。
因此客户端的正确做法是：**收到 `permission_ask` 后必须走 confirm 流程，在确认完成前不要发新消息。**

E2E 的 H6 场景按此真实行为断言，不按「排队后成功」断言。

### 2.4 会话协议锁定（V29，2026-12-14 起）

会话在**首次入口请求**即锁定协议并落库 `session_user.protocol`（Flyway V29，列 DEFAULT
`'native'`）：`/chat` 首聊 upsert `native`；AGUI 首 run upsert `agui`。此后跨协议调用一律拒绝，
**两种拒绝形态**：

- **HTTP 409 `protocol_mismatch`**：`/chat`、`/threads/{sid}/subscribe`、`/threads/{sid}/confirm`、
  `/threads/{sid}/confirm-stream` 与 `GET /agui/threads/{tid}/events` 经全局异常处理器统一返回
  CONFLICT，响应体 `{"error":"protocol_mismatch","message":"…","sessionProtocol":"…"}`；
- **AGUI run 的流内 RUN_ERROR 帧**：`POST /agui/runs` 对 native 会话返回 HTTP 200 的 SSE 流，
  流内 `{"type":"RUN_ERROR","code":"PROTOCOL_MISMATCH","message":"protocol_mismatch: …"}`（非 HTTP 409）。

只读端点（history / status）与单轮停止（`POST /threads/{sid}/stop`）跨协议通用。
**客户端应按 `GET /threads` 响应的 `protocol` 字段选择正确入口**（`native` → `/threads/chat`，
`agui` → `/agui/runs`），不要混用两套入口调同一会话。

---

## 三、接口详情

### 3.1 POST /threads/chat — 发送消息

**请求体：**

```json
{
  "message": "帮我分析一下销售数据",     // 必填（或 fileIds 至少一项）
  "userId": "user-123",                 // 可选，X-User-Id 优先
  "sessionId": "my-session-1",          // 可选，省略则自动生成 UUID 并首发 session_created
  "fileIds": ["file-abc", "file-def"],  // 可选，上传文件 ID
  "model": "3f1c...",                   // 可选，会话模型（GET /models 的 id，见 §3.8；缺省=不改变绑定）
  "skills": ["refund", "order"],        // 可选，本轮可用技能白名单（缺省=全部；[] = 无技能；仅本轮生效，不落库不跨轮沿用）
  "systemPrompt": "你是发布评审专家…"  // 可选，本轮动态人设提示词（≤65536 字符，HITL 恢复自动继承）
}
```

**响应：** SSE 事件流（`text/event-stream`）

```
id: 1
data: {"type":"AGENT_START","id":"evt-1","replyId":"rid-xxx"}

id: 2
data: {"type":"MODEL_CALL_START","id":"evt-2","replyId":"rid-xxx"}

id: 3
data: {"type":"TEXT_BLOCK_DELTA","id":"evt-3","delta":"你","replyId":"rid-xxx","blockId":"blk-1"}

id: 4
data: {"type":"TEXT_BLOCK_DELTA","id":"evt-4","delta":"好","replyId":"rid-xxx","blockId":"blk-1"}

id: 5
data: {"type":"TOOL_CALL_START","id":"evt-5","toolName":"read_file","toolCallId":"tc-1","replyId":"rid-xxx"}

id: 6
data: {"type":"TOOL_CALL_DELTA","id":"evt-6","delta":"{\"path\":\"data.csv\"}","toolCallId":"tc-1","toolCallName":"read_file"}

id: 7
data: {"type":"TOOL_CALL_END","id":"evt-7","toolCallId":"tc-1","toolCallName":"read_file"}

id: 8
data: {"type":"TOOL_RESULT_START","id":"evt-8","toolCallId":"tc-1","toolCallName":"read_file"}

id: 9
data: {"type":"TOOL_RESULT_TEXT_DELTA","id":"evt-9","delta":"文件内容...","toolCallId":"tc-1","toolCallName":"read_file"}

id: 10
data: {"type":"TOOL_RESULT_END","id":"evt-10","state":"SUCCESS","toolCallId":"tc-1","toolCallName":"read_file"}

id: 11
data: {"type":"MODEL_CALL_END","id":"evt-11","inputTokens":500,"outputTokens":200,"totalTokens":700}

id: 12
data: {"type":"AGENT_END","id":"evt-12","replyId":"rid-xxx"}
```

> **注意：** `/chat` 收到 `AGENT_END` 后流直接关闭，**不发 `done` 帧**（见 §4.1 `done` 行）。

#### HITL 场景（工具需人工确认）

当 Agent 请求确认时，SSE 会发 `permission_ask` 事件代替 `done`：

```
id: 8
data: {"type":"permission_ask","id":"evt-8","reply_id":"rid-xxx","tool_calls":[{"tool_call_id":"tc-2","name":"execute","input":{"command":"rm -rf /tmp/test"}}]}
```

此时前端弹出确认卡片，用户点击批准/拒绝后调用 `confirm-stream`。

> **通道限制**：以上 HITL 确认流仅覆盖本 HTTP threads 链路。A2A（`message/send`）通道不支持 ask 工具——挂起态不落平台 confirm_context，无法经 A2A 批准，同会话后续请求会持续 `IllegalStateException`。变更类操作请使用本链路（该限制已声明在 `/.well-known/agent-card.json` 的 description）。

#### 排队等待

如果当前有其他 turn 在执行，SSE 会持续发 waiting 帧保持连接：

```
data: {"type":"waiting"}
```

### 3.2 POST /threads/{sessionId}/confirm-stream — 确认恢复

**请求体：**

```json
{
  "results": [
    {
      "tool_call_id": "tc-2",
      "confirmed": true,
      "accept_rule": false
    }
  ]
}
```

**响应：** 与 `/chat` 相同格式的 SSE 流。

### 3.3 GET /threads/{sessionId}/subscribe — 断连续传

页面刷新后，用 `afterSeq` 查询参数续传（**不读 `Last-Event-ID` 请求头**，原生 `EventSource`
自动重连对本端点无效）：

```
GET /threads/my-session-001/subscribe?afterSeq=13
```

- `afterSeq`：上次收到的最后一个事件 ID，从该位置之后回放
- `replyId`（可选）：仅订阅指定 turn 的事件

如果 turn 已完成，回放历史后追加 `done` 帧并关闭。

### 3.4 GET /threads/{sessionId}/status — 查询状态

**响应：**

```json
{
  "session_id": "my-session-001",
  "state": "working",
  "latest_event_seq": 42,
  "reply_id": "rid-xxx",
  "pending_confirm": ""
}
```

| state | 含义 |
|-------|------|
| `working` | Agent 正在执行 |
| `completed` | Turn 已完成 |
| `waiting_confirm` | 等待人工确认（`pending_confirm` 非空） |
| `idle` | 空闲，等待用户输入 |
| `interrupted` | 有事件但**无租约、无待确认**——执行副本崩溃或被抢占（2026-09 起新增的第 5 态） |
| （不新增态） | 用户停止的 turn 以 `cancelled` 收尾，`/status` 归为 `completed`；history 对应消息带 `stopped: true` |

> `pending_confirm`：与 `/history` 同口径取 FIFO 头，本地 HITL 行或远程确认行
> （远程行 additive 附 `confirm_key` / `remote_task` 字段，2026-09-29 起）。

**503 分支（事件存储不可用）：**

```json
HTTP/1.1 503
{"error":"event_store_unavailable"}
```

MySQL / Redis 任一不可用都会显式报错，而不是假装 idle。**客户端必须保留本地游标、不得重置为 0**，
否则会触发整场重放。前端需自行区分 503 与「真的没有事件」。

### 3.5 GET /threads/{sessionId} — 会话详情

**响应：**

```json
{
  "session_id": "my-session-001",
  "user_id": "user-123",
  "updated_at": "2026-09-10T10:30:00",
  "title": "销售数据分析",
  "model": "",
  "pendingConfirm": null,
  "files": [
    {"type": "file_ready", "file_id": "f-1", "file_name": "report.xlsx",
     "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
     "size": 12345, "download_url": "/files/f-1", "reply_id": "reply-001"}
  ],
  "messages": [
    {"role": "user", "content": "帮我分析一下销售数据"},
    {"role": "assistant", "content": "好的，让我读取数据文件..."}
  ]
}
```

### 3.6 GET /threads — 会话列表

```
GET /threads?userId=user-123
```

**响应：**

```json
[
  {
    "session_id": "my-session-001",
    "thread_id": "001",
    "user_id": "user-123",
    "title": "销售数据分析",
    "model": "3f1c...",
    "protocol": "native",
    "updated_at": "2026-09-10T10:30:00"
  },
  {
    "session_id": "my-session-002",
    "thread_id": "002",
    "user_id": "user-123",
    "title": "",
    "model": "",
    "protocol": "native",
    "updated_at": "2026-09-09T15:00:00"
  }
]
```

> `title`：手动重命名或**系统模型自动生成**（新会话首条消息后异步生成，≤20 字，已有标题不覆盖）；
> `model`：会话绑定模型 id，空串 = 默认（系统）模型。
> `protocol`：会话协议标识（`native`|`agui`，Flyway V29，空/NULL 回落 `"native"`）；客户端应据此
> 选择正确入口，跨协议调用返回 409 `protocol_mismatch`（见 §2.4）。

### 3.7 DELETE /threads/{sessionId} — 删除会话

级联清理所有关联数据（agent_state、agent_fs、session_user、confirm_context、turn_lease、file_asset；session_event 已迁 Redis，对 `sess:{sid}:events` / `sess:{sid}:replies` 两把 key 做一次 `DEL`，删得的 key 数计入 rows_affected）。

**响应：**

```json
{
  "session_id": "my-session-001",
  "deleted": true,
  "rows_affected": 15
}
```

### 3.8 PATCH /threads/{sessionId} — 更新会话（重命名 + 会话模型切换）

**请求体：**

```json
{
  "title": "Q3 销售分析",
  "model": "3f1c..."
}
```

**响应：**

```json
{
  "session_id": "my-session-001",
  "title": "Q3 销售分析",
  "model": "3f1c..."
}
```

> `title` 存储在 `session_user.remark` 字段；`model` 存储在 `session_user.model` 列（均自动 DDL 添加）。

**会话模型（model 字段）语义** —— `/threads/chat` 的 `model` 与 PATCH 一致：

| 取值 | 行为 |
|------|------|
| 缺省 / `null` | 不改变会话绑定（PATCH 响应回显当前绑定） |
| `""` 或 `"system"` | 清除覆盖，回到默认（系统）模型 |
| 托管模型 id | 校验（存在且 enabled）→ 绑定该模型，**下一次模型调用生效**（含进行中 turn 的后续 ReAct 轮） |
| 未知 id / 已禁用 | `400` + `{"error":"unknown_model"|"model_disabled","message":"..."}`；chat 端点返回 SSE error 帧 |

模型列表数据源：`GET /models` → `{default_model, models:[{id, name, model_id, is_default, source, enabled}]}`；
托管模型的增删改与连接测试见 `/models` REST（debug 页「Models」模块）与
[session-model-switch-design.md](session-model-switch-design.md)。系统模型（`LLM_*`）只读，恒为标题生成与记忆压缩所用。

---

## 四、SSE 事件词表

### 4.1 完整事件类型

| type | 方向 | 关键字段 | 说明 |
|------|------|---------|------|
| `AGENT_START` | S→C | `replyId` | Turn 开始 |
| `AGENT_END` | S→C | `replyId` | Turn 结束 |
| `MODEL_CALL_START` | S→C | `replyId` | LLM 调用开始 |
| `MODEL_CALL_END` | S→C | `inputTokens`, `outputTokens`, `totalTokens` | LLM 调用结束 |
| `TEXT_BLOCK_START` | S→C | `replyId`, `blockId` | 文本块开始 |
| `TEXT_BLOCK_DELTA` | S→C | `delta`, `replyId`, `blockId` | 文本增量（逐 token） |
| `TEXT_BLOCK_END` | S→C | `replyId`, `blockId` | 文本块结束 |
| `THINKING_BLOCK_START` | S→C | `replyId`, `blockId` | 思维链开始 |
| `THINKING_BLOCK_DELTA` | S→C | `delta`, `replyId`, `blockId` | 思维链增量 |
| `THINKING_BLOCK_END` | S→C | `replyId`, `blockId` | 思维链结束 |
| `DATA_BLOCK_START` | S→C | `replyId`, `blockId` | 多模态数据块开始 |
| `DATA_BLOCK_DELTA` | S→C | `delta`, `replyId`, `blockId` | 多模态数据增量 |
| `DATA_BLOCK_END` | S→C | `replyId`, `blockId` | 多模态数据块结束 |
| `TOOL_CALL_START` | S→C | `toolName`, `toolCallId`, `replyId` | 工具调用开始 |
| `TOOL_CALL_DELTA` | S→C | `delta`, `toolCallId`, `toolCallName` | 工具输入参数增量 |
| `TOOL_CALL_END` | S→C | `toolCallId`, `toolCallName` | 工具调用结束 |
| `TOOL_RESULT_START` | S→C | `toolCallId`, `toolCallName` | 工具结果开始 |
| `TOOL_RESULT_TEXT_DELTA` | S→C | `delta`, `toolCallId`, `toolCallName` | 工具结果文本增量 |
| `TOOL_RESULT_DATA_DELTA` | S→C | `tool_call_id`, `tool_call_name`, `media_type`, `data`/`url` | 工具结果二进制增量（⚠️ **字段是 snake_case**，与同组 camelCase 事件不一致） |
| `TOOL_RESULT_END` | S→C | `state`, `toolCallId`, `toolCallName` | 工具结果结束。`state` ∈ `SUCCESS`/`ERROR`/`INTERRUPTED`/`DENIED`/`RUNNING` |
| `tool_call_summary` | S→C | `summary`, `toolCallId`, `toolName` | **合成帧**：工具调用中文摘要。HITL 恢复段 SDK 不重放 `TOOL_CALL_*`，框架按 `toolCallId` 在 `RESULT_END` 兜底补发 |
| `tool_result_preview` | S→C | `preview`, `toolCallId`, `toolName` | **合成帧**：工具结果预览（同上兜底机制） |
| `AGENT_RESULT` | S→C | `replyId` | 最终结果聚合（实测于 HITL 恢复段末尾、`AGENT_END` 之前） |
| `USER_CONFIRM_RESULT` | S→C | `replyId`, `confirmed` | HITL 确认结果落地（`confirm-stream` 恢复段首个业务事件） |
| `permission_ask` | S→C | `reply_id`, `tool_calls[]` | HITL 请求确认。**不携带 `suggested_rules`**（SDK `ToolUseBlock` 无此方法） |
| `file_ready` | S→C | `file_id`, `file_name`, `mime_type`, `size`, `download_url` | 产出文件就绪。`download_url` 恒为相对路径 `/files/{id}`，前端需拼 Base URL |
| `session_created` | S→C | `session_id` | **仅新会话首帧**（请求未传 `sessionId` 时）。回传的是 `PathSafe` 清洗后的值，应以此为准 |
| `waiting` | S→C | — | 排队等待租约，每 15s 一帧，最多等 120s |
| `error` | S→C | `error` | 错误（如 `turn_in_progress` 排队超时、`unknown_model`） |
| `done` | S→C | — | **仅 `/subscribe` 追到终态时补发**；`POST /threads/chat` **不发** `done` 帧（收到 `AGENT_END` 后流直接关闭） |
| `interrupted` | S→C | `reason:"turn_interrupted"` | **仅 `/subscribe` 补发**：执行副本崩溃，本 turn 无法继续 |
| `cancelled` | S→C | `reason:"user_stopped"` | **用户停止**（`POST /threads/{sid}/stop` 生效）：排在 `AGENT_END` 之前；排队 turn 被停止时直接收流（不落库） |
| `subagent_exposed` | S→C | `subagent_id`, `agent_id`, `session_id`, `label` | 子 agent 调用收口（`AgentSpawnTool` 结果返回时发出，snake_case，2026-09-30 起） |

> 合成帧（`tool_call_summary` / `tool_result_preview` / `file_ready`）经 `emitSynthetic` 落库后广播，
> **支持断线回放**——刷新页面能从历史里完整重建工具气泡。
>
> **远程转发标注（2026-09-30 起）：** 远程子 agent 事件经 SDK 回流 lead 的 SSE 时，additive 附
> `source`（lead 自身事件恒无此字段）、`taskId`、`parentSessionId`——前端据此路由进「远程调用面板」；
> 转发的 `AGENT_END` 只代表子任务终点，**不关闭主 turn 流**。

### 4.2 心跳

无业务事件时，服务端每 20s 发送 SSE comment 帧：

```
: hb
```

前端忽略即可，作用是防止 Nginx/CDN 的 60s 读超时断连。

间隔由 `AGENT_SSE_HEARTBEAT_SECONDS` 控制（默认 20）。心跳帧**没有 `id:` 行**，不推进游标。

---

## 五、前端状态机

```
                    ┌──────────────┐
                    │    IDLE      │ ← 初始 / 收到 error / 收到 AGENT_END
                    └──────┬───────┘
                           │ 用户发送消息
                           ▼
                    ┌──────────────┐
               ┌──▶│   WORKING    │◀──┐
               │   └──────┬───────┘   │
               │          │           │
               │   ┌──────▼───────┐   │
               │   │WAITING_CONFIRM│   │ 用户 confirm
               │   └──────┬───────┘   │
               │          │           │
               │   用户 confirm       │
               │          │           │
               │          └───────────┘
               │
          error/abort
               │
               ▼
         回到 IDLE

  ┌──────────────┐
  │ INTERRUPTED  │ ← 收到 interrupted 帧，或 /status 返回 state=interrupted
  │ 执行副本崩溃  │   展示中断态，允许用户重发
  └──────────────┘
```

`/status` 的 `state` 与前端状态机的映射：`idle`→IDLE、`working`→WORKING、
`waiting_confirm`→WAITING_CONFIRM、`interrupted`→INTERRUPTED、`completed`→回放历史后进 IDLE。

---

## 六、刷新恢复流程

```
页面加载
  │
  ├── 1. 从 localStorage 取 sessionId
  │
  ├── 2. GET /threads/{sessionId}/status
  │     │
  │     ├── state=idle/completed
  │     │     → GET /threads/{sessionId} 还原消息，等待用户输入
  │     │
  │     ├── state=working
  │     │     → GET /threads/{sessionId} 还原消息
  │     │     → GET /threads/{sessionId}/subscribe?afterSeq=N 续传 SSE
  │     │
  │     └── state=waiting_confirm
  │           → GET /threads/{sessionId} 还原消息 + pendingConfirm
  │           → 弹出确认卡片
  │
  └── 3. 无 sessionId → 生成新的，展示空会话
```

> **说明（2026-10-12）**：turn 执行中（`state=working`）`GET /threads/{sessionId}` 已能还原
> **本回合用户提问**——回合起始归档中间件（`TurnInputArchiveMiddleware`）在输入确定、尚未
> 执行时即把用户输入写入 `session_message`，不再等到整轮结束。助手回复仍由 `/subscribe`
> 续传增量补齐（历史回放不含未完成消息，见 `assistant` 落库时机）。修复前该窗口内历史恒空，
> 刷新后连用户自己的提问都看不到。
>
> **失败留痕（2026-10-12）**：若 turn 以 `error` 终态结束（如模型网关 503 重试耗尽），服务端
> 会把 `⚠️ 本次执行失败：<原因>` 以一条 `role=assistant` 消息写入 `session_message`——刷新后
> `GET /threads/{sessionId}/history` 直接可见失败提示，不再只剩「孤儿提问」。`/status` 此时为
> `idle`（turn 已结束，无可续传），前端据历史里的失败消息渲染即可。

---

## 七、错误码

| HTTP | SSE error | 说明 |
|------|-----------|------|
| 400 | `message or fileIds is required` | 请求体缺少 message 和 fileIds |
| 400 | `unknown_model` / `model_disabled` | 会话 `model` 参数指向未知或已停用的托管模型 |
| 404 | `thread_not_found` | 会话不存在或非归属用户（归属校验，issue #158；响应体 `{"error":"thread_not_found"}`，SSE 端点以 404 状态码表达） |
| 404 | `confirm_context_not_found` | 确认上下文不存在或已过期 |
| 409 | `confirm_already_consumed` | 确认已被处理 |
| 409 | `turn_in_progress` | 会话正在执行中，等本轮终态后重试 |
| 409 | `protocol_mismatch` | 会话协议锁定拒绝（V29）：`/chat`、`/subscribe`、`/confirm`、`/confirm-stream` 与 `GET /agui/threads/{tid}/events` 跨协议调用返回 HTTP 409，响应体 `{"error":"protocol_mismatch","message":"…","sessionProtocol":"…"}`；`POST /agui/runs` 的跨协议拒绝是 HTTP 200 SSE 流内的 RUN_ERROR 帧（`code="PROTOCOL_MISMATCH"`），非 409。按 `/threads` 的 `protocol` 字段选择正确入口（见 §2.4） |
| — (SSE error 帧) | `turn_pending_confirm` | 会话挂起等待人工确认，新 turn 入口预检拒绝（先走 confirm 流程再发新消息） |
| 503 | — | `GET /status` 事件存储不可用，响应体 `{"error":"event_store_unavailable"}`（保留本地游标，勿重置） |
| 500 | `error` | 服务端内部错误 |

---

## 八、注意事项

1. **不能用 EventSource** — `/chat` 是 POST 请求，`EventSource` 只支持 GET。用 `fetch` + `ReadableStream` 消费。

2. **必须等本轮终态** — `/chat` 不发 `done` 帧，连续发消息必须等 `AGENT_END`（或 `error` / `permission_ask` 走完 confirm 流程）后再发，否则会收到 `turn_in_progress`（排队超时）或 `turn_pending_confirm`（ASKING 挂起预检拒绝）错误。

3. **sessionId 持久化** — 存 `localStorage`，刷新后能恢复。换 sessionId = 新会话。

4. **上下文压缩** — 超过 30 条消息自动压缩，保留语义但不保留原文。重要信息建议用户主动保存。

5. **会话保留期** — `agent_state` 默认 7 天，过期后由每日定时清理；`session_event`（Redis）留存 = 每次**写入续期**的 7 天 TTL 与单 session 25 万条上限取小，即「最后一次写入后 7 天」，不参与每日清理。`session_user` 映射同步清理。

6. **文件上传** — 先调 `POST /files/upload` 获取 `fileId`，再在 `/chat` 的 `fileIds` 中引用。

7. **CORS** — 如前后端分离部署，需配置 CORS 允许 `text/event-stream` 响应头。
