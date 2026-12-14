# Agent Framework — 前端对接接口文档（SSE 模式）

**版本:** v2.4.0 | **架构:** 无状态单次流 SSE（Durable SSE）  
**Base URL:** `http://{host}:8100`  
**Content-Type:** 请求 `application/json`；SSE 响应 `text/event-stream`  
**复核日期:** 2026-10-01（master @ `4a4dea8`）

> **通用请求头：** 所有接口均支持 `X-User-Id` 请求头传递用户标识（网关注入优先，
> 缺省回落请求参数中的 `userId`，再缺省 `debug-user`）。

> **本版变更（v2.4.0）**：`/status` 补 `interrupted` 态与 503 分支；`TOOL_RESULT_END.state`
> 枚举订正为 `SUCCESS`/`ERROR`/`INTERRUPTED`/`DENIED`/`RUNNING`；**修正续传游标示例**（游标在 SSE
> `id:` 行而非 `data` 内的 `seq`）；补 `/models` CRUD、`/admin/reload`、`/skills/users/*` 三组端点；
> 修目录死锚。面向使用者的上手流程见 [agent-creation-guide.md](agent-creation-guide.md)。

---

## 目录

1. [概述与核心概念](#1-概述与核心概念)
2. [SSE 对话接口](#2-sse-对话接口)
   - [POST /threads/chat](#21-post-threadschat)
   - [GET /threads/{sessionId}/subscribe](#22-get-threadssessionidsubscribe)
   - [GET /threads/{sessionId}/status](#23-get-threadssessionidstatus)
3. [HITL 人工确认接口](#3-hitl-人工确认接口)
   - [POST /threads/{sessionId}/confirm](#31-post-threadssessionidconfirm)
   - [POST /threads/{sessionId}/confirm-stream](#32-post-threadssessionidconfirm-stream)
4. [会话管理接口](#4-会话管理接口)
   - [GET /threads](#41-get-threads)
   - [GET /threads/{sessionId}](#42-get-threadssessionid)
   - [GET /threads/{sessionId}/history](#43-get-threadssessionidhistory)
   - [PATCH /threads/{sessionId}](#44-patch-threadssessionid)
   - [DELETE /threads/{sessionId}](#45-delete-threadssessionid)
   - [GET /threads/{sessionId}/llm-calls](#46-get-threadssessionidllm-calls)
5. [文件上传下载接口](#5-文件上传下载接口)
   - [POST /files/upload](#51-post-filesupload)
   - [GET /files/{fileId}](#52-get-filesfileid)
6. [Agent 信息接口](#6-agent-信息接口)
7. [工具与 MCP 接口](#7-工具与-mcp-接口)
8. [Skill 管理与 /引用接口](#8-skill-管理与-引用接口)
9. [SSE 事件词表（常用）](#9-sse-事件词表常用)
10. [模型管理接口](#10-模型管理接口)
11. [运维接口（OAF 热加载）](#11-运维接口oaf-热加载)
12. [错误处理](#12-错误处理)
13. [前端对接指南](#13-前端对接指南)
14. [数据表参考](#14-数据表参考)
15. [AG-UI 协议输出面](#15-ag-ui-协议输出面)

---

## 1. 概述与核心概念

### 1.1 Durable SSE 架构

所有对话走 **POST 请求 + SSE 单次流**，事件经 EventBus 持久化 + 广播，SSE 断连不影响 Agent 执行：

```
前端 ──POST /threads/chat (SSE)──▶ 服务端
       ├─ 抢 Turn 租约（排队时发 waiting 帧）
       ├─ Agent 执行 → 事件写入 EventBus → 持久化 + 广播 → SSE 订阅吐出
       └─ AGENT_END / error 帧关闭流
（SSE 断连后可通过 GET /subscribe 重连续传）
```

**核心特性：**
- **事件持久化**：所有 Agent 事件写入 `session_event`（session 事件流，已迁到 Redis Streams，见 §14），SSE 断连后可通过 `GET /subscribe?afterSeq=N` 回放+续传
- **Turn 租约串行化**：同 session 并发请求自动排队（waiting 帧），超时 120s 返回 error
- **HITL 暂停**：`permission_ask` 时上下文落库、释放租约，确认后走 `confirm-stream` 恢复
- **心跳防超时**：EventBus 心跳流（默认 20s 间隔），防止 Nginx/CDN 读超时；`/subscribe` 回放后先发 `: connected` 就绪 comment，空闲订阅的响应头即时提交

### 1.2 Session ID 格式

```
{tenant_prefix}:{threadId}
```

示例：`acme-test-agent:thread-1`

### 1.3 SSE 数据格式

每帧格式：
```
data: {"type":"TEXT_BLOCK_DELTA","delta":"Hello","replyId":"xxx","blockId":"yyy","id":"evt-001"}
```

- 所有事件均为 JSON，`type` 字段标识事件类型
- 通用字段：`type`、`id`（事件 ID）、`replyId`（回复 ID）、`blockId`（块 ID）

---

## 2. SSE 对话接口

### 2.1 POST /threads/chat

**唯一对话端点**——sessionId 在请求体中，可选：

- 不传 `sessionId` 时自动生成 UUID，首个 SSE 事件为 `session_created`
- 传了 `sessionId` 则续接已有会话

**适用场景：** 前端首次调用无需预知 sessionId，适合「新建对话」流程。

```
POST /threads/chat
Content-Type: application/json
Accept: text/event-stream
```

**请求体：**

```json
{
  "message": "你好",
  "userId": "alice",
  "sessionId": "my-session-1",
  "fileIds": [],
  "skills": ["refund"],
  "tools": ["query", "get_order"],
  "presetTurn": { "question": "总结今天的头条", "answer": "今天共有三条要闻：……" },
  "systemPrompt": "你是发布评审专家",
  "outputSchema": { "type": "object", "properties": { "summary": { "type": "string" } }, "required": ["summary"] }
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `message` | String | ⚠️ | 用户消息内容（`message`、`fileIds`、`presetTurn` 至少提供其一） |
| `userId` | String | ❌ | 用户标识，默认 `debug-user`（`X-User-Id` Header 优先） |
| `sessionId` | String | ❌ | 会话 ID（不传则自动生成 UUID） |
| `model` | String | ❌ | 会话级模型选择（`model_config.id`）。`""`/`"system"` 清除覆盖回默认；未知或已停用 → error 帧 `unknown_model` / `model_disabled` |
| `fileIds` | Array\<String\> | ⚠️ | 上传文件 ID 列表 |
| `skills` | Array\<String\> | ❌ | 本轮可用技能白名单（**缺省 = 全部**；`[]` = 无技能；仅本轮生效，不落库、不跨轮沿用；白名单外技能不进 `<available_skills>`、不可 `load_skill_through_path` 加载、`/Skill` 不注入；未知技能名忽略、已禁用技能剔除） |
| `tools` | Array\<String\> | ❌ | 本轮可用工具白名单（缺省 = 全部；`[]` = 仅内置；仅本轮生效、不落库；作用域限 MCP+自定义工具，内置工具恒可见；名单可用裸名或 `mcp__{server}__{tool}`，可传清单见 GET /tools 的 sessionTools） |
| `presetTurn` | Object（{question, answer}） | ❌ | 预置一问一答轮：question/answer 原样写入会话历史、不触达真实模型；与 message/fileIds/outputSchema 互斥（冲突报 `preset_turn_conflict`；question/answer 缺失报 `preset_turn_invalid`） |
| `systemPrompt` | String | ❌ | 本轮 system prompt 覆盖（仅 `AGENT_TURN_SYSTEM_PROMPT_ENABLED=true` 时生效，关闭时忽略；超长报 `system_prompt_too_long`） |
| `outputSchema` | Object | ❌ | 本轮结构化输出 JSON Schema（非空 JSON 对象，≤ 32KB；非法报 `invalid_output_schema`，超限报 `output_schema_too_large`，与 `presetTurn` 冲突报 `preset_turn_conflict`）；支持 `model`/`skills`/`tools`/`systemPrompt`/`fileIds`，命中 ASK 工具时正常下发 `permission_ask` 供确认恢复（恢复轮不再施加 `outputSchema`） |

**新会话 SSE 响应示例（2026-11-11 起每帧带 `session_id`；末帧 AGENT_END 带 turn 级汇总）：**

```
data: {"type":"session_created","session_id":"auto-uuid-xxx"}
data: {"type":"AGENT_START","session_id":"auto-uuid-xxx","created_at":1794389270601,"replyId":"r1","turnId":"r1",...}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"auto-uuid-xxx","delta":"你好！","replyId":"r1","blockId":"b1",...}
data: {"type":"AGENT_END","session_id":"auto-uuid-xxx","replyId":"r1","usage":{"input_tokens":123,"cached_tokens":98,"output_tokens":45,"total_tokens":168,"model_calls":1},"elapsed_ms":4200}
```

**续接已有会话：**

```
→ POST /threads/chat  {"message":"继续","sessionId":"my-session-1","userId":"alice"}
← SSE 事件流（无 session_created 前缀）
```

> **注意：** 其余端点（subscribe / status / confirm / history）仍需 sessionId 在路径中，因为它们是面向已知会话的操作。

**cURL 示例：**

```bash
# 新建对话（自动生成 sessionId）
curl -s -N -X POST "http://localhost:8100/threads/chat" \
  -H 'Content-Type: application/json' \
  -d '{"message":"你好"}'

# 续接已有会话
curl -s -N -X POST "http://localhost:8100/threads/chat" \
  -H 'Content-Type: application/json' \
  -d '{"message":"继续","sessionId":"acme-test-agent:thread-1"}'
```

---

### 2.2 GET /threads/{sessionId}/subscribe

**SSE 重连续传端点**——前端 SSE 断连后调用此接口，从 `afterSeq` 之后回放历史 + 订阅实时事件。

```
GET /threads/{sessionId}/subscribe?afterSeq=42&replyId=r1
Accept: text/event-stream
```

**路径参数：**

| 参数 | 类型 | 说明 |
|------|------|------|
| `sessionId` | String | 会话 ID |

**查询参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `afterSeq` | Integer | ❌ | 回放游标（回放**严格大于**该 seq 的事件），默认 0 = 从头回放 |
| `replyId` | String | ❌ | **Turn 信封 id**（= `/status.reply_id` / 帧内 `turnId`），仅回放/订阅指定 turn 的事件。注意与帧内 SDK 事件级 `replyId` 不是同一个值 |

> ⚠️ **本端点不读 `Last-Event-ID` 请求头。** 浏览器原生 `EventSource` 的自动重连对本 API 无效
> ——必须用 `fetch` + `ReadableStream`（见 §13），或自建 EventSource 并把最后的 `id:` 显式拼进 `afterSeq`。

**响应行为：**

- **Turn 进行中**：先回放 `afterSeq` 之后的历史事件（从 `session_event` 事件流读取，见 §14），再发一帧 `: connected` 就绪 comment（立即提交响应头与首字节，让「已连上但暂无增量」可观测），随后对同一存储做游标追赶（`SessionEventTailer` 轮询）——观察者路径**不使用**本 Pod 的 EventBus
- **Turn 已完成**：回放历史事件后追加 `done` 帧并关闭（不订阅实时流）
- **静默期**：每 `AGENT_SSE_HEARTBEAT_SECONDS`（默认 20s）写一帧 `: hb` comment。客户端判定「是否还活着」必须按**任意字节**（含 comment）计时，不能只按 `data:` 帧；超过 2× 心跳无任何字节应按已收 `id:` 游标重新订阅，而不是推断 turn 已结束

**`done` 帧示例（仅已完成 turn 出现）：**

```
data: {"type":"done"}
```

> 前端应在每个 SSE 事件中记录 `seq`（序号），断连后用最后收到的 `seq` 作为 `afterSeq` 续传。

---

### 2.3 GET /threads/{sessionId}/status

**查询当前 Turn 状态**——前端刷新恢复时先调用此接口判断执行状态。

```
GET /threads/{sessionId}/status
```

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "state": "working",
  "latest_event_seq": 42,
  "reply_id": "r1",
  "pending_confirm": "",
  "error": ""
}
```

| 字段 | 类型 | 说明 |
|------|------|------|
| `state` | String | `working` / `completed` / `waiting_confirm` / `idle` / `interrupted` / `failed`（6 态；`failed` 为 additive） |
| `latest_event_seq` | Integer | 最新事件序号（供 `afterSeq` 参数使用） |
| `reply_id` | String | 最新事件所属 turn 的回复 ID；`working` 且新 turn 尚未产出任何事件时为空串（此时客户端应按 `latest_event_seq` 无 `replyId` 过滤续传，否则会一直过滤旧 turn） |
| `pending_confirm` | String/Object | 待确认上下文（`waiting_confirm` 时非空）；与 `/history` 同口径取 FIFO 头，本地 HITL 行或远程确认行（远程行 additive 附 `confirm_key` / `remote_task`） |
| `error` | String | additive：`failed` 态时的失败原因（排队超时 / 建立失败），其余状态为空串 |

**状态语义：**

| state | 含义 | 前端动作 |
|-------|------|----------|
| `working` | 有活跃租约，或本会话有排队中的 turn（意图行存在），正在执行 | 走 `/subscribe?afterSeq={latest_event_seq}&replyId={reply_id}`（排队中 `reply_id` 即本轮 turn id） |
| `waiting_confirm` | 挂起等待人工确认 | 渲染确认卡（用 `pending_confirm` 重建） |
| `completed` | turn 终态（`AGENT_END` / `error` / `cancelled` / `turn_finished`——落库流最后一帧） | 回放历史（失败原因见 history 的失败留痕；用户停止见 `stopped: true`） |
| `interrupted` | 有事件但**无租约、无待确认**——执行副本崩溃或被抢占 | 展示中断态，允许重发 |
| `idle` | 无事件、无租约、无待确认 | 显示空白输入状态 |
| `failed` | 排队的 turn 超时或建立失败（无事件可回放；`error` 给原因） | 展示失败提示，不订阅 |

**503 分支（事件存储不可用）：**

```json
HTTP/1.1 503
{"error":"event_store_unavailable"}
```

MySQL / Redis 任一不可用都会显式报错，而不是假装 idle。
**必须保留本地游标、不得重置为 0**，否则会触发整场重放。

**前端刷新恢复逻辑：**

```
1. GET /status → 判断 state
2. working / waiting_confirm → GET /subscribe?afterSeq=N 续传
3. completed → GET /subscribe?afterSeq=N 回放（收到 done 帧后关闭）
4. interrupted → 展示中断态（执行副本已崩溃，本 turn 无法继续）
5. idle → 显示空白输入状态
6. 503 event_store_unavailable → 保留本地游标，走错误提示，不要重置为 0
```

---

## 3. HITL 人工确认接口

当 SSE 流中出现 `permission_ask` 事件时，Agent 暂停等待用户决策。
确认后通过以下接口恢复执行。

### 3.1 POST /threads/{sessionId}/confirm

**同步确认**——恢复 Agent 执行，阻塞返回最终回复。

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
  ]
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `results` | Array | ✅ | 确认结果列表 |
| `results[].tool_call_id` | String | ✅ | 工具调用 ID（对应 `permission_ask` 中的 `tool_call_id`） |
| `results[].confirmed` | Boolean | ✅ | `true`=批准执行，`false`=拒绝执行 |
| `results[].accept_rule` | Boolean | ❌ | 是否接受建议规则（后续同型调用自动放行），默认 `false` |

**成功响应（200）：**

```json
{
  "response": "文件已成功写入 /tmp/test.txt",
  "thread_id": "thread-1"
}
```

**错误响应：**

| 状态码 | error | 说明 |
|--------|-------|------|
| 404 | `confirm_context_not_found` | 会话不存在或确认上下文已过期 |
| 409 | `confirm_already_consumed` | 重复确认（CAS 防护） |

---

### 3.2 POST /threads/{sessionId}/confirm-stream

**流式确认**——恢复 Agent 执行，通过 SSE 流式下发恢复过程的所有事件。

```
POST /threads/{sessionId}/confirm-stream
Content-Type: application/json
Accept: text/event-stream
```

**请求体：** 同 [3.1 confirm](#31-post-threadssessionidconfirm)

**响应（SSE 事件流）：**

事件词表与普通对话流完全一致（`TEXT_BLOCK_DELTA`、`TOOL_CALL_START`、`AGENT_END` 等），
前端可复用同一渲染逻辑。

```
data: {"type":"AGENT_START","session_id":"sid-1","created_at":1794389401120,"replyId":"reply-001","id":"evt-100"}
data: {"type":"TOOL_RESULT_START","session_id":"sid-1","toolCallId":"call-abc","toolCallName":"write_file",...,"id":"evt-101"}
data: {"type":"TOOL_RESULT_TEXT_DELTA","session_id":"sid-1","delta":"File written successfully","toolCallId":"call-abc",...,"id":"evt-102"}
data: {"type":"TOOL_RESULT_END","session_id":"sid-1","state":"SUCCESS","toolCallId":"call-abc",...,"id":"evt-103"}
data: {"type":"TEXT_BLOCK_START","session_id":"sid-1","replyId":"reply-001","blockId":"blk-010",...,"id":"evt-104"}
data: {"type":"TEXT_BLOCK_DELTA","session_id":"sid-1","delta":"文件已写入","replyId":"reply-001","blockId":"blk-010",...,"id":"evt-105"}
data: {"type":"AGENT_END","session_id":"sid-1","replyId":"reply-001","usage":{"input_tokens":310,"cached_tokens":260,"output_tokens":64,"total_tokens":374,"model_calls":1},"elapsed_ms":5100,"id":"evt-106"}
```

**预检失败时的 error 帧：**

```
data: {"type":"error","error":"confirm_context_not_found: Session not found or confirm context expired"}
data: {"type":"error","error":"turn_in_progress: session '...' has an active turn"}
```

**cURL 示例：**

```bash
curl -s -N -X POST "http://localhost:8100/threads/acme-test-agent:thread-1/confirm-stream" \
  -H 'Content-Type: application/json' \
  -d '{"results":[{"tool_call_id":"call-abc","confirmed":true,"accept_rule":false}]}'
```

---

## 4. 会话管理接口

### 4.1 GET /threads

获取会话列表，支持按 `userId` 过滤。

```
GET /threads?userId=alice
```

**查询参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `userId` | String | ❌ | 用户标识过滤（`X-User-Id` Header 优先） |

**请求头：**

| Header | 说明 |
|--------|------|
| `X-User-Id` | 网关注入的用户标识，优先于查询参数 `userId` |

**响应：**

```json
[
  {
    "session_id": "acme-test-agent:thread-1",
    "thread_id": "thread-1",
    "user_id": "alice",
    "title": "报表分析",
    "model": "",
    "protocol": "native",
    "updated_at": "2026-08-21T10:00:00"
  },
  {
    "session_id": "acme-test-agent:thread-2",
    "thread_id": "thread-2",
    "user_id": "alice",
    "title": "",
    "model": "",
    "protocol": "native",
    "updated_at": "2026-08-20T15:30:00"
  }
]
```

**字段注：** `model` = 会话绑定模型（空串 = 默认/系统模型，绑定 `model_config.id`）；
`protocol` = 会话协议标识（`native`|`agui`，Flyway V29，空/NULL 回落 `"native"`；跨协议 409 `protocol_mismatch`）。

---

### 4.2 GET /threads/{sessionId}

获取会话详情（元信息 + 历史消息 + 待确认 + 产出文件）。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1
```

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "user_id": "alice",
  "updated_at": "2026-08-21T10:00:00",
  "pendingConfirm": {
    "reply_id": "reply-001",
    "tools": [
      {
        "tool_call_id": "call-abc",
        "name": "write_file",
        "input": {"path": "/tmp/test.txt", "content": "hello"}
      }
    ],
    "created_at": "2026-08-21T10:05:00"
  },
  "files": [
    {
      "type": "file_ready",
      "file_id": "f1e2d3c4-b5a6-7890-abcd-ef1234567890",
      "file_name": "report.xlsx",
      "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      "size": 12345,
      "download_url": "/files/f1e2d3c4-b5a6-7890-abcd-ef1234567890",
      "reply_id": "reply-001"
    }
  ],
  "messages": [
    {"role": "user", "content": "帮我写文件"},
    {"role": "agent", "content": "请确认是否写入？", "tool_calls": [...]}
  ]
}
```

---

### 4.3 GET /threads/{sessionId}/history

获取会话历史消息 + 待确认信息 + 产出文件（供页面刷新后重建 UI）。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/history
```

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "pendingConfirm": {
    "reply_id": "reply-001",
    "tools": [
      {
        "tool_call_id": "call-abc",
        "name": "write_file",
        "input": {"path": "/tmp/test.txt", "content": "hello"}
      }
    ],
    "created_at": "2026-08-21T10:05:00"
  },
  "files": [
    {
      "type": "file_ready",
      "file_id": "f1e2d3c4-b5a6-7890-abcd-ef1234567890",
      "file_name": "report.xlsx",
      "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      "size": 12345,
      "download_url": "/files/f1e2d3c4-b5a6-7890-abcd-ef1234567890",
      "reply_id": "reply-001"
    }
  ],
  "messages": [
    {"role": "user", "content": "帮我写文件"},
    {"role": "agent", "content": "请确认是否写入？", "tool_calls": [...]}
  ]
}
```

> `pendingConfirm` 仅为待确认状态时存在，无待确认时为 `null`。  
> `files` 为 Agent 产出的文件列表（origin=generated），前端据此渲染下载卡片。卡片字段与 SSE
> `file_ready` 帧对齐（`type`/`file_id`/`file_name`/`mime_type`/`size`/`download_url`），
> 另带 `reply_id` 用于挂回对应轮次气泡；`download_url` 与 SSE 同口径（代理下带 `X-Forwarded-Prefix`）。  
> `messages` 为双源合并时间线（2026-09-27 起）：归档消息轨 `session_message`（压缩前原文）为基底，
> agent_state 当前上下文的独有消息（存量会话/未归档尾部）在首页末尾合入；摘要消息带
> `type: "compaction_summary"`——压缩后的会话历史仍可完整回查。  
> 前端据此在刷新后重建确认卡片和产出文件卡片。

---

### 4.4 PATCH /threads/{sessionId}

重命名会话 / 切换会话级模型。**两个字段都可选**，只传其一合法。

```
PATCH /threads/{sessionId}
Content-Type: application/json
```

**请求体：**

```json
{
  "title": "报表分析",
  "model": "my-model-id"
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `title` | String | ❌ | 新标题（不可为空）。自动生成后也可在此手动改 |
| `model` | String | ❌ | 会话绑定模型（`model_config.id`）；`""`/`"system"` 清除覆盖回默认 |

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "title": "报表分析"
}
```

---

### 4.5 DELETE /threads/{sessionId}

删除会话及其所有关联数据（级联清理）。

```bash
curl -X DELETE http://localhost:8100/threads/acme-test-agent:thread-1
```

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "deleted": true,
  "rows_affected": 15
}
```

> 级联清理范围：agent_state、agent_fs、session_event、session_user、confirm_context、turn_lease、file_asset（generated 文件）。

---

### 4.6 GET /threads/{sessionId}/llm-calls

获取 LLM 调用记录。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/llm-calls
```

**响应：**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "calls": [
    {
      "call_id": "call-001",
      "timestamp": "2026-08-21T10:00:05",
      "request": "...",
      "response": "..."
    }
  ]
}
```

---

## 5. 文件上传下载接口

### 5.1 POST /files/upload

**文件上传**——multipart 表单上传，返回 `file_id` 供对话接口引用。

```
POST /files/upload
Content-Type: multipart/form-data
```

**表单参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `file` | File | ✅ | 上传的文件 |
| `userId` | String | ❌ | 用户标识（`X-User-Id` Header 优先，默认 `debug-user`） |
| `sessionId` | String | ❌ | 绑定会话 ID（可选，沙箱模式首执行时按 session 注入） |

**请求头：**

| Header | 说明 |
|--------|------|
| `X-User-Id` | 网关注入的用户标识，优先于表单参数 `userId` |

**校验规则：**

| 规则 | 默认值 | 说明 |
|------|--------|------|
| 上传开关 | `true` | `file.upload-enabled=false` 时返回 403 |
| 文件大小上限 | 20 MB | `file.upload-max-mb`，超限返回 413 |
| MIME 白名单 | `image/*,text/plain,text/markdown,text/csv,application/pdf,application/vnd.openxmlformats-officedocument.*,application/vnd.ms-*,application/msword,application/zip,application/x-zip-compressed` | `file.upload-allowed-mime`，不匹配返回 415 |
| 扩展名/MIME 交叉校验 | — | 扩展名必须与声明的 MIME 类型一致，不一致返回 400 |
| 待消费文件数上限 | 20 | `file.upload-max-pending`，超限返回 429 |

**危险扩展名黑名单：** `exe`, `bat`, `cmd`, `ps1`, `vbs`, `js`, `wsf`, `msi`, `scr`, `com`, `dll`, `sys`, `reg`, `inf`, `hta`, `cpl`, `msp`, `mst`——即使 MIME 声明为安全类型也会被拒绝。

**成功响应（200）：**

```json
{
  "file_id": "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
  "file_name": "report.xlsx",
  "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  "size": 12345
}
```

**错误响应：**

| 状态码 | error | 说明 |
|--------|-------|------|
| 400 | `no_file_uploaded` | 未提供文件 |
| 400 | `invalid_file_name` | 文件名非法 |
| 400 | `extension_mime_mismatch` | 扩展名与 MIME 不匹配 |
| 403 | `upload_disabled` | 上传功能已关闭 |
| 413 | `file_too_large` | 文件超过大小上限 |
| 415 | `unsupported_file_type` | MIME 不在白名单 |
| 429 | `too_many_pending_files` | 待消费文件数超限 |
| 500 | `storage_write_failed` / `metadata_write_failed` | 存储/元数据写入失败 |

**cURL 示例：**

```bash
curl -X POST "http://localhost:8100/files/upload" \
  -F "file=@report.xlsx" \
  -F "userId=alice" \
  -F "sessionId=acme-test-agent:thread-1"
```

> **文件状态机（沙箱模式）：** 上传文件状态为 `pending`，沙箱容器首次执行时经 files API 注入后置 `injected`；非沙箱模式直接置 `injected` 并写入本地工作区 `uploads/` 目录。

---

### 5.2 GET /files/{fileId}

**文件下载/预览**——流式返回文件字节，支持内联预览。

```
GET /files/{fileId}?inline=1
```

**路径参数：**

| 参数 | 类型 | 说明 |
|------|------|------|
| `fileId` | String | 文件 ID（UUID 格式，防路径遍历） |

**查询参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `inline` | Integer | ❌ | `1`=内联预览（仅 `image/*` 和 `text/*`），默认 `0`=附件下载 |

**响应头：**

| Header | 说明 |
|--------|------|
| `Content-Type` | 文件 MIME 类型 |
| `Content-Length` | 文件字节数 |
| `Content-Disposition` | `attachment` 或 `inline`（含 RFC 5987 编码的文件名） |
| `X-Content-Type-Options` | `nosniff`（防 MIME 嗅探） |

**错误响应：**

| 状态码 | 说明 |
|--------|------|
| 400 | `fileId` 非 UUID 格式 |
| 403 | 下载功能已关闭 |
| 404 | 文件不存在 |
| 502 | 存储后端对象丢失 |

**cURL 示例：**

```bash
# 下载文件
curl -O http://localhost:8100/files/a1b2c3d4-e5f6-7890-abcd-ef1234567890

# 浏览器内联预览图片
curl http://localhost:8100/files/a1b2c3d4-e5f6-7890-abcd-ef1234567890?inline=1
```

---

## 6. Agent 信息接口

### 6.1 GET /

服务信息 + 协议声明。

```json
{
  "agent": "test-agent",
  "slug": "acme-test-agent",
  "version": "1.0.0",
  "description": "A test agent",
  "protocols": {"a2a": "1.0.0", "a2ui": "v0.8", "oaf": "v0.8.0", "agent_protocol": {"enabled": false, "streaming": false, "hitl": false, "task_store": ""}},
  "oaf": {
    "tools": ["Read", "Bash", "Edit"],
    "skills": 1,
    "mcp": 1,
    "sub_agents": 0
  },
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

### 6.2 GET /health

健康检查。

```json
{
  "status": "healthy",
  "agent": "test-agent",
  "slug": "acme-test-agent",
  "version": "1.0.0",
  "llm_configured": true,
  "engine": "AgentScope Java 2.0",
  "tenant_prefix": "acme-test-agent"
}
```

### 6.3 GET /metadata

Agent 完整元数据。

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `includeDetails` | Boolean | ❌ | 是否返回详细信息（tools/subAgents/model/endpoints），默认 `false` |

### 6.4 GET /system-prompt

获取系统提示词。

```json
{
  "system_prompt": "...(完整系统提示词)",
  "base_prompt": "...(OAF 基础提示词)"
}
```

### 6.5 GET /.well-known/agent-card.json

A2A Agent Card 发现端点。

---

## 7. 工具与 MCP 接口

### 7.1 GET /tools

工具列表。`includeInternal=true` 时输出两段并列的内置视图（issue #39 拆字段）：
`tools` 内的 `internal` 段为 CustomTool 运行时注册集（含插件 SPI 并入的工具，issue #28），
`tools` 之外的 `sdkInternal` 段为 SDK（Harness 框架）注册进 Toolkit 的内置工具实际注册集
（文件/记忆/会话/计划/技能/子 Agent/异步任务/Shell 等，取自运行中 agent，deniedTools 剔除后剩余）。

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `includeInternal` | Boolean | ❌ | 是否包含内置工具（internal + sdkInternal 两段），默认 `false` |

**响应（includeInternal=true）：**

```json
{
  "tools": [
    {
      "name": "get_weather",
      "server": "weather-service",
      "category": "mcp",
      "description": "Get weather"
    },
    {
      "name": "echo",
      "category": "internal",
      "source": "builtin",
      "declared": true
    }
  ],
  "totalCount": 2,
  "mcpCount": 1,
  "internalCount": 1,
  "sdkInternal": [
    { "name": "plan_enter", "category": "sdk", "source": "sdk" },
    { "name": "read_file", "category": "sdk", "source": "sdk" }
  ],
  "sdkInternalCount": 2
}
```

| 字段 | 说明 |
|------|------|
| `name` | 工具名 |
| `server` | 来源 MCP 服务器名 |
| `category` | `mcp` / `internal` / `sdk` |
| `description` | 工具描述 |
| `uiResourceUri` | （可选）MCP Apps UI 资源 URI |
| `appOnly` | （可选）`true` 时仅卡片展示，不在对话中暴露 |
| `declared` | （仅 internal 段）是否在 OAF `tools:` 声明列表内——声明是展示意图，非存在性开关 |
| `totalCount` / `mcpCount` / `internalCount` | 只统计 MCP + CustomTool 段（既有口径不变），SDK 段规模看 `sdkInternalCount` |
| `sdkInternal` / `sdkInternalCount` | SDK 内置工具段（独立于 `tools` 数组，调用方按需取用） |

### 7.2 GET /skills

技能列表（只读，动态数据源：frontmatter 声明 ∪ 配置目录实际内容，冲突以目录为准）。

**查询参数：** 可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212）。

**响应示例：**

```json
[
  {
    "name": "ppt-generation",
    "description": "生成 PPT",
    "version": "1.0.0",
    "source": "local",
    "required": false,
    "dynamic": false,
    "declaredButMissing": false
  },
  {
    "name": "data-analysis",
    "description": "数据分析",
    "version": "",
    "source": "local-dynamic",
    "required": false,
    "dynamic": true,
    "declaredButMissing": false
  }
]
```

| 字段 | 说明 |
|------|------|
| `name` | 技能名 |
| `description` | 描述 |
| `version` | 版本（目录中 SKILL.md frontmatter 的 version） |
| `source` | `local`（frontmatter 声明）/ `local-dynamic`（目录实际内容） |
| `required` | 是否必需（来自 frontmatter 声明） |
| `dynamic` | `true` = 目录中实际存在但 frontmatter 未声明 |
| `declaredButMissing` | `true` = frontmatter 声明但目录中不存在 |

### 7.3 GET /mcp

MCP 服务器列表。

```json
[
  {
    "server": "filesystem",
    "vendor": "block",
    "connection_type": "sse",
    "url": "http://localhost:8811/sse",
    "tool_count": 5,
    "has_ui": true
  }
]
```

### 7.4 GET /mcp/{server}/resources/ui

读取 MCP Apps UI 资源 HTML。

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `uri` | String | ✅ | `ui://` 资源 URI |

**响应：**

```json
{
  "html": "<div>...</div>",
  "mimeType": "text/html",
  "csp": "default-src 'self'; script-src 'unsafe-inline'"
}
```

### 7.5 GET /mcp/{server}/resources

列出该 server 全部 `ui://` 资源。

**响应：**

```json
{
  "server": "filesystem",
  "resources": [
    "ui://filesystem/write-file",
    "ui://filesystem/read-file"
  ]
}
```

### 7.6 POST /mcp/{server}/tools/{tool}

UI 卡片代发工具调用。

**请求体：**

```json
{
  "arguments": {"path": "/tmp/test.txt", "content": "hello"},
  "confirmed": false
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `arguments` | Object | ✅ | 工具参数 |
| `confirmed` | Boolean | ❌ | ask 工具是否已确认，默认 `false` |

**成功响应（200）：**

```json
{
  "content": [{"type": "text", "text": "File written successfully"}],
  "isError": false,
  "structuredContent": {}
}
```

**需要确认（403）：**

```json
{
  "needsConfirm": true,
  "toolCalls": [
    {
      "tool_call_id": "uuid-xxx",
      "name": "write_file",
      "input": {"path": "/tmp/test.txt", "content": "hello"}
    }
  ]
}
```

### 7.7 POST /mcp/ui-context

静默更新模型上下文（MCP Apps 4.7）。

**请求体：**

```json
{
  "sessionId": "acme-test-agent:thread-1",
  "content": "当前页面: 订单详情页, 订单号: ORD-001",
  "structuredContent": {"page": "order-detail", "orderId": "ORD-001"}
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `sessionId` | String | ✅ | 会话 ID（`tenant:thread` 格式） |
| `content` | String | ❌ | 文本内容（与 structuredContent 至少一个） |
| `structuredContent` | Object | ❌ | 结构化内容 |

**响应：**

```json
{"updated": true, "sessionId": "acme-test-agent:thread-1"}
```

---

## 8. Skill 管理与 /引用接口

### 8.1 /Skill 引用机制

用户可以在消息中使用 `/Skill名称` 来显式引用一个 Skill，系统会在发送给 Agent 之前自动注入该 Skill 的完整内容。

**语法规则：**

- 格式：`/Skill名称`，/ 前不能是单词字符、冒号或斜杠（防止匹配 URL、Unix 路径等；中文紧邻合法）
- Skill 名称支持：中文字符、字母、数字、下划线、连字符、点号
- 同一 Skill 被 / 引用多次时只注入一次
- 被禁用的 Skill 的 / 引用会被保留原样，不注入内容
- 消息中不含 / 引用时零开销，直接透传

**注入效果：**

用户发送：
```
帮我用/ppt生成大师 生成一个产品介绍PPT
```

Agent 实际接收到的消息：
```
帮我用[/Skill:ppt生成大师] 生成一个产品介绍PPT

---
## Referenced Skills

### Skill: ppt生成大师
```
（ppt生成大师 SKILL.md 的完整内容）
```

---
```

### 8.2 GET /skills/available

**可用 Skill 摘要列表**——前端输入框中检测到 / 符号时调用，展示候选 Skill 列表。

```
GET /skills/available
```

**查询参数：** 可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212）。

**响应示例：**

```json
[
  { "name": "ppt生成大师", "description": "根据主题生成专业PPT演示文稿" },
  { "name": "pdf", "description": "读取、合并、拆分、加密PDF文件" },
  { "name": "xlsx", "description": "处理Excel电子表格文件" }
]
```

> 仅返回已启用（enabled=true）的 Skill，精简 name+description 两字段，降低传输开销。

### 8.3 GET /skills/parse-refs

**解析消息中的 /Skill 引用**——前端在输入过程中可实时调用，预览已匹配的 Skill 列表。

```
GET /skills/parse-refs?message=帮我用/ppt生成大师做PPT
```

**查询参数：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `message` | String | ✅ | 用户输入的消息片段 |
| `skills` | String | ❌ | 可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212） |

**响应示例：**

```json
{
  "skills": ["ppt生成大师"],
  "count": 1
}
```

### 8.4 GET /skills/manage

**管理视图**——列出所有 Skill（含被禁用的），每个条目带 `enabled` 字段。供管理页面使用。

```
GET /skills/manage
```

**响应示例：**

```json
[
  {
    "name": "ppt生成大师",
    "description": "根据主题生成专业PPT演示文稿",
    "version": "1.0.0",
    "source": "local-dynamic",
    "required": false,
    "dynamic": true,
    "declaredButMissing": false,
    "enabled": true
  },
  {
    "name": "deprecated-skill",
    "description": "已弃用",
    "version": "0.1.0",
    "source": "local",
    "required": false,
    "dynamic": false,
    "declaredButMissing": false,
    "enabled": false
  }
]
```

### 8.5 Skill 管理操作端点

`/config/skills` 是**只读**的 OAF 包内容，因此管理面走 `agent_fs`（可写区），分两档：
包内基线（L2，动态加载）+ 用户个人技能（L4，按 userId 隔离）。设计与仲裁语义见
[oaf-skills-dynamic-loading-plan.md](oaf-skills-dynamic-loading-plan.md)。

**包内技能管理：**

| 端点 | 方法 | 说明 | 响应 |
|------|------|------|------|
| `/skills/manage` | GET | 全部技能（含禁用项，多一个 `enabled`） | `[{name, description, enabled, ...}]` |
| `/skills/available` | GET | `/` 补全候选。按 `X-User-Id`（或 `?userId=`）合并该用户 L4 | `[{name, description}]` |
| `/skills/parse-refs?message=` | GET | 预览消息中的 `/Skill` 解析 | `{skills:[...], count}` |
| `/skills/upload` | POST | 上传 zip 格式的 Skill 包（multipart `file`，≤20MB） | `{name, message, skill?}` |
| `/skills/{name}` | DELETE | 删除指定 Skill（校验无 `..` / `/` / `\` 开头 `.`） | `{name, message}` |
| `/skills/{name}/toggle` | PUT | 切换启停状态 | `{name, enabled, message}` |
| `/skills/{name}/content` | GET | 读取 SKILL.md 内容 | `{name, content}` |
| `/skills/{name}/content` | PUT | 修改 SKILL.md 内容，body `{content}`（≤100KB） | `{name, message}` |
| `/skills/{name}/download` | GET | 下载技能整目录为 zip（`{name}.zip`，含 scripts 等资源） | `application/zip` 附件 |
| `/skills/batch` | POST | 批量上传 zip 技能包（multipart `files`，≤20 个、单包 ≤20MB，整批原子校验；S3 模式递增 revision 原子发布 `_manifest.json`） | `{names, count, revision}` |

**用户个人技能（L4）：** 用户身份取网关注入的 `X-User-Id` 请求头（缺失/非法 400），URL 不携带 userId。

| 端点 | 方法 | 说明 | 响应 |
|------|------|------|------|
| `/skills/users` | GET | 当前用户的 L4 技能（每项含 `description`/`enabled`/`updatedAt`） | `{userId, skills, tombstones}` |
| `/skills/users/{name}` | GET | 读单个个人技能。query `file` 默认 `SKILL.md`（只读） | `{userId, name, file, content, source, hasUserOverride, version, files, userOverrideExists}` |
| `/skills/users/{name}/download` | GET | 下载技能整目录为 zip（`{name}.zip`） | `application/zip` 附件 |
| `/skills/users/{name}` | PUT | 写个人技能，body `{content}`（≤1MB；自动清除禁用标记） | `{userId, name, action, version, message}` |
| `/skills/users/{name}/toggle` | PUT | 启停个人技能（禁用写 `/{name}/.disabled`） | `{userId, name, enabled, message}` |
| `/skills/users/upload` | POST | zip 上传个人技能（multipart `file`，≤10MB；文本单文件 ≤1MB、单技能总大小 ≤20MB、文件数 ≤200；图片等资源文件不参与单文件上限，仅计入总大小；二进制跳过并列入 `skipped`；**包内公共技能重名的新建 409 `name_conflicts_with_package`**，已有同名 L4 覆盖时按更新放行） | `{userId, name, action, files, skipped, version, message}` |
| `/skills/users/{name}` | DELETE | 删个人技能（**写 tombstone**） | `{..., deletedFiles, hasPackageBaseline, tombstone:{name, clearHint}}` |
| `/skills/users/{name}/sync-from-package` | POST | 包内基线下发为个人版 | `{files, skipped, message}` |
| `/debug/user-skills` | GET | 全量用户索引（运维/调试） | `{count, users:[...], truncated?}` |

> ⚠️ 路由歧义（框架内已注明）：`GET /skills/users/{name}` 与 `GET /skills/{name}/content`
> 在 `name == "content"` 时同时匹配，由更具体的 `/skills/{name}/content` 命中；
> `name` 为 `toggle` 时同理被 `/skills/{name}/toggle` 命中。

**生效范围分档：** 非沙箱档管理面写入**下一轮会话生效**；沙箱档会话读容器内 `/workspace/skills` 副本，
管理面写入由「会话开始物化 L4」（`WorkspaceReader.materializeUserSkills`）投影进容器，
在**该用户下一个 turn** 生效。

**回写仲裁（两个 KV 元数据键，命中即跳过同名技能）：** 删除写 `/{name}/.deleted`（防容器内副本复活），
管理面写入写 `/{name}/.admin-override`（防管理面写入被同代容器旧副本改回）。代价是标记生效期间，
容器内 `skill_manage` 对该技能的修改不落库。状态与清除方式经 `tombstones` 字段与删除 / PUT 响应下发。

调试页在「用户技能」区块展示同名信息并醒目标注仲裁标记。

---

## 9. SSE 事件词表（常用）

### 9.1 生命周期事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `session_created` | `POST /threads/chat` 未传 sessionId 时自动生成（**仅此端点**） | `session_id` |
| `AGENT_START` | Agent 执行开始 | `replyId`, `session_id`, `created_at`（**agent 开始处理墙钟时刻**，epoch 毫秒整数，SDK 事件构造时生成、下发时转换；与 AGENT_END 的 elapsed_ms 联合可拆「排队+准备/执行」两段） |
| （通用） | 非 delta 事件（里程碑/合成帧） | additive `turnId`：**turn 信封 id**，`GET /subscribe?replyId=` 的过滤口径；delta 帧不注入（token 热路径），可从任一里程碑帧或 `/status.reply_id` 获取 |
| `AGENT_END` | Agent 执行完成（**流关闭信号**，终态帧） | `replyId`；additive `usage`（`input_tokens`/`cached_tokens`/`output_tokens`/`total_tokens` 本 turn 全部模型调用**求和** + `model_calls`，usage 为 null 的调用计次不计量）与 `elapsed_ms`（agent 执行段耗时，不含排队等租约）——仅 lead 自身 AGENT_END 携带，远程转发的 AGENT_END 不带 |
| `cancelled` | 用户停止（`POST /threads/{sid}/stop` 生效，排在 `AGENT_END` 前） | `reason:"user_stopped"` |
| `subagent_exposed` | 子 agent 调用收口（`AgentSpawnTool` 在结果返回时发出，snake_case） | `subagent_id`, `agent_id`, `session_id`, `label` |
| `structured_output` | **合成帧**：请求携带 `outputSchema` 且产出结构化结果时发出（`AGENT_RESULT` 之后、`AGENT_END` 之前，落库可回放） | `session_id`, `data` |

> **每帧会话归属（2026-11-11 新增，chat-trace-observability-design §3）：**
> 经 EventBus 的每一条 data 帧（含 delta 热路径）顶层恒带 `session_id`；前置校验失败的
> error 帧（`/threads/chat` 直发、不经 EventBus）同样携带。存量（升级前落库）事件经
> `/subscribe` 回放由读端兜底补齐；客户端对 TTL 过渡窗口内极旧的行仍应容忍缺失。
> 旁路面（工具审计等）不受影响。


> **远程转发标注（2026-09-30 新增）：** 远程子 agent 的事件经 SDK 回流 lead 的 SSE 时，
> 序列化层对转发事件 additive 附 `source`（来源 agent 名，lead 自身事件恒无此字段）、
> `taskId`、`parentSessionId` 三字段——前端据此把转发事件路由进「远程调用面板」而非主回复流。
> 转发的 `AGENT_END` 只代表子任务运行终点，**不关闭主 turn 流**（收尾以 lead 自身 `AGENT_END` 为准）。

**`session_created` 详细结构：**

```json
{
  "type": "session_created",
  "session_id": "auto-generated-uuid"
}
```

> 前端应将此 `session_id` 存入状态，后续调用 `/subscribe`、`/confirm` 等端点需引用此 ID。

### 9.2 模型调用事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `MODEL_CALL_START` | LLM 调用开始 | `replyId` |
| `MODEL_CALL_END` | LLM 调用结束 | `replyId`, `inputTokens`, `outputTokens`, `totalTokens` |

### 9.3 文本流式事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `TEXT_BLOCK_START` | 文本块开始 | `replyId`, `blockId` |
| `TEXT_BLOCK_DELTA` | 文本 token 增量 | `delta`, `replyId`, `blockId` |
| `TEXT_BLOCK_END` | 文本块结束 | `replyId`, `blockId` |

**前端处理：** 按 `blockId` 分组，累加 `delta` 拼接完整文本。

### 9.4 思维链事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `THINKING_BLOCK_START` | 思维块开始 | `replyId`, `blockId` |
| `THINKING_BLOCK_DELTA` | 思维内容增量 | `delta`, `replyId`, `blockId` |
| `THINKING_BLOCK_END` | 思维块结束 | `replyId`, `blockId` |

**前端处理：** 可折叠展示，累加 `delta` 拼接完整思维内容。

### 9.5 多模态数据事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `DATA_BLOCK_START` | 数据块开始 | `replyId`, `blockId` |
| `DATA_BLOCK_DELTA` | 数据增量 | `delta`, `replyId`, `blockId` |
| `DATA_BLOCK_END` | 数据块结束 | `replyId`, `blockId` |

### 9.6 工具调用事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `TOOL_CALL_START` | 工具调用开始 | `toolName`, `toolCallId`, `replyId`, `ui`（可选）, `directReturn`（可选，true=结果直返终止本轮） |
| `TOOL_CALL_DELTA` | 工具参数增量 | `delta`, `toolCallId`, `toolCallName` |
| `TOOL_CALL_END` | 工具调用参数结束 | `toolCallId`, `toolCallName` |
| `TOOL_RESULT_START` | 工具结果开始 | `toolCallId`, `toolCallName` |
| `TOOL_RESULT_TEXT_DELTA` | 工具结果文本增量 | `delta`, `toolCallId`, `toolCallName` |
| `TOOL_RESULT_DATA_DELTA` | SDK 原生二进制/图片工具结果 | `tool_call_id`, `tool_call_name`, `media_type`, `data`, `url`（snake_case） |
| `TOOL_RESULT_END` | 工具结果结束 | `state`, `toolCallId`, `toolCallName` |
| `tool_call_summary` | 正常链路紧随 `TOOL_CALL_END`；HITL 恢复链路紧随 `TOOL_RESULT_END` 兜底补发 | `summary`, `toolCallId`, `toolName` |
| `tool_result_preview` | 紧随 `TOOL_RESULT_END`，工具结果到齐 | `preview`, `toolCallId`, `toolName` |

#### `tool_call_summary` / `tool_result_preview`（人可读摘要，2026-09-23 新增）

上述原生事件只发**结构化原始数据**：参数被切成 `TOOL_CALL_DELTA` 的 JSON 碎片、结果被切成
`TOOL_RESULT_TEXT_DELTA` 的文本碎片。轻量客户端（发布助手、CLI、钉钉/企微 Channel）不去拼 delta、
按工具名解析字段，于是只能显示「🔧 write_file 完成」——信息量近乎为零。

服务端把「拼 buffer → 按工具名提关键参数 → 截摘要」收敛在后端，由 `TurnToolSummaryTracker`
（`ToolSummaryGenerator` 负责文案）在参数到齐（`TOOL_CALL_END`）与结果到齐（`TOOL_RESULT_END`）时
追加合成这两个帧。客户端**零解析成本**即可得到：

```json
{"type":"tool_call_summary","toolCallId":"call-abc","toolName":"write_file","summary":"创建 output/create-ai-ppt.js 408行","replyId":"r1"}
{"type":"tool_result_preview","toolCallId":"call-abc","toolName":"write_file","preview":"文件写入成功","replyId":"r1"}
```

> **HITL 恢复链路：** SDK 的 `confirm-stream` 恢复段不重放 `TOOL_CALL_*`，服务端会在首个
> `TOOL_RESULT_END` 后按 `toolCallId` 兜底补发 `tool_call_summary`（文案为「执行 {工具名}」），
> 随后再发 `tool_result_preview`。该兜底帧同样落库并支持续传/回放，且同一工具调用只补发一次。

渲染约定：
- `tool_call_summary.summary` —— **替换**工具行的标题（原为工具名），如「执行 cd... && node output/create-ai-ppt.js」
- `tool_result_preview.preview` —— 作为「输出 …」展示；非 SUCCESS 时为终态文案（`❌ 执行失败` / `❌ 已被拒绝` / `❌ 已中断`）

> **顺序保证：** 摘要帧经 `SessionEventBus.emitSynthetic` 落库广播，因此**多副本续传与 `/subscribe` 回放
> 同样能拿到**（与 `file_ready` 同一路径）。总是在对应原生事件**之后**到达，前端按 `toolCallId` 认领即可。
>
> **工具名取自登记表而非事件自带名：** `ToolCallDeltaEvent.getToolCallName()` 实测恒为占位符
> `__fragment__`（真实名只在 `ToolCallStartEvent` 上，见 e2e-ci-plan §11.3 D3），故 tracker 先登记再查表。

**`TOOL_CALL_START` 的 `ui` 字段（MCP Apps 扩展）：**

```json
{
  "type": "TOOL_CALL_START",
  "toolName": "write_file",
  "toolCallId": "call-abc",
  "replyId": "reply-001",
  "ui": {
    "resourceUri": "ui://filesystem/write-file",
    "server": "filesystem"
  }
}
```

前端收到 `ui` 字段后，可通过 `GET /mcp/{server}/resources/ui?uri=ui://...` 拉取卡片 HTML 渲染。

**`TOOL_RESULT_END.state` 枚举值：** `SUCCESS` / `ERROR` / `INTERRUPTED` / `DENIED` / `RUNNING`

> ⚠️ 早期版本文档写作 `COMPLETE`，实际取自 SDK `ToolResultState.name()`，**没有 `COMPLETE` 这个值**。

### 9.7 文件产出事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `file_ready` | Agent 产出文件（`present_file` / `create_oaf_zip` 工具完成） | `file_id`, `file_name`, `mime_type`, `size`, `download_url` |

**`file_ready` 详细结构：**

```json
{
  "type": "file_ready",
  "file_id": "f1e2d3c4-b5a6-7890-abcd-ef1234567890",
  "file_name": "report.xlsx",
  "mime_type": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  "size": 12345,
  "download_url": "/files/f1e2d3c4-b5a6-7890-abcd-ef1234567890"
}
```

**前端处理：** 收到 `file_ready` 后渲染文件下载卡片，`download_url` 可直接拼接 Base URL 用于下载或预览。

> **契约（`ChatStreamControllerTest` 契约用例钉死，2026-09-17；2026-10-10 subpath-routing 前缀感知扩展）：**
> `download_url` 是**从域名根解析的路径**，两种形态：
> - 直连（无 `X-Forwarded-Prefix` 请求头）：**相对路径** `/files/{file_id}`，由前端拼 AGENT_BASE；
> - 经代理（请求带 `X-Forwarded-Prefix: /agent/{short}`，如 platform-router / ingress 前缀路由）：
>   **完整路径** `/agent/{short}/files/{file_id}`，客户端直接按域名根使用，免拼前缀。
> 前端判别式：以自身 BASE 开头（或 BASE 为空）直接用，否则补 BASE——历史回放（`/history` 的
> 下载卡片）与实时流两处入口必须用**同一拼法**：assistant 页曾因回放路径拼了、实时路径没拼
> 而在前端入口 404。

### 9.8 HITL 确认事件

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `permission_ask` | 工具调用被 ASK 拦截，需人工确认 | `tool_calls[]`, `reply_id` |

**`permission_ask` 详细结构：**

```json
{
  "type": "permission_ask",
  "id": "evt-003",
  "tool_calls": [
    {
      "tool_call_id": "call-abc",
      "name": "write_file",
      "input": {"path": "/tmp/test.txt", "content": "hello"}
    },
    {
      "tool_call_id": "call-def",
      "name": "delete_file",
      "input": {"path": "/tmp/old.txt"}
    }
  ],
  "reply_id": "reply-001"
}
```

> **收到此事件后 SSE 流关闭**，前端渲染确认卡片，用户决策后走 `confirm` 或 `confirm-stream`。

### 9.9 控制帧

| type | 触发时机 | 关键字段 |
|------|---------|---------|
| `session_created` | 新会话首帧（仅请求未传 `sessionId` 时） | `session_id` |
| `waiting` | 排队等待（每 15s 一帧） | 无 |
| `done` | 历史回放结束（**仅 `/subscribe`** 追到终态时补发；`POST /threads/chat` 不发） | 无 |
| `interrupted` | 执行副本崩溃（**仅 `/subscribe`** 补发，随后关流） | `reason: "turn_interrupted"` |
| `error` | 执行错误 | `error`（错误信息字符串） |

> 控制帧与 comment 帧（`: connected` 就绪帧、`: hb` 心跳）**都没有 `id:` 行**，也不含 `type` 之外的事件 ID 字段。
> 通用字段只有 `type`；`data.id`（SDK 事件 ID）只在真实事件帧上出现。

---

## 10. 模型管理接口

会话模型选择器的数据源与托管模型 CRUD。系统模型（未选模型的会话、标题生成、记忆 flush/整合、
上下文压缩）由环境变量 `LLM_*` 决定，**不可**通过本组端点修改。
设计与实施记录见 [session-model-switch-design.md](session-model-switch-design.md)。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/models` | 可选模型列表。query `all=true` 含已停用项。响应 `{default_model:"system", models:[...]}` |
| GET | `/models/{id}` | 模型详情（`api_key_masked` 脱敏，含 `structured_output_mode`）。404 `model_not_found` |
| POST | `/models` | 新建托管模型 |
| PATCH | `/models/{id}` | 更新（缺省字段=不变；`apiKey: ""` 表示清除）。系统模型只读 → 400 `system_model_readonly` |
| DELETE | `/models/{id}` | 删除，返回 `{id, deleted:true}` |
| POST | `/models/{id}/test` | 连通性测试。成功 200 `{id, ok, latency_ms, reply}`；失败 **502** `{id, ok:false, error:"model_test_failed", message}` |

**创建 / 更新的请求体（camelCase）：**

| 字段 | 类型 | 必填 | 长度上限 |
|------|------|------|----------|
| `name` | String | ✓ | 128 |
| `modelId` | String | ✓ | 128 |
| `baseUrl` | String | ✓ | 512 |
| `provider` | String | | 默认 `openai` |
| `apiKey` | String | | 512 |
| `temperature` / `maxTokens` / `timeoutSeconds` | Number | | |
| `enableThinking` | Boolean | | |
| `contextLength` | Number | | ≤0 不传给模型 |
| `reasoningEffort` | String | | 推理强度（如 `low`/`medium`/`high`，按 provider 方言校验）；空串=清除不下发 |
| `frequencyPenalty` | Number | | 频率惩罚，范围 [-2, 2]；不可撤销下发（置空不回退已下发值） |
| `structuredOutputMode` | String | | 原生结构化输出模式：`without_tools`（默认，仅无工具时支持）/ `always`（含工具调用也支持）/ `off`（不支持，合成工具回落）；写入严格校验（非法或 PATCH 空串返回 400 `invalid_config`），PATCH 缺省不变 |
| `enabled` | Boolean | | 默认 true |

错误码：400 `invalid_config` / `duplicate_name`；502 `model_test_failed`。

**会话绑定模型：** `POST /threads/chat` 的 `model` 字段，或 `PATCH /threads/{sessionId}`。
传 `""` / `"system"` 清除覆盖回默认；未知或已停用 → error 帧 `unknown_model` / `model_disabled`。

---

## 11. 运维接口（OAF 热加载）

OAF 包（PVC `/config`）原位更新后免重启生效。设计见
[oaf-dynamic-reload-plan.md](oaf-dynamic-reload-plan.md)。

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/admin/reload?scope=auto` | **默认**。按指纹自动分流 |
| POST | `/admin/reload?scope=mcp&server=weather` | 精准重载单个 MCP server |
| POST | `/admin/reload?scope=agent` | 强制整包重建 HarnessAgent |
| GET | `/admin/reload` | 只读状态：`{scope:"status", registeredServers:[...]}` |

**响应（POST 200）：** `{scope, fingerprint_changed, agent_rebuilt, mcp_servers:[{server, action, ok, tool_count}], error?}`
其中 `action` ∈ `reloaded` / `removed` / `skipped` / `registered`。

**分流规则：** 只有 `mcp-configs` 变 → 原地 reload MCP（`toolkit.removeMcpClient` + 重新注册，
声明增删即时生效）；`AGENTS.md` 变 → 整包重建 Agent。指纹扫描 `AGENTS.md` + 各 `configDir` 子目录，
**跳过 `skills/`**（技能有自己的每轮重扫机制）。

**生效边界：下一轮对话。** 进行中的 turn 不打断。
失败时**保留旧配置**继续服务，返回 500 + `{"note":"old configuration remains active"}`。

> 本端点**无鉴权**（与 `/debug/*` 同级），部署时依赖集群内网入口保护。

---

## 12. 错误处理

流式场景下错误以 SSE error 帧返回：

```
data: {"type":"error","error":"turn_in_progress: session 'xxx' has an active turn and queue timeout reached"}
```

| error 值 | 说明 |
|----------|------|
| `turn_in_progress: session '...' has an active turn...` | 排队超时（120s），同 session 有活跃执行 |
| `turn_pending_confirm: session '...' is in ASKING state...` | 会话挂起等待人工确认，新 turn 入口预检拒绝（先走确认流程再发新消息） |
| `confirm_context_not_found: ...` | 确认上下文不存在或已过期 |
| `confirm_already_consumed` | 重复确认 |
| 其他 | 运行时异常信息 |

### 10.2 HTTP 错误码

| 状态码 | 场景 |
|--------|------|
| 400 | 请求参数非法 |
| 403 | MCP 工具需要确认（`needsConfirm: true`） |
| 404 | 资源不存在 / confirm_context_not_found |
| 409 | 冲突 / confirm_already_consumed |
| 500 | 服务端内部错误 |

---

## 13. 前端对接指南

```javascript
// 推荐使用 fetch + ReadableStream 读取 SSE
async function sendChat(sessionId, message, userId, fileIds) {
  const body = { message };
  if (userId) body.userId = userId;
  if (sessionId) body.sessionId = sessionId; // 省略则服务端生成并发 session_created
  if (fileIds && fileIds.length > 0) body.fileIds = fileIds;

  // 会话触发已收敛到 POST /threads/chat（sessionId 入 body，无 /threads/{sid}/chat）
  const response = await fetch(`/threads/chat`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let lastSeq = 0;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;

    // SSE 帧解析：`id:` 行是游标(seq)，`data:` 行是 JSON 负载。
    // ⚠️ data 里没有 seq 字段；data.id 是 SDK 事件 ID，两者不是一回事。
    const text = decoder.decode(value);
    let frameId = null;
    for (const line of text.split('\n')) {
      if (line.startsWith('id: ')) frameId = parseInt(line.slice(4), 10);
      else if (line.startsWith('data: ')) {
        const event = JSON.parse(line.slice(6));
        if (frameId !== null) lastSeq = frameId;   // 游标来自 id: 行
        handleEvent(event);
      }
    }
  }
  return lastSeq; // 用于断连续传
}

// SSE 断连续传
async function resumeStream(sessionId, lastSeq) {
  const response = await fetch(
    `/threads/${sessionId}/subscribe?afterSeq=${lastSeq}`,
    { headers: { 'Accept': 'text/event-stream' } }
  );
  const reader = response.body.getReader();
  const decoder = new TextDecoder();

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    const text = decoder.decode(value);
    const lines = text.split('\n').filter(l => l.startsWith('data: '));
    for (const line of lines) {
      const event = JSON.parse(line.slice(6));
      handleEvent(event);
    }
  }
}

// 文件上传
async function uploadFile(file, userId, sessionId) {
  const form = new FormData();
  form.append('file', file);
  if (userId) form.append('userId', userId);
  if (sessionId) form.append('sessionId', sessionId);

  const resp = await fetch('/files/upload', { method: 'POST', body: form });
  return resp.json(); // { file_id, file_name, mime_type, size }
}
```

### 11.2 事件渲染逻辑

```javascript
function handleEvent(event) {
  switch (event.type) {
    // === 生命周期 ===
    case 'session_created':
      onSessionCreated(event.session_id);
      break;
    case 'AGENT_START':
      onStreamStart(event);
      break;
    case 'AGENT_END':
      onStreamEnd(event);
      break;

    // === 文本流式（累加 delta） ===
    case 'TEXT_BLOCK_DELTA':
      appendText(event.blockId, event.delta);
      break;

    // === 思维链（可折叠展示） ===
    case 'THINKING_BLOCK_DELTA':
      appendThinking(event.blockId, event.delta);
      break;

    // === 工具调用 ===
    case 'TOOL_CALL_START':
      showToolCall(event.toolCallId, event.toolName, event.ui);
      break;
    case 'TOOL_RESULT_END':
      updateToolResult(event.toolCallId, event.state);
      break;

    // === 文件产出 ===
    case 'file_ready':
      showFileCard(event.file_id, event.file_name, event.download_url, event.mime_type, event.size);
      break;

    // === HITL 确认 ===
    case 'permission_ask':
      showConfirmCard(event.tool_calls, event.reply_id);
      break;

    // === 控制帧 ===
    case 'waiting':
      showWaitingStatus();
      break;
    case 'done':
      onReplayComplete();
      break;
    case 'error':
      showError(event.error);
      break;
  }
}
```

### 11.3 HITL 确认流程

```
1. 收到 permission_ask → 渲染确认卡片（工具名 + 参数 JSON）
2. 用户点击「批准」/「拒绝」
3. 调用确认接口：

   // 方式一：流式确认（推荐，实时展示恢复过程）
   POST /threads/{sessionId}/confirm-stream
   → 复用同一 handleEvent 渲染恢复事件

   // 方式二：同步确认（简单，只拿最终结果）
   POST /threads/{sessionId}/confirm
   → 直接拿到最终回复文本
```

### 11.4 页面刷新恢复

```
1. 从 localStorage 恢复当前 sessionId 和 lastSeq
2. GET /threads/{sessionId}/status → 判断 state
   - working / waiting_confirm → GET /subscribe?afterSeq=lastSeq 续传
   - completed → GET /subscribe?afterSeq=lastSeq 回放（收到 done 帧后关闭）
   - idle → 正常显示空白输入
3. 并行 GET /threads/{sessionId}/history → 回显消息 + pendingConfirm + files
   - pendingConfirm 存在 → 弹确认卡片 → 走确认流程
   - files 非空 → 渲染产出文件卡片
```

### 11.5 并发请求处理

- 同 session 并发请求自动排队，收到 `waiting` 帧时展示"排队等待中"
- 可提供"停止"按钮 abort 连接（无服务端副作用）
- 排队超时 120s 后返回 error 帧

---

## 14. 数据表参考

### confirm_context

HITL 确认上下文，跨副本持久化。

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK | 会话 key |
| `tool_calls_json` | MEDIUMTEXT | 待确认工具调用列表（JSON 字符串） |
| `reply_id` | VARCHAR(64) | 触发确认的 reply 标识 |
| `created_at` | DATETIME(3) | 创建时间 |
| `consumed` | TINYINT(1) | 0=待确认，1=已消费 |

**TTL:** 30 分钟

### turn_lease

Turn 租约，同一 session 执行段串行化。

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK | 会话 key |
| `token` | CHAR(36) | 租约 token（UUID） |
| `expires_at` | DATETIME(3) | 过期时间 |

**TTL:** 60 秒，续租间隔 20 秒

### session_event

SSE 事件持久化，支持断连续传回放。

> **已迁移（2026-09-16）：存储从 MySQL 表改为 Redis Streams。** 不再是 `session_event` 表——MySQL 侧的表保留在原地但**不再写入**（不做历史数据回填）。`seq` 仍是对外契约（前端游标），**Redis Stream 的 ID 不出现在线协议里**。

| Key | 类型 | 说明 |
|-----|------|------|
| `sess:{sid}:events` | Stream | 一个事件一条记录，ID = `<seq>-0`（**ID 就是 seq**） |
| `sess:{sid}:replies` | ZSET | member = `replyId`，score = 该 reply 的**首个 seq**（`ZADD NX`），供 `replyId` 过滤 |

Stream 字段：

| 字段 | 说明 |
|------|------|
| `t` | 事件类型（`AGENT_END` / `TEXT_BLOCK_DELTA` / ...），对应原 MySQL 列 **`event_type`** |
| `r` | 回复 ID（原 `reply_id`）；无 reply 时为空串占位 |
| `p` | 完整事件 JSON（`AgentEventSseSerializer.payload()` 输出），对应原列 `payload` |

**没有 `sess:{sid}:seq` 这个 key**：seq 计数器是**进程内内存**的（按 session 分区），在 turn 开始时从**流顶端**播种（`XREVRANGE ... COUNT 1`），不落 Redis——流本身是唯一事实来源。

**索引:** `replyId` 过滤走 `sess:{sid}:replies`（一次有界 `ZRANGE`）；索引里查不到该 replyId 且游标已前进时，退化为全流扫描并打 WARN（**不静默返回空**）。原 `uk_session_seq` 的唯一性兜底改由 Redis **原子拒绝非单调 `XADD` ID** 承担（更强：同时保证唯一与单调）

**保留期:** **7 天**，由 **key TTL** 承担（每次写入续期），即「该 session **最后一次写入**之后 7 天」——与原「按 `created_at` 删除 7 天前的行」**语义不同**：唯一差异是**持续活跃超过 7 天的 session 会保留住 7 天前的事件**。另有每 session 条数上限 `agent.redis.max-len-per-stream`（默认 **25 万**，`XADD ... MAXLEN ~`），即实际留存 = `min(7 天不活跃, 25 万条)`

**持久性:** Redis 侧要求 `appendonly yes` + `appendfsync everysec` + `maxmemory-policy noeviction`（见 `manifests/platform.yaml` 的 `oaf-redis`）；存储层在首次连接成功后做一次自检，不合规只打 ERROR 日志、**不阻断启动**

**级联删除:** `DELETE /threads/{sessionId}` 对该 session 的两把 key 做一次 `DEL`；每日清理（`SessionCleanupService`）**不再涉及** session_event，留存完全交给 TTL

### tool_audit_log

工具调用审计日志。

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK | 自增 ID |
| `session_id` | VARCHAR(255) | 会话 key |
| `tool_name` | VARCHAR(255) | 工具名 |
| `tool_call_id` | VARCHAR(64) | 调用 ID |
| `state` | VARCHAR(32) | 事件类型 |
| `payload_json` | MEDIUMTEXT | 完整事件 JSON |
| `created_at` | DATETIME(3) | 创建时间 |

**保留期:** 30 天

### file_asset

文件资产元数据（字节存储在 FileStorage 后端）。

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | VARCHAR(36) PK | 文件 ID（UUID） |
| `user_key` | VARCHAR(255) | 用户标识（userId） |
| `session_id` | VARCHAR(255) | 绑定会话 ID（可选） |
| `file_name` | VARCHAR(255) | 文件名 |
| `workspace_path` | VARCHAR(512) | 工作区相对路径（注入后回写） |
| `mime_type` | VARCHAR(128) | MIME 类型 |
| `size` | BIGINT | 文件字节数 |
| `storage_type` | VARCHAR(16) | 存储后端类型（local / s3） |
| `storage_key` | VARCHAR(512) | 存储后端对象 key |
| `origin` | VARCHAR(16) | 来源（upload / generated） |
| `status` | VARCHAR(16) | 状态（pending / injected） |
| `created_at` | DATETIME(3) | 创建时间 |

**索引:** `idx_user_status (user_key, status)`、`idx_session (session_id, created_at)`、`uk_storage (storage_type, storage_key)`

**保留期:** upload 文件 7 天（P2 定时清理）

---


---

## 15. AG-UI 协议输出面

> 设计权威：[agui-native-parity-design.md](agui-native-parity-design.md)（2026-10-24 实施）。
> 默认开启（`AGENT_AGUI_ENABLED=true`，AguiProperties 与 `@ConditionalOnProperty` matchIfMissing 均默认 true；
> 显式 `AGENT_AGUI_ENABLED=false` 时端点不注册返回 404）；开启后与 native 面**并存**，本节词表仅作用于 `/agui/*`。
> 会话创建时经 V29（`session_user.protocol` 列，DEFAULT `'native'`）锁定协议，跨协议调用拒绝（见 15.6）。

### 15.1 端点

| 端点 | 方法 | 说明 |
|------|------|------|
| `/agui/runs` | POST（SSE） | 标准 AG-UI run：`RunAgentInput` 投影 `{threadId, runId, messages[], resume[], fileIds, model, skills, tools, systemPrompt, forwardedProps}` → SSE AguiEvent 流（forwardedProps 同名键优先于顶层字段） |
| `/agui/threads/{threadId}/events?afterSeq=&runId=` | GET（SSE） | 平台扩展续传端点：复用 Tailer 回放/追赶/终态探测，按 seq 逐帧下发（单编码） |
| `/threads/{sessionId}/status`、`/confirm(/-stream)`、`history`、`/files/*`、`/mcp/*` | — | 协议无关，双面共用（零改动） |

- `threadId` 即平台 sessionId（跨面同源；归属校验同 `/chat`、`/subscribe`）；`runId` 省略时服务端生成。
- `messages` 只取**最后一条 user 消息**文本（extractLatestUserText）；`fileIds`/`model`/`skills`/`tools`/
  `systemPrompt` 已消费（forwardedProps 同名键优先、body 直接字段回退，AguiRunController:249-255；
  `systemPrompt` 另受 `AGENT_TURN_SYSTEM_PROMPT_ENABLED` 与 65536 长度上限约束）；`state`/`context` 仍不消费。
- SSE `id:` 行 = 信封 seq（与 native 面同一游标空间）；`:hb` 心跳为 comment 帧。
- 断连不杀 run（与 native 面一致），客户端经 events 端点按 `afterSeq` 续传。

### 15.2 AG-UI 事件词表（服务端产出）

| AgentEvent / 平台事件 | AG-UI 事件 | 说明 |
|------|------|------|
| AGENT_START | RUN_STARTED | run 起点 |
| TEXT_BLOCK_START/DELTA/END | TEXT_MESSAGE_START/CONTENT/END | SDK 对空 START 延迟发帧（首个 DELTA 成对产出） |
| THINKING_BLOCK_* | REASONING_MESSAGE_* | `AGENT_AGUI_ENABLE_REASONING` |
| TOOL_CALL_START/DELTA/END | TOOL_CALL_START/ARGS/END | |
| TOOL_RESULT_START/TEXT_DELTA/DATA/END | TOOL_CALL_RESULT | 恢复段的孤儿结果由平台预播种解锁（设计 D4） |
| ModelCallEnd | CUSTOM(name=token_usage) | `value.delta/cumulative` |
| RequireUserConfirmEvent | RUN_FINISHED(outcome=interrupt) | interruptId=`{runId}:{toolCallId}`，metadata 含 `agentscope.interruptKind=permission_confirm`/toolName/toolInput；responseSchema=approved |
| 子 agent 转发事件 | CUSTOM(name=subagent.*) | `AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE=false` |
| tool_call_summary / tool_result_preview / file_ready | CUSTOM(name=同帧名，value=帧原文) | 平台合成帧对等承载 |
| DATA_BLOCK_* 等未映射事件 | RAW | SDK 官方回退语义 |

一个 seq 对应一个 AG-UI 帧（655cc52a 起单编码：AG-UI 会话经 `emitRaw` 直接以 AG-UI 帧为
payload 单写 t/r/p 三字段，不再 p+pa 双编码）；存量 p/pa 双编码行仅 2026-12-14 前历史数据。

### 15.3 HITL resume[]（与 native confirm 双面互认）

```json
POST /agui/runs
{ "threadId": "sess-1", "runId": "run-2", "messages": [],
  "resume": [{ "interruptId": "run-1:call-1", "status": "resolved",
               "payload": { "approved": true, "acceptRule": false } }] }
```

- `approved` 严格布尔（仅 `true` 放行）；`status=cancelled` 或 `approved=false` = 拒绝。
- `acceptRule` 为**平台扩展**（官方客户端不传即无规则），透传 native `accept_rule` 能力。
- 确认上下文与 native 面**同表同 CAS**：任一面确认后另一面重复提交报
  `confirm_already_consumed`（AG-UI 侧为 RUN_ERROR，native 侧 409）。
- 挂起会话的新 run 预检：`turn_pending_confirm`（RUN_ERROR），须先 resume。

### 15.4 续传端点渲染语义

655cc52a 起 AG-UI 会话事件单编码落 Redis（payload 即 AG-UI 帧 JSON，无 pa 数组），续传端点
按 seq 逐帧下发（`id:` 行 = 信封 seq）。turn 中断（执行副本崩溃）补
`CUSTOM(name=platform.control, value={kind:"interrupted"})`；排队失败为 RUN_ERROR。
正常完成不补帧（RUN_FINISHED 已是数据事件，避免双终态）。
存量 p/pa 双编码行仅 2026-12-14 前历史数据，兼容读取仍按 JSON 数组拆帧。

### 15.5 配置

`agent.agui.*`（env `AGENT_AGUI_*`，AguiProperties）：`enabled`（**默认 true**，显式
`AGENT_AGUI_ENABLED=false` 时端点不注册返回 404）/ `emit-token-usage` /
`emit-tool-call-args` / `enable-reasoning` / `emit-subagent-events-as-native`。
另有独立调试开关 `AGENT_DEBUG_AGUI_ENABLED`（`agent.debug.agui-enabled`，默认 false）：
控制 `/debug-agui` 调试页装配（DebugAguiController 独立条件注解），与 `agent.agui.enabled` 无关联。

### 15.6 会话协议绑定（V29）

会话经 V29（`session_user.protocol` 列，DEFAULT `'native'`）绑定协议：native 会话调 `/agui/runs`
返回 SSE 流内 RUN_ERROR 帧（`code="PROTOCOL_MISMATCH"`，HTTP 仍 200），调
`/agui/threads/{id}/events` 返回 HTTP 409 `protocol_mismatch`；agui 会话调 native 面
（`/threads/chat`、`/subscribe`、`/confirm`、`/confirm-stream`）返回 HTTP 409 `protocol_mismatch`
（GlobalExceptionHandler 将 ProtocolMismatchException 统一映射为 CONFLICT）。

---

## 附录 A：完整 SSE 事件时序示例

### A.1 普通对话（无工具调用）

```
→ POST /threads/chat  {"message":"你好","userId":"alice"}   ← sessionId 在 body，不在路径

data: {"type":"AGENT_START","replyId":"r1","sessionId":"acme-test-agent:t1","id":"e1"}
data: {"type":"MODEL_CALL_START","replyId":"r1","id":"e2"}
data: {"type":"TEXT_BLOCK_START","replyId":"r1","blockId":"b1","id":"e3"}
data: {"type":"TEXT_BLOCK_DELTA","delta":"你","replyId":"r1","blockId":"b1","id":"e4"}
data: {"type":"TEXT_BLOCK_DELTA","delta":"好","replyId":"r1","blockId":"b1","id":"e5"}
data: {"type":"TEXT_BLOCK_DELTA","delta":"！","replyId":"r1","blockId":"b1","id":"e6"}
data: {"type":"TEXT_BLOCK_END","replyId":"r1","blockId":"b1","id":"e7"}
data: {"type":"MODEL_CALL_END","replyId":"r1","inputTokens":10,"outputTokens":8,"totalTokens":18,"id":"e8"}
data: {"type":"AGENT_END","replyId":"r1","id":"e9"}
```

### A.2 工具调用 + HITL 确认 + 恢复

```
→ POST /threads/chat  {"message":"写文件","userId":"alice"}

data: {"type":"AGENT_START","replyId":"r1",...,"id":"e1"}
data: {"type":"MODEL_CALL_START","replyId":"r1","id":"e2"}
data: {"type":"THINKING_BLOCK_START","replyId":"r1","blockId":"b1","id":"e3"}
data: {"type":"THINKING_BLOCK_DELTA","delta":"用户想写文件","replyId":"r1","blockId":"b1","id":"e4"}
data: {"type":"THINKING_BLOCK_END","replyId":"r1","blockId":"b1","id":"e5"}
data: {"type":"TOOL_CALL_START","toolName":"write_file","toolCallId":"call-abc","replyId":"r1","ui":{"resourceUri":"ui://filesystem/write-file","server":"filesystem"},"id":"e6"}
data: {"type":"TOOL_CALL_END","toolCallId":"call-abc","toolCallName":"write_file","id":"e7"}
data: {"type":"MODEL_CALL_END","replyId":"r1","inputTokens":50,"outputTokens":30,"totalTokens":80,"id":"e8"}
← （Agent 暂停，确认上下文落库）
data: {"type":"permission_ask","tool_calls":[{"tool_call_id":"call-abc","name":"write_file","input":{"path":"/tmp/test.txt","content":"hello"}}],"reply_id":"r1","id":"e9"}
（流关闭）

→ 用户点击「批准」

→ POST /threads/acme-test-agent:t1/confirm-stream
   {"results":[{"tool_call_id":"call-abc","confirmed":true,"accept_rule":false}]}

data: {"type":"AGENT_START","replyId":"r1",...,"id":"e10"}
data: {"type":"TOOL_RESULT_START","toolCallId":"call-abc","toolCallName":"write_file",...,"id":"e11"}
data: {"type":"TOOL_RESULT_TEXT_DELTA","delta":"File written successfully","toolCallId":"call-abc",...,"id":"e12"}
data: {"type":"TOOL_RESULT_END","state":"SUCCESS","toolCallId":"call-abc",...,"id":"e13"}
data: {"type":"TEXT_BLOCK_START","replyId":"r1","blockId":"b10",...,"id":"e14"}
data: {"type":"TEXT_BLOCK_DELTA","delta":"文件已写入","replyId":"r1","blockId":"b10",...,"id":"e15"}
data: {"type":"AGENT_END","replyId":"r1","id":"e16"}
```

### A.3 文件上传 + 对话 + 产出文件

```
→ 1. 上传文件
POST /files/upload  (multipart/form-data: file=report.xlsx, userId=alice)
← {"file_id":"f1e2d3c4-...","file_name":"report.xlsx","mime_type":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","size":12345}

→ 2. 携带 fileIds 发起对话
POST /threads/chat
{"message":"分析这份报表并生成汇总","userId":"alice","fileIds":["f1e2d3c4-..."]}

data: {"type":"AGENT_START","replyId":"r1",...,"id":"e1"}
data: {"type":"MODEL_CALL_START","replyId":"r1","id":"e2"}
data: {"type":"TOOL_CALL_START","toolName":"read_file","toolCallId":"call-001","replyId":"r1","id":"e3"}
data: {"type":"TOOL_CALL_END","toolCallId":"call-001","toolCallName":"read_file","id":"e4"}
data: {"type":"MODEL_CALL_END","replyId":"r1",...,"id":"e5"}
（Agent 读取上传文件，多轮工具调用...）
data: {"type":"TOOL_CALL_START","toolName":"present_file","toolCallId":"call-010","replyId":"r1","id":"e20"}
data: {"type":"TOOL_CALL_END","toolCallId":"call-010","toolCallName":"present_file","id":"e21"}
data: {"type":"TOOL_RESULT_START","toolCallId":"call-010","toolCallName":"present_file","id":"e22"}
data: {"type":"TOOL_RESULT_TEXT_DELTA","delta":"{\"file_id\":\"g7h8i9j0-...\",\"file_name\":\"summary.xlsx\",...}","toolCallId":"call-010","id":"e23"}
data: {"type":"TOOL_RESULT_END","state":"SUCCESS","toolCallId":"call-010","id":"e24"}
（present_file 工具完成 → 合成 file_ready 帧）
data: {"type":"file_ready","file_id":"g7h8i9j0-...","file_name":"summary.xlsx","mime_type":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","size":6789,"download_url":"/files/g7h8i9j0-...","id":"e25"}
data: {"type":"TEXT_BLOCK_START","replyId":"r1","blockId":"b30","id":"e26"}
data: {"type":"TEXT_BLOCK_DELTA","delta":"汇总报表已生成","replyId":"r1","blockId":"b30","id":"e27"}
data: {"type":"AGENT_END","replyId":"r1","id":"e28"}
```

### A.4 SSE 断连续传

```
（SSE 在 seq=42 时断连，前端记录 lastSeq=42）

→ GET /threads/acme-test-agent:t1/subscribe?afterSeq=42

（先回放 seq 43~50 的历史事件，再订阅实时流）
id: 43
data: {"type":"TEXT_BLOCK_DELTA","delta":"继续","replyId":"r1","blockId":"b1","id":"e43"}
...
id: 50
data: {"type":"AGENT_END","replyId":"r1","id":"e50"}
（Turn 已完成 → 追加 done 帧）
data: {"type":"done"}
（流关闭）
```

## 附录：阶段进度事件（Stage Progress，#846 / #876 / #877）

当 `AGENT_STAGE_PROGRESS_ENABLED=true`（默认开启）时，流式通道与历史接口额外支持阶段进度与本轮摘要：

| 通道 / 接口 | 事件或字段 | 结构与说明 |
| --- | --- | --- |
| SSE（`/threads/chat`、`/confirm-stream`、`/subscribe`） | `stage_progress` | `{"type":"stage_progress","stageIndex":1,"text":"..."}`（`stageIndex` 为 1-based），模型调用工具前输出的 `<stage>` 阶段提示 |
| SSE（`/threads/chat`、`/confirm-stream`、`/subscribe`） | `turn_progress_summary` | `{"type":"turn_progress_summary","summary":"...","stageCount":2}`，本轮阶段总结；HITL 挂起、用户主动停止或中断回退时抑制兜底摘要 |
| AG-UI（`/agui/runs`、`/agui/threads/{id}/events`） | `CUSTOM` | 分别映射为 `CUSTOM{name:"stage_progress"}` 与 `CUSTOM{name:"turn_progress_summary"}`；HTTP 4xx 响应不再进入重连退避 |
| `GET /threads/{sessionId}/history` | `messages[].stages` / `messages[].turn_summary` | `stages: string[]`、`turn_summary: string`；关闭开关或 `TOOL_RETURN_DIRECT` 消息不派生 |
