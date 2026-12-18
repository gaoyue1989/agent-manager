# 05 · 数据面接口速查与 TypeScript 客户端模板（SSE / AG-UI）

> **定位**：本文是 [04 前端从 0 对接指南](04-frontend-integration.md) 的互补篇。04 讲「怎么理解、怎么走流程」，本文讲「接口字段长什么样、代码直接抄哪段」。两者面向同一条链路：**业务前端 ↔ 已发布 Agent 运行时（agent-framework，数据面）**，均不经过平台控制面。
>
> **权威字段字典**：[agent-framework/docs/api-frontend-sse.md](../../agent-framework/docs/api-frontend-sse.md)。本文只做速查与工程化封装；字段语义冲突时以权威字典为准。
>
> 复核日期：2026-12-18

---

## 1. 三十秒接入速览

| 项 | 结论 |
|----|------|
| Base URL（router 默认） | `https://{gateway-host}/agent/{short}` |
| Base URL（host 模式） | `https://{k8sName}{suffix}` |
| 对话主端点 | `POST {BASE}/threads/chat`（native）或 `POST {BASE}/agui/runs`（AG-UI，默认开启） |
| 服务端调用凭据 | `Authorization: Bearer ak-...`（BFF 持有，禁止硬编码进浏览器产物） |
| 身份头 | `X-User-Id`，同一会话全流程必须一致，否则归属校验 404 |
| 流读取 | 必须 `fetch` + `ReadableStream`，浏览器原生 `EventSource` 发不出 POST/自定义头 |
| 断连续传游标 | SSE `id:` 行的序号（不是 `data.seq`），存为 `lastSeq` 供 `afterSeq` 使用 |
| 推荐协议 | 新项目优先 AG-UI（§7.5）；已有原生 SSE 前端沿用 native（§7.1–§7.4） |

**协议锁定铁律**：会话首次创建即绑定协议（`session_user.protocol` = `native`/`agui`）。跨协议调用一律 `409 protocol_mismatch`。只读的历史 `/status`、`/history`、单轮 `/stop` 跨协议通用。

---

## 2. 端点速查表

前缀均省略 `{BASE}`。完整路径字典见权威文档 §「服务端点」。

### 2.1 对话与流

| 方法 | 路径 | 用途 | 响应 |
|------|------|------|------|
| POST | `/threads/chat` | native 唯一对话入口；`sessionId` 在 body，省略则新建并首帧 `session_created` | SSE |
| GET | `/threads/{sid}/subscribe?afterSeq=&replyId=` | native 断线重连续传（回放 + 实时追赶） | SSE |
| GET | `/threads/{sid}/status` | 当前 turn 状态 + `latest_event_seq` + `reply_id` | JSON |
| POST | `/threads/{sid}/stop` | 单轮协作式停止（**不是**断浏览器连接） | 202/404/409/503 |

### 2.2 HITL 人工确认

| 方法 | 路径 | 用途 |
|------|------|------|
| POST | `/threads/{sid}/confirm` | 同步确认，阻塞返回最终回复（JSON） |
| POST | `/threads/{sid}/confirm-stream` | 流式确认，事件词表同对话流（SSE） |

### 2.3 会话管理

| 方法 | 路径 | 用途 |
|------|------|------|
| GET | `/threads?userId=` | 会话列表（含 `title`/`model`/`protocol`），按最近活跃排序 |
| GET | `/threads/{sid}/history?includeArchived=&limit=&beforeId=` | 历史消息 + `pendingConfirm` + `files[]` + `context[]` |
| GET | `/threads/{sid}` | 会话详情（元信息 + 历史 + 待确认 + 文件） |
| PATCH | `/threads/{sid}` | 重命名 `title` / 切换会话模型 `model` |
| DELETE | `/threads/{sid}` | 删除会话 |
| POST | `/threads/{sid}/context` | 注入参考资料 `{key,title?,content}`（不调模型，下一轮生效） |
| GET | `/threads/{sid}/context?includeContent=` | 列出已注入上下文 |
| DELETE | `/threads/{sid}/context/{key}` | 移除指定资料 |

### 2.4 文件

| 方法 | 路径 | 用途 |
|------|------|------|
| POST | `/files/upload` | multipart 上传，返回 `file_id` |
| GET | `/files/{fileId}?inline=1` | 下载/预览（`inline=1` 仅 image/*、text/*） |

### 2.5 Agent 信息 / 工具 / MCP（渲染辅助）

| 方法 | 路径 | 用途 |
|------|------|------|
| GET | `/`、`/metadata`、`/health` | 服务信息 / 元数据 / 健康检查 |
| GET | `/.well-known/agent-card.json` | A2A Agent Card |
| GET | `/tools?includeInternal=true` | 工具列表；`sessionTools` 为可传 `tools` 白名单汇总 |
| GET | `/models` | 会话可选模型列表（`default_model`、`fallback_model`） |
| GET | `/skills`、`/skills/available?userId=` | 技能目录 / 可用技能摘要 |
| GET | `/mcp/{server}/resources/ui?uri=` | MCP Apps 卡片 HTML |
| POST | `/mcp/{server}/tools/{tool}` | MCP Apps 卡片工具调用代理 |
| POST | `/mcp/ui-context` | MCP Apps 静默更新模型上下文 |

### 2.6 AG-UI 协议面

| 方法 | 路径 | 用途 |
|------|------|------|
| POST | `/agui/runs` | 标准 AG-UI run（`RunAgentInput` → SSE AguiEvent 流） |
| GET | `/agui/threads/{threadId}/events?afterSeq=&runId=` | AG-UI 续传（与 native 共用 seq 空间） |

### 2.7 浏览器人工接管（需 `AGENT_BROWSER_ENABLED=true`）

| 方法 | 路径 | 用途 |
|------|------|------|
| GET | `/threads/{sid}/browser` | 接管状态（只读探测） |
| POST | `/threads/{sid}/browser/takeover` | 请求接管 |
| POST | `/threads/{sid}/browser/vnc-ticket` | 换取一次性 VNC WS ticket |
| GET | `/threads/{sid}/browser/vnc?ticket=` | noVNC WebSocket 实时画面 |
| POST | `/threads/{sid}/browser/release` | 交还控制权并续跑 |

---

## 3. 通用约定

### 3.1 请求头

| Header | 取值 | 说明 |
|--------|------|------|
| `Content-Type` | `application/json` / `multipart/form-data` | 上传用 multipart |
| `Accept` | `text/event-stream` | 所有 SSE 端点 |
| `Authorization` | `Bearer <jwt 或 ak-...>` | 网关注入 `X-User-Id` 的前提之一 |
| `X-User-Id` | 业务用户 ID | 网关鉴权模式下由网关覆盖注入，前端不要伪造 |

身份优先级（全端点一致）：`X-User-Id` 头 > body/form `userId` > `debug-user`。

### 3.2 SSE 帧格式

```
id: 42\n
data: {"type":"TEXT_BLOCK_DELTA","delta":"你好","replyId":"r1","blockId":"b1",...}\n
\n
```

三类行：

- `id:` —— **信封 seq**，仅真实事件帧有；断连后作为 `afterSeq` 重连游标。**续传游标只认它，不认 `data.seq`**。
- `data:` —— JSON 事件，可多行拼接；`type` 决定事件种类。
- `:hb` / `: connected` —— comment 帧，直接忽略。心跳默认 20s 一帧；判活按「任意字节」计时，超过 2× 心跳无字节应按 `lastSeq` 重订阅，**不能**据此判定 turn 结束。

### 3.3 下载 URL 前缀兼容

`file_ready.download_url` 与 `/history.files[].download_url` 同构，两种形态：直连为 `/files/{id}`（相对 BASE），经 router 代理为 `/agent/{short}/files/{id}`（域名根完整路径）。统一拼法见 §7.5 `resolveDownloadUrl`。

---

## 4. 核心字段字典

### 4.1 `POST /threads/chat` 请求体

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `message` | string | ⚠️ | 用户消息；`message`/`fileIds`/`presetTurn` 至少其一 |
| `sessionId` | string | ❌ | 省略则服务端生成 UUID，首帧 `session_created` |
| `fileIds` | string[] | ❌ | `POST /files/upload` 返回的 `file_id` 列表 |
| `model` | string | ❌ | 会话级模型 id；`""`/`"system"` 回默认；未知/停用 → error `unknown_model`/`model_disabled` |
| `skills` | string[] | ❌ | 本轮技能白名单；缺省=全部，`[]`=禁用；仅本轮生效 |
| `tools` | string[] | ❌ | 本轮工具白名单；缺省=全部，`[]`=仅内置；裸名或 `mcp__{server}__{tool}`，可传值见 `GET /tools.sessionTools` |
| `systemPrompt` | string | ❌ | 本轮动态系统提示词，需 `AGENT_TURN_SYSTEM_PROMPT_ENABLED=true` |
| `outputSchema` | object | ❌ | 结构化输出 JSON Schema（≤32KB），命中时下发 `structured_output` 帧（位于 `AGENT_END` 前） |
| `presetTurn` | `{question,answer}` | ❌ | 预置问答轮，不触达真实模型；与 `message`/`fileIds`/`outputSchema` 互斥 |

### 4.2 `GET /threads/{sid}/status` 响应

```json
{ "session_id": "s1", "state": "working", "latest_event_seq": 42,
  "reply_id": "r1", "pending_confirm": "", "error": "" }
```

`state` 六态与前端动作见 §6.1。

### 4.3 `GET /threads/{sid}/history` 响应（刷新重建 UI 的数据源）

```json
{
  "session_id": "s1",
  "messages": [{"role":"user","content":"..."}, {"role":"agent","content":"...","blocks":[]}],
  "files": [{"type":"file_ready","file_id":"f1","file_name":"report.xlsx",
             "mime_type":"...","size":12345,"download_url":"/files/f1","reply_id":"r1"}],
  "pendingConfirm": {"reply_id":"r1","tools":[{"tool_call_id":"c1","name":"write_file","input":{}}]},
  "context": [{"key":"order-1001","title":"工单详情","content":"..."}]
}
```

- 新数据 `messages[].blocks[]` 为**有序**段落数组（思考/文本/工具按到达顺序，同类合并），前端按序追加渲染。
- `pendingConfirm` 为 `null` 时无挂起确认；有值时据此重建 HITL 卡片。
- 归档开启时含 `role:"compaction"` 分隔条 + `hasMore`/`nextBeforeId` 分页。

### 4.4 `permission_ask` 帧（HITL 触发）

```json
{"type":"permission_ask","id":"evt-003","reply_id":"r1",
 "tool_calls":[{"tool_call_id":"c1","name":"write_file","input":{"path":"/tmp/a.txt"}}]}
```

收到后保存 `tool_calls[]` + `reply_id`，渲染确认卡。**帧序注意**：当前版本 `permission_ask` 后 SDK 仍继续收尾，典型顺序为 `permission_ask` → `REQUEST_STOP` → `AGENT_RESULT` → `AGENT_END`，流以 `AGENT_END` 关闭（前端归一终态可取 `permission_ask`）；挂起态落库，`/status` 显示 `waiting_confirm`。

---

## 5. SSE 事件词表（按到达顺序分段渲染）

### 5.1 生命周期与控制帧

| `type` | 关键字段 | 前端动作 |
|--------|----------|----------|
| `session_created` | `session_id` | 新会话首帧，存 ID |
| `AGENT_START` | `replyId`, `turnId`, `created_at` | 记录 turn 起点 |
| `AGENT_END` | `replyId`, `usage`, `elapsed_ms` | **主回复流终态**，关加载态 |
| `cancelled` | `reason:"user_stopped"` | 单轮停止生效，在 `AGENT_END` 前 |
| `structured_output` | `data` | 符合 `outputSchema` 的结果，在 `AGENT_END` 前 |
| `permission_ask` | `tool_calls[]`, `reply_id`, `turnId` | 见 §4.4；其后仍会收到 `AGENT_END` 关流 |
| `waiting` | 无 | 排队中（每 15s 一帧） |
| `done` | 无 | **仅 `/subscribe`** 追到终态补发 |
| `interrupted` | `reason:"turn_interrupted"` | **仅 `/subscribe`**，执行副本崩溃 |
| `error` | `error` | 展示错误并结束当前轮 |

### 5.2 内容流（按 `blockId` 累加）

| 类别 | START / DELTA / END |
|------|---------------------|
| 正文 | `TEXT_BLOCK_START` / `TEXT_BLOCK_DELTA` / `TEXT_BLOCK_END`（`delta`,`blockId`） |
| 思考 | `THINKING_BLOCK_*`（可折叠渲染） |
| 数据 | `DATA_BLOCK_*` |

### 5.3 工具调用（按 `toolCallId` 认领）

| `type` | 关键字段 |
|--------|----------|
| `TOOL_CALL_START` | `toolName`,`toolCallId`,`ui?`,`directReturn?` |
| `TOOL_CALL_DELTA` / `TOOL_CALL_END` | `delta` / `toolCallId`,`toolCallName` |
| `TOOL_RESULT_START` / `TOOL_RESULT_TEXT_DELTA` | `toolCallId`,`delta` |
| `TOOL_RESULT_END` | `state`,`toolCallId`,`toolCallName` |
| `tool_call_summary` | `summary`,`toolCallId`,`toolName`（**替换**工具行标题） |
| `tool_result_preview` | `preview`,`toolCallId`,`toolName`（结果到齐后展示） |
| `file_ready` | `file_id`,`file_name`,`mime_type`,`size`,`download_url` |

### 5.4 三个必踩的坑

1. **`TOOL_RESULT_END.state` 无 `COMPLETE`**：取值仅 `SUCCESS`/`ERROR`/`INTERRUPTED`/`DENIED`/`RUNNING`。
2. **远程子 Agent 事件带 `source`**：凡顶层有 `source` 的事件属于子任务，路由进子面板；其 `AGENT_END` **不能**关闭主回复。仅无 `source` 的主 `AGENT_END`/`error`/`permission_ask` 才是主 turn 终态。
3. **两条摘要帧是服务端合成**：`tool_call_summary`/`tool_result_preview` 经 EventBus 落库，续传/回放同样可拿到；HITL 恢复段会兜底补发 `tool_call_summary`（文案「执行 {工具名}」）。按 `toolCallId` 认领即可，前端零解析成本。

---

## 6. 状态机与错误码

### 6.1 `/status.state` 六态

| state | 含义 | 前端动作 |
|-------|------|----------|
| `working` | 有活跃租约或有排队 turn | `/subscribe?afterSeq=latest_event_seq&replyId=reply_id` |
| `waiting_confirm` | HITL 挂起 | 用 `pending_confirm` 重建确认卡 |
| `completed` | turn 终态（AGENT_END/error/cancelled） | `/subscribe` 回放至 `done`，或读 `/history` |
| `interrupted` | 有事件无租约（副本崩溃/被抢占） | 展示中断态，允许重发 |
| `idle` | 无事件无租约 | 空白输入态 |
| `failed` | 排队超时/建立失败（`error` 给原因） | 展示失败，不订阅 |

`working` 且 `reply_id=""`（新 turn 尚无事件）时：**不要带 `replyId` 过滤**，按 `latest_event_seq` 续传，否则一直过滤到旧 turn。

### 6.2 HTTP 错误码

| 码 | 场景 |
|----|------|
| 400 | 请求参数非法 |
| 403 | MCP 工具需确认（`needsConfirm:true`） |
| 404 | 资源不存在 / 会话归属不符 / `confirm_context_not_found` |
| 409 | `confirm_already_consumed` / `protocol_mismatch` / `AGENT_TURN_STOP` 的 HITL 挂起 |
| 413 | 上传超限 / 上下文预算超限 |
| 415 / 429 | 文件 MIME 不支持 / 待消费文件数超限 |
| 500 | 服务端内部错误 |
| 503 | 事件存储不可用（`event_store_unavailable`）或关闭能力 |

### 6.3 SSE `error` 帧常见值

`turn_in_progress`（排队 120s 超时）、`turn_pending_confirm`（必须先确认再发新消息）、`confirm_context_not_found`、`confirm_already_consumed`、`unknown_model`/`model_disabled`、`protocol_mismatch`（AG-UI 侧为 RUN_ERROR）。

**4xx 不重试**：断连退避仅针对网络错误与 5xx；收到 401/403/404/409 应立即停止并提示用户。

---

## 7. TypeScript 客户端模板

> 可拼成单个 `agent-client.ts`。依赖浏览器原生 `fetch`/`ReadableStream`，无第三方库。

### 7.1 通用 SSE 读取器（采集 `lastSeq`）

```ts
export interface SseFrame {
  seq?: number;
  data: Record<string, any>;
}

export class SseError extends Error {
  constructor(public status: number, message: string) { super(message); }
}

export async function consumeSse(
  url: string,
  init: RequestInit,
  onFrame: (frame: SseFrame) => void,
  signal?: AbortSignal,
): Promise<void> {
  const res = await fetch(url, {
    ...init,
    headers: { Accept: "text/event-stream", ...(init.headers || {}) },
    signal,
  });
  if (!res.ok || !res.body) {
    throw new SseError(res.status, `SSE HTTP ${res.status}: ${await res.text()}`);
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder("utf-8");
  let buffer = "";
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });

    let sep: number;
    while ((sep = buffer.indexOf("\n\n")) !== -1) {
      const block = buffer.slice(0, sep);
      buffer = buffer.slice(sep + 2);

      let seq: number | undefined;
      const dataLines: string[] = [];
      for (const line of block.split("\n")) {
        if (line.startsWith(":")) continue;            // :hb / :connected
        if (line.startsWith("id:")) {
          const n = Number(line.slice(3).trim());
          if (!Number.isNaN(n)) seq = n;                // 续传游标唯一来源
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trimStart());
        }
      }
      if (dataLines.length) {
        onFrame({ seq, data: JSON.parse(dataLines.join("\n")) });
      }
    }
  }
}
```

### 7.2 客户端类

```ts
export interface AgentClientOptions {
  base: string;                  // 如 https://gateway/agent/demo
  headers?: Record<string, string>; // 如 { Authorization: "Bearer ak-..." }
  userId: string;
}

export class AgentClient {
  readonly base: string;
  readonly userId: string;
  private headers: Record<string, string>;
  lastSeq = 0;

  constructor(opts: AgentClientOptions) {
    this.base = opts.base.replace(/\/+$/, "");
    this.userId = opts.userId;
    this.headers = {
      "Content-Type": "application/json",
      "X-User-Id": this.userId,
      ...(opts.headers || {}),
    };
  }

  private url(path: string): string {
    return `${this.base}${path.startsWith("/") ? "" : "/"}${path}`;
  }

  private onFrame = (f: SseFrame): void => {
    if (f.seq !== undefined) this.lastSeq = f.seq; // 每帧更新，断连可靠续传
    this.render(f.data);
  };

  render(_data: Record<string, any>): void {
    // 由业务层实现：按 type 分派，按 blockId/toolCallId 累加
  }

  async chat(body: {
    message?: string;
    sessionId?: string;
    fileIds?: string[];
    model?: string;
    skills?: string[];
    tools?: string[];
    systemPrompt?: string;
    outputSchema?: Record<string, any>;
    presetTurn?: { question: string; answer: string };
  }, signal?: AbortSignal): Promise<void> {
    await consumeSse(
      this.url("/threads/chat"),
      { method: "POST", headers: this.headers, body: JSON.stringify(body), signal },
      this.onFrame,
      signal,
    );
  }

  async confirm(sessionId: string, results: Array<{
    tool_call_id: string; confirmed: boolean; accept_rule?: boolean;
  }>, stream = true): Promise<void> {
    const path = `/threads/${encodeURIComponent(sessionId)}/${stream ? "confirm-stream" : "confirm"}`;
    if (!stream) {
      await fetch(this.url(path), {
        method: "POST", headers: this.headers, body: JSON.stringify({ results }),
      });
      return;
    }
    await consumeSse(this.url(path),
      { method: "POST", headers: this.headers, body: JSON.stringify({ results }) }, this.onFrame);
  }

  async status(sessionId: string): Promise<StatusResponse> {
    const res = await fetch(this.url(`/threads/${encodeURIComponent(sessionId)}/status`),
      { headers: this.headers });
    if (!res.ok) throw new Error(`status HTTP ${res.status}`);
    return res.json();
  }

  async subscribe(sessionId: string, replyId?: string, signal?: AbortSignal): Promise<void> {
    const q = new URLSearchParams({ afterSeq: String(this.lastSeq) });
    if (replyId) q.set("replyId", replyId);
    await consumeSse(
      this.url(`/threads/${encodeURIComponent(sessionId)}/subscribe?${q}`),
      { headers: { ...this.headers, Accept: "text/event-stream" }, signal },
      this.onFrame, signal,
    );
  }

  async stop(sessionId: string): Promise<number> {
    const res = await fetch(this.url(`/threads/${encodeURIComponent(sessionId)}/stop`), {
      method: "POST", headers: this.headers,
    });
    return res.status; // 202 已受理 / 404 无运行 turn / 409 HITL 或尚无事件 / 503 关闭
  }
}

export interface StatusResponse {
  session_id: string;
  state: "working" | "completed" | "waiting_confirm" | "idle" | "interrupted" | "failed";
  latest_event_seq: number;
  reply_id: string;
  pending_confirm: any;
  error: string;
}
```

### 7.3 页面刷新 / 断线恢复

```ts
export async function resume(client: AgentClient, sessionId: string): Promise<void> {
  const s = await client.status(sessionId);
  switch (s.state) {
    case "working":
      await client.subscribe(sessionId, s.reply_id || undefined);
      break; // reply_id 为空时不带过滤，按 lastSeq 续传
    case "waiting_confirm":
      // 拉 /history，用 pendingConfirm.tools 重建确认卡
      break;
    case "completed":
      await client.subscribe(sessionId); // 回放至 done 帧后自动关闭
      break;
    case "interrupted":
    case "failed":
    case "idle":
      break; // 展示对应状态，不订阅
  }
}
```

> `status` 返回 503 `event_store_unavailable` 时：**保留本地 `lastSeq`，不要重置为 0**，否则触发整场重放。

### 7.4 文件上传与下载链接

```ts
export async function uploadFile(
  base: string, userId: string, file: File, sessionId?: string,
): Promise<{ file_id: string; file_name: string; mime_type: string; size: number }> {
  const form = new FormData();
  form.append("file", file);
  form.append("userId", userId);
  if (sessionId) form.append("sessionId", sessionId);
  const res = await fetch(`${base.replace(/\/+$/, "")}/files/upload`, {
    method: "POST",
    headers: { "X-User-Id": userId }, // 不要手设 Content-Type，浏览器自动带 boundary
    body: form,
  });
  if (!res.ok) throw new Error(`upload HTTP ${res.status}`);
  return res.json();
}

export function resolveDownloadUrl(base: string, downloadUrl: string): string {
  if (/^https?:\/\//i.test(downloadUrl)) return downloadUrl;
  const b = base.replace(/\/+$/, "");
  try {
    const basePath = new URL(b, window.location.origin).pathname.replace(/\/+$/, "");
    if (basePath && downloadUrl.startsWith(basePath + "/")) {
      return new URL(downloadUrl, b).toString(); // 已带前缀，域名根直接用
    }
  } catch { /* base 非完整 URL，走下方拼接 */ }
  return `${b}${downloadUrl.startsWith("/") ? "" : "/"}${downloadUrl}`;
}
```

预览在下载 URL 后追加 `?inline=1`。

### 7.5 AG-UI 最小客户端

```ts
export async function aguiRun(
  base: string, threadId: string, userId: string, text: string,
  onFrame: (f: SseFrame) => void,
  resume?: Array<{ interruptId: string; status: "resolved"; payload: {
    approved: boolean; acceptRule?: boolean;
  } }>,
): Promise<void> {
  const body: Record<string, any> = {
    threadId,
    messages: [{ role: "user", content: text }],
    forwardedProps: { model: "system" },
  };
  if (resume) body.resume = resume;
  await consumeSse(
    `${base.replace(/\/+$/, "")}/agui/runs`,
    { method: "POST", headers: {
      "Content-Type": "application/json", "X-User-Id": userId, Accept: "text/event-stream",
    }, body: JSON.stringify(body) },
    onFrame,
  );
}
```

AG-UI 事件映射：`AGENT_START→RUN_STARTED`、`TEXT_BLOCK_*→TEXT_MESSAGE_*`、`THINKING_BLOCK_*→REASONING_MESSAGE_*`、`TOOL_CALL_*→TOOL_CALL_*`、`TOOL_RESULT_*→TOOL_CALL_RESULT`；平台增强事件（token_usage、file_ready、tool_call_summary 等）走 `CUSTOM(name, value)`。

**HITL resume**：收到 `RUN_FINISHED(outcome="interrupt")` 后，从 `interruptId`（形如 `{runId}:{toolCallId}`）构造 `resume[]` 再次请求 `/agui/runs`。agui 会话**不可**向 `/threads/{sid}/confirm-stream` 提交（409）。续传用 `GET /agui/threads/{threadId}/events?afterSeq=&runId=`。

---

## 8. 上线前核对清单（速查版）

- [ ] API Key 仅在 BFF/服务端持有，未打包进浏览器产物。
- [ ] 同一会话全端点 `X-User-Id` 一致；网关鉴权开启时不伪造身份头。
- [ ] SSE 用 `fetch` + `ReadableStream`；每帧从 `id:` 更新 `lastSeq`，刷新走 `/status` + `/subscribe`。
- [ ] 仅在无 `source` 的主 `AGENT_END`/`error`/`permission_ask` 到达时结束加载态。
- [ ] `TOOL_RESULT_END.state` 按五值处理，无 `COMPLETE`；工具标题用 `tool_call_summary` 替换。
- [ ] 点停止调用 `POST /threads/{sid}/stop`，而非仅 `AbortController.abort()`。
- [ ] 下载链接用统一 `resolveDownloadUrl`，router/host 双模式均可预览。
- [ ] 前端若自建 Nginx/BFF 代理：`proxy_buffering off`、`proxy_read_timeout 3600s`、`Cache-Control: no-cache`。
- [ ] 4xx 不触发重连；503 保留游标不归零。
