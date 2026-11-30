export interface FeatureGuide {
  id: string;
  phase: "Phase 1" | "Phase 2" | "Phase 3";
  title: string;
  summary: string;
  contract: string;
  sourceFile: string;
  samplePrompt?: string;
  code: string;
}

export const FEATURE_GUIDES: FeatureGuide[] = [
  {
    id: "basic-chat",
    phase: "Phase 1",
    title: "极简流式对话",
    summary: "零手写 SSE 解析、零 Node Runtime，约 25 行代码直接对接 POST /agui/runs，开箱获得流式文本、推理折叠与 Markdown 渲染。",
    contract: "POST /agui/runs · RUN_STARTED → REASONING_MESSAGE_* → TEXT_MESSAGE_* → RUN_FINISHED",
    sourceFile: "demo/copilotkit-agui-minimal/src/App.tsx",
    samplePrompt: "请用一句话介绍你能帮我做什么，不要调用工具。",
    code: `import { CopilotChat, CopilotKitProvider, HttpAgent } from "@copilotkit/react-core/v2";
import "@copilotkit/react-core/v2/styles.css";

const agent = new HttpAgent({
  url: "/agui/runs",
  threadId,
  headers: { "X-User-Id": userId },
});

<CopilotKitProvider agents__unsafe_dev_only={{ default: agent }}>
  <CopilotChat agentId="default" threadId={threadId} />
</CopilotKitProvider>`,
  },
  {
    id: "forwarded-props",
    phase: "Phase 1",
    title: "模型 / 附件 / Skills / Tools 透传",
    summary: "继承 HttpAgent 重写 run() 与 clone()，通过 AG-UI 标准 forwardedProps 透传每轮模型、上传文件 fileIds 与技能/工具白名单（身份仍严格走 X-User-Id 请求头）。",
    contract: "POST /agui/runs · forwardedProps: { model, fileIds, skills, tools } · POST /files/upload",
    sourceFile: "demo/copilotkit-agui-full/src/agui-transport.ts",
    code: `export class PlatformAguiAgent extends HttpAgent {
  override run(input: Parameters<HttpAgent["run"]>[0]) {
    const opts = this.getOptions();
    const extra: Record<string, unknown> = {};
    if (opts.model && opts.model !== "system") extra.model = opts.model;
    if (opts.fileIds?.length) extra.fileIds = opts.fileIds;
    if (opts.skills) extra.skills = opts.skills;
    if (opts.tools) extra.tools = opts.tools;
    return super.run({
      ...input,
      forwardedProps: { ...(input.forwardedProps as Record<string, unknown>), ...extra },
    });
  }
}`,
  },
  {
    id: "history-replay",
    phase: "Phase 1",
    title: "历史回填与断联续传",
    summary: "切换会话时拉取 GET /threads/{id}/history 并调用 agent.setMessages() 恢复上下文；页面刷新或网络中断后经 GET /agui/threads/{id}/events?afterSeq= 补齐错过事件。",
    contract: "GET /threads/{id}/history · GET /agui/threads/{id}/events?afterSeq=N · POST /threads/{id}/stop",
    sourceFile: "demo/copilotkit-agui-full/src/agui-transport.ts",
    code: `const { agent } = useAgent({ agentId: "default" });

useEffect(() => {
  if (!agent) return;
  fetchHistoryMessages(base, threadId, userId).then((msgs) => {
    if (msgs.length > 0 && agent.messages.length === 0) {
      agent.setMessages(msgs);
    }
  });
}, [agent, base, threadId, userId]);

const frames = await replayAguiEvents(base, threadId, lastSeq, userId);`,
  },
  {
    id: "tool-summary",
    phase: "Phase 1",
    title: "工具总结与输出预览",
    summary: "通过 useAgent 监听 CUSTOM:tool_call_summary 与 CUSTOM:tool_result_preview 按 toolCallId 缓存，再由 useRenderTool({ name: '*', group: true }) 在气泡内渲染可读工具步骤。",
    contract: "CUSTOM(tool_call_summary) · CUSTOM(tool_result_preview) · TOOL_CALL_*",
    sourceFile: "demo/copilotkit-agui-full/src/components/ToolAndMcpRenderer.tsx",
    samplePrompt: "请调用 glob_files 工具列出当前工作区文件，并一句话总结。",
    code: `useRenderTool(
  {
    name: "*",
    group: true,
    render: ({ name, toolCallId, parameters, status, result }) => {
      const meta = summaries[toolCallId];
      return (
        <div className="tool-summary-card">
          <div>{status === "complete" ? "✓" : "⋯"} {meta?.summary || name}</div>
          {meta?.preview && <div>{meta.preview}</div>}
        </div>
      );
    },
  },
  [summaries]
);`,
  },
  {
    id: "hitl-approval",
    phase: "Phase 1",
    title: "HITL 人工审批（含记住规则）",
    summary: "后端挂起时在 RUN_FINISHED.outcome.interrupts 下发审批项；前端使用 useInterrupt 渲染确认卡，点击批准/拒绝自动组装 resume[] 恢复执行，并支持平台扩展字段 acceptRule。",
    contract: "RUN_FINISHED(outcome.interrupts[]) → POST /agui/runs { resume: [{ interruptId, status, payload }] }",
    sourceFile: "demo/copilotkit-agui-full/src/components/HitlApprovalBridge.tsx",
    code: `useInterrupt({
  render: ({ interrupts, resolve, cancel }) => (
    <div className="interrupt-box">
      {interrupts.map((item) => (
        <div key={item.id}>
          <span>{item.message}</span>
          <button onClick={() => resolve({ approved: true }, item.id)}>批准</button>
          <button onClick={() => resolve({ approved: true, acceptRule: true }, item.id)}>批准并记住规则</button>
          <button onClick={() => cancel(item.id)}>拒绝</button>
        </div>
      ))}
    </div>
  ),
});`,
  },
  {
    id: "mcp-apps",
    phase: "Phase 2",
    title: "MCP Apps 沙箱交互卡片",
    summary: "工具携带 UI 元数据时后端下发 CUSTOM:mcp_app_ui；前端在 useRenderTool 中挂载 McpAppCard，从 /mcp/{server}/resources/ui 拉取 HTML 并在 sandbox='allow-scripts' iframe 中完成 JSON-RPC 握手。",
    contract: "CUSTOM(mcp_app_ui) · GET /mcp/{server}/resources/ui · POST /mcp/{server}/tools/{tool} · POST /mcp/ui-context",
    sourceFile: "demo/copilotkit-agui-full/src/components/McpAppCard.tsx",
    code: `if (event.name === "mcp_app_ui" && v.toolCallId && v.resourceUri) {
  onMcpApp({
    toolCallId: String(v.toolCallId),
    toolName: String(v.toolName),
    server: String(v.server),
    resourceUri: String(v.resourceUri),
  });
}

{appMeta && (
  <McpAppCard
    base={base}
    userId={userId}
    threadId={threadId}
    meta={appMeta}
    toolInput={parameters}
    toolResult={result}
  />
)}`,
  },
  {
    id: "local-subagent",
    phase: "Phase 2",
    title: "本地子 Agent 执行轨迹",
    summary: "后端 AguiEventCodec 默认将本地子 Agent 事件映射为 CUSTOM:subagent.*，并补发 CUSTOM:subagent_exposed 收口帧；前端按事件流归集至右侧多 Agent 面板展示。",
    contract: "CUSTOM(subagent.*) · CUSTOM(subagent_exposed) · AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE",
    sourceFile: "demo/copilotkit-agui-full/src/components/SubagentAndRemotePanel.tsx",
    code: `onCustomEvent: ({ event }) => {
  if (event.name.startsWith("subagent.") || event.name === "subagent_exposed") {
    onSubagent({
      id: randomId("sub"),
      ts: now(),
      name: event.name,
      payload: event.value,
    });
  }
}`,
  },
  {
    id: "remote-agent",
    phase: "Phase 3",
    title: "远程 Agent 隔离与跨服务 HITL",
    summary: "后端对 isRemoteForwarded(event) 封装为 CUSTOM:remote_agent_event（带 source），避免污染主气泡；远程子 Agent 挂起审批通过 task:{taskId}:{toolCallId} 经 RemoteConfirmBridge 路由恢复。",
    contract: "CUSTOM(remote_agent_event{source, event}) · resume(task:{taskId}:{toolCallId}) → CUSTOM(confirm_routed)",
    sourceFile: "agent-framework/.../AguiRunController.java + HitlApprovalBridge.tsx",
    code: `onCustomEvent: ({ event }) => {
  if (event.name === "remote_agent_event") {
    const v = event.value as { source?: string; event?: Record<string, unknown> };
    onRemoteAgent({
      id: randomId("rem"),
      ts: now(),
      source: String(v.source ?? "remote"),
      eventType: String(v.event?.type ?? "EVENT"),
      payload: v.event,
    });
  }
}`,
  },
];
