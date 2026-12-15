# Agent Framework — 前端对接接口文档（SSE 模式）

**版本:** v3.0.0 | **架构:** 无状态单次流 SSE（Durable SSE，native + AG-UI 双协议面）
**Base URL:** `http://{host}:8100`
**Content-Type:** 请求 `application/json`（文件上传 / zip 技能上传为 `multipart/form-data`）；SSE 响应 `text/event-stream`
**复核日期:** 2026-12-15（master @ `b81a32ba`，按 `controller/`、`AgentEventSseSerializer`、`application.yml` 与 Flyway 迁移逐项重核）

> **通用请求头：**
> - `X-User-Id`：网关注入的用户标识，优先于请求参数/请求体 `userId`；缺省回落 `debug-user`。支持复合伙伴身份 `u-{uid}__{buddyKey}`（正则 `^u-\d+(__[a-z0-9][a-z0-9_-]{0,63})?$`）。
> - `X-Forwarded-Prefix`：子路径部署时由代理注入（如 `/agent/{short}`），用于 `GET /` 的 `endpoints`/`base_url`、Agent Card `url`、`file_ready.download_url` 及历史文件卡片 `download_url`。
> - 会话归属：已存在会话只允许归属用户访问；非归属用户按端点约定返回 404 `thread_not_found`（不泄露存在性）。
> - 会话创建即锁定协议（`native` / `agui`，Flyway V29），跨协议调用返回 HTTP 409 `protocol_mismatch`（见 §1.4）。

> **本版变更（v3.0.0）**：逐端点重核并补齐 —— per-turn `systemPrompt`（门控 + 追加语义 + HITL 快照）、`outputSchema`/`structured_output`、`model` 三态与 `structuredOutputMode`、`presetTurn`、`skills`/`tools` 白名单及 `/tools` 的 `fullName`/`sessionControllable`/`sessionTools`、`/skills/users/*`（含 `validate`）、`/skills/batch`、会话上下文注入、单轮停止、文件归档与 Range/CSP、AG-UI 默认开启与 V29 协议锁定、错误码/事件词表/时序示例更新；修正旧版 `systemPrompt`「覆盖」表述、`/status` 六态与 `stopping`、上传状态机、前端 SSE 分包解析示例与章节编号。

---

## 目录

1. [概述与核心概念](#1-概述与核心概念)
2. [SSE 对话接口](#2-sse-对话接口)
3. [HITL 人工确认接口](#3-hitl-人工确认接口)
4. [会话管理接口](#4-会话管理接口)
5. [文件上传下载接口](#5-文件上传下载接口)
6. [Agent 信息接口](#6-agent-信息接口)
7. [工具与 MCP 接口](#7-工具与-mcp-接口)
8. [Skill 管理与 /引用接口](#8-skill-管理与-引用接口)
9. [SSE 事件词表（常用）](#9-sse-事件词表常用)
10. [模型管理接口](#10-模型管理接口)
11. [运维与辅助接口](#11-运维与辅助接口)
12. [错误处理](#12-错误处理)
13. [前端对接指南](#13-前端对接指南)
14. [数据表参考](#14-数据表参考)
15. [AG-UI 协议输出面](#15-ag-ui-协议输出面)
- [附录 A：完整 SSE 事件时序示例](#附录-a完整-sse-事件时序示例)
- [附录 B：阶段进度事件（Stage Progress）](#附录-b阶段进度事件stage-progress)
- [附录 C：前端相关配置速查](#附录-c前端相关配置速查)

---

## 1. 概述与核心概念

### 1.1 Durable SSE 架构

所有对话走 **POST 请求 + SSE 单次流**，事件经 EventBus 持久化到 Redis Streams 并广播，SSE 断连不影响 Agent 执行：

```
前端 ──POST /threads/chat (SSE)──▶ 服务端
       ├─ 抢 Turn 租约（排队时每 15s 发 waiting 帧）
       ├─ Agent 执行 → 事件写入 EventBus → 持久化到 Redis + 广播 → SSE 消费吐出
       └─ AGENT_END（流关闭信号）/ error / cancelled / permission_ask 挂起后收尾
（SSE 断连后可通过 GET /threads/{sid}/subscribe?afterSeq=N 在任意副本续传）
```

**核心特性：**

- **事件持久化**：事件写入 Redis Streams（`sess:{sid}:events`）与 reply 索引，SSE 断连后通过 `/subscribe` 回放 + 追赶；跨 Pod 任意副本可续传。
- **Turn 租约串行化**：同 session 并发请求自动排队（`waiting` 帧），默认等待 120s 超时返回 `turn_in_progress` error 帧；租约 TTL 60s、续租 20s。
- **HITL 暂停**：`permission_ask` 时确认上下文落库，释放租约等待确认；确认后走 `/confirm` 或 `/confirm-stream` 恢复。
- **心跳防超时**：SSE 空闲每 `AGENT_SSE_HEARTBEAT_SECONDS`（默认 20s）发送 `: hb` comment；`/subscribe` 回放后先发 `: connected` 就绪 comment。
- **双协议面**：native SSE（`/threads/chat` 等）与 AG-UI（`/agui/*`，默认开启）并存，会话创建时锁定协议，共享租约、确认上下文、历史与文件接口。

### 1.2 Session ID 格式与身份

- 业务 sessionId 为任意字符串（常见形态 `{tenant_prefix}:{threadId}` 或 `{slug}__{threadId}`），服务端经 `PathSafe.sanitize` 归一；不传则由服务端生成 UUID。
- 保留命名空间（不可作为普通会话 ID）：`u-*`（用户标识形态）、`debug-user`、`gw-*`（网关运行时会话）。
- 用户标识解析优先级：`X-User-Id` 请求头 > 请求参数/请求体 `userId` > `debug-user`；比较大小写不敏感（`utf8mb4_unicode_ci`）。`/skills/users/*` 强制要求 `X-User-Id`，缺失/非法返回 400。
- 会话归属存于 `session_user` 表；会话列表、历史、状态、确认、停止、文件归档、会话上下文均做归属校验。

### 1.3 SSE 数据格式

每帧格式：

```
id: 42
data: {"type":"TEXT_BLOCK_DELTA","session_id":"acme-test-agent:thread-1","delta":"Hello","replyId":"r1","blockId":"b1","id":"evt-001","turnId":"turn-uuid"}
```

- 所有事件均为 JSON，`type` 字段标识事件类型。
- **游标在 SSE `id:` 行**（信封 seq），`data` 里没有 `seq` 字段；`data.id` 是 SDK 事件 ID，两者不同。
- 经 EventBus 的每条 `data` 帧顶层恒带 `session_id`（前置校验失败的 `error` 帧也带）；非 delta 事件（里程碑/合成帧）additive 带 `turnId`（turn 信封 id，即 `/status.reply_id` 与 `/subscribe?replyId=` 的过滤口径）；delta 帧不注入 `turnId`。
- 控制帧（`session_created`/`waiting`/`done`/`interrupted`）与 `: connected` / `: hb` comment 帧**没有 `id:` 行**；真实事件帧带 `id:`。
- 断线后前端必须记录最后收到的 `id:` 作为 `afterSeq` 续传；**本服务不读 `Last-Event-ID`**。

### 1.4 会话协议绑定（Flyway V29）

- `session_user.protocol` 列取值 `native`（默认）或 `agui`。新会话首次经哪一面创建即绑定哪一面。
- native 会话调用 `/agui/runs`、`/agui/threads/{id}/events` 返回 HTTP 409 `{"error":"protocol_mismatch","message":"...","sessionProtocol":"native"}`。
- agui 会话调用 `/threads/chat`、`/threads/{sid}/subscribe`、`/threads/{sid}/confirm`、`/threads/{sid}/confirm-stream` 同样返回 HTTP 409 `protocol_mismatch`（`sessionProtocol:"agui"`）。
- `GET /threads`、`GET /threads/{sid}`、`/history`、`/status`、`/stop`、`/files/*`、`/mcp/*`、会话上下文、模型等协议无关接口双面共享。

---

## 2. SSE 对话接口

### 2.1 POST /threads/chat

单次流 SSE 对话端点（**native 面唯一对话入口**）。`sessionId` 在请求体中且可选：不传则自动生成 UUID，首个 SSE 事件为 `session_created`；传了则续接已有会话（需归属本用户且协议为 `native`）。

```
POST /threads/chat
Content-Type: application/json
Accept: text/event-stream
```

**请求头：**

| Header | 必填 | 说明 |
|--------|------|------|
| `X-User-Id` | ❌ | 用户标识（优先于 body `userId`）；支持 `u-{uid}__{buddyKey}` |
| `X-Forwarded-Prefix` | ❌ | 代理前缀，影响 `file_ready.download_url` |
| `reqHeader:<小写头名>` 声明的业务请求头 | ❌ | 例如代理传入的 `X-Tenant-Id`：仅当 OAF `mcp-configs/{server}/config.yaml` 的 `userHeaders` 声明了 `reqHeader:<小写头名>`（如 `reqHeader:x-tenant-id`）时按该白名单捕获该 HTTP 头并双通道注入对应 MCP server（headers/arguments）；未声明不捕获，值不落盘不进日志、不进 `_meta`；confirm 恢复与 AG-UI run 同规则 |

**请求体：**

```json
{
  "message": "你好",
  "userId": "alice",
  "sessionId": "acme-test-agent:thread-1",
  "model": "model-config-id",
  "fileIds": ["..."],
  "skills": ["refund"],
  "tools": ["query", "get_order"],
  "systemPrompt": "你是发布评审专家",
  "presetTurn": null,
  "outputSchema": null
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `message` | String | 与 `fileIds`/`presetTurn` 至少一项 | 用户消息（`fileIds` 非空时可为空） |
| `userId` | String | ❌ | 用户标识，默认 `debug-user`（`X-User-Id` 优先） |
| `sessionId` | String | ❌ | 会话 ID；省略自动生成 UUID |
| `fileIds` | String[] | ❌ | 先经 `POST /files/upload` 上传的文件 ID；注入会话工作区，图片内联为 ImageBlock |
| `model` | String | ❌ | 会话级模型选择（`model_config.id` 或 `system`）。缺省=不改变绑定；传值即绑定本会话并本 turn 生效；`""`/`"system"` 清除覆盖回默认；未知/禁用返回 error 帧 `unknown_model` / `model_disabled` |
| `skills` | String[] | ❌ | 本轮可用技能白名单：缺省=全部启用；`[]`=无技能；仅本轮生效、不落库、不跨轮沿用；未知技能名忽略、已禁用技能剔除（禁用优先） |
| `tools` | String[] | ❌ | 本轮可用 MCP + 自定义工具白名单：缺省=全部；`[]`=仅内置（内置工具恒可见，不受会话级控制，关闭走包级 `deniedTools`）；仅本轮生效、不落库；支持裸名或 `mcp__{server}__{tool}` 全名；可传清单见 `GET /tools` 的 `sessionTools` |
| `systemPrompt` | String | ❌ | 本轮动态系统提示词，经 `TurnSystemPromptMiddleware` **追加**到基础系统提示词之后（位于会话上下文注入之前），不替换基础提示词；仅 `AGENT_TURN_SYSTEM_PROMPT_ENABLED=true` 时生效（默认 `false`，关闭时忽略并打 WARN）；最大 65536 字符，超限返回 error 帧 `system_prompt_too_long`；HITL 挂起时持久化到 `confirm_context.system_prompt`（Flyway V25/V26），恢复流自动继承 |
| `presetTurn` | Object `{question, answer}` | ❌ | 预置一问一答轮：本轮不触达真实模型，`question` 作用户消息、`answer` 作助手消息写入会话；与 `message`（非空）/ `fileIds`（非空）/ `outputSchema` 互斥；缺失或空白报 `preset_turn_invalid`，冲突报 `preset_turn_conflict`；`skills`/`tools`/`systemPrompt` 对该轮无效；`model` 仍照常绑定会话 |
| `outputSchema` | Object | ❌ | 本轮结构化输出 JSON Schema：必须为非空 JSON 对象，序列化后 ≤ 32KB；非法报 `invalid_output_schema`，超限报 `output_schema_too_large`；与 `presetTurn` 冲突报 `preset_turn_conflict`。按当前生效模型的 `structuredOutputMode` 决定原生 `response_format` 或合成工具回落；`model`/`skills`/`tools`/`systemPrompt`/`fileIds` 照常生效；命中 ASK 工具时正常下发 `permission_ask` 并落确认上下文（恢复轮不再施加 `outputSchema`） |

**响应（SSE）：**

```
data: {"type":"session_created","session_id":"auto-uuid-xxx"}          ← 仅请求未传 sessionId
data: {"type":"AGENT_START","session_id":"...","created_at":1794389270601,"replyId":"r1","turnId":"r1"}
data: {"type":"waiting","session_id":"..."}                             ← 排队等待，每 15s 一帧
id: 10
data: {"type":"TEXT_BLOCK_DELTA","session_id":"...","delta":"Hello","replyId":"r1","blockId":"b1","turnId":"r1"}
id: 11
data: {"type":"AGENT_END","session_id":"...","replyId":"r1","turnId":"r1","usage":{"input_tokens":123,"cached_tokens":98,"output_tokens":45,"total_tokens":168,"model_calls":1},"elapsed_ms":4200}
```

**执行语义与边界：**

- 单次 POST 即完成整段执行，无需先建立订阅；事件经 EventBus 持久化并可被 `/subscribe` 回放。
- 同 session 并发请求自动排队（Turn 租约），排队期间每 15s 发 `waiting` 帧；等待超时 120s 返回 `turn_in_progress` error 帧。
- 会话处于 `waiting_confirm`（ASKING 挂起）时新 turn 在入口被拒绝：error 帧 `turn_pending_confirm`，需先确认。
- 会话归属校验失败（已存在会话非当前用户）：error 帧 `thread_not_found`；不写任何映射/模型绑定/标题。
- 协议不匹配（agui 会话）：HTTP 409 `protocol_mismatch`（不是 SSE 帧）。
- 沙箱配额预检满（`SANDBOX_LIFECYCLE_ENABLED=true` 且 `SANDBOX_USER_QUOTA>0`）：HTTP 409 JSON `{"code":"user_quota_exhausted","message":"...","quota":N,"bindings":[{"session_id":"...","expires_at":"...","state":"executing|confirm_holding","confirm_hold_expires_at":"..."}]}`；预检放行后竞态撞配额改为 SSE error 帧 `{"type":"error","code":"user_quota_exhausted","quota":N,"message":"...","bindings":[{"session_id":"...","expires_at":"...","turn_running":true|false}]}`。
- 新会话首个业务帧前发出 `session_created`；前置校验失败的 error 帧同样带 `session_id`（若未传 sessionId 则使用预生成 UUID）。
- 请求携带 `outputSchema` 且产出结构化结果时，在 `AGENT_RESULT` 后、`AGENT_END` 前发出合成帧 `structured_output`，`data` 为结构化结果，经 EventBus 落库可回放。

### 2.2 GET /threads/{sessionId}/subscribe

只读观察端点：不执行 Agent，仅从 Redis Stream 回放历史 + 追赶实时事件 + 读租约判定终态。可在任意副本订阅。

```bash
curl -sN -G "http://localhost:8100/threads/acme-test-agent:thread-1/subscribe" \
  --data-urlencode "afterSeq=42" \
  --data-urlencode "replyId=turn-uuid" \
  -H 'Accept: text/event-stream' \
  -H 'X-User-Id: alice'
```

**Query 参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `afterSeq` | Integer | ❌ | 回放游标（严格大于该 seq），默认 0 = 从头回放整个会话 |
| `replyId` | String | ❌ | 只回放/订阅指定 turn（**turn 信封 id**，= `/status.reply_id` / 非 delta 帧的 `turnId`）；与帧内 SDK 级 `replyId` 不是同一个值 |

**响应行为：**

- **Turn 进行中**：先回放 `afterSeq` 之后历史，再发 `: connected` 就绪 comment，随后按游标追赶实时事件（观察者路径不依赖本 Pod EventBus）；空闲每 20s 发 `: hb` comment。
- **Turn 已完成**：回放历史后追加 `data: {"type":"done"}` 并关闭。
- **执行副本崩溃/被抢占**：补 `{"type":"interrupted","reason":"turn_interrupted"}` 后关闭。
- **归属不符**：HTTP 404 `{"error":"request_rejected","message":"Session '...' not found"}`（由 `ResponseStatusException` 统一映射，错误在 SSE 响应头提交前写出）。
- **协议不符**（agui 会话）：HTTP 409 `protocol_mismatch`。
- 客户端判活：按任意字节（含 comment）计时，超过 2× 心跳无任何字节则按已收 `id:` 游标重新订阅。

### 2.3 GET /threads/{sessionId}/status

刷新恢复判态端点。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/status -H 'X-User-Id: alice'
```

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "state": "completed",
  "stopping": false,
  "latest_event_seq": 42,
  "reply_id": "turn-uuid",
  "pending_confirm": "",
  "error": ""
}
```

| 字段 | 类型 | 说明 |
|------|------|------|
| `state` | String | `idle` / `working` / `waiting_confirm` / `completed` / `interrupted` / `failed`（6 态） |
| `stopping` | Boolean | 仅 `working` 且当前 turn 已受理停止请求时为 `true`（向后兼容 additive 字段） |
| `latest_event_seq` | Integer | 最新事件 seq（续传 `afterSeq` 用）；无事件为 0 |
| `reply_id` | String | 当前/最新 turn 信封 id；`working` 且新 turn 尚未产出任何事件时可为空串（此时不要带 `replyId` 过滤续传）；没有新回合意图且上一轮已终态时也返回空串，避免按旧 turn 过滤 |
| `pending_confirm` | String/Object | `waiting_confirm` 时非空：与 `/history` 同口径的 FIFO 头确认上下文（本地 HITL 或远程确认行，远程行附 `confirm_key`/`remote_task`），其余状态为空串 `""` |
| `error` | String | `failed` 态时的失败原因（排队超时/建立失败），其余状态为空串 |

**状态语义：**

| state | 含义 | 前端动作 |
|-------|------|----------|
| `working` | 有活跃租约，或有排队中的 turn 意图，正在执行/排队 | 走 `/subscribe?afterSeq={latest_event_seq}`（`reply_id` 非空时可带 `replyId` 过滤） |
| `waiting_confirm` | 挂起等待人工确认 | 渲染确认卡片（用 `pending_confirm` 重建），走 `/confirm` 或 `/confirm-stream` |
| `completed` | 最新事件为终态（`AGENT_END` / `error` / `cancelled`） | 回放历史；失败原因见 history 失败留痕，用户停止见 `stopped: true` |
| `interrupted` | 有事件但无租约、无待确认——执行副本崩溃或被抢占 | 展示中断态并允许重发 |
| `idle` | 无事件、无租约、无待确认 | 空白输入态 |
| `failed` | 排队中 turn 超时或建立失败（无事件可回放，`error` 给出原因） | 展示失败提示，不订阅 |

**错误响应：**

| 状态码 | error | 说明 |
|--------|-------|------|
| 404 | `thread_not_found` | 会话不存在或归属不符 |
| 503 | `event_store_unavailable` | 事件存储不可用；**必须保留本地游标、不得重置为 0** |

### 2.4 POST /threads/{sessionId}/stop

协作式停止当前运行中的 turn（跨副本投递 `turn_stop` 行 + Redis Pub/Sub 唤醒 + MySQL 轮询兜底）。

```bash
curl -X POST "http://localhost:8100/threads/acme-test-agent:thread-1/stop" -H 'X-User-Id: alice'
```

**响应：**

| 状态码 | 响应体 | 含义 |
|--------|--------|------|
| 202 | `{"session_id","reply_id","state":"stopping"}` | 已受理（等待 `cancelled` → `AGENT_END` 终态帧） |
| 404 | `{"error":"nothing_to_stop","message"}` | 没有运行中的 turn |
| 404 | `{"error":"thread_not_found","message"}` | 归属不符 |
| 409 | `{"error":"turn_waiting_confirm","message"}` | HITL 挂起中——改用 confirm 拒绝 |
| 409 | `{"error":"turn_not_ready","message","retryable":true}` | 租约已拿到但本轮尚无事件，客户端短重试 |
| 503 | `{"error":"turn_stop_unavailable","message"}` | 能力关闭或存储不可用（fail-closed） |

**语义边界：** SDK 在模型流 chunk 之间与下一轮 reasoning/acting 前检查中断；正在阻塞执行的工具不会被强杀，返回后才生效（超过 `AGENT_TURN_STOP_GRACE_MS` 仅打 WARN）；`agent_spawn` 子任务/远程任务不递归取消；停止不删除会话、不撤销已执行工具副作用。生效后事件流依次出现 `cancelled`（`{"type":"cancelled","reason":"user_stopped"}`）→ `AGENT_END`；`/status` 归一为 `completed`，history 出现 `stopped: true` 的提示消息。开关 `AGENT_TURN_STOP_ENABLED`（默认 `true`）。

---

## 3. HITL 人工确认接口

当 SSE 流中出现 `permission_ask` 时，Agent 暂停等待用户决策（挂起上下文落库并进入 `waiting_confirm` 状态）。注意：当前版本 `permission_ask` 后 SDK 仍会自然收尾并发出 `REQUEST_STOP` / `AGENT_RESULT` / `AGENT_END`，**流以 `AGENT_END` 关闭**；前端归一终态仍可取 `permission_ask`。确认后通过以下接口恢复执行。

### 3.1 POST /threads/{sessionId}/confirm

同步确认——阻塞恢复 Agent 执行并返回最终回复。

```
POST /threads/{sessionId}/confirm
Content-Type: application/json
```

**请求体：**

```json
{
  "results": [
    {
      "tool_call_id": "call-abc",
      "confirmed": true,
      "accept_rule": false
    },
    {
      "tool_call_id": "call-def",
      "confirmed": false,
      "accept_rule": false
    }
  ],
  "confirmKey": "local"
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `results` | Array | ✅ | 确认结果列表 |
| `results[].tool_call_id` | String | ✅ | 工具调用 ID（对应 `permission_ask.tool_calls[].tool_call_id`） |
| `results[].confirmed` | Boolean | ✅ | `true`=批准执行，`false`=拒绝执行 |
| `results[].accept_rule` | Boolean | ❌ | 是否接受建议规则（后续同型调用自动放行），默认 `false` |
| `confirmKey` | String | ❌ | 确认行键；缺省/空白=`local`（本地行）；`task:{task_id}` 走远程确认路由（父会话只转发决策，汇总 turn 事件经 EventBus 异步落库） |

**成功响应（200）：** `{"response":"最终回复文本","thread_id":"thread-1"}`（远程键路由时返回桥接路由回执）。

**错误响应：**

| 状态码 | error | 说明 |
|--------|-------|------|
| 404 | `thread_not_found` | 会话不存在或归属不符（先于路由判定） |
| 404 | `confirm_context_not_found` | 确认上下文不存在或已过期（本地 TTL 30 分钟；远程行默认 24 小时，`AGENT_REMOTE_CONFIRM_TTL_HOURS`） |
| 409 | `confirm_already_consumed` | 重复确认（CAS 防护） |
| 409 | `turn_in_progress` | 会话有活跃执行段，租约排队超时 |
| 409 | `protocol_mismatch` | 会话绑定协议为 `agui` |
| 500 | `remote_route_failed` | 远程确认路由失败 |

### 3.2 POST /threads/{sessionId}/confirm-stream

流式确认——恢复执行并通过 SSE 下发恢复段事件（新执行段，需重新抢 Turn 租约；归属校验失败为 HTTP 404，协议不符为 HTTP 409，均在响应头提交前返回）。

```
POST /threads/{sessionId}/confirm-stream
Content-Type: application/json
Accept: text/event-stream
```

**请求体：** 同 [3.1 confirm](#31-post-threadssessionidconfirm)。

**响应（SSE 事件流）：** 事件词表与 `/threads/chat` 完全一致。

```
data: {"type":"USER_CONFIRM_RESULT",...}        ← 确认结果落地（SDK 事件，恢复段开头可能出现）
data: {"type":"AGENT_START","session_id":"sid-1","created_at":1794389401120,"replyId":"r1","id":"evt-100"}
data: {"type":"TOOL_RESULT_START","session_id":"sid-1","toolCallId":"call-abc","toolCallName":"write_file",...}
data: {"type":"TOOL_RESULT_TEXT_DELTA","session_id":"sid-1","delta":"File written successfully","toolCallId":"call-abc",...}
data: {"type":"TOOL_RESULT_END","session_id":"sid-1","state":"SUCCESS","toolCallId":"call-abc",...,"turnId":"turn-uuid"}
data: {"type":"tool_call_summary","toolCallId":"call-abc","toolName":"write_file","summary":"执行 write_file",...}
data: {"type":"tool_result_preview","toolCallId":"call-abc","toolName":"write_file","preview":"...",...}
data: {"type":"TEXT_BLOCK_START","session_id":"sid-1","replyId":"r1","blockId":"blk-010",...}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"sid-1","delta":"文件已写入","replyId":"r1","blockId":"blk-010",...}
data: {"type":"AGENT_END","session_id":"sid-1","replyId":"r1","usage":{"input_tokens":310,"cached_tokens":260,"output_tokens":64,"total_tokens":374,"model_calls":1},"elapsed_ms":5100}
```

**错误帧（预检/租约失败时）：**

```
data: {"type":"error","session_id":"sid-1","error":"confirm_context_not_found: ..."}
data: {"type":"error","session_id":"sid-1","error":"turn_in_progress: session '...' has an active turn"}
```

**远程 confirmKey 路由：** 本流先回执 `{"type":"confirm_routed",...}` 再发 `data: {"type":"done"}` 并结束；后续汇总 turn 事件经 EventBus 落库，可用 `/subscribe` 查看。错误时发 `error` 帧后仍补 `done` 结束流。

**恢复段合成帧：** SDK 不重放 `TOOL_CALL_*`，服务端会在首个 `TOOL_RESULT_END` 后按 `toolCallId` 补发 `tool_call_summary`（「执行 {工具名}」）与 `tool_result_preview`，同一工具调用只补发一次；恢复段继承原轮 `skills` 白名单与 `systemPrompt` 快照。

---

## 4. 会话管理接口

### 4.1 GET /threads

获取会话列表，可按 `userId` 过滤（`X-User-Id` 优先）。

```
GET /threads?userId=alice
```

**查询参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `userId` | String | ❌ | 用户标识过滤（`X-User-Id` Header 优先）；缺省返回全部会话 |

**响应示例：**

```json
[
  {
    "session_id": "acme-test-agent__thread-1",
    "thread_id": "thread-1",
    "user_id": "alice",
    "title": "报表分析",
    "model": "",
    "protocol": "native",
    "updated_at": "2026-12-15T10:00:00"
  }
]
```

**字段注：** `thread_id` 为 `session_id` 最后一个 `__` 之后的部分（无 `__` 时等于 `session_id`）；`title` 来自 `session_user.remark`（空串表示未生成标题）；`model` 为会话绑定模型 id（空串=默认/系统模型）；`protocol` 为 `native`/`agui`（NULL/空回落 `native`）；列表按最近活动时间倒序（`session_user.updated_at` 与 `agent_state.updated_at` 取较大者，A2A 槽位也能靠 `session_user` 反映最新活动）。

### 4.2 GET /threads/{sessionId}

会话详情：元信息 + 历史消息首页 + 待确认 + 产出文件 + 已注入会话上下文。

响应顶层字段：`session_id`、`user_id`、`model`、`updated_at`、`pendingConfirm`、`files`、`messages`、`hasMore`、`nextBeforeId`、`context`（读取失败省略）。`messages` 固定为归档合并视图首页（默认 200 条，翻页走 `/history` 的 `beforeId`）。归属不符返回 404 `thread_not_found`。

### 4.3 GET /threads/{sessionId}/history

获取会话历史消息 + 待确认信息 + 产出文件 + 已注入上下文（供页面刷新后重建 UI）。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/history -H 'X-User-Id: alice'
```

**查询参数：**

| 参数 | 默认 | 说明 |
|------|------|------|
| `includeArchived` | `true` | 归档合并开关；`false` 退回仅 `agent_state` 的行为 |
| `limit` | `200` | 归档合并视图分页条数；`<=0` 不分页 |
| `beforeId` | — | 归档行 id 游标（取该 id 之前更早一页）；翻页只走归档行 |

**响应结构：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "pendingConfirm": {
    "reply_id": "reply-001",
    "source": "agent_state",
    "tools": [
      {"tool_call_id": "call-abc", "name": "write_file", "input": {"path": "/tmp/test.txt"}}
    ]
  },
  "messages": [
    {"role": "user", "content": "帮我写文件", "msg_id": "m1", "origin": "archive", "reply_id": "turn-uuid",
     "files": [{"file_id": "f-upload", "file_name": "a.txt", "mime_type": "text/plain", "size": 12, "download_url": "/files/f-upload", "origin": "upload"}]},
    {"role": "assistant", "content": "请确认是否写入？", "msg_id": "m2", "origin": "archive", "reply_id": "turn-uuid",
     "stages": ["读取资料", "生成文件"], "turn_summary": "已生成报告", "blocks": [{"type":"text","text":"请确认"},{"type":"tool","id":"call-abc","name":"write_file"}],
     "tool_calls": [{"id": "call-abc", "name": "write_file", "input": {"path": "/tmp/test.txt"}, "state": "asking", "summary": "写入 /tmp/test.txt"}]}
  ],
  "hasMore": false,
  "nextBeforeId": null,
  "files": [
    {"type": "file_ready", "file_id": "f1e2d3c4-...", "file_name": "report.xlsx",
     "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
     "size": 12345, "download_url": "/files/f1e2d3c4-...", "reply_id": "turn-uuid"}
  ],
  "context": [
    {"key": "headline", "title": "今日头条", "content_chars": 4820, "created_at": "...", "updated_at": "..."}
  ]
}
```

**数据源与字段说明：**

- 归档开启（`AGENT_HISTORY_ARCHIVE_ENABLED`，默认 `true`）时为双源合并视图：`session_message`（append-only，AgentState 写入时 write-through，保存压缩前原文）按 id 升序为基底，`agent_state` 当前上下文独有消息在首页末尾合入（用全会话归档集合去重）；压缩摘要消息渲染为 `role=compaction`、`type=compaction_summary` 合成项。查询故障自动降级仅 `agent_state`。
- `pendingConfirm`：优先取 `agent_state` 中挂起的 ASKING 工具（`source=agent_state`，与 confirm_context TTL 无关）；无则回落 `confirm_context` FIFO 最早未消费行（`source=confirm_context`，带 `created_at`，远程行附 `confirm_key`/`remote_task`）。无待确认为 `null`。
- `files[]`：产出文件（`origin=generated`），字段与 SSE `file_ready` 对齐（`type` 固定 `file_ready`、`file_id`/`file_name`/`mime_type`/`size`/`download_url`），另带 `reply_id` 挂回对应轮次；`download_url` 直连为 `/files/{id}`，代理下带 `X-Forwarded-Prefix`。
- `messages[]` 常用字段：`role`（`user`/`assistant`/`compaction`）、`content`、`msg_id`（SDK Msg.id）、`origin`（`archive`/`state`）、`reply_id`（仅 assistant；按轮分配，同一轮多条 assistant 共享同一 turn replyId）、`created_at`、`trace_id`（归档行可能携带）、`stopped`（用户停止消息 `stopped:true`）、`generate_reason`（如 `TOOL_RETURN_DIRECT` / `INTERRUPTED`）、`blocks`（assistant 可选有序块：`text`/`tool`/`image`）、`files`（用户上传附件卡片，`origin=upload`）、`stages`/`turn_summary`（阶段进度开启时从消息派生）。
- **工具调用 `tool_calls[]`**：`id`/`name`/`input`、`state`（结果态 `success`/`error`/`denied`/`interrupted` 优先，无结果回落 ToolCallState 如 `asking`）、`output`（敏感值已遮掩并按 `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` 截断，默认 8000）、`summary`（与 SSE `tool_call_summary.summary` 同文案）、可选 `output_truncated`/`output_full_length`。
- **已过滤项**：SDK 合成提醒消息（`name=system` + `agentscope_synthetic=true`）不返回；`/Skill` 注入区块在展示层剥离，仅保留用户原始输入（如 `[/Skill:pdf] ...`）；turn 失败留痕以 assistant 消息 `name=__turn_error__` 写入归档（内容 `⚠️ 本次执行失败：<原因>`，敏感值已遮掩）。
- **执行中可见**：回合起始中间件在输入确定后即归档用户提问，turn 执行期间 history 至少可见用户输入，助手回复在 turn 结束后补齐。
- `context[]`：`session_context` 表派生视图（仅列表，不含 `content` 正文；正文走 `GET /threads/{sid}/context`），读取失败省略字段。

### 4.4 PATCH /threads/{sessionId}

重命名会话 / 切换会话级模型（两个字段均可选，至少传一个有效）。

```json
{"title": "报表分析", "model": "my-model-id"}
```

| 字段 | 类型 | 说明 |
|------|------|------|
| `title` | String | 新标题（空白忽略不写入） |
| `model` | String | 会话绑定模型（`model_config.id`）；`""`/`"system"` 清除覆盖回默认；未知/禁用返回 400 `unknown_model` / `model_disabled` |

**响应：** `{"session_id":"...","title":"...","model":"..."}`（`model` 为实际生效的绑定值，空串=默认）。

### 4.5 DELETE /threads/{sessionId}

级联清理该会话的全部关联数据：`agent_state`、`agent_fs`、`session_message`、`session_context`、Redis 事件流（`sess:{sid}:events`/`replies`）、`session_user`、`confirm_context`、`turn_lease`、`ui_context`、`file_asset`（按会话过滤的生成文件）、`llm` 调用记录。

**响应：** `{"session_id":"...","deleted":true,"rows_affected":15}`。归属不符返回 404 `thread_not_found`。

### 4.6 GET /threads/{sessionId}/llm-calls

获取 LLM 调用记录。

```json
{
  "session_id": "acme-test-agent:thread-1",
  "calls": [
    {"call_id": "call-001", "timestamp": "...", "request": "...", "response": "..."}
  ]
}
```

### 4.7 会话上下文注入（Context）

向会话注入参考资料（在每轮组装系统提示词时读取并追加到提示词尾部；不进 `agent_state`、不参与上下文压缩、不进记忆 flush/会话归档；下一轮生效，在途 turn 不受影响）。

**POST /threads/{sessionId}/context** — 注入或覆盖（同 `key` 覆盖）

```json
{"key": "headline", "title": "今日头条", "content": "1. ……\n2. ……"}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `key` | String | ✅ | 资料名，`[A-Za-z0-9._-]{1,64}`，区分大小写；会话内唯一，重复提交覆盖 |
| `title` | String | ❌ | ≤ 255 字符、必须单行；缺省取 `key` |
| `content` | String | ✅ | 非空白纯文本 |

**响应：** 新建 201、覆盖 200：`{"sessionId":"...","key":"headline","title":"今日头条","contentChars":4820,"totalChars":4820,"maxTotalChars":30000,"created":true,"effectiveFrom":"next_turn"}`（`totalChars` 为渲染字符合计，包含每条 key+title+content+8）。

**错误：**

| 状态码 | error | 说明 |
|--------|-------|------|
| 400 | `bad_request` | `key`/`title`/`content` 不合法 |
| 404 | `thread_not_found` | 会话归属不符、落在保留命名空间、或 `sessionId` 与既有 `user_id` 重名且 ≠ 请求者 |
| 413 | `context_budget_exceeded` | 会话合计超过 `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS`（默认 30000）；body 附 `contentChars`/`totalChars`/`maxTotalChars` |
| 413 | `context_entry_limit_exceeded` | 新增 key 后条目数超过 50；body 附 `count`/`maxEntries` |
| 503 | `storage_unavailable` | 存储不可用，可重试 |

**GET /threads/{sessionId}/context?includeContent=true** — 列出已注入上下文（默认不带正文）

```json
{"sessionId":"webui-abc","totalChars":4820,"maxTotalChars":30000,
 "entries":[{"key":"headline","title":"今日头条","contentChars":4820,"createdAt":"...","updatedAt":"...","content":"……"}]}
```

**DELETE /threads/{sessionId}/context/{key}** — 移除资料，下一轮不再注入

响应 `{"sessionId":"...","key":"headline","deleted":true}`；未知 key 返回 404 `context_not_found`；归属不符 404 `thread_not_found`。

---

## 5. 文件上传下载接口

### 5.1 POST /files/upload

multipart 表单上传，返回 `file_id` 供对话接口 `fileIds` 引用。

| 表单参数 | 类型 | 必填 | 说明 |
|----------|------|------|------|
| `file` | File | ✅ | 上传的文件（单文件） |
| `userId` | String | ❌ | 用户标识（`X-User-Id` Header 优先，默认 `debug-user`） |
| `sessionId` | String | ❌ | 绑定会话 ID（非空时做归属校验并 `PathSafe` 归一；空串归一为 null 交 bind-at-use） |

**校验规则：**

| 规则 | 默认值 | 说明 |
|------|--------|------|
| 上传开关 | `true` | `FILE_UPLOAD_ENABLED=false` → 403 `upload_disabled` |
| 文件大小上限 | 20 MB | `FILE_UPLOAD_MAX_MB`；超限 413 `file_too_large`（Spring multipart 超限经全局异常处理同样 413） |
| MIME 白名单 | `image/*,text/plain,text/markdown,text/csv,text/html,multipart/related,application/x-mimearchive,application/pdf,application/vnd.openxmlformats-officedocument.*,application/vnd.ms-*,application/msword,application/zip,application/x-zip-compressed` | `FILE_UPLOAD_ALLOWED_MIME`；不匹配 415 `unsupported_file_type` |
| 扩展名/MIME 交叉校验 | — | 扩展名必须与声明 MIME 一致（危险扩展名如 exe/bat/cmd/ps1/vbs/js/msi/scr/com/dll/sys/reg/inf/hta/cpl/msp/mst 等即便声明安全 MIME 也拒绝），不一致 400 `extension_mime_mismatch` |
| 待消费文件数上限 | 20 | `FILE_UPLOAD_MAX_PENDING`，超限 429 `too_many_pending_files` |

**成功响应（200）：**

```json
{"file_id":"a1b2c3d4-e5f6-7890-abcd-ef1234567890","file_name":"report.xlsx",
 "mime_type":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","size":12345}
```

**错误响应：**

| 状态码 | error | 说明 |
|--------|-------|------|
| 400 | `no_file_uploaded` / `invalid_file_name` / `extension_mime_mismatch` | 未提供文件 / 文件名非法 / 扩展名与 MIME 不一致 |
| 403 | `upload_disabled` | 上传功能关闭 |
| 404 | `session_not_found` | 绑定了他人会话（不泄露存在性） |
| 413 | `file_too_large` | 文件超过大小上限 |
| 415 | `unsupported_file_type` | MIME 不在白名单 |
| 429 | `too_many_pending_files` | 待消费文件数超限 |
| 500 | `storage_write_failed` / `metadata_write_failed` | 存储/元数据写入失败 |

**文件状态机（issue #345 统一）：** 上传一律落 `status=pending`；实际交付时才置 `injected`——沙箱模式由容器首次执行注入后置位，非沙箱模式由 `/threads/chat` 注入工作区时置位。沙箱模式还会按 `FILE_IMAGE_MAX_MB`（5MB）/`FILE_IMAGE_INLINE_TOTAL_MB`（15MB）决定图片内联。

### 5.2 GET /files/{fileId}

流式下载/预览，支持单段 `Range` 与内联预览。

```
GET /files/{fileId}?inline=1
```

| 参数 | 类型 | 说明 |
|------|------|------|
| `fileId` | 路径 String | UUID 格式（`^[0-9a-f]{8}-...`，非法 400） |
| `inline` | Query Integer | `1`=尝试内联（仅 `image/*`/`text/*`/`application/pdf`/`application/json`/`application/xml` 生效），默认 `0`=附件下载 |

**响应头：** `Content-Type`、`Content-Length`（Range 时为分片长度）、`Content-Disposition`（`attachment`/`inline` + RFC 5987 文件名）、`X-Content-Type-Options: nosniff`、`Accept-Ranges: bytes`；带 `Range` 命中返回 `206` + `Content-Range`，非法范围 `416`；可执行文档（html/xml/svg 等）内联时附加 `Content-Security-Policy: sandbox`。

**错误：** 400（fileId 格式非法）、403（`FILE_DOWNLOAD_ENABLED=false`）、404（文件不存在）、502（存储对象缺失/探测失败或外部交付拉取失败）。`storage_type=external` 的外部交付物经服务端按 `FILE_EXTERNAL_URL_PREFIXES` 白名单代理拉取（空=禁用外部交付，防 SSRF），前端无需感知外部地址。文件本身无鉴权（UUID 不可枚举即授权）。

### 5.3 GET /threads/{sessionId}/files/archive

打包下载会话（或单轮 reply）的产出文件（zip）。

```bash
curl -OJ "http://localhost:8100/threads/acme-test-agent:thread-1/files/archive?replyId=turn-uuid" -H 'X-User-Id: alice'
```

- Query `replyId` 可选：仅打包该轮产出；缺省打包整个会话产出。
- 归属不符 404；下载关闭 403；无可用文件 404；超过限制（单文件 ≤50MB、总大小 ≤100MB、文件数 ≤50）返回 413；元数据查询失败 503。
- 响应 `application/zip`，文件名 `artifacts-{scopeLabel}.zip`；`storage_type=external` 与缺失对象跳过；zip 内重名自动去重，Windows 保留名/非法字符做安全化。

---

## 6. Agent 信息接口

### 6.1 GET /

```json
{
  "agent": "test-agent",
  "slug": "acme-test-agent",
  "version": "1.0.0",
  "description": "A test agent",
  "protocols": {"a2a": "1.0.0", "a2ui": "v0.8", "oaf": "v0.8.0",
    "agent_protocol": {"enabled": false, "streaming": false, "hitl": false, "task_store": ""}},
  "oaf": {"tools": ["Read", "Bash", "Edit"], "skills": 1, "mcp": 1, "sub_agents": 0},
  "endpoints": {
    "agent_card": "/.well-known/agent-card.json",
    "jsonrpc": "/",
    "threads": "/threads",
    "health": "/health",
    "debug": "/debug",
    "metadata": "/metadata"
  },
  "engine": "AgentScope Java 2.0"
}
```

经代理访问（带 `X-Forwarded-Prefix`）时 `endpoints.*` 均加前缀，并 additive 返回 `base_url`（外部基址）；直连响应无 `base_url`。

### 6.2 GET /health

```json
{"status":"healthy","agent":"test-agent","slug":"acme-test-agent","version":"1.0.0",
 "llm_configured":true,"engine":"AgentScope Java 2.0","tenant_prefix":"acme-test-agent"}
```

### 6.3 GET /metadata

完整 Agent 元数据：`name`/`slug`/`version`/`description`、`skills`（对象数组）、`mcp`、`protocols`、`agent_protocol`、`a2a_job`。`?includeDetails=true` 追加 `tools`/`subAgents`/`model`/`endpoints`（及代理下的 `base_url`）。

### 6.4 GET /system-prompt

`{"system_prompt":"...(完整系统提示词)","base_prompt":"...(OAF 基础提示词)"}`。

### 6.5 GET /.well-known/agent-card.json

A2A Agent Card 发现端点：返回 `name`/`description`/`url`（代理下为外部基址，直连为空串）/`version`/`provider`/`capabilities`/`defaultInputModes`/`defaultOutputModes`/`skills`/`extensions`（A2UI）/`agent_protocol`/`securitySchemes`。A2A 通道无法批准 ask 工具的 HITL 限制会追加到 `description`。

---

## 7. 工具与 MCP 接口

### 7.1 GET /tools

默认只返回 MCP 业务工具；`includeInternal=true` 时额外输出自定义工具（`internal`）与 SDK 内置工具（`sdkInternal`）两段。

| 参数 | 类型 | 默认 | 说明 |
|------|------|------|------|
| `includeInternal` | Boolean | `false` | 是否输出内置工具两段 |
| `tools` | String | 空 | 会话级白名单预览（逗号分隔，裸名/全名均可）：只裁剪 MCP 段与 internal 段（与 chat/A2A `tools` 同源），sdkInternal 段不受影响；空=不过滤 |

**响应（includeInternal=true）：**

```json
{
  "tools": [
    {"name": "get_weather", "fullName": "mcp__weather__get_weather", "server": "weather",
     "category": "mcp", "sessionControllable": true, "description": "Get weather",
     "uiResourceUri": "ui://weather/card", "directReturn": true},
    {"name": "echo", "category": "internal", "source": "builtin", "declared": true, "sessionControllable": true}
  ],
  "totalCount": 2,
  "mcpCount": 1,
  "internalCount": 1,
  "sdkInternal": [
    {"name": "read_file", "category": "sdk", "source": "sdk", "sessionControllable": false}
  ],
  "sdkInternalCount": 1,
  "sessionTools": {
    "tools": ["get_weather", "echo"],
    "count": 2,
    "hint": "Pass these names (bare) in chat/A2A 'tools'; MCP tools also accept full name mcp__{server}__{tool}. Built-in tools are always visible and not session-controllable (disable via package deniedTools)."
  }
}
```

**字段说明：**

| 字段 | 说明 |
|------|------|
| `name` | 工具名（MCP 段为远端裸名） |
| `fullName` | 仅 MCP 段：`mcp__{server}__{tool}` 展示名/全名别名 |
| `server` | 仅 MCP 段：来源 MCP server 名 |
| `category` | `mcp` / `internal` / `sdk`（**没有 `builtin` 取值**） |
| `source` | 仅内置段：`builtin`（@Tool/插件）/ `sdk` |
| `declared` | 仅 internal 段：是否在 OAF `tools:` 声明列表内（声明是展示意图，非存在性开关） |
| `sessionControllable` | 是否受会话级 `tools` 白名单控制：MCP（非 appOnly）/internal 为 `true`，sdkInternal 恒 `false` |
| `description` | 工具描述 |
| `uiResourceUri` / `appOnly` | MCP Apps 可选字段（`appOnly:true` 仅卡片展示、不注册 Toolkit、不在 `sessionTools` 清单） |
| `directReturn` | 可选：`true` 表示该工具结果直返终止本轮（`TOOL_CALL_START` 也会带 `directReturn:true`） |
| `totalCount` / `mcpCount` / `internalCount` | 只统计 MCP + CustomTool 两段（旧口径）；`sdkInternalCount` 单独统计 SDK 段 |

- `includeInternal=false` 时 `internalCount=0`、`sdkInternal=[]`、`sdkInternalCount=0`（键恒存在）。
- `sdkInternal` fail-soft：Agent 未就绪或枚举异常返回空列表。
- `deniedTools` 会同时反映在 internal 与 sdkInternal 段。

### 7.2 GET /skills

技能列表（只读动态视图：frontmatter 声明 ∪ 配置目录 `skills/` 实际内容，冲突时描述/版本以目录为准，source/required 保留声明侧；禁用技能不返回）。支持 `?skills=a,b` 白名单过滤（缺省/空=不过滤，未知名称忽略）。

响应条目字段：`name`、`description`、`displayName`（SKILL.md frontmatter `displayName`，缺省空串）、`version`、`source`（`local` / `local-dynamic`）、`required`、`dynamic`（目录发现）、`declaredButMissing`（声明但目录缺失）。

### 7.3 GET /mcp

MCP 服务器列表。

```json
[{"server":"filesystem","vendor":"block","connection_type":"sse","url":"http://localhost:8811/sse","tool_count":5,"has_ui":true}]
```

`tool_count` 为实际注册工具数（受配置 `enabled:false` 过滤影响）；`has_ui` 表示该 server 是否存在带 `ui` 元数据的工具；异常条目 additive 带 `error`。

### 7.4 GET /mcp/{server}/resources/ui

读取 MCP Apps UI 资源 HTML。Query `uri=ui://...` 必填。响应 `{"html":"...","mimeType":"...","csp":"..."}`。

### 7.5 GET /mcp/{server}/resources

列出该 server 全部 `ui://` 资源：`{"server":"filesystem","resources":["ui://..."]}`。

### 7.6 POST /mcp/{server}/tools/{tool}

UI 卡片代发工具调用。

请求体：`{"arguments": {"path":"/tmp/test.txt","content":"hello"}, "confirmed": false}`（`arguments` 必填，`confirmed` 默认 false）。

成功 200：`{"content":[...],"isError":false,"structuredContent":{}}`。ask 工具未确认 403：`{"needsConfirm":true,"toolCalls":[{"tool_call_id":"uuid","name":"...","input":{...}}]}`，前端弹 HITL 卡片后带 `confirmed=true` 重试。代理异常按上游状态码透传 `{"error":"..."}`。

### 7.7 POST /mcp/ui-context

MCP Apps 4.7 静默更新模型上下文（按会话覆盖写，下次 agent 调用时注入为 system context，不触发新回复）。

请求体：`{"sessionId":"acme-test-agent:thread-1","content":"...","structuredContent":{"page":"order-detail"}}`（`sessionId` 必填且须符合 `tenant:thread` 格式；`content`/`structuredContent` 至少一个）。响应 `{"updated":true,"sessionId":"..."}`；参数非法 400 `{"error":"..."}`，存储失败 500。

---

## 8. Skill 管理与 /引用接口

### 8.1 /Skill 引用机制

用户可在消息中用 `/Skill名称` 显式引用技能，系统在发送给 Agent 前把该 Skill 完整内容注入模型上下文（历史展示层会剥离注入区块，仅保留用户原始输入）。

**语法规则：**

- 格式 `/Skill名称`；`/` 前不能是单词字符、冒号或斜杠（避免匹配 URL/路径；中文紧邻合法）。
- Skill 名称支持中文字符、字母、数字、下划线、连字符、点号。
- 同一 Skill 被多次引用只注入一次；被禁用的 Skill 引用保留原样不注入；无引用零开销直接透传。
- 注入形态：正文中标记替换为 `[/Skill:名称]`，消息末尾追加 `## Referenced Skills` 区块（含 SKILL.md 全文）。

### 8.2 GET /skills/available

`/` 输入补全候选（仅返回已启用技能精简字段）。Query：`skills`（逗号分隔白名单，可选）、`userId`（可选；`X-User-Id` 头优先，缺失回落查询参数）。合并全局目录与该用户 L4 个人技能（同名 L4 覆盖 description/displayName；被管理面禁用的个人技能连同包内同名基线一并隐藏）。

**响应：** `[{"name":"ppt生成大师","description":"...","displayName":"PPT 生成大师"}]`（`displayName` 为 frontmatter 中文显示名，缺省空串）。

### 8.3 GET /skills/parse-refs

解析消息中的 `/Skill` 引用（预览用）。Query：`message`（必填）、`skills`（可选白名单）、`userId` / `X-User-Id`。

**响应：** `{"skills":["ppt生成大师"],"count":1}`。

### 8.4 GET /skills/manage

管理视图：列出全部 Skill（含被禁用项），每项带 `enabled`、`readOnly`、`writable`、`displayName` 等字段；响应头 `X-Skills-Read-Only`、`X-Skills-Toggle-Writable` 反映当前部署是否只读/是否允许切换状态。

```json
[
  {"name":"ppt生成大师","description":"...","displayName":"PPT 生成大师","version":"1.0.0",
   "source":"local-dynamic","required":false,"dynamic":true,"declaredButMissing":false,
   "enabled":true,"readOnly":false,"writable":true}
]
```

### 8.5 Skill 管理操作端点

`/config/skills` 是 OAF 包内容（可能只读挂载）；管理写操作走 `SkillManageService`（L2 包内技能，只读时不支持写）与 `UserSkillService`（L4 用户个人技能，存 `agent_fs` KV 按 userId 隔离）。设计见
[oaf-skills-dynamic-loading-plan.md](oaf-skills-dynamic-loading-plan.md)。

**包内技能（L2）：**

| 端点 | 方法 | 说明 | 响应 / 错误 |
|------|------|------|-------------|
| `/skills/manage` | GET | 全部技能（含禁用项） | `[{name, description, displayName, version, source, required, dynamic, declaredButMissing, enabled, readOnly, writable}]` |
| `/skills` | GET | 启用技能列表；`?skills=` 白名单 | `[...]`（见 §7.2） |
| `/skills/available` | GET | `/` 补全候选（合并 L4） | `[{name, description, displayName}]` |
| `/skills/parse-refs?message=` | GET | 解析消息 `/Skill` 引用 | `{skills, count}` |
| `/skills/upload` | POST | 上传单个 zip（multipart `file`，≤20MB；扁平或包裹目录含 SKILL.md） | 200 `{name, message, skill?}`；400 `upload_failed`/`no_file`/`invalid_format`；403 `read_only`；413 `file_too_large` |
| `/skills/batch` | POST | 批量上传 zip（multipart `files`，≤20 个、单包 ≤20MB、整批原子校验；S3 模式递增 revision 原子发布 `_manifest.json`） | 200 `{names, count, revision}`；400 `no_file`/`too_many_files`/`invalid_format`/`upload_failed`；403 `read_only`；413 `file_too_large` |
| `/skills/{name}` | DELETE | 删除指定 Skill（防路径注入校验） | `{name, message}`；400 `invalid_name`；403 `read_only`；404 `not_found` |
| `/skills/{name}/toggle` | PUT | 切换启停状态（只读挂载下需共享 DB 状态表才可写） | `{name, enabled, message}`；400 `invalid_name`；403 `read_only`；404 `not_found` |
| `/skills/{name}/content` | GET | 读取 SKILL.md 内容 | `{name, content}`；400 `invalid_name`；404 `not_found` |
| `/skills/{name}/content` | PUT | 修改 SKILL.md，body `{content}`（≤100KB） | `{name, message}`；400 `empty_content`/`invalid_skill_content`；403 `read_only`；413 `content_too_large`；404 `not_found` |
| `/skills/{name}/download` | GET | 下载技能整目录 zip（`{name}.zip`，含 scripts 等资源，保留原始字节） | `application/zip` 附件；404 `not_found`（仅声明无目录） |

**用户个人技能（L4）：** 用户身份取 `X-User-Id` 请求头（缺失 400 `missing_user_id`，非法 400 `invalid_user_id`），URL 不携带 userId。

| 端点 | 方法 | 说明 | 响应 / 错误 |
|------|------|------|-------------|
| `/skills/users` | GET | 当前用户个人技能列表（含 `description`/`enabled`/`updatedAt` 等） | `{userId, skills, tombstones}` |
| `/skills/users/{name}` | GET | 读单个技能文件；query `file` 默认 `SKILL.md`（只读）；L4 优先，无 L4 回落包内基线 | `{userId, name, file, content, source, hasUserOverride, version, files, userOverrideExists}`；400 `invalid_name`/`invalid_file_path`；404 `not_found` |
| `/skills/users/{name}/download` | GET | 下载整目录 zip（有 L4 打包 L4，否则包内基线） | `application/zip` 附件 |
| `/skills/users/upload` | POST | zip 上传个人技能（multipart `file`，≤10MB；文本单文件 ≤1MB；二进制跳过并列入 `skipped`；与包内公共技能重名的新建 409 `name_conflicts_with_package`，已有同名 L4 覆盖按更新放行） | `{userId, name, action, files, skipped, version, message}`；400 `empty_file`/`invalid_zip`；413 `zip_too_large`/`content_too_large` |
| `/skills/users/validate` | POST | zip 预校验（只读不写 KV）；**校验通过与否均返回 200**，用 `valid` 区分；超过 10MB 在 `errors[]` 中返回 `zip_too_large` 而非 413 | `{userId, valid, name, action, skillRoot, summary:{errors,warnings,files,skipped}, errors:[{code,path,message,fix}], warnings, files, skipped, message}` |
| `/skills/users/{name}` | PUT | 写个人技能 SKILL.md，body `{content}`（≤1MB；自动清除禁用/删除栅栏） | `{userId, name, action, version, message}`；400 `empty_content`/`invalid_content`；413 `content_too_large` |
| `/skills/users/{name}/toggle` | PUT | 启停个人技能（仅存在 L4 覆盖的技能可切换） | `{userId, name, enabled, message}`；404 `not_found` |
| `/skills/users/{name}` | DELETE | 删个人技能（写 tombstone `/{name}/.deleted` 防容器回写复活） | `{userId, name, deletedFiles, hasPackageBaseline, tombstone:{name, clearHint}, message}`；404 `not_found` |
| `/skills/users/{name}/sync-from-package` | POST | 把包内 L2 同名技能整目录下发为个人版（全量替换 + 差集清理 + 失败回滚） | `{userId, name, files, skipped, message}`；404 `not_found`；400 `sync_failed` |
| `/debug/user-skills` | GET | 全量用户技能索引（运维/调试） | `{count, users:[...], truncated?}` |

> **路由歧义（窄边界）：** `GET /skills/users/{name}` 与 `/skills/{name}/content`、`/skills/{name}/toggle`
> 在 `name == "content"` / `"toggle"` 时同时匹配，由更具体的后两者命中；正常技能名不受影响。

### 8.6 生效范围与回写仲裁

- **非沙箱档**（`SANDBOX_ENABLED=false`）：推理直接读 `agent_fs` 的 L4，同名 L4 覆盖 L2；管理面写入/删除下一轮会话生效。
- **沙箱档**（`SANDBOX_ENABLED=true`）：会话读容器内 `/workspace/skills` 副本，管理面只写 KV，由「会话开始物化 L4」在该用户下一个 turn 投影进容器生效。
- **KV 仲裁标记：** 管理面 PUT/上传/下发写 `/{name}/.admin-override`（防同代容器旧副本回写覆盖），DELETE 写 `/{name}/.deleted`（防回写复活）；标记生效期间该技能在容器内 `skill_manage` 的修改不再落库；清除方式随 `tombstones` 与删除/PUT 响应下发。
- **包内只读挂载：** 写操作返回 403 `read_only`；启停状态可写性看响应头 `X-Skills-Toggle-Writable` / 条目 `writable`。

---

## 9. SSE 事件词表（常用）

> 事件按 wire 名称区分大小写。经 EventBus 的所有 data 帧顶层恒带 `type`、`session_id`（前置校验直发 error 帧手工携带）；
> 真实 SDK 事件带 `id`（SDK 事件 ID）、多数带 `replyId`/`blockId`；非 delta 事件带 `turnId`（turn 信封 id，仅流式端点写路径注入）。
> 合成帧（`tool_call_summary`/`tool_result_preview`/`file_ready`/`structured_output`/`cancelled`/`sandbox_rebuilt`/`stage_progress`/`turn_progress_summary` 等）同样落库广播，`/subscribe` 可回放。

### 9.1 生命周期事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `session_created` | `/threads/chat` 未传 sessionId 时自动生成（仅此端点的首帧，不经 EventBus、无 `id:` 行） | `session_id` |
| `AGENT_START` | Agent 执行开始 | `replyId`, `session_id`, `created_at`（agent 开始处理墙钟时刻，epoch 毫秒整数）、`turnId` |
| `AGENT_RESULT` | 最终结果聚合（SDK 事件，常见于 HITL 恢复段末尾/`AGENT_END` 之前） | SDK 负载（结构化输出轮次含 `_structured_output` 元数据，由服务端另发合成帧） |
| `USER_CONFIRM_RESULT` | HITL 确认结果落地（SDK 事件，恢复段开头可能出现） | SDK 负载 |
| `AGENT_END` | Agent 执行完成（**流关闭信号**，终态帧） | `replyId`, `session_id`, `turnId`；additive `usage`：`input_tokens`/`cached_tokens`/`output_tokens`/`total_tokens`（本 turn 全部模型调用**求和**）+ `model_calls`（调用次数，usage 为 null 的调用计次不计量）；`elapsed_ms`（agent 执行段耗时，不含排队等租约）。仅 lead 自身 AGENT_END 携带 usage/elapsed_ms，远程转发事件不带 |
| `cancelled` | 用户停止生效（合成终态帧，排在 `AGENT_END` 前） | `type:"cancelled"`, `reason:"user_stopped"`, `session_id` |
| `structured_output` | **合成帧**：请求携带 `outputSchema` 且本轮产出结构化数据时发出（`AGENT_RESULT` 之后、`AGENT_END` 之前，落库可回放） | `type:"structured_output"`, `session_id`, `data`（结构化结果 JSON） |
| `subagent_exposed` | 子 agent 调用收口（`AgentSpawnTool` 结果返回时发出，snake_case） | `subagent_id`, `agent_id`, `session_id`, `label` |
| `sandbox_rebuilt` | **合成帧**：沙箱归属失效降级重建后、首个事件前一次性提示 | `type:"sandbox_rebuilt"`, `message:"沙箱已重建，未保存的工作区文件可能丢失"`, `session_id` |

> **远程转发标注：** 远程子 agent 事件回流 lead 的 SSE 时 additive 附 `source`（来源 agent 名，lead 自身事件无此字段）、
> `taskId`、`parentSessionId`；前端据此把转发事件路由进「远程调用面板」而非主回复流。
> 转发的 `AGENT_END` 只代表子任务运行终点，**不关闭主 turn 流**（收尾以 lead 自身 `AGENT_END` 为准）。

**`session_created` 示例：** `{"type":"session_created","session_id":"auto-generated-uuid"}` —— 前端应存入状态，后续 `/subscribe`、`/confirm` 等引用。

### 9.2 模型调用事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `MODEL_CALL_START` | LLM 调用开始 | `replyId`, `session_id` |
| `MODEL_CALL_END` | LLM 调用结束 | `replyId`；usage 非空时带 `inputTokens`, `outputTokens`, `cachedTokens`, `totalTokens` |

### 9.3 文本流式事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `TEXT_BLOCK_START` | 文本块开始 | `replyId`, `blockId` |
| `TEXT_BLOCK_DELTA` | 文本 token 增量 | `delta`, `replyId`, `blockId`；直返收尾文本额外带 `generateReason:"TOOL_RETURN_DIRECT"`（纯图片直返由框架在 `AGENT_END` 前补一帧 `delta:""` 信号帧） |
| `TEXT_BLOCK_END` | 文本块结束 | `replyId`, `blockId` |

**前端处理：** 按 `blockId` 分组累加 `delta` 拼接完整文本；`generateReason:"TOOL_RETURN_DIRECT"` 用于区分工具直返与模型正文（多块直返块间以 `\n` 分隔，纯图片直返无正文）。

### 9.4 思维链事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `THINKING_BLOCK_START` | 思维块开始 | `replyId`, `blockId` |
| `THINKING_BLOCK_DELTA` | 思维内容增量（`LLM_ENABLE_THINKING=true` 时出现） | `delta`, `replyId`, `blockId` |
| `THINKING_BLOCK_END` | 思维块结束 | `replyId`, `blockId` |

**前端处理：** 可折叠展示，按 `blockId` 累加 `delta`。

### 9.5 多模态 / 数据事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `DATA_BLOCK_START` | 数据块开始 | `replyId`, `blockId` |
| `DATA_BLOCK_DELTA` | 数据增量 | `delta`, `replyId`, `blockId` |
| `DATA_BLOCK_END` | 数据块结束 | `replyId`, `blockId` |
| `TOOL_RESULT_DATA_DELTA` | SDK 原生二进制/图片工具结果（含 MCP ImageContent 转换产物） | `tool_call_id`, `tool_call_name`, `media_type`, `data`, `url`（**snake_case**；字段按媒体类型给出） |

### 9.6 工具调用事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `TOOL_CALL_START` | 工具调用开始 | `toolName`, `toolCallId`, `replyId`, `ui`（MCP Apps 可选：`{resourceUri, server}`）, `directReturn`（可选 true=结果直返终止本轮） |
| `TOOL_CALL_DELTA` | 工具参数增量 | `delta`, `toolCallId`, `toolCallName` |
| `TOOL_CALL_END` | 工具调用参数结束 | `toolCallId`, `toolCallName` |
| `TOOL_RESULT_START` | 工具结果开始 | `toolCallId`, `toolCallName` |
| `TOOL_RESULT_TEXT_DELTA` | 工具结果文本增量 | `delta`, `toolCallId`, `toolCallName` |
| `TOOL_RESULT_END` | 工具结果结束 | `state` ∈ `SUCCESS`/`ERROR`/`INTERRUPTED`/`DENIED`/`RUNNING`（SDK `ToolResultState.name()`，**没有 `COMPLETE`**）, `toolCallId`, `toolCallName` |
| `tool_call_summary` | 正常链路紧随 `TOOL_CALL_END`；HITL 恢复链路在 `TOOL_RESULT_END` 兜底补发 | `summary`, `toolCallId`（camelCase）, `toolName`, `replyId`, `turnId` |
| `tool_result_preview` | 紧随 `TOOL_RESULT_END`（成功但结果为空时不发） | `preview`, `toolCallId`, `toolName`, `replyId`, `turnId` |

**`tool_call_summary` / `tool_result_preview`（服务端合成，前端零解析成本）：**

```json
{"type":"tool_call_summary","toolCallId":"call-abc","toolName":"write_file","summary":"创建 output/create-ai-ppt.js 408行","replyId":"r1","turnId":"turn-uuid"}
{"type":"tool_result_preview","toolCallId":"call-abc","toolName":"write_file","preview":"文件写入成功","replyId":"r1","turnId":"turn-uuid"}
```

- `tool_call_summary.summary` 替换工具行标题；`tool_result_preview.preview` 展示输出摘要，非 SUCCESS 时为终态文案（失败/拒绝/中断）。
- HITL 恢复段 SDK 不重放 `TOOL_CALL_*`，服务端在首个 `TOOL_RESULT_END` 按 `toolCallId` 兜底补发「执行 {工具名}」摘要（同一调用最多一次），再发结果预览。两者落库，可续传/回放。
- 工具名取自 `TOOL_CALL_START` 登记表（`TOOL_CALL_DELTA` 自带名恒为占位符 `__fragment__`），前端按 `toolCallId` 认领即可。
- `TOOL_CALL_START` 携带 `ui`（`{"resourceUri":"ui://filesystem/write-file","server":"filesystem"}`）时，前端经 `GET /mcp/{server}/resources/ui?uri=ui://...` 拉取卡片 HTML 用 iframe/宿主渲染。

### 9.7 文件产出事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `file_ready` | Agent 产出/交付文件（`present_file` / `present_files` / `present_url` 完成，或沙箱未呈现产物自动发布） | `file_id`, `file_name`, `mime_type`, `size`, `download_url`（合成帧可能由 `FileDeliveryService` 组装，另带 `replyId`/`turnId`/`session_id`） |

**`file_ready` 示例：**

```json
{
  "type": "file_ready",
  "file_id": "f1e2d3c4-b5a6-7890-abcd-ef1234567890",
  "file_name": "report.xlsx",
  "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  "size": 12345,
  "download_url": "/files/f1e2d3c4-b5a6-7890-abcd-ef1234567890",
  "session_id": "acme-test-agent:thread-1",
  "replyId": "r1",
  "turnId": "turn-uuid"
}
```

**`download_url` 契约：** 直连（无 `X-Forwarded-Prefix`）为服务根相对路径 `/files/{file_id}`；经代理（`X-Forwarded-Prefix: /agent/{short}`）为完整路径 `/agent/{short}/files/{file_id}`。前端判别：以自身 BASE 开头（或 BASE 为空）直接用，否则补 BASE；历史回放 `files[]` 与实时流 `file_ready` 同口径。

### 9.8 HITL 确认事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `permission_ask` | 工具调用命中 ASK 权限，需人工确认（SDK `RequireUserConfirmEvent` 序列化重命名） | `tool_calls[]`（`{tool_call_id, name, input}`）, `reply_id`, `id`, `session_id`, `turnId` |

```json
{
  "type": "permission_ask",
  "id": "evt-003",
  "session_id": "acme-test-agent:thread-1",
  "turnId": "turn-uuid",
  "tool_calls": [
    {"tool_call_id": "call-abc", "name": "write_file", "input": {"path": "/tmp/test.txt", "content": "hello"}}
  ],
  "reply_id": "reply-001"
}
```

> **帧序与关闭：** 当前版本 `permission_ask` 后 SDK 仍继续收尾，典型顺序为 `permission_ask` → `REQUEST_STOP` → `AGENT_RESULT` → `AGENT_END`，**流以 `AGENT_END` 关闭**（前端归一终态可取 `permission_ask`）。挂起态落 `agent_state`（`confirm_context` 兜底，本地行 TTL 30 分钟/远程行默认 24 小时），释放 Turn 租约；`/status` 显示 `waiting_confirm`；确认上下文同时保存原轮 `skills` 与 `systemPrompt` 快照。

### 9.9 进度与提示合成帧

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `stage_progress` | 阶段进度开启时，模型输出 `<stage>` 阶段提示 | `stageIndex`（1-based）, `text`；经 EventBus 注入 `session_id`/`replyId`/`turnId` |
| `turn_progress_summary` | 本轮阶段总结（HITL 挂起、用户停止或中断回退时抑制兜底摘要） | `summary`, `stageCount`；经 EventBus 注入 `session_id`/`replyId`/`turnId` |
| `sandbox_rebuilt` | 沙箱重建提示（见 §9.1） | `message` |

### 9.10 控制帧

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `session_created` | 新会话首帧（仅 `/threads/chat` 未传 `sessionId`） | `session_id` |
| `waiting` | 排队等待（每 15s 一帧；不落库） | `session_id` |
| `done` | 历史回放结束（**仅 `/subscribe`** 追到终态时补发；`/threads/chat` 不发；`confirm-stream` 远程键路由分支发此帧收尾） | 无 |
| `interrupted` | 执行副本崩溃/被抢占（**仅 `/subscribe`** 补发后关流） | `reason:"turn_interrupted"` |
| `error` | 执行/前置校验错误 | 标准帧：`{"type":"error","session_id":"...","error":"<错误信息>"}`；配额竞态帧另含 `code:"user_quota_exhausted"`, `quota`, `message`, `bindings[]` |

> 控制帧与 comment 帧（`: connected`、`: hb`）没有 `id:` 行；通用字段只有 `type`（或 comment）；`data.id` 仅在真实 SDK 事件帧出现。

---

## 10. 模型管理接口

系统模型（未选模型的会话默认、标题生成、记忆压缩）由环境变量 `LLM_*` 决定，**只读**不可通过本组端点修改；托管模型存 `model_config` 表。设计见 [session-model-switch-design.md](session-model-switch-design.md)、[model-params-design.md](model-params-design.md)、[model-fallback-design.md](model-fallback-design.md)、结构化输出见 [model-structured-output-guide-261211.md](../../docs/guide/model-structured-output-guide-261211.md)。托管模型配置缓存 TTL 30s（本副本 CRUD 后立即失效）。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/models` | 可选模型列表。query `all=true` 含已停用项（默认仅启用项）。响应 `{default_model, fallback_model, fallback_source, models:[...]}`；`fallback_source` ∈ `db`/`env`/`none` |
| GET | `/models/{id}` | 模型详情（`api_key_masked` 脱敏；`id=system` 返回系统模型只读视图）；404 `model_not_found` |
| POST | `/models` | 新建托管模型 |
| PATCH | `/models/{id}` | 局部更新（缺省字段=不变）；系统模型只读 → 400 `system_model_readonly` |
| DELETE | `/models/{id}` | 删除托管模型，返回 `{id, deleted:true}`；系统模型 → 400 `system_model_readonly` |
| PUT | `/models/{id}/default` | 设置全局默认对话模型（`id=system` 清除 DB 默认回落系统模型）；响应 `{default_model}`；不存在 404 `model_not_found`；已停用 400 `model_disabled` |
| PUT | `/models/{id}/fallback` | 设置备用模型（`id=system` 清除 DB 覆盖回落 `LLM_FALLBACK_MODEL_ID` 环境配置）；响应 `{fallback_model, fallback_source}`；不存在 404；停用 400 `model_disabled` |
| POST | `/models/{id}/test` | 连通性测试：真实发起最小 completion（max_tokens=16，超时 60s）。成功 200 `{id, ok:true, latency_ms, reply}`；失败 **502** `{id, ok:false, latency_ms, error:"model_test_failed", message}` |

**模型视图字段（snake_case）：** `id`, `name`, `provider`, `model_id`, `base_url`, `api_key_masked`, `temperature`, `max_tokens`, `timeout_seconds`, `enable_thinking`, `reasoning_effort`, `frequency_penalty`, `context_length`, `structured_output_mode`, `enabled`, `is_default`, `is_fallback`, `source`（`system`/`managed`）, `read_only`；托管模型另带 `created_at`/`updated_at`。

**创建 / 更新请求体（camelCase）：**

| 字段 | 类型 | 必填 | 说明 / 默认 |
|------|------|------|------------|
| `name` | String | POST ✓ | ≤128；重名 400 `duplicate_name` |
| `modelId` | String | POST ✓ | ≤128 |
| `baseUrl` | String | POST ✓ | ≤512 |
| `provider` | String | ❌ | 默认 `openai`；写入严格校验 `openai`/`vllm`/`sglang`/`glm`/`deepseek`（方言） |
| `apiKey` | String | ❌ | ≤512；POST 缺省复用 `LLM_API_KEY`；PATCH 缺省=不变、`""`=清除 |
| `temperature` | Number | ❌ | 默认 0.3 |
| `maxTokens` | Number | ❌ | 默认 16384；PATCH ≤0 返回 400 `invalid_config` |
| `timeoutSeconds` | Number | ❌ | 默认 120 |
| `enableThinking` | Boolean | ❌ | 默认 false |
| `reasoningEffort` | String | ❌ | 推理强度（小写字母数字下划线格式校验）；空串=清除不下发；PATCH 缺省不变 |
| `frequencyPenalty` | Number | ❌ | 范围 [-2, 2]；不可撤销下发（PATCH 传 null/缺省不变） |
| `contextLength` | Number | ❌ | 默认 0；≤0 不传给模型 |
| `structuredOutputMode` | String | ❌ | 三态 `always`（含工具调用也支持原生结构化输出）/ `without_tools`（默认，仅无工具时原生，含工具走合成工具回落）/ `off`（不支持原生，统一合成工具回落）；写入严格校验，非法或 PATCH 空串 400 `invalid_config`；PATCH 缺省不变 |
| `enabled` | Boolean | ❌ | 默认 true |

**保存行为：** 托管模型名称唯一；PATCH 改名冲突 400 `duplicate_name`；字段长度超限 400 `invalid_config`；响应体为模型视图（含掩码 key）。错误码：400 `invalid_config` / `duplicate_name` / `system_model_readonly` / `model_disabled`；404 `model_not_found`；502 `model_test_failed`。

**会话绑定模型：** `POST /threads/chat` / `POST /agui/runs` 的 `model` 字段，或 `PATCH /threads/{sessionId}`。`""` / `"system"` 清除覆盖回默认；未知/已停用 → chat error 帧 `unknown_model` / `model_disabled`（不改变既有绑定）；运行期模型被删/禁用/查库失败时回落默认模型（fail-soft）。

---

## 11. 运维与辅助接口

### 11.1 OAF 热加载（`/admin/reload`）

OAF 包（`/config`）原位更新后免重启生效。设计见 [oaf-dynamic-reload-plan.md](oaf-dynamic-reload-plan.md)。

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/admin/reload?scope=auto` | **默认**：按指纹自动分流（仅 mcp-configs 变→原地 reload；AGENTS.md 变→整包重建 Agent） |
| POST | `/admin/reload?scope=mcp&server=weather` | 重载指定 MCP server；不带 `server` 重载全部 MCP |
| POST | `/admin/reload?scope=agent` | 强制整包重建 HarnessAgent（含 MCP 全量注册） |
| GET | `/admin/reload` | 只读状态：`{scope:"status", registeredServers:[{server, connected, tool_count, ...}]}` |

**响应（POST 200）：** `{scope, fingerprint_changed, agent_rebuilt, mcp_servers:[{server, action, ok, tool_count}], error?}`，`action` ∈ `reloaded`/`removed`/`skipped`/`registered`。非法 scope 返回 400；失败返回 500 `{scope, error, note:"old configuration remains active"}`（旧配置继续服务，下一轮对话生效，进行中的 turn 不打断）。端点无独立鉴权（与 `/debug/*` 同级，依赖集群内网入口保护）。

### 11.2 沙箱环境变量热更新（`PUT /sandbox/env`）

按 `userId + sessionId` 定位当前沙箱容器（USER 隔离域），把 env 合并写入 execd 的 `EXECD_ENVS` 点文件；后续命令由 execd 自动加载（`applied:"next_exec"`）。鉴权与 `/admin/*` 同级；值不落盘、不落日志、不出现在响应。

请求体：`{"userId":"...","sessionId":"...","env":{"KEY":"VALUE"}}`（`userId`/`sessionId` 非空 ≤256 且无控制字符，`env` 至少一键）。

成功响应：`{"userId","sessionId","sandboxId","updatedKeys":[...],"keys":[...],"count":N,"applied":"next_exec"}`。错误：400 `invalid_user_id`/`invalid_session_id`/`invalid_env`；409 `sandbox_disabled`；其他按 `SandboxEnvException` 状态码（沙箱不存在直接报错不兜底）。

### 11.3 浏览器人工接管（条件启用）

仅 `AGENT_BROWSER_ENABLED=true` 时注册路由（默认 `false` → 404）。会话归属校验同其它接口。

| 端点 | 方法 | 说明 |
|------|------|------|
| `/threads/{sessionId}/browser` | GET | 返回当前控制态 `{control:{owner,reason,by,trigger,since,expires_in_seconds}, sandbox:{ready,sandbox_id?|reason}, vnc_path:"/threads/{sid}/browser/vnc"}`；`owner` ∈ `AGENT`/`HUMAN` |
| `/threads/{sessionId}/browser/takeover` | POST | 人工接管（body 可选 `{reason}`），停止当前 agent turn，返回 `{control, stop_outcome}` |
| `/threads/{sessionId}/browser/release` | POST（SSE） | 人工释放控制并自动发起恢复对话轮（`RESUME_MESSAGE`），返回该 chat 的 SSE 流；未接管时 error 帧 `not_taken_over: ...`；首次业务帧失败自动恢复接管态 |
| `/threads/{sessionId}/browser/vnc-ticket` | POST | 签发 VNC 视图一次性票据 `{ticket, expires_in_seconds}` |

控制存储不可用返回 503 `control_store_unavailable` / `view_ticket_unavailable`。

### 11.4 skills-syncd 内部端点（集群内）

无鉴权、仅集群内访问（业务入口排除）：

| 端点 | 方法 | 说明 |
|------|------|------|
| `/internal/skills/version` | GET | `{version, skillCount, fileCount, sizeBytes, serverProtocol:"v1"}`；版本计算失败/不可用返回 503 |
| `/internal/skills/bundle?version=...` | GET | 返回 `application/gzip` 技能包，响应头 `X-Bundle-Sha256`；版本不匹配/不存在 404 |

### 11.5 A2A 接口

- **A2A JSON-RPC**：`POST /`（`application/json` 或 SSE `text/event-stream`），全量透传 SDK：`message/send`、`message/stream`、`tasks/get`、`tasks/cancel`、`tasks/resubscribe` 等。`message.metadata.sessionId`/`userId` 为保留键（支持 `X-User-Id` 覆盖身份）；`message/stream` 返回 `text/event-stream` 的 `event: jsonrpc` 帧；归属不符返回 JSON-RPC error `-32001`。
- **A2A 幂等 Job**（`agent.a2a-job.enabled=true` 时注册，默认关闭；需 `Agent-A2A-Job-Token` 认证过滤器）：

| 端点 | 方法 | 说明 |
|------|------|------|
| `/a2a/jobs` | POST | Header `Idempotency-Key`（或 body `idempotencyKey`）+ body `{text}`（≤32KB 非空）→ 200 `{job:{idempotencyKey,taskId,state}, idempotent:bool}`；409/503 附 `Retry-After: 5`；400 参数非法；401 token 缺失/错误；502 内部发送被拒 |
| `/a2a/jobs/{key}` | GET | 200 `{idempotencyKey,taskId,state:"in_progress"|"done"}` / 404；key 非 `[A-Za-z0-9._-]{1,128}` → 400；503 存储/准入不可用 |

### 11.6 调试与监控接口（`/debug/*`、`/monitor`）

- 页面：`GET /debug`（Debug Console，`static/debug/`）、`GET /monitor`（运营监控独立页，`static/monitor/`）、`GET /debug-agui`（仅 `AGENT_DEBUG_AGUI_ENABLED=true` 时装配，默认 false）。
- `/debug/config/env`、`/debug/config/oaf`：当前环境变量/OAF 配置（只读，脱敏）。
- `/debug/database/status`：各表行数/连接状态。
- `/debug/monitor/overview?userId=&from=&to=`：会话/用户/消息/轮次/工具调用与问题会话概览。
- `/debug/monitor/tools?limit=&userId=&from=&to=`：工具调用统计与最近调用明细。
- `GET /debug/monitor/guard`（别名 `/debug/api/monitor/guard`）：漏调工具守卫日志、按模型汇总与延迟分布；query `from/to/model/mode/verdict/sessionId/userId/beforeId/limit/includeSummary/includeRequest`。
- `/debug/monitor/sessions?userId=&keyword=&from=&to=&onlyProblem=&limit=&offset=`、`/debug/monitor/messages?...`、`/debug/monitor/qa-export?...`：监控会话列表/消息检索/QA 导出。
- `/debug/memory`、`/debug/user-skills`、`/debug/sandbox`、`/debug/sandbox-bindings`、`/debug/workspace`、`/debug/logs?level=&limit=`：内存、用户技能索引、沙箱、工作区与内存日志查看。
- `POST /debug/sandbox-cleanup`：仅 `AGENT_SANDBOX_LIFECYCLE_E2E_HOOKS=true` 时条件注册（测试钩子，默认 404）。
- `GET /actuator/health`：Spring Boot 健康检查（如启用 actuator）。

---

## 12. 错误处理

### 12.1 SSE error 帧

流式场景下错误以 SSE 帧返回（HTTP 200 + `text/event-stream`）：

```
data: {"type":"error","session_id":"...","error":"turn_in_progress: session 'xxx' has an active turn"}
```

| error / code | 说明 |
|--------------|------|
| `message or fileIds is required` | `message` 与 `fileIds` 均缺失（presetTurn 也不存在） |
| `preset_turn_invalid: ...` | `presetTurn.question`/`answer` 缺失或空白 |
| `preset_turn_conflict: ...` | `presetTurn` 与非空 `message`/`fileIds`/`outputSchema` 同传 |
| `invalid_output_schema: ...` | `outputSchema` 非非空 JSON 对象 |
| `output_schema_too_large: ...` | `outputSchema` 序列化后 > 32KB |
| `system_prompt_too_long: ...` | `systemPrompt` 超过 65536 字符（门控开启时校验） |
| `thread_not_found: ...` | 会话不存在或归属不符 |
| `unknown_model: xxx` / `model_disabled: xxx` | `model` 选择不存在/已停用 |
| `turn_in_progress: session '...' has an active turn...` | 同 session 排队等待 120s 超时 |
| `turn_pending_confirm: session '...' is in ASKING state...` | 会话挂起等待人工确认，入口预检拒绝；先走确认流程 |
| `confirm_context_not_found: ...` | 确认上下文不存在或已过期（confirm-stream 预检） |
| `turn_setup_failed: ...` / `sandbox_create_failed: ...` 等 | 运行期建立/执行异常 |
| `user_quota_exhausted`（error 帧 `code` 字段） | 预检放行后竞态撞配额（附 `quota`/`message`/`bindings`，见 §2.1） |
| `control_store_unavailable` / `not_taken_over` | 浏览器接管相关错误帧 |

### 12.2 HTTP 错误响应

非流式/预检错误统一 JSON：`{"error":"<机器码>","message":"<人读说明>"}`（配额 409 用 `code` 字段；个别端点如确认/停止按上表返回）。

| 状态码 | 典型场景 |
|--------|----------|
| 400 | 请求体/参数非法（`bad_request`/`invalid_config`/`invalid_*`/`unknown_model`/`model_disabled`/`invalid_name` 等） |
| 401 | A2A Job token 缺失/错误（条件启用时） |
| 403 | 上传/下载关闭（`upload_disabled`）、技能目录只读（`read_only`）、MCP ask 需确认（`needsConfirm:true`） |
| 404 | 资源不存在（`thread_not_found`/`model_not_found`/`not_found`/`context_not_found`/`confirm_context_not_found`/`nothing_to_stop`/`session_not_found`） |
| 409 | 协议冲突 `protocol_mismatch`、沙箱配额满 `user_quota_exhausted`、重复确认 `confirm_already_consumed`、租约冲突 `turn_in_progress`、HITL 挂起 `turn_waiting_confirm`、`turn_not_ready`、`conflict`、`name_conflicts_with_package`、远程确认预检/路由冲突 |
| 413 | 上传/内容超限（`file_too_large`/`content_too_large`/`zip_too_large`/`context_budget_exceeded`/`context_entry_limit_exceeded`）、归档超限（413 无 body） |
| 415 | MIME 不在白名单（`unsupported_file_type`） |
| 429 | 待消费文件数超限（`too_many_pending_files`） |
| 500 | 服务端内部错误（`internal_error`、技能读写失败、远程路由失败 `remote_route_failed`） |
| 502 | 模型连接测试失败（`model_test_failed`）、文件存储对象丢失/外部代理失败、A2A Job 确定未受理 |
| 503 | 依赖或能力不可用（`event_store_unavailable`/`storage_unavailable`/`turn_stop_unavailable` 等，以及技能/沙箱/Bridge 不可用） |

> `ResponseStatusException` 统一映射为 `{"error":"request_rejected","message":"..."}` 并透传其状态码；`IllegalStateException` → 409 `conflict`；未匹配静态资源/未注册条件端点 → 404 `not_found`；未捕获异常 → 500 `internal_error`。

---

## 13. 前端对接指南

### 13.1 基础 SSE 客户端（正确处理 TCP 分包）

```javascript
// 推荐 fetch + ReadableStream；所有请求带 X-User-Id（网关注入时可省略）
async function postSse(path, body, { userId, signal, onFrame } = {}) {
  const response = await fetch(path, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Accept': 'text/event-stream',
      ...(userId ? { 'X-User-Id': userId } : {}),
    },
    body: JSON.stringify(body),
    signal,
  });
  if (!response.ok) {
    // 409 user_quota_exhausted / protocol_mismatch、404 等非 SSE 错误
    const payload = await response.json().catch(() => ({}));
    return { ok: false, status: response.status, payload };
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let lastSeq = 0;
  const emitBlock = (block) => {
    let frameId = null;
    const dataLines = [];
    for (const line of block.split(/\r?\n/)) {
      if (line.startsWith(':')) continue;                    // comment (: connected / : hb)
      if (line.startsWith('id:')) frameId = Number(line.slice(3).trim());
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
    }
    if (dataLines.length === 0) return;
    const event = JSON.parse(dataLines.join('\n'));
    if (Number.isFinite(frameId)) lastSeq = frameId;         // 游标取 SSE id: 行
    onFrame?.(event, frameId);
  };
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let sep;
    while ((sep = buffer.indexOf('\n\n')) >= 0) {
      emitBlock(buffer.slice(0, sep));
      buffer = buffer.slice(sep + 2);
    }
  }
  if (buffer.trim()) emitBlock(buffer);
  return { ok: true, lastSeq };
}

async function sendChat(sessionId, message, userId, extra = {}) {
  const body = { message, ...extra };
  if (userId) body.userId = userId;
  if (sessionId) body.sessionId = sessionId; // 省略则由服务端生成并下发 session_created
  return postSse('/threads/chat', body, { userId });
}
```

**断连续传（任意副本）：**

```javascript
async function resumeStream(sessionId, lastSeq, userId, onFrame, signal) {
  const url = `/threads/${encodeURIComponent(sessionId)}/subscribe?afterSeq=${lastSeq}`;
  const response = await fetch(url, {
    headers: { Accept: 'text/event-stream', ...(userId ? { 'X-User-Id': userId } : {}) },
    signal,
  });
  if (!response.ok) {
    // 404 归属/不存在；409 protocol_mismatch；503 event_store_unavailable：保留本地游标不要重置
    throw new Error(`resume failed: HTTP ${response.status}`);
  }
  // 解析逻辑同 postSse（按 \n\n 分块，id: 行更新 lastSeq，comment 行用于判活）
  // 收到 done 关闭；收到 interrupted 展示中断态；收到 error 展示错误
}
```

**文件上传：**

```javascript
async function uploadFile(file, userId, sessionId) {
  const form = new FormData();
  form.append('file', file);
  if (userId) form.append('userId', userId);
  if (sessionId) form.append('sessionId', sessionId);
  const resp = await fetch('/files/upload', {
    method: 'POST', body: form, headers: userId ? { 'X-User-Id': userId } : {},
  });
  if (!resp.ok) throw new Error(JSON.stringify(await resp.json().catch(() => ({}))));
  return resp.json(); // { file_id, file_name, mime_type, size }
}
```

**会话停止：**

```javascript
async function stopTurn(sessionId, userId) {
  const resp = await fetch(`/threads/${encodeURIComponent(sessionId)}/stop`, {
    method: 'POST', headers: userId ? { 'X-User-Id': userId } : {},
  });
  // 202 {state:"stopping"}；404 nothing_to_stop/thread_not_found；409 turn_waiting_confirm/turn_not_ready；503 turn_stop_unavailable
  return { status: resp.status, body: await resp.json().catch(() => ({})) };
}
```

> 仅 abort 前端 SSE 连接**不会**停止服务端执行（Durable SSE 断连不杀 turn）；要停止必须调用 `POST /threads/{sid}/stop`。

### 13.2 事件渲染逻辑

```javascript
function handleEvent(event) {
  switch (event.type) {
    case 'session_created': onSessionCreated(event.session_id); break;
    case 'AGENT_START': onStreamStart(event); break;
    case 'waiting': showWaitingStatus(event.session_id); break;
    case 'TEXT_BLOCK_DELTA': appendText(event.blockId, event.delta, event.generateReason); break;
    case 'TEXT_BLOCK_START': openTextBlock(event.blockId); break;
    case 'TEXT_BLOCK_END': closeTextBlock(event.blockId); break;
    case 'THINKING_BLOCK_DELTA': appendThinking(event.blockId, event.delta); break;
    case 'MODEL_CALL_END': updateTokens(event); break;
    case 'TOOL_CALL_START': showToolCall(event.toolCallId, event.toolName, event.ui, event.directReturn); break;
    case 'TOOL_CALL_DELTA': appendToolArgs(event.toolCallId, event.delta); break;
    case 'TOOL_CALL_END': finishToolArgs(event.toolCallId); break;
    case 'TOOL_RESULT_TEXT_DELTA': appendToolOutput(event.toolCallId, event.delta); break;
    case 'TOOL_RESULT_DATA_DELTA': showToolMedia(event.tool_call_id, event.media_type, event.data, event.url); break;
    case 'TOOL_RESULT_END': updateToolResult(event.toolCallId, event.state); break;
    case 'tool_call_summary': renameToolRow(event.toolCallId, event.summary); break;
    case 'tool_result_preview': setToolPreview(event.toolCallId, event.preview); break;
    case 'file_ready': showFileCard(event); break;
    case 'structured_output': showStructuredOutput(event.data); break;
    case 'stage_progress': onStageProgress(event.stageIndex, event.text); break;
    case 'turn_progress_summary': onTurnSummary(event.summary, event.stageCount); break;
    case 'sandbox_rebuilt': showNotice(event.message); break;
    case 'subagent_exposed': onSubagentExposed(event); break;
    case 'permission_ask': showConfirmCard(event.tool_calls, event.reply_id, event.turnId); break;
    case 'cancelled': onUserStopped(event.reason); break;
    case 'AGENT_RESULT': onAgentResult(event); break;
    case 'AGENT_END': onStreamEnd(event.usage, event.elapsed_ms); break;
    case 'done': onReplayComplete(); break;
    case 'interrupted': onTurnInterrupted(event.reason); break;
    case 'error': showError(event.error, event.code, event); break;
    default:
      // 远程转发事件按 event.source 路由进远程面板（勿混入主回复流）；
      // 其余未知 SDK 原生事件可忽略或原样展示
      if (event.source) onRemoteEvent(event);
      break;
  }
}
```

**渲染约定：** 文本按 `blockId` 累加；`TOOL_RESULT_END.state` 取 `SUCCESS`/`ERROR`/`INTERRUPTED`/`DENIED`/`RUNNING`；`tool_call_summary`/`tool_result_preview` 用 camelCase `toolCallId` 认领工具行；`file_ready` 与历史 `files[]` 共用下载卡片组件；`structured_output.data` 直接作为结构化结果对象渲染。

### 13.3 HITL 确认流程

```
1. 收到 permission_ask → 渲染确认卡片（工具名 + 参数 JSON + tool_calls[].tool_call_id）
   （注意：之后仍会收到 REQUEST_STOP/AGENT_RESULT/AGENT_END，流以 AGENT_END 关闭；归一终态取 permission_ask）
2. 用户点击「批准」/「拒绝」，对每个 tool_call_id 组装 results[]（confirmed:true/false, accept_rule）
3. 调用确认接口（确认期间若已切到 waiting_confirm，可先读 /status 的 pending_confirm 重建卡片）：
   - 方式一（推荐，流式）：POST /threads/{sessionId}/confirm-stream
     → 复用同一 handleEvent 渲染恢复事件（含 tool_call_summary/tool_result_preview 补发帧）
     → 远程确认行带 confirmKey（如 task:{id}），流回 confirm_routed + done，后续事件转 /subscribe 观察
   - 方式二（同步）：POST /threads/{sessionId}/confirm
     → 阻塞拿到 {response, thread_id}
4. 错误处理：404 confirm_context_not_found/thread_not_found；409 confirm_already_consumed/turn_in_progress/protocol_mismatch
```

### 13.4 页面刷新恢复

```
1. 从 localStorage 恢复当前 sessionId、userId 与最后收到的 lastSeq（游标取 SSE id: 行）
2. GET /threads/{sessionId}/status（带 X-User-Id）→ 判断 state：
   - working → GET /subscribe?afterSeq=lastSeq（reply_id 非空时可加 replyId=reply_id）
   - waiting_confirm → 渲染确认卡（pending_confirm 非空时优先用其重建）→ 走确认流程
   - completed → 可直接 GET /subscribe?afterSeq=lastSeq 回放至 done，或仅用 history 回显
   - interrupted / failed → 展示中断/失败态并允许重发
   - idle → 空白输入状态
   - 503 event_store_unavailable → 保留本地游标，提示可重试，不要重置为 0
3. 并行 GET /threads/{sessionId}/history（或 /threads/{sessionId}）：
   - messages 回显（含工具调用摘要/输出、压缩分隔条、失败留痕）
   - pendingConfirm 存在 → 弹确认卡片 → 走确认流程
   - files 非空 → 渲染产出文件卡片；context 非空 → 展示已注入资料
```

### 13.5 并发、停止与断连

- 同 session 并发请求自动排队；收到 `waiting` 帧展示排队提示，每 15s 一帧；超时 120s 返回 `turn_in_progress` error 帧。
- 用户点击「停止」调用 `POST /threads/{sid}/stop`（202 后可显示 `stopping`），等待 `cancelled` → `AGENT_END`；`/status` 的 `stopping:true` 可用于刷新后识别停止中。
- 仅 abort 连接不会终止服务端执行；需要终止执行时调用 stop。断连后凭最后 `id:` 调 `/subscribe?afterSeq=` 续传；SSE 超时判活按任意字节（含 `:hb`）计时。
- 协议锁定：同一会话不要混用 native 与 AG-UI 接口；混用返回 409 `protocol_mismatch`。

---

## 14. 数据表参考

> 完整 DDL 见 [schema-full.sql](schema-full.sql)（快照同步至 V29）。表名支持前缀隔离模式（`AGENT_DB_TABLE_PREFIX` + Flyway `db/migration-common` / `db/migration-prefixed` 变体）；表结构演进一律走 Flyway 迁移。以下为与本前端文档相关的主要表：

### session_user（会话→用户映射 / 标题 / 模型 / 协议）

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK | 业务会话 id |
| `user_id` | VARCHAR(255) | 归属用户 |
| `remark` | VARCHAR(512) | 会话标题（空串=未生成） |
| `model` | VARCHAR(128) | 会话绑定托管模型 id（空串=默认模型） |
| `protocol` | VARCHAR(16) NOT NULL DEFAULT `'native'` | V29：`native` / `agui` |
| `created_at` / `updated_at` | DATETIME(3) | 创建/最近活动时间 |

### confirm_context（HITL 确认上下文）

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` + `confirm_key` | VARCHAR(255)+VARCHAR(191) PK | 本地行 `local`；远程行 `task:{task_id}` |
| `tool_calls_json` | MEDIUMTEXT | 待确认工具调用列表 |
| `skills_json` | MEDIUMTEXT NULL | V16：原轮技能白名单快照 |
| `system_prompt` | MEDIUMTEXT NULL | V25（前缀变体 V26）：原轮 systemPrompt 快照 |
| `remote_task` | MEDIUMTEXT NULL | 远程任务信息 |
| `reply_id` | VARCHAR(64) | 触发确认的 reply 标识 |
| `runtime_session_id` / `runtime_user_id` | VARCHAR(255) | 网关运行时身份 |
| `created_at` / `consumed` | DATETIME(3) / TINYINT(1) | 创建时间；0=待确认，1=已消费（CAS） |

**TTL：** 本地行默认 30 分钟（`AGENT_CLEANUP_CONFIRM_TTL_MINUTES`）；远程行默认 24 小时（`AGENT_REMOTE_CONFIRM_TTL_HOURS`）。

### turn_lease / turn_intent / turn_stop

| 表 | 关键列 | 说明 |
|----|--------|------|
| `turn_lease` | `session_id` PK, `token` CHAR(36), `expires_at`, `created_at` | 单会话执行权互斥；TTL 默认 60s、续租 20s；HITL 挂起在 turn 收尾释放 |
| `turn_intent` | `session_id` PK, `reply_id`, `state`, `error_text`, `expires_at` | 排队 turn 意图：排队期暴露 turn id 给 `/status`；超时/失败写 `FAILED` 供 `/status` 展示 `failed`；TTL 180s |
| `turn_stop` | `session_id` PK, `reply_id`, `requested_by`, `requested_at` | 单轮停止请求；属主副本按 reply_id 栅栏匹配并 interrupt；收尾即删 |

### Redis 事件流（原 session_event 表已停写）

| Key | 类型 | 说明 |
|-----|------|------|
| `sess:{sid}:events` | Stream | 事件流；Stream ID = `<seq>-0`（ID 即 seq）；字段：`t` 事件类型、`r` replyId、`p` 完整事件 JSON（AG-UI 会话为 AG-UI 帧数组 JSON） |
| `sess:{sid}:replies` | ZSET | member=replyId，score=该 reply 首个 seq，供 `replyId` 过滤/回放 |

- **seq 计数器**在进程内按 session 维护，turn 开始时从流顶端 `XREVRANGE ... COUNT 1` 播种，不落 Redis。
- **保留期：** key TTL 7 天（每次写入续期，表示最后一次写入后 7 天），单 session 最多 250,000 条（`AGENT_REDIS_MAX_LEN_PER_STREAM`，`XADD MAXLEN ~`）。
- **持久性要求：** Redis `appendonly yes`、`appendfsync everysec`、`maxmemory-policy noeviction`（合规自检仅 ERROR 日志不阻断启动）。
- 删除会话时 `DEL` 两把 key；每日清理不涉及事件流。

### session_message（会话消息轨归档）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK 自增 | 归档分页游标（`beforeId`/`nextBeforeId`） |
| `session_id` + `msg_id` | VARCHAR(255)+VARCHAR(128) 唯一 | 幂等归档（重复按 merge 合并） |
| `kind` | VARCHAR(32) | 默认 `message` |
| `role` | VARCHAR(32) | user / assistant / …；压缩摘要 `name=__compaction_summary__` |
| `reply_id` | VARCHAR(64) | turn 信封 id |
| `trace_id` | VARCHAR(32) | OTel traceId（首非空优先） |
| `msg_data` | LONGTEXT | 消息 JSON |
| `created_at` / `updated_at` | DATETIME(3) | 时间 |

**开关：** `AGENT_HISTORY_ARCHIVE_ENABLED`（默认 true）；清理：`SessionCleanupService` 按保留期删除（默认 30 天，`AGENT_CLEANUP_SESSION_RETENTION_DAYS`）。

### session_context（会话注入上下文）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK 自增 | — |
| `session_id` + `context_key` | 唯一键 | key 规则 `[A-Za-z0-9._-]{1,64}`（`utf8mb4_bin` 区分大小写） |
| `title` | VARCHAR(255) | 单行 ≤255，缺省取 key |
| `content` / `content_chars` | MEDIUMTEXT / INT | 正文与字符数 |
| `user_id` | VARCHAR(255) | 认领/归属用户 |
| `created_at` / `updated_at` | DATETIME(3) | 时间 |

**预算：** 会话合计 `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS`（默认 30000，含渲染字符），条目上限 50。

### file_asset（文件资产元数据）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | VARCHAR(36) PK | 文件 ID（UUID） |
| `user_key` | VARCHAR(255) | 用户标识 |
| `session_id` / `reply_id` | VARCHAR(255)/VARCHAR(64) | 绑定会话/产出轮次 |
| `file_name` / `workspace_path` | VARCHAR(255)/VARCHAR(512) | 文件名 / 工作区相对路径 |
| `mime_type` / `size` | VARCHAR(128) / BIGINT | MIME / 字节数 |
| `storage_type` / `storage_key` | VARCHAR(16)/VARCHAR(512) | `local`/`s3`/`external`（外部交付代理）与对象 key（唯一约束） |
| `origin` | VARCHAR(16) | `upload`（用户上传）/ `generated`（Agent 产出） |
| `status` | VARCHAR(16) | `pending` / `injected` |
| `created_at` | DATETIME(3) | 创建时间 |

**索引：** `idx_user_status (user_key,status)`、`idx_session (session_id,created_at)`、`idx_origin_status`、`idx_reply (reply_id)`、`idx_fa_origin_created_at`、`uk_storage (storage_type,storage_key)`。**保留期：** upload 文件默认 7 天（`FILE_RETENTION_DAYS`）。

### tool_audit_log（工具调用审计）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK 自增 | — |
| `session_id` / `tool_name` / `tool_call_id` | VARCHAR | 会话/工具名/调用 ID |
| `state` | VARCHAR(32) | 事件类型（`TOOL_CALL_START`/`TOOL_RESULT_END` 等） |
| `payload_json` | MEDIUMTEXT | 事件 JSON |
| `created_at` | DATETIME(3) | 时间 |

异步批量写入、失败静默降级；保留期默认 30 天（`AGENT_CLEANUP_AUDIT_RETENTION_DAYS`）。

### model_config（托管模型配置）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | VARCHAR(64) PK | UUID |
| `name` | VARCHAR(128) UNIQUE | 唯一名称 |
| `provider` | VARCHAR(32) DEFAULT `openai` | 方言 `openai`/`vllm`/`sglang`/`glm`/`deepseek` |
| `model_id` / `base_url` | VARCHAR(128) / VARCHAR(512) | 模型 ID / 端点 |
| `api_key` | VARCHAR(512) NULL | 明文列（接口一律掩码返回） |
| `temperature` / `max_tokens` / `timeout_seconds` | DOUBLE / INT / INT | 默认 0.3 / 16384 / 120 |
| `enable_thinking` / `reasoning_effort` / `frequency_penalty` | TINYINT(1)/VARCHAR(16)/DOUBLE | 采样参数 |
| `context_length` | INT | >0 才传给模型 |
| `structured_output_mode` | VARCHAR(32) NOT NULL DEFAULT `'without_tools'` | V28：`always`/`without_tools`/`off` |
| `enabled` / `is_default` / `is_fallback` | TINYINT(1) | 启用/全局默认/备用（DB 覆盖 env） |
| `created_at` / `updated_at` | DATETIME(3) | 时间 |

### ui_context（MCP Apps 静默上下文）

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK | 会话 |
| `content` | MEDIUMTEXT NULL | 文本内容 |
| `structured_context` | JSON NULL | 结构化内容 |
| `updated_at` | DATETIME(3) | 更新时间 |

### sandbox_user / sandbox_binding（沙箱配额与绑定）

- `sandbox_user`：`user_key` PK + `binding_count`（配额计数锚点，与绑定行数不变量同事务维护）。
- `sandbox_binding`：`id` 自增 PK、`user_key`、`session_id`（唯一）、`sandbox_id`（唯一，PENDING 占位为 `pending:{uuid}`）、`expires_at`、时间列；过期行由懒剔除 + `SessionCleanupService` 清理（默认保留 7 天，`AGENT_CLEANUP_SANDBOX_BINDING_RETENTION_DAYS`）。

### skill_state / global_skill_sync / guard_judge_log

- `skill_state`：`(agent_slug, skill_name)` PK + `disabled` BOOLEAN（V20/V21，只读挂载下包内技能启停持久化；`skill_name` 为 `utf8mb4_bin` 区分大小写）。
- `global_skill_sync`：`sync_key` PK + `package_version`、`skill_revision`、`deleted_skills_json`、`updated_at`（V22，跨服务全局技能同步/发布 revision）。
- `guard_judge_log`：漏调工具守卫判定日志（V27）：`id`、`session_id`、`turn_id`、`mode`、`model`、`verdict`、`confidence`、`suggested_tool`、`nudge_triggered`、`error_fail_open`、`latency_ms`、`probs_json`、`request_json`、`reason`、`human_label`、`created_at` 及汇总索引；保留期 `AGENT_GUARD_MISSING_TOOL_LOG_RETENTION_DAYS`（默认 14 天）。

### agent_state / agent_fs（SDK 持久层）

- `agent_state`：`(session_id, state_key, item_index)` PK、`state_data` LONGTEXT、`version`、`created_at`/`updated_at`——当前对话上下文与 HITL ASKING 快照权威源。
- `agent_fs`：`(namespace_path, item_key)` PK、`value_json` LONGTEXT、`version`、`updated_at`——用户技能 L4、会话工作区文件等 KV 存储（`IsolationScope.USER` 按用户隔离）。

---

## 15. AG-UI 协议输出面

> 设计权威：[agui-native-parity-design.md](agui-native-parity-design.md)（2026-10-24 实施）。
> **默认开启**：`AGENT_AGUI_ENABLED=true`（`application.yml` 与 `@ConditionalOnProperty` matchIfMissing 均默认 true）；
> 显式 `AGENT_AGUI_ENABLED=false` 时端点不注册返回 404。开启后与 native 面并存，本节词表仅作用于 `/agui/*`。
> 会话创建时经 V29（`session_user.protocol` 列，DEFAULT `'native'`）锁定协议，跨协议调用返回 HTTP 409 `protocol_mismatch`（见 15.7）。

### 15.1 端点

| 端点 | 方法 | 说明 |
|------|------|------|
| `/agui/runs` | POST（SSE） | 标准 AG-UI run：`RunAgentInput` 平台投影，请求体字段见 15.2 → SSE AguiEvent 流；输出 `id:` 行 = 信封 seq，空闲 `: hb` comment |
| `/agui/threads/{threadId}/events?afterSeq=&runId=` | GET（SSE） | 平台扩展续传端点：复用 Tailer 回放/追赶/终态探测，按 seq 逐帧渲染；`runId` 可选过滤单 run |
| `/threads/{sessionId}/status`、`/stop`、`/history`、`/files/*`、`/mcp/*`、`/models` 等 | — | 协议无关，双面共用 |

- `threadId` 即平台 sessionId（跨面同源；归属校验同 native 面）；省略时服务端生成 UUID 并绑定为 `agui` 协议。
- 身份只认 `X-User-Id` 请求头（网关注入；没有 body `userId` 字段），缺省 `debug-user`。
- `messages` 只取**最后一条 `role=user` 消息**文本（content 为字符串，或 content blocks 中 `type=text` 的拼接）；`fileIds`/`model`/`skills`/`tools`/`systemPrompt` 已消费，`forwardedProps` 同名键优先于请求体顶层字段；`state`/`context` 不消费。
- `systemPrompt` 受 `AGENT_TURN_SYSTEM_PROMPT_ENABLED`（默认 false）与 65536 长度上限门控；超限返回 `RUN_ERROR` `system_prompt_too_long`。
- 断连不杀 run（与 native 面一致），客户端经 events 端点按 `afterSeq` 续传。

### 15.2 请求体（POST /agui/runs）

```json
{
  "threadId": "sess-1",
  "runId": "run-1",
  "messages": [{"id": "m1", "role": "user", "content": "你好"}],
  "resume": [],
  "forwardedProps": {
    "model": "model-id",
    "skills": ["refund"],
    "tools": ["query"],
    "systemPrompt": "你是发布评审专家",
    "fileIds": ["..."]
  },
  "fileIds": [], "model": "", "skills": [], "tools": [], "systemPrompt": ""
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `threadId` | String | ❌ | 平台 sessionId；省略生成 UUID；已存在会话需归属本用户且协议为 `agui` |
| `runId` | String | ❌ | run 标识；省略生成 UUID；同时用于 interruptId 前缀与事件过滤 |
| `messages` | Array | 非 resume 轮需含最后一条 user 消息 | `{id, role, content}`；只取最后一条 user 文本/文本块 |
| `resume` | Array | ❌ | 非空走 HITL 恢复（见 15.4），此时忽略 messages 文本 |
| `forwardedProps` | Object | ❌ | 平台消费键：`fileIds`/`model`/`skills`/`tools`/`systemPrompt`，同名键优先于顶层字段 |
| `fileIds` / `model` / `skills` / `tools` / `systemPrompt` | — | ❌ | 与 native `/threads/chat` 同名语义一致（`systemPrompt` 门控/上限相同）；`tools` 顶层仅接受字符串数组，`forwardedProps.tools` 接受任意元素转字符串 |
| `outputSchema` / `presetTurn` | — | — | AG-UI 投影当前**不支持**，勿传入（会被忽略，不触发结构化输出） |

**错误帧（`RUN_ERROR`）：** `{"type":"RUN_ERROR","threadId":"...","runId":"...","message":"...","code":"PLATFORM_ERROR"}`（`code` 默认 `PLATFORM_ERROR`；流内竞态撞沙箱配额时为 `USER_QUOTA_EXHAUSTED`，`message` 为配额 SSE 帧 JSON；预检配额拒绝同样以 `RUN_ERROR` 帧返回，`message` 为配额载荷）。常见 message：`thread_not_found: ...`、`invalid_input_error: no user message`、`unknown_model: ...`/`model_disabled: ...`、`turn_pending_confirm: ...`、`turn_in_progress: ...`、`invalid_resume: ...`、`confirm_context_not_found: ...`、`turn_setup_failed: ...`、`turn_lease_max_lifetime_exceeded: ...`、`turn_lease_lost: ...`、`remote_confirm_bridge_unavailable`。native 会话调用 `/agui/runs` 为 HTTP 409 `protocol_mismatch`（不是 RUN_ERROR）。

### 15.3 AG-UI 事件词表（服务端产出）

| AgentEvent / 平台事件 | AG-UI 事件 | 说明 |
|------|------|------|
| AGENT_START | `RUN_STARTED` | run 起点（每 run 重新发起；平台控制帧另见下） |
| TEXT_BLOCK_START/DELTA/END | `TEXT_MESSAGE_START/CONTENT/END` | SDK 对空 START 延迟发帧（首个 DELTA 成对产出） |
| THINKING_BLOCK_* | `REASONING_MESSAGE_*` | 受 `AGENT_AGUI_ENABLE_REASONING` 控制 |
| TOOL_CALL_START/DELTA/END | `TOOL_CALL_START/ARGS/END` | 参数发射受 `AGENT_AGUI_EMIT_TOOL_CALL_ARGS` 控制 |
| TOOL_RESULT_START/TEXT_DELTA/DATA/END | `TOOL_CALL_RESULT` | 恢复段孤儿结果由平台预播种解锁 |
| ModelCallEnd | `CUSTOM(name=token_usage)` | value 含 `delta`/`cumulative` token 统计（受 `AGENT_AGUI_EMIT_TOKEN_USAGE` 控制） |
| RequireUserConfirmEvent | `RUN_FINISHED(outcome=interrupt)` | interruptId=`{runId}:{toolCallId}`；metadata 含 `agentscope.interruptKind=permission_confirm`、`toolName`、`toolInput`、`replyId`；responseSchema=approved；同一 run 内多个 ask 合成在唯一 RUN_FINISHED 上 |
| 子 agent 转发事件 | `CUSTOM(name=remote_agent_event)` | value=`{source, event}`（不受 emitSubagentEventsAsNative 影响，远程回流统一隔离）；本地子 agent 事件受 `AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE` 控制 |
| tool_call_summary / tool_result_preview | `CUSTOM(name=同帧名)` | value=帧原文（含 `toolCallId`/`toolName`/`summary` 或 `preview`） |
| file_ready | `CUSTOM(name=file_ready)` | value=帧原文（`file_id`/`file_name`/`download_url` 等） |
| mcp_app_ui | `CUSTOM(name=mcp_app_ui)` | value=`{type, toolCallId, toolName, server, resourceUri}`；前端可装载 MCP App 卡片 |
| subagent_exposed | `CUSTOM(name=subagent_exposed)` | value=帧原文 |
| sandbox_rebuilt | `CUSTOM(name=sandbox_rebuilt)` | value=帧原文 |
| stage_progress / turn_progress_summary | `CUSTOM(name=同帧名)` | value=帧原文；见附录 B |
| 取消 | `CUSTOM(name=platform.control, value={kind:"cancelled",reason:"user_stopped"})` | 排在 `RUN_FINISHED` 前 |
| 远程确认路由回执 | `CUSTOM(name=platform.control, value=confirm_routed 回执)` | resume[] 带远程 `confirmKey` 时，随后 `RUN_FINISHED` |
| DATA_BLOCK_* 等未映射事件 | `RAW` | SDK 官方回退语义 |

**单编码与多帧：** AG-UI 会话经 `emitRaw` 直接以 AG-UI 帧 JSON 数组为 payload 单写 `t/r/p` 三字段（不再 p+pa 双写）；一次事件编码出多帧时，续传端点按数组元素逐帧下发，各帧共享同一 `id:`（信封 seq，`afterSeq` 整组跳过）。存量 `p/pa` 双编码行仅 2026-12-14 前历史数据，读侧兼容按 JSON 数组拆帧。

### 15.4 HITL `resume[]`（与 native confirm 双面互认）

```json
POST /agui/runs
{
  "threadId": "sess-1",
  "runId": "run-2",
  "messages": [],
  "resume": [
    {
      "interruptId": "run-1:call-1",
      "status": "resolved",
      "payload": {"approved": true, "acceptRule": false}
    }
  ]
}
```

- `interruptId` 形如 `<runId>:<toolCallId>`（按最后一个 `:` 解析 toolCallId；缺失/格式错 → `RUN_ERROR invalid_resume`）。
- `status=resolved` 且 `payload.approved === true`（严格布尔，仅 `true` 放行）才批准；`status=cancelled` 或 `approved=false` 视为拒绝。
- `payload.acceptRule` 为**平台扩展**（官方客户端不传即无规则），透传 native `accept_rule` 能力；`payload.confirmKey`（非 `local`）或 `interruptId` 以 `task:` 开头可路由远程确认（本流返回 `RUN_STARTED` → `platform.control(confirm_routed)` → `RUN_FINISHED`，后续事件经 `/agui/threads/{id}/events` 续传）。
- 确认上下文与 native 面**同表同 CAS**：任一面确认后另一面重复提交报错（AG-UI 侧 `RUN_ERROR`，native 侧 409 `confirm_already_consumed`）。
- 挂起会话（ASKING）直接发起新 run（无 `resume`）：`RUN_ERROR turn_pending_confirm`，须先 resume；无待确认时提交 resume → `confirm_context_not_found`。
- 恢复段继承原轮 `skills` 与 `systemPrompt` 快照（Flyway V25/V26）。

### 15.5 续传端点渲染语义（GET /agui/threads/{threadId}/events）

- 归属不符：HTTP 404（`ResponseStatusException` 映射 `request_rejected`）；native 会话：HTTP 409 `protocol_mismatch`。
- 按 seq 逐帧下发：读取事件的 `p` 字段（JSON 数组按元素拆分，单元素逐帧下发，`id:` 行均为信封 seq；非数组 payload 原样作为单帧下发）；`runId` 传入时经 replies 索引过滤单 run。
- 回放/追赶期间空闲发 `: hb` comment；执行副本崩溃/被抢占补 `CUSTOM(name=platform.control, value={kind:"interrupted", reason:"turn_interrupted"})` 并关流；正常完成不补帧（`RUN_FINISHED` 已是数据事件，避免双终态）；错误补 `RUN_ERROR`（code `PLATFORM_TURN_ERROR`）；排队失败为 `RUN_ERROR`。
- 本端点不读 `Last-Event-ID`，游标显式传 `afterSeq`。

### 15.6 配置（`application.yml` → `agent.agui.*` / env `AGENT_AGUI_*`）

| 键 | env | 默认 | 说明 |
|----|-----|------|------|
| `agent.agui.enabled` | `AGENT_AGUI_ENABLED` | `true` | 总开关；false 时 `/agui/*` 404 |
| `agent.agui.emit-token-usage` | `AGENT_AGUI_EMIT_TOKEN_USAGE` | `true` | 是否发 `CUSTOM(token_usage)` |
| `agent.agui.emit-tool-call-args` | `AGENT_AGUI_EMIT_TOOL_CALL_ARGS` | `true` | 是否发 `TOOL_CALL_ARGS` |
| `agent.agui.enable-reasoning` | `AGENT_AGUI_ENABLE_REASONING` | `true` | 是否映射 `REASONING_MESSAGE_*` |
| `agent.agui.emit-subagent-events-as-native` | `AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE` | `false` | 子 agent 事件是否走原生映射（默认 `CUSTOM(subagent.*)`） |
| `agent.debug.agui-enabled` | `AGENT_DEBUG_AGUI_ENABLED` | `false` | 独立控制 `/debug-agui` 调试页注册，与 `agent.agui.enabled` 无关 |

### 15.7 会话协议绑定（V29）

会话经 V29（`session_user.protocol` 列，DEFAULT `'native'`）绑定协议：native 会话调 `/agui/runs` 与 `/agui/threads/{id}/events` 返回 HTTP 409 `protocol_mismatch`；agui 会话调 native 面（`/threads/chat`、`/threads/{sid}/subscribe`、`/threads/{sid}/confirm`、`/threads/{sid}/confirm-stream`）返回 HTTP 409 `protocol_mismatch`（`GlobalExceptionHandler` 将 `ProtocolMismatchException` 统一映射为 CONFLICT + JSON）。

---

## 附录 A：完整 SSE 事件时序示例

> 示例省略部分重复/可选字段；所有业务帧顶层含 `session_id`，非 delta 帧含 `turnId`（= turn 信封 id）；真实事件有 `id:` 行（下表省略 `id:` 行写法）。

### A.1 普通对话（无工具调用）

```
→ POST /threads/chat  {"message":"你好","userId":"alice"}   ← sessionId 在 body，前省略自动生成

data: {"type":"session_created","session_id":"auto-uuid-1"}
data: {"type":"AGENT_START","session_id":"auto-uuid-1","replyId":"r1","turnId":"turn-1","created_at":1794389270601,"id":"e1"}
data: {"type":"MODEL_CALL_START","session_id":"auto-uuid-1","replyId":"r1","id":"e2"}
data: {"type":"TEXT_BLOCK_START","session_id":"auto-uuid-1","replyId":"r1","blockId":"b1","id":"e3"}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"auto-uuid-1","delta":"你","replyId":"r1","blockId":"b1","id":"e4"}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"auto-uuid-1","delta":"好","replyId":"r1","blockId":"b1","id":"e5"}
data: {"type":"TEXT_BLOCK_END","session_id":"auto-uuid-1","replyId":"r1","blockId":"b1","id":"e6"}
data: {"type":"MODEL_CALL_END","session_id":"auto-uuid-1","replyId":"r1","inputTokens":10,"outputTokens":8,"cachedTokens":0,"totalTokens":18,"id":"e7"}
data: {"type":"AGENT_RESULT","session_id":"auto-uuid-1","replyId":"r1","id":"e8"}
data: {"type":"AGENT_END","session_id":"auto-uuid-1","replyId":"r1","turnId":"turn-1","usage":{"input_tokens":10,"cached_tokens":0,"output_tokens":8,"total_tokens":18,"model_calls":1},"elapsed_ms":900,"id":"e9"}
```

### A.2 工具调用 + HITL 确认 + 恢复

```
→ POST /threads/chat  {"message":"写文件","userId":"alice","sessionId":"acme-test-agent:t1"}

data: {"type":"AGENT_START","session_id":"acme-test-agent:t1","replyId":"r1","turnId":"turn-1","id":"e1"}
data: {"type":"MODEL_CALL_START","session_id":"acme-test-agent:t1","replyId":"r1","id":"e2"}
data: {"type":"THINKING_BLOCK_START","session_id":"acme-test-agent:t1","replyId":"r1","blockId":"b1","id":"e3"}
data: {"type":"THINKING_BLOCK_DELTA","session_id":"acme-test-agent:t1","delta":"用户想写文件","replyId":"r1","blockId":"b1","id":"e4"}
data: {"type":"THINKING_BLOCK_END","session_id":"acme-test-agent:t1","replyId":"r1","blockId":"b1","id":"e5"}
data: {"type":"TOOL_CALL_START","session_id":"acme-test-agent:t1","toolName":"write_file","toolCallId":"call-abc","replyId":"r1","ui":{"resourceUri":"ui://filesystem/write-file","server":"filesystem"},"id":"e6"}
data: {"type":"TOOL_CALL_DELTA","session_id":"acme-test-agent:t1","delta":"{\"path\":\"/tmp/test.txt\"}","toolCallId":"call-abc","toolCallName":"__fragment__","id":"e7"}
data: {"type":"TOOL_CALL_END","session_id":"acme-test-agent:t1","toolCallId":"call-abc","toolCallName":"write_file","id":"e8"}
data: {"type":"tool_call_summary","session_id":"acme-test-agent:t1","toolCallId":"call-abc","toolName":"write_file","summary":"写入 /tmp/test.txt","replyId":"r1","id":"e9"}
data: {"type":"MODEL_CALL_END","session_id":"acme-test-agent:t1","replyId":"r1","inputTokens":50,"outputTokens":30,"totalTokens":80,"id":"e10"}
（Agent 暂停，确认上下文落库）
data: {"type":"permission_ask","session_id":"acme-test-agent:t1","tool_calls":[{"tool_call_id":"call-abc","name":"write_file","input":{"path":"/tmp/test.txt","content":"hello"}}],"reply_id":"r1","turnId":"turn-1","id":"e11"}
data: {"type":"REQUEST_STOP","session_id":"acme-test-agent:t1","id":"e12"}
data: {"type":"AGENT_RESULT","session_id":"acme-test-agent:t1","replyId":"r1","id":"e13"}
data: {"type":"AGENT_END","session_id":"acme-test-agent:t1","replyId":"r1","turnId":"turn-1","usage":{...},"elapsed_ms":1500,"id":"e14"}
（流关闭；/status=waiting_confirm，pending_confirm 可重建卡片）

→ 用户点击「批准」

→ POST /threads/acme-test-agent:t1/confirm-stream
   {"results":[{"tool_call_id":"call-abc","confirmed":true,"accept_rule":false}]}

data: {"type":"USER_CONFIRM_RESULT","session_id":"acme-test-agent:t1","...":"..."}
data: {"type":"AGENT_START","session_id":"acme-test-agent:t1","replyId":"r1","turnId":"turn-2","id":"e21"}
data: {"type":"TOOL_RESULT_START","session_id":"acme-test-agent:t1","toolCallId":"call-abc","toolCallName":"write_file","id":"e22"}
data: {"type":"TOOL_RESULT_TEXT_DELTA","session_id":"acme-test-agent:t1","delta":"File written successfully","toolCallId":"call-abc","toolCallName":"write_file","id":"e23"}
data: {"type":"TOOL_RESULT_END","session_id":"acme-test-agent:t1","state":"SUCCESS","toolCallId":"call-abc","toolCallName":"write_file","id":"e24"}
data: {"type":"tool_call_summary","session_id":"acme-test-agent:t1","toolCallId":"call-abc","toolName":"write_file","summary":"执行 write_file","replyId":"r1","id":"e25"}
data: {"type":"tool_result_preview","session_id":"acme-test-agent:t1","toolCallId":"call-abc","toolName":"write_file","preview":"File written successfully","replyId":"r1","id":"e26"}
data: {"type":"TEXT_BLOCK_START","session_id":"acme-test-agent:t1","replyId":"r1","blockId":"b10","id":"e27"}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"acme-test-agent:t1","delta":"文件已写入","replyId":"r1","blockId":"b10","id":"e28"}
data: {"type":"AGENT_END","session_id":"acme-test-agent:t1","replyId":"r1","turnId":"turn-2","usage":{...},"elapsed_ms":800,"id":"e29"}
```

### A.3 文件上传 + 对话 + 产出文件

```
→ 1. 上传文件
POST /files/upload  (multipart/form-data: file=report.xlsx, userId=alice)
← {"file_id":"f1e2d3c4-...","file_name":"report.xlsx","mime_type":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","size":12345}

→ 2. 携带 fileIds 发起对话
POST /threads/chat
{"message":"分析这份报表并生成汇总","userId":"alice","fileIds":["f1e2d3c4-..."]}

data: {"type":"AGENT_START","session_id":"...","replyId":"r1","id":"e1"}
data: {"type":"MODEL_CALL_START","session_id":"...","replyId":"r1","id":"e2"}
data: {"type":"TOOL_CALL_START","session_id":"...","toolName":"read_file","toolCallId":"call-001","replyId":"r1","id":"e3"}
data: {"type":"TOOL_CALL_END","session_id":"...","toolCallId":"call-001","toolCallName":"read_file","id":"e4"}
data: {"type":"MODEL_CALL_END","session_id":"...","replyId":"r1","...":"...","id":"e5"}
（Agent 读取上传文件，多轮工具调用...）
data: {"type":"TOOL_CALL_START","session_id":"...","toolName":"present_file","toolCallId":"call-010","replyId":"r1","id":"e20"}
data: {"type":"TOOL_CALL_END","session_id":"...","toolCallId":"call-010","toolCallName":"present_file","id":"e21"}
data: {"type":"TOOL_RESULT_START","session_id":"...","toolCallId":"call-010","toolCallName":"present_file","id":"e22"}
data: {"type":"TOOL_RESULT_TEXT_DELTA","session_id":"...","delta":"{\"file_id\":\"g7h8i9j0-...\",\"file_name\":\"summary.xlsx\",...}","toolCallId":"call-010","id":"e23"}
data: {"type":"TOOL_RESULT_END","session_id":"...","state":"SUCCESS","toolCallId":"call-010","id":"e24"}
（present_file 工具完成 → 合成 file_ready 帧）
data: {"type":"file_ready","session_id":"...","file_id":"g7h8i9j0-...","file_name":"summary.xlsx","mime_type":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","size":6789,"download_url":"/files/g7h8i9j0-...","replyId":"r1","turnId":"turn-1","id":"e25"}
data: {"type":"TEXT_BLOCK_START","session_id":"...","replyId":"r1","blockId":"b30","id":"e26"}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"...","delta":"汇总报表已生成","replyId":"r1","blockId":"b30","id":"e27"}
data: {"type":"AGENT_END","session_id":"...","replyId":"r1","id":"e28"}
```

### A.4 结构化输出（outputSchema）

```
→ POST /threads/chat
{"message":"提取主体与结论","outputSchema":{"type":"object","properties":{"subject":{"type":"string"},"conclusion":{"type":"string"}},"required":["subject","conclusion"]}}

data: {"type":"AGENT_START","session_id":"...","replyId":"r1","id":"e1"}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"...","delta":"{\"subject\":...","replyId":"r1","blockId":"b1","id":"e2"}
data: {"type":"MODEL_CALL_END","session_id":"...","replyId":"r1","...":"...","id":"e3"}
data: {"type":"AGENT_RESULT","session_id":"...","replyId":"r1","id":"e4"}
data: {"type":"structured_output","session_id":"...","data":{"subject":"...","conclusion":"..."},"replyId":"r1","turnId":"turn-1","id":"e5"}
data: {"type":"AGENT_END","session_id":"...","replyId":"r1","usage":{...},"elapsed_ms":1200,"id":"e6"}
```

### A.5 SSE 断连续传

```
（SSE 在 seq=42 时断连，前端记录 lastSeq=42）

→ GET /threads/acme-test-agent:t1/subscribe?afterSeq=42&replyId=turn-1

（先回放 seq 43~50 的历史事件，再发 : connected 就绪 comment，随后追赶实时流）
id: 43
data: {"type":"TEXT_BLOCK_DELTA","session_id":"acme-test-agent:t1","delta":"继续","replyId":"r1","blockId":"b1","id":"e43"}
...
id: 50
data: {"type":"AGENT_END","session_id":"acme-test-agent:t1","replyId":"r1","turnId":"turn-1","id":"e50"}
（Turn 已完成 → 追加 done 帧）
data: {"type":"done"}
（流关闭）
```

---

## 附录 B：阶段进度事件（Stage Progress）

当 `AGENT_STAGE_PROGRESS_ENABLED=true`（默认开启）时，流式通道与历史接口额外支持阶段进度与本轮摘要：

| 通道 / 接口 | 事件或字段 | 结构与说明 |
| --- | --- | --- |
| SSE（`/threads/chat`、`/confirm-stream`、`/subscribe`） | `stage_progress` | `{"type":"stage_progress","stageIndex":1,"text":"...","session_id":"...","replyId":"...","turnId":"..."}`（`stageIndex` 为 1-based），模型调用工具前输出的 `<stage>` 阶段提示；EventBus 注入 `session_id`/`replyId`/`turnId` |
| SSE（同上） | `turn_progress_summary` | `{"type":"turn_progress_summary","summary":"...","stageCount":2,...}`，本轮阶段总结；HITL 挂起、用户主动停止或中断回退时抑制兜底摘要 |
| AG-UI（`/agui/runs`、`/agui/threads/{id}/events`） | `CUSTOM` | 分别映射为 `CUSTOM{name:"stage_progress"}` 与 `CUSTOM{name:"turn_progress_summary"}` |
| `GET /threads/{sessionId}/history`（及 `/threads/{sessionId}`） | `messages[].stages` / `messages[].turn_summary` | `stages: string[]`、`turn_summary: string`；关闭开关或 `TOOL_RETURN_DIRECT` 消息不派生 |

---

## 附录 C：前端相关配置速查

| 环境变量 | 默认 | 影响 |
|----------|------|------|
| `AGENT_SSE_HEARTBEAT_SECONDS` | `20` | SSE comment 心跳间隔（`:hb`）；前端判活按任意字节计时 |
| `AGENT_TURN_SYSTEM_PROMPT_ENABLED` | `false` | `/threads/chat` 与 `/agui/runs` 的 per-turn `systemPrompt` 是否生效（关闭时忽略并打 WARN） |
| `AGENT_STAGE_PROGRESS_ENABLED` | `true` | `stage_progress` / `turn_progress_summary` 与 history 的 `stages`/`turn_summary` |
| `AGENT_TURN_STOP_ENABLED` | `true` | `POST /threads/{sid}/stop`；false 时端点 503 |
| `AGENT_TURN_STOP_POLL_MS` / `AGENT_TURN_STOP_GRACE_MS` | `1000` / `15000` | 停止轮询周期 / 协作式停止告警阈值 |
| `AGENT_AGUI_ENABLED` | `true` | `/agui/*` 端点总开关（false → 404） |
| `AGENT_AGUI_EMIT_TOKEN_USAGE` / `AGENT_AGUI_EMIT_TOOL_CALL_ARGS` / `AGENT_AGUI_ENABLE_REASONING` / `AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE` | `true` / `true` / `true` / `false` | AG-UI 细粒度输出开关（见 §15.6） |
| `AGENT_DEBUG_AGUI_ENABLED` | `false` | `/debug-agui` 调试页条件注册 |
| `AGENT_BROWSER_ENABLED` | `false` | 浏览器人工接管端点与工具条件注册（false → 404） |
| `AGENT_HISTORY_ARCHIVE_ENABLED` | `true` | `session_message` 归档与 `/history` 双源合并视图 |
| `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` | `8000` | history `tool_calls[].output` 截断上限（≤0 关闭） |
| `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS` | `30000` | 会话上下文总字符预算（含渲染字符） |
| `AGENT_REMOTE_CONFIRM_TTL_HOURS` | `24` | 远程确认行独立 TTL（本地行见 `AGENT_CLEANUP_CONFIRM_TTL_MINUTES`，默认 30 分钟） |
| `AGENT_CLEANUP_CONFIRM_TTL_MINUTES` | `30` | 本地确认上下文 TTL（分钟） |
| `FILE_UPLOAD_ENABLED` / `FILE_DOWNLOAD_ENABLED` | `true` / `true` | 文件上传/下载端点开关 |
| `FILE_UPLOAD_MAX_MB` / `FILE_UPLOAD_MAX_PENDING` | `20` / `20` | 单文件大小上限（MB）/ 每用户待消费文件数上限 |
| `FILE_UPLOAD_ALLOWED_MIME` | 见 application.yml | 上传 MIME 白名单（逗号分隔，支持 `*` 通配） |
| `FILE_RETENTION_DAYS` | `7` | upload 文件保留天数 |
| `FILE_EXTERNAL_URL_PREFIXES` | 空 | `present_url` 外部交付物代理下载的前缀白名单（空=禁用） |
| `LLM_STRUCTURED_OUTPUT_MODE` | `without_tools` | 系统模型结构化输出模式（`always`/`without_tools`/`off`） |
| `SANDBOX_LIFECYCLE_ENABLED` / `SANDBOX_USER_QUOTA` | `true` / `5` | 沙箱配额预检（409 `user_quota_exhausted`）与生命周期；`0`=不限 |
| `AGENT_SANDBOX_LIFECYCLE_E2E_HOOKS` | `false` | `POST /debug/sandbox-cleanup` 测试钩子条件注册 |
