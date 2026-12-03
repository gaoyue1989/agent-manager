# CopilotKit + AG-UI 全功能接入示例（Phase 1 + Phase 2 + Phase 3）

本示例完整演示如何基于 `@copilotkit/react-core/v2` 对接 `agent-framework` 的全量 AG-UI 能力，覆盖基础对话与平台控制参数（Phase 1）、MCP Apps 卡片与本地子 Agent（Phase 2）、以及跨 Agent 远程调用隔离与远程 HITL 审批（Phase 3）。

## 快速启动

```bash
cd demo/copilotkit-agui-full
npm install

# 连接本地 agent-framework（需 AGENT_AGUI_ENABLED=true）
npm run dev

# 连接集群服务
VITE_AGENT_PROXY_TARGET=http://<PLATFORM_HOST>:<PORT>/agent/<short-name> npm run dev
```

打开 `http://localhost:5174`。

---

## 按模块接入代码示例

### 1. Phase 1 · 扩展 `HttpAgent` 透传模型 / 附件 / Skills / Tools（`src/agui-transport.ts`）

通过重写 `HttpAgent.run` 与 `clone`，把平台级参数放进标准 AG-UI `forwardedProps`（身份仍严格走 `X-User-Id` 请求头）：

```ts
export class PlatformAguiAgent extends HttpAgent {
  private readonly getOptions: () => RunOptions;

  constructor(config: { url: string; threadId: string; headers?: Record<string, string>; getOptions: () => RunOptions }) {
    super({ url: config.url, threadId: config.threadId, headers: config.headers });
    this.getOptions = config.getOptions;
  }

  override run(input: Parameters<HttpAgent["run"]>[0]) {
    const opts = this.getOptions();
    const extra: Record<string, unknown> = {};
    if (opts.model && opts.model !== "system") extra.model = opts.model;
    if (opts.fileIds?.length) extra.fileIds = opts.fileIds;
    if (opts.skills) extra.skills = opts.skills;
    if (opts.tools) extra.tools = opts.tools;
    return super.run({ ...input, forwardedProps: { ...(input.forwardedProps as Record<string, unknown>), ...extra } });
  }
}
```

### 2. Phase 1 · 历史消息回填与 `afterSeq` 断联续传

- **历史回填**：在 `useAgent` 挂载后请求 `GET /threads/{threadId}/history` 并调用 `agent.setMessages(msgs)`。
- **断联续传**：调用 `GET /agui/threads/{threadId}/events?afterSeq={seq}` 补齐断连期间落库的 AG-UI 帧。

### 3. Phase 1 + Phase 2 · 工具总结与 MCP Apps 卡片（`src/components/ToolAndMcpRenderer.tsx` + `McpAppCard.tsx`）

后端 `AguiRunController` 在工具调用时同步下发 `CUSTOM:tool_call_summary`、`CUSTOM:tool_result_preview` 以及（命中 UI 元数据时）`CUSTOM:mcp_app_ui`。前端通过 `useRenderTool({ name: "*", group: true })` 统一渲染：

```tsx
useRenderTool(
  {
    name: "*",
    group: true,
    render: ({ name, toolCallId, parameters, status, result }) => {
      const meta = summaries[toolCallId];
      const appMeta = mcpApps[toolCallId];
      return (
        <div className="tool-summary-card">
          <div>{status === "complete" ? "✓" : "⋯"} {meta?.summary || name}</div>
          {meta?.preview && <div>{meta.preview}</div>}
          {appMeta && <McpAppCard base={base} userId={userId} threadId={threadId} meta={appMeta} toolInput={parameters} toolResult={result} />}
        </div>
      );
    },
  },
  [summaries, mcpApps]
);
```

`McpAppCard` 自动拉取 `GET /mcp/{server}/resources/ui?uri=...`，在 `sandbox="allow-scripts"` 的 iframe 中完成 `ui/initialize` → `ui/notifications/initialized` 握手，并把卡片内 `tools/call` 代理到 `POST /mcp/{server}/tools/{tool}`、`ui/update-model-context` 代理到 `POST /mcp/ui-context`。

### 4. Phase 1 + Phase 3 · 本地与跨服务远程 HITL 审批（`src/components/HitlApprovalBridge.tsx`）

`useInterrupt` 统一承接 `RUN_FINISHED.outcome.interrupts`：
- 本地审批：`resolve({ approved: true })` 或 `resolve({ approved: true, acceptRule: true })`；
- 远程子 Agent 审批：`interruptId` 为 `task:{taskId}:{toolCallId}` 或携带 `confirmKey`，后端 `AguiRunController` 自动路由至 `RemoteConfirmBridge.routeDecision`，回传 `CUSTOM:confirm_routed` + `RUN_FINISHED`。

### 5. Phase 2 + Phase 3 · 本地子 Agent 与远程 Agent 调用隔离（`src/components/SubagentAndRemotePanel.tsx`）

- **本地子 Agent**：`useAgent` 的 `onCustomEvent` 订阅 `CUSTOM:subagent.*` 与 `CUSTOM:subagent_exposed`，展示子 Agent 嵌套执行过程。
- **远程 Agent 调用**：后端已对 `isRemoteForwarded(event)` 封装为 `CUSTOM:remote_agent_event`（含 `source` 与原始事件），避免混入主对话气泡；前端按 `source` 分组展示在右侧多 Agent 面板。
