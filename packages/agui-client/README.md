# `@oaf/agui-client`

Agent Manager 平台的轻量级标准 AG-UI 协议客户端适配器，基于官方 `@ag-ui/client` `HttpAgent` 封装，补齐平台扩展参数透传、断联续传、协作式停止、HITL 恢复与文件上传能力。

## 功能概览

- `PlatformAguiAgent`：继承 `@ag-ui/client` `HttpAgent`，重写 `run()` 与 `clone()`，支持通过 `forwardedProps` 透传 `model`、`fileIds`、`skills`、`tools`、`systemPrompt`，并支持自定义请求头（`X-User-Id`、`Authorization` 等）。
- `replayAguiEvents`：对接 `GET /agui/threads/{threadId}/events?afterSeq=` 断联续传并解析 SSE 帧与 `id:` 游标。
- `stopAguiTurn`：对接 `POST /threads/{threadId}/stop` 发起单轮协作式停止。
- `buildHitlResumePayload`：组装标准 `resume[]` 载荷，支持 `approved`、`editedArgs`、`reason`、`acceptRule`。
- `uploadAguiFile`：对接 `POST /files/upload` 上传附件并返回 `file_id`。
- `AGUI_CUSTOM_EVENT_NAMES`：平台扩展 `CUSTOM` 事件名常量（`token_usage`、`tool_call_summary`、`tool_result_preview`、`file_ready`、`mcp_app_ui`、`remote_agent_event`、`platform.control`、`subagent_exposed`、`confirm_routed`）及对应 TypeScript 类型定义。

## 快速开始

```ts
import {
  PlatformAguiAgent,
  AGUI_CUSTOM_EVENT_NAMES,
  buildHitlResumePayload,
  replayAguiEvents,
  stopAguiTurn,
  uploadAguiFile,
} from "@oaf/agui-client";

const agentBase = "https://your-gateway/agent/my-agent";

const agent = new PlatformAguiAgent({
  url: `${agentBase}/agui/runs`,
  threadId: "agui-thread-001",
  headers: {
    "X-User-Id": "u-1001",
    Authorization: "Bearer ak-...",
  },
  getOptions: () => ({
    model: "system",
    systemPrompt: "请使用简洁中文回答。",
  }),
});
```

### 断联续传与单轮停止

```ts
const frames = await replayAguiEvents(agentBase, "agui-thread-001", {
  afterSeq: 12,
  userId: "u-1001",
  onFrame: (frame) => {
    if (frame.data.type === "CUSTOM" && frame.data.name === AGUI_CUSTOM_EVENT_NAMES.FILE_READY) {
      console.log("file ready:", frame.data.value);
    }
  },
});

await stopAguiTurn(agentBase, "agui-thread-001", { userId: "u-1001" });
```

### HITL 恢复与文件上传

```ts
const resume = buildHitlResumePayload({
  interruptId: "run-1:tool-call-1",
  approved: true,
  acceptRule: true,
});

const uploaded = await uploadAguiFile(agentBase, file, {
  userId: "u-1001",
  sessionId: "agui-thread-001",
});
```

## 构建与测试

```bash
npm install
npm run build
npm test
```
