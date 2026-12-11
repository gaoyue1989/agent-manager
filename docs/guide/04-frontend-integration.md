# 04 · 前端从 0 对接指南（Durable SSE & AG-UI）

本文面向业务前端与客户端开发团队，提供从 0 接入 Agent Manager 业务运行时的完整协议说明、状态机设计与可直接复用的 TypeScript 代码示例。

> 完整接口字段字典与底层数据表说明见 [agent-framework/docs/api-frontend-sse.md](../../agent-framework/docs/api-frontend-sse.md)。

---

## 1. 接入前准备：Endpoint、鉴权与用户隔离

### 1.1 获取 Agent Endpoint（`AGENT_BASE`）

在控制台进入 **Agent 详情 → 概览**，复制「对外入口」地址（注意去掉末尾多余斜杠以便拼接路径）：

- **router 子路径模式（默认）**：`https://{gateway-host}/agent/{short}`
- **host 域名模式**：`https://{k8sName}{suffix}`

> 建议前端通过自身 BFF / 反向代理转发至业务运行时，避免将长期 API Key 暴露在浏览器端代码中。

### 1.2 鉴权方式与 `X-User-Id` 身份信任链

平台网关（`platform-router`）通过 `ROUTER_AUTH_MODE` 控制数据面鉴权（`off` / `report` / `enforce`）：

| 调用场景 | 推荐凭据 | `X-User-Id` 处理规则 |
|----------|----------|----------------------|
| **业务系统服务端 / BFF 代理调用（推荐）** | `Authorization: Bearer ak-...`（在 Agent 详情「调用凭证」签发） | 开启网关鉴权时，网关校验 API Key 并自动覆盖注入可信的 `X-User-Id`；若需在业务端区分终端 C 端用户，请与平台管理员确认透传策略 |
| **同源控制台 / 登录态浏览器直连** | JWT（`Authorization: Bearer <jwt>` 或 `oaf_session` Cookie） | 网关调用 `/api/v1/auth/introspect` 自动注入 `X-User-Id: u-{uid}` |
| **本地直连 / 内网免鉴权调试** | 无需 Token | 直接在请求头传 `X-User-Id: <业务用户ID>`（缺省回落 body `userId`，再缺省 `debug-user`） |

> **关键约束**：同一会话从创建、对话、历史查询、文件下载到 HITL 确认，**必须使用完全一致的 `X-User-Id`**，否则会被归属校验拦截返回 `404`。

---

## 2. 对接协议选型

| 对比项 | 方案 A：平台原生 Durable SSE（推荐） | 方案 B：标准 AG-UI 协议面 |
|--------|--------------------------------------|---------------------------|
| **开启状态** | 默认开启，零配置 | 需配置 `AGENT_AGUI_ENABLED=true`（默认关闭） |
| **核心端点** | `POST /threads/chat`、`GET /threads/{sid}/subscribe`、`POST /threads/{sid}/confirm-stream` | `POST /agui/runs`、`GET /agui/threads/{id}/events` |
| **适用场景** | 自研对话 UI，需完整利用 HITL、文件卡片、MCP Apps、阶段进度、结果直返、会话上下文、预置问答、浏览器接管等全部能力 | 已有 CopilotKit 或标准 AG-UI 客户端，追求标准协议零适配 |

以下 §3–§8 以**方案 A（原生 Durable SSE）**为主线展开，§9 单独说明**方案 B（AG-UI）**对接要点。

---

## 3. 核心对话：发起请求与解析 SSE 流

### 3.1 `POST /threads/chat` 请求参数

```json
{
  "message": "帮我分析这份销售报表",
  "sessionId": "可选：不传则服务端自动生成 UUID 并首发 session_created",
  "fileIds": ["可选：POST /files/upload 返回的文件 ID"],
  "model": "可选：托管模型 id，空串或 system 回落默认模型",
  "skills": ["可选：本轮可用技能白名单；缺省=全部，[]=禁用全部"],
  "tools": ["可选：本轮可用 MCP/自定义工具白名单；缺省=全部，[]=仅内置"],
  "outputSchema": { "type": "object", "properties": { "summary": { "type": "string" } } }
}
```

> **重要**：浏览器原生 `EventSource` 只支持 `GET`，无法发 `POST` 和自定义 Header，前端必须使用 **`fetch` + `ReadableStream`** 手动解析 SSE 帧。

### 3.2 通用 SSE 流读取器（TypeScript）

每一帧由空行 `\n\n` 分隔，包含可选的 `id:` 游标行和 `data:` JSON 行（`:hb` 为 20 秒心跳注释行，直接忽略）：

```ts
export interface SseFrame {
  seq?: number;
  data: Record<string, any>;
}

export async function consumeSseStream(
  url: string,
  init: RequestInit,
  onFrame: (frame: SseFrame) => void,
  signal?: AbortSignal
): Promise<void> {
  const res = await fetch(url, {
    ...init,
    headers: {
      Accept: "text/event-stream",
      ...(init.headers || {}),
    },
    signal,
  });
  if (!res.ok || !res.body) {
    throw new Error(`SSE HTTP ${res.status}: ${await res.text()}`);
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder("utf-8");
  let buffer = "";

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });

    let sepIdx: number;
    while ((sepIdx = buffer.indexOf("\n\n")) !== -1) {
      const rawBlock = buffer.slice(0, sepIdx);
      buffer = buffer.slice(sepIdx + 2);

      let seq: number | undefined;
      const dataLines: string[] = [];

      for (const line of rawBlock.split("\n")) {
        if (line.startsWith(":")) continue; // 心跳帧 :hb
        if (line.startsWith("id:")) {
          const parsed = Number(line.slice(3).trim());
          if (!Number.isNaN(parsed)) seq = parsed;
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trimStart());
        }
      }

      if (dataLines.length > 0) {
        const data = JSON.parse(dataLines.join("\n"));
        onFrame({ seq, data });
      }
    }
  }
}
```

---

## 4. SSE 事件词表与推荐渲染模型

### 4.1 必须处理的事件清单

| 事件 `type` | 含义与前端动作 |
|-------------|----------------|
| `session_created` | 新会话首帧，保存 `data.session_id` 到本地状态与 URL/localStorage |
| `AGENT_START` | 本轮开始，记录 `turnId`（或 `replyId`，供断连续传过滤）与 `created_at` |
| `THINKING_BLOCK_START` / `DELTA` / `END` | 思考过程流式增量，按 `blockId` 累加渲染可折叠思考块 |
| `TEXT_BLOCK_START` / `DELTA` / `END` | 正文流式增量，按 `blockId` 累加渲染 Markdown；若 `generateReason === "TOOL_RETURN_DIRECT"` 表示该轮为工具结果直返 |
| `stage_progress` | 阶段进度提示（`stageIndex`, `text`），渲染在步骤进度条 |
| `turn_progress_summary` | 本轮阶段总结（`summary`, `stageCount`） |
| `TOOL_CALL_START` / `DELTA` / `END` | 工具调用开始/参数/结束；若携带 `ui: { resourceUri, server }`，可挂载 MCP Apps 卡片；若携带 `directReturn: true` 表示直返工具 |
| `tool_call_summary` | 服务端已整理好的人可读工具标题（如「读取 report.csv」），直接替换工具行标题 |
| `TOOL_RESULT_START` / `TEXT_DELTA` / `END` | 工具执行结果；`TOOL_RESULT_END.state` 枚举为 `SUCCESS` / `ERROR` / `INTERRUPTED` / `DENIED` / `RUNNING`（**没有 `COMPLETE`**） |
| `tool_result_preview` | 服务端整理好的结果预览摘要，直接展示在工具行下方 |
| `file_ready` | 产物文件就绪，渲染下载卡片（见 §7 路径拼接规则） |
| `structured_output` | 请求携带 `outputSchema` 时下发的结构化结果帧（`data` 为符合 Schema 的 JSON 对象，位于 `AGENT_END` 之前） |
| `permission_ask` | **流将关闭**，保存 `tool_calls[]` 与 `reply_id`，渲染 HITL 确认卡片（见 §5） |
| `cancelled` | 单轮协作式停止生效（`reason: "user_stopped"`），排在 `AGENT_END` 之前 |
| `AGENT_END` | **流终态信号**（附 `usage` 与 `elapsed_ms`），结束加载态。*注意：带 `source` 字段的远程子 Agent 转发 `AGENT_END` 仅代表子任务结束，**不可**关闭主回复状态* |
| `waiting` | 同会话并发排队中（每 15s 一帧），展示「排队等待中…」 |
| `done` / `interrupted` | 仅 `/subscribe` 补发：分别表示已追至终态或执行副本崩溃 |
| `error` | 展示错误提示并结束当前轮 |

### 4.2 关键渲染细节（避坑指南）

1. **按到达顺序分段渲染**：一条助手回复可能包含「开场白 → 工具调用 → 思考 → 最终总结」。前端应维护有序 `blocks[]` 数组，按事件到达顺序追加段落（同类连续合并），不要强行把所有工具提到文本顶部。
2. **远程子 Agent 事件隔离**：任何事件若顶层携带 `source` 字段，说明来自远程委派的子 Agent，应路由至对应 `agent_spawn` 工具行的嵌套子面板，切勿混入主回复气泡或提前结束主 Turn。
3. **记录续传游标 `lastSeq`**：每收到带 `seq`（来自 SSE `id:` 行，而非 `data.id`）的帧，立即更新 `lastSeq = seq`，供断线重连使用。

---

## 5. HITL 人工确认交互流程

当收到 `permission_ask` 帧后，当前 SSE 连接自动结束，前端渲染批准/拒绝卡片并调用 `POST /threads/{sessionId}/confirm-stream` 恢复流：

```ts
await consumeSseStream(
  `${AGENT_BASE}/threads/${encodeURIComponent(sessionId)}/confirm-stream`,
  {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${API_KEY}`,
      "X-User-Id": userId,
    },
    body: JSON.stringify({
      results: toolCalls.map((tc) => ({
        tool_call_id: tc.tool_call_id,
        confirmed: userApproved, // true=批准, false=拒绝
        accept_rule: false,      // true=本会话记住放行规则（可选）
      })),
    }),
  },
  handleSseFrame
);
```

> 若页面在等待用户确认期间被刷新，重新拉取 `GET /threads/{sessionId}/history` 时，响应中的 `pendingConfirm` 字段会完整还原挂起的 `tool_calls[]`，前端直接重新渲染确认卡片即可。

---

## 6. 断线重连、页面刷新恢复与单轮停止

### 6.1 页面刷新或网络断开后的标准恢复流程

Durable SSE 保证后端执行不受前端断连影响。页面重新加载或网络闪断后，按以下 3 步恢复：

1. **先查状态**：`GET /threads/{sessionId}/status`
2. **按状态分支处理**：
   - `working`：使用返回的 `reply_id` 与本地记录的 `lastSeq`（刷新后可从 `0` 开始或先加载 `/history`），连接 `GET /threads/{sessionId}/subscribe?afterSeq=${lastSeq}&replyId=${replyId}` 无缝追赶实时流。
   - `waiting_confirm`：拉取 `GET /threads/{sessionId}/history`，根据 `pendingConfirm` 渲染 HITL 确认卡片。
   - `completed` / `idle` / `interrupted` / `failed`：直接拉取 `GET /threads/{sessionId}/history` 渲染最新消息（`failed` 时展示 `error` 提示）。
3. **HTTP 4xx 不重试**：断线重连退避仅针对网络错误或 `5xx`，收到 `401/403/404/409` 等客户端错误应立即停止重连并提示用户。

### 6.2 单轮协作式停止

用户点击「停止生成」按钮时，**不要只做前端 `AbortController.abort()`**（那只会断开连接，后端模型与工具仍会继续运行并扣费），应调用停止接口：

```ts
const res = await fetch(`${AGENT_BASE}/threads/${encodeURIComponent(sessionId)}/stop`, {
  method: "POST",
  headers: { Authorization: `Bearer ${API_KEY}`, "X-User-Id": userId },
});
// 202: 已受理，继续等 SSE 吐出 cancelled + AGENT_END 终态帧再关流
// 409: 若为刚发起尚无事件（retryable），短暂退避后可重试一次；若为 HITL 挂起则提示先处理确认卡
// 404: 当前已无运行中轮次
```

---

## 7. 文件上传与产物下载卡片

### 7.1 上传文件并在对话中引用

```ts
const form = new FormData();
form.append("file", file);
form.append("userId", userId);

const uploadRes = await fetch(`${AGENT_BASE}/files/upload`, {
  method: "POST",
  headers: { Authorization: `Bearer ${API_KEY}`, "X-User-Id": userId },
  body: form,
});
const { file_id } = await uploadRes.json();

// 随后在 POST /threads/chat 的 body 中传入 fileIds: [file_id]
```

### 7.2 解析产物下载链接（兼容 router 子路径与直连模式）

无论是实时 SSE 的 `file_ready` 帧，还是历史接口 `GET /threads/{sid}/history` 返回的 `files[]`，服务端都会根据 `X-Forwarded-Prefix` 返回适配路径。前端统一使用以下工具函数拼接最终下载 URL：

```ts
export function resolveFileDownloadUrl(agentBase: string, downloadUrl: string): string {
  if (/^https?:\/\//i.test(downloadUrl)) return downloadUrl;
  const normalizedBase = agentBase.replace(/\/+$/, "");
  if (!normalizedBase) return downloadUrl;
  // 若经 router 代理，downloadUrl 已带前缀（如 /agent/demo/files/xxx），直接从域名根使用
  try {
    const basePath = new URL(normalizedBase, window.location.origin).pathname.replace(/\/+$/, "");
    if (basePath && downloadUrl.startsWith(basePath + "/")) {
      return new URL(downloadUrl, normalizedBase).toString();
    }
  } catch {
    if (downloadUrl.startsWith(normalizedBase)) return downloadUrl;
  }
  return `${normalizedBase}${downloadUrl.startsWith("/") ? "" : "/"}${downloadUrl}`;
}
```

预览文件可在下载 URL 后追加 `?inline=1`。

---

## 8. 会话管理与进阶能力对接

### 8.1 会话列表与历史回放

- **会话列表**：`GET /threads`（返回按最近活跃排序的会话，含 `session_id`、`title`、`model`）。
- **历史回放**：`GET /threads/{sid}/history?includeArchived=true&limit=50&beforeId=...`
  - 返回 `messages[]`（新数据带按序排列的 `blocks[]`、`stages[]`、`turn_summary`、`generate_reason`；开启归档时含 `role: "compaction"` 压缩分隔条及 `hasMore`/`nextBeforeId` 分页游标）；
  - 顶层 `files[]`（按 `reply_id` 关联到对应消息渲染文件卡片，用户上传带 `origin: "upload"`）；
  - 顶层 `context[]`（已注入的会话参考资料，建议渲染在会话顶部可折叠卡片中，正文按纯文本渲染防外部资源泄露）；
  - 顶层 `pendingConfirm`（若有未处理的 HITL 确认项）。
- **重命名 / 切换会话模型**：`PATCH /threads/{sid}`，body `{ "title": "...", "model": "..." }`。
- **删除会话**：`DELETE /threads/{sid}`。

### 8.2 会话上下文注入与预置问答

- **注入参考资料（不调模型）**：
  ```ts
  await fetch(`${AGENT_BASE}/threads/${sid}/context`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: `Bearer ${API_KEY}`, "X-User-Id": userId },
    body: JSON.stringify({ key: "order-1001", title: "当前工单详情", content: "工单号 1001，状态：待发货..." }),
  });
  ```
- **写入预置一问一答轮次（不调模型）**：
  ```ts
  // 调用 POST /threads/chat，传入 presetTurn（与 message/fileIds 互斥）
  body: JSON.stringify({
    sessionId: sid,
    presetTurn: { question: "帮我查看今日待办", answer: "您今日有 2 项待处理审批..." },
  })
  ```

### 8.3 MCP Apps 卡片与浏览器人工接管

- **MCP Apps**：收到 `TOOL_CALL_START.ui` 后，通过 `GET /mcp/{server}/resources/ui?uri=...` 拉取 HTML，挂载到独立的 `<iframe sandbox="allow-scripts" srcdoc="...">`（**务必挂载在独立容器节点，避免被文本流 `innerHTML` 重绘冲掉**）；通过 `postMessage` 处理 `ui/initialize`、`tools/call`（代理到 `POST /mcp/{server}/tools/{tool}`）及 `ui/update-model-context`（提交至 `POST /mcp/ui-context`）。
- **浏览器人工接管**：轮询或按事件查询 `GET /threads/{sid}/browser`；点击接管调 `POST /threads/{sid}/browser/takeover`，随后调 `POST /threads/{sid}/browser/vnc-ticket` 换取一次性 ticket，使用 noVNC 连接 `wss://{host}{agentBasePath}/threads/{sid}/browser/vnc?ticket={ticket}`（握手带 Origin 校验：页面 Origin（`window.location.origin`）与服务端所见请求不同源（TLS 在入口终止、前端经改写 Host 的代理）时，须在 Agent 环境变量配置 `AGENT_BROWSER_ALLOWED_ORIGIN_PATTERNS=<页面 Origin>`（如 `https://console.example.com`；禁止 `*`），否则握手 403）；操作完毕后调用 `POST /threads/{sid}/browser/release` 消费 SSE 续跑流。

---

## 9. 方案 B：标准 AG-UI 协议对接

若前端采用 CopilotKit 或标准 AG-UI SDK，在 Agent 环境变量中开启 `AGENT_AGUI_ENABLED=true` 后可直接接入：

- **运行端点**：`POST {AGENT_BASE}/agui/runs`（SSE）
  - 请求体为标准 `RunAgentInput`：`{ threadId, runId?, messages[], resume[]?, forwardedProps?: { model?, fileIds?, skills?, tools? } }`（`threadId` 即平台 `sessionId`，服务端自动维护历史，仅提取最后一条 user 消息文本；`threadId` 留空 = 服务端新建会话，`RUN_STARTED` 回传 threadId）。`forwardedProps` 四键语义同原生面 §3.1：`model` 为托管模型 id、`fileIds` 为 `POST /files/upload` 返回值、`skills`/`tools` 为本轮白名单（缺省 = 全部、`[]` = 禁用）；顶层同名字段亦接受，同名时 `forwardedProps` 优先。服务端按首条 user 文本自动生成会话标题。
  - 产出标准 AG-UI 事件：`RUN_STARTED`、`TEXT_MESSAGE_*`、`REASONING_MESSAGE_*`、`TOOL_CALL_*`、`TOOL_CALL_RESULT`、`RUN_FINISHED`、`RUN_ERROR`；平台增强事件（`token_usage`、`tool_call_summary`、`tool_result_preview`、`file_ready`、`stage_progress`、`turn_progress_summary`、`subagent.*`）均通过 `CUSTOM` 事件对等透出。
  - 增强事件还包括：`mcp_app_ui`（MCP Apps 卡片元数据 `toolCallId`/`toolName`/`server`/`resourceUri`，渲染方式见 §8.3）、`remote_agent_event`（远程子 Agent 事件，载荷 `{source, event}`，须按 `source` 路由到子面板、**不可据此结束主 run**）、`platform.control`（`kind=cancelled`，本轮被停止时发出）、`subagent_exposed`（本地子 Agent 收口帧）；远程 HITL 恢复时另可能收到 `confirm_routed`。以上均为 `CUSTOM` 事件（`name` = 事件名，`value` = 载荷）。
- **HITL 恢复（与原生面双面互认）**：收到 `RUN_FINISHED(outcome="interrupt")` 后，再次请求 `POST /agui/runs` 并传 `resume: [{ interruptId, status: "resolved", payload: { approved: true } }]`。
- **断连续传**：`GET {AGENT_BASE}/agui/threads/{threadId}/events?afterSeq={seq}&runId={runId}`。
- **单轮停止**：AG-UI run 同样调 `POST {AGENT_BASE}/threads/{threadId}/stop`（运行中与排队中均生效，返回码语义同 §6.2）。终态判定分两种：**运行中**停止收到 `CUSTOM(platform.control){kind:"cancelled"}` 后紧跟 `RUN_FINISHED`，此时关流；**排队中**停止只收到 `CUSTOM(platform.control){kind:"cancelled"}` 即关流，**不再有 `RUN_FINISHED`**。
- **对接自测**：运行时自带 AG-UI 调试页 `{AGENT_BASE}/debug-agui/`（CopilotKit v2 真实客户端，含事件流 / 一键对等验证 P1–P8 / 多 Agent / 跨面检查页签），同样依赖 `AGENT_AGUI_ENABLED=true`，可在对接前验证 AG-UI 面与原生面（`/threads/chat`）的对等性。
- **可运行示例**：`demo/copilotkit-agui-minimal`（`src/App.tsx` 约 30 行，CopilotKit HttpAgent 最小接入）与 `demo/copilotkit-agui-full`（forwardedProps 透传、HITL、MCP Apps、子 Agent/远程 Agent 隔离、续传、停止的全特性示例，含分模块讲解 README）。

---

## 10. 上线前前端对接检查清单

- [ ] **鉴权安全**：生产环境 `ak-...` API Key 存放于后端/BFF 代理层，未硬编码在前端打包产物中。
- [ ] **身份一致**：同一会话的 `/chat`、`/subscribe`、`/status`、`/history`、`/confirm-stream`、`/stop`、`/files/*` 均携带一致的 `X-User-Id`。
- [ ] **游标续传**：已按 SSE `id:` 行保存 `lastSeq`，刷新页面能通过 `/status` + `/subscribe` 或 `/history` 完整还原状态（含 `pendingConfirm`）。
- [ ] **终态与远程事件**：仅在无 `source` 字段的主 `AGENT_END` / `error` / `permission_ask` 到达时结束加载态；`4xx` 响应不触发无限重连。
- [ ] **协作式停止**：点击停止时调用 `POST /threads/{sid}/stop` 而非仅断开浏览器连接。
- [ ] **文件链接兼容**：文件下载卡片使用统一的前缀兼容拼接函数，在 router 子路径和 host 域名模式下均可正常预览与下载。
- [ ] **代理缓冲关闭**：若前端前方还有自建 Nginx/BFF 代理，已配置 `proxy_buffering off`、`proxy_read_timeout 3600s` 及 `Cache-Control: no-cache`，防止 SSE 流被缓冲或中途断开。
