import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { CopilotChat, CopilotKitProvider, useAgent } from "@copilotkit/react-core/v2";
import "@copilotkit/react-core/v2/styles.css";
import {
  fetchHistoryMessages,
  fetchModels,
  fetchThreads,
  PlatformAguiAgent,
  randomId,
  replayAguiEvents,
  stopTurn,
  uploadFile,
  type ModelOption,
  type RunOptions,
  type ThreadSummary,
} from "./agui-transport";
import { HitlApprovalBridge } from "./components/HitlApprovalBridge";
import type { McpAppMeta } from "./components/McpAppCard";
import {
  SubagentAndRemotePanel,
  type RemoteAgentTraceItem,
  type SubagentTraceItem,
} from "./components/SubagentAndRemotePanel";
import { ToolAndMcpRenderer, type ToolSummaryMeta } from "./components/ToolAndMcpRenderer";

interface EventLogEntry {
  id: string;
  ts: string;
  type: string;
  payload: unknown;
}

interface FileReadyItem {
  file_id: string;
  file_name: string;
  download_url: string;
}

function AgentStreamBridge({
  base,
  threadId,
  userId,
  onEvent,
  onToolSummary,
  onMcpApp,
  onFileReady,
  onSubagent,
  onRemoteAgent,
  onTokenUsage,
}: {
  base: string;
  threadId: string;
  userId: string;
  onEvent: (entry: EventLogEntry) => void;
  onToolSummary: (toolCallId: string, patch: ToolSummaryMeta) => void;
  onMcpApp: (meta: McpAppMeta) => void;
  onFileReady: (file: FileReadyItem) => void;
  onSubagent: (item: SubagentTraceItem) => void;
  onRemoteAgent: (item: RemoteAgentTraceItem) => void;
  onTokenUsage: (usage: { input?: number; output?: number; total?: number }) => void;
}) {
  const { agent } = useAgent({ agentId: "default" });

  useEffect(() => {
    if (!agent) return;
    fetchHistoryMessages(base, threadId, userId)
      .then((msgs) => {
        if (msgs.length > 0 && agent.messages.length === 0) {
          agent.setMessages(msgs);
        }
      })
      .catch(() => {});
  }, [agent, base, threadId, userId]);

  useEffect(() => {
    if (!agent) return;
    const now = () => new Date().toTimeString().slice(0, 8);
    const push = (type: string, payload: unknown) => {
      onEvent({ id: randomId("ev"), ts: now(), type, payload });
    };
    const sub = agent.subscribe({
      onRunStartedEvent: ({ event }) => push("RUN_STARTED", event),
      onTextMessageContentEvent: ({ event }) => push("TEXT_MESSAGE_CONTENT", { delta: event.delta }),
      onToolCallStartEvent: ({ event }) => push("TOOL_CALL_START", event),
      onToolCallResultEvent: ({ event }) => push("TOOL_CALL_RESULT", event),
      onRunFinishedEvent: ({ event }) => push("RUN_FINISHED", event),
      onRunErrorEvent: ({ event }) => push("RUN_ERROR", event),
      onCustomEvent: ({ event }) => {
        push(`CUSTOM:${event.name}`, event.value);
        const v = event.value && typeof event.value === "object" ? (event.value as Record<string, unknown>) : null;
        if (!v) return;
        if (event.name === "tool_call_summary" && v.toolCallId && typeof v.summary === "string") {
          onToolSummary(String(v.toolCallId), { summary: v.summary });
        } else if (event.name === "tool_result_preview" && v.toolCallId && typeof v.preview === "string") {
          onToolSummary(String(v.toolCallId), { preview: v.preview });
        } else if (event.name === "mcp_app_ui" && v.toolCallId && v.resourceUri && v.server) {
          onMcpApp({
            toolCallId: String(v.toolCallId),
            toolName: String(v.toolName ?? "mcp_app"),
            server: String(v.server),
            resourceUri: String(v.resourceUri),
          });
        } else if (event.name === "file_ready" && v.file_id) {
          onFileReady({
            file_id: String(v.file_id),
            file_name: String(v.file_name ?? "file"),
            download_url: String(v.download_url ?? `/files/${v.file_id}`),
          });
        } else if (event.name === "token_usage") {
          const d = (v.delta ?? v) as Record<string, unknown>;
          onTokenUsage({
            input: Number(d.inputTokens ?? 0),
            output: Number(d.outputTokens ?? 0),
            total: Number(d.totalTokens ?? 0),
          });
        } else if (event.name.startsWith("subagent.") || event.name === "subagent_exposed") {
          onSubagent({ id: randomId("sub"), ts: now(), name: event.name, payload: v });
        } else if (event.name === "remote_agent_event") {
          const inner = (v.event ?? {}) as Record<string, unknown>;
          onRemoteAgent({
            id: randomId("rem"),
            ts: now(),
            source: String(v.source ?? "remote"),
            eventType: String(inner.type ?? "EVENT"),
            payload: inner,
          });
        }
      },
    });
    return () => {
      sub.unsubscribe();
    };
  }, [agent, onEvent, onToolSummary, onMcpApp, onFileReady, onSubagent, onRemoteAgent, onTokenUsage]);

  return null;
}

export default function App() {
  const base = (import.meta.env.VITE_API_BASE || "").replace(/\/+$/, "");
  const [threadId, setThreadId] = useState<string>(() => randomId("full-demo"));
  const [userId, setUserId] = useState<string>("demo-user");
  const [model, setModel] = useState<string>("system");
  const [skillsInput, setSkillsInput] = useState<string>("");
  const [toolsInput, setToolsInput] = useState<string>("");
  const [attachments, setAttachments] = useState<Array<{ file_id: string; file_name: string }>>([]);
  const [readyFiles, setReadyFiles] = useState<FileReadyItem[]>([]);
  const [models, setModels] = useState<ModelOption[]>([]);
  const [threads, setThreads] = useState<ThreadSummary[]>([]);
  const [toolSummaries, setToolSummaries] = useState<Record<string, ToolSummaryMeta>>({});
  const [mcpApps, setMcpApps] = useState<Record<string, McpAppMeta>>({});
  const [subagentTraces, setSubagentTraces] = useState<SubagentTraceItem[]>([]);
  const [remoteTraces, setRemoteTraces] = useState<RemoteAgentTraceItem[]>([]);
  const [events, setEvents] = useState<EventLogEntry[]>([]);
  const [tokenUsage, setTokenUsage] = useState<{ input?: number; output?: number; total?: number }>({});
  const [tab, setTab] = useState<"multi" | "events">("multi");
  const [statusNote, setStatusNote] = useState<string>("");
  const fileRef = useRef<HTMLInputElement>(null);

  const optionsRef = useRef<RunOptions>({});
  useEffect(() => {
    const parseList = (raw: string): string[] | undefined => {
      const t = raw.trim();
      if (!t) return undefined;
      if (t === "[]") return [];
      return t.split(",").map((s) => s.trim()).filter(Boolean);
    };
    optionsRef.current = {
      model: model !== "system" ? model : undefined,
      fileIds: attachments.map((a) => a.file_id),
      skills: parseList(skillsInput),
      tools: parseList(toolsInput),
    };
  }, [model, attachments, skillsInput, toolsInput]);

  useEffect(() => {
    fetchModels(base, userId).then(setModels).catch(() => {});
    fetchThreads(base, userId).then(setThreads).catch(() => {});
  }, [base, userId]);

  const agent = useMemo(
    () =>
      new PlatformAguiAgent({
        url: `${base}/agui/runs`,
        threadId,
        headers: userId ? { "X-User-Id": userId } : {},
        getOptions: () => optionsRef.current,
      }),
    [base, threadId, userId]
  );

  const handleEvent = useCallback((entry: EventLogEntry) => {
    setEvents((prev) => [entry, ...prev].slice(0, 200));
  }, []);

  const handleToolSummary = useCallback((toolCallId: string, patch: ToolSummaryMeta) => {
    setToolSummaries((prev) => ({ ...prev, [toolCallId]: { ...prev[toolCallId], ...patch } }));
  }, []);

  const handleMcpApp = useCallback((meta: McpAppMeta) => {
    setMcpApps((prev) => ({ ...prev, [meta.toolCallId]: meta }));
  }, []);

  const handleFileReady = useCallback((file: FileReadyItem) => {
    setReadyFiles((prev) => (prev.some((x) => x.file_id === file.file_id) ? prev : [...prev, file]));
  }, []);

  const handleSubagent = useCallback((item: SubagentTraceItem) => {
    setSubagentTraces((prev) => [item, ...prev].slice(0, 100));
  }, []);

  const handleRemoteAgent = useCallback((item: RemoteAgentTraceItem) => {
    setRemoteTraces((prev) => [item, ...prev].slice(0, 100));
  }, []);

  const handleUpload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
      const res = await uploadFile(base, file, userId);
      setAttachments((prev) => [...prev, res]);
    } finally {
      e.target.value = "";
    }
  };

  const handleReplay = async () => {
    setStatusNote("回放中...");
    try {
      const frames = await replayAguiEvents(base, threadId, 0, userId);
      setStatusNote(`已回放 ${frames.length} 帧`);
    } catch (err) {
      setStatusNote(err instanceof Error ? err.message : String(err));
    }
  };

  const handleStop = async () => {
    const code = await stopTurn(base, threadId, userId);
    setStatusNote(`stop HTTP ${code}`);
  };

  const handleSwitchThread = (nextId: string) => {
    setThreadId(nextId);
    setToolSummaries({});
    setMcpApps({});
    setSubagentTraces([]);
    setRemoteTraces([]);
    setEvents([]);
    setReadyFiles([]);
    setTokenUsage({});
  };

  return (
    <div className="layout">
      <header className="topbar">
        <span className="brand">CopilotKit AG-UI Full Demo</span>
        <span className="badge">Phase 1 + 2 + 3</span>
        <select
          value={threadId}
          onChange={(e) => handleSwitchThread(e.target.value)}
          style={{ height: 28, fontSize: 12 }}
        >
          <option value={threadId}>{threadId}</option>
          {threads
            .filter((t) => t.session_id !== threadId)
            .map((t) => (
              <option key={t.session_id} value={t.session_id}>
                {t.title || t.session_id}
              </option>
            ))}
        </select>
        <button className="btn btn-ghost" onClick={() => handleSwitchThread(randomId("full-demo"))}>
          新会话
        </button>
        <input
          value={userId}
          onChange={(e) => setUserId(e.target.value)}
          placeholder="X-User-Id"
          style={{ width: 96, height: 28, fontSize: 12 }}
        />
        <select value={model} onChange={(e) => setModel(e.target.value)} style={{ height: 28, fontSize: 12 }}>
          <option value="system">system</option>
          {models.map((m) => (
            <option key={m.id} value={m.id}>
              {m.name || m.modelId || m.id}
            </option>
          ))}
        </select>
        <input
          value={skillsInput}
          onChange={(e) => setSkillsInput(e.target.value)}
          placeholder="skills: a,b"
          style={{ width: 90, height: 28, fontSize: 12 }}
        />
        <input
          value={toolsInput}
          onChange={(e) => setToolsInput(e.target.value)}
          placeholder="tools: a,b"
          style={{ width: 90, height: 28, fontSize: 12 }}
        />
        <input ref={fileRef} type="file" style={{ display: "none" }} onChange={handleUpload} />
        <button className="btn btn-ghost" onClick={() => fileRef.current?.click()}>
          上传附件
        </button>
        <button className="btn btn-ghost" onClick={handleReplay}>
          断联续传回放
        </button>
        <button className="btn btn-danger" onClick={handleStop}>
          停止
        </button>
        {statusNote && <span className="badge">{statusNote}</span>}
      </header>

      <main className="workspace">
        <section className="pane">
          <div className="pane-header">
            <span>对话主窗口（含工具总结 / MCP Apps 卡片 / HITL 审批）</span>
            {tokenUsage.total ? (
              <span className="badge">
                {tokenUsage.input ?? 0} in / {tokenUsage.output ?? 0} out
              </span>
            ) : null}
          </div>
          {(attachments.length > 0 || readyFiles.length > 0) && (
            <div className="file-strip">
              {attachments.map((a) => (
                <span key={a.file_id} className="chip">
                  {a.file_name}
                </span>
              ))}
              {readyFiles.map((f) => (
                <a key={f.file_id} href={`${base}${f.download_url}`} target="_blank" rel="noreferrer" className="chip">
                  下载 {f.file_name}
                </a>
              ))}
            </div>
          )}
          <div className="chat-wrap">
            <CopilotKitProvider key={`${base}:${threadId}:${userId}`} agents__unsafe_dev_only={{ default: agent }}>
              <ToolAndMcpRenderer
                base={base}
                userId={userId}
                threadId={threadId}
                summaries={toolSummaries}
                mcpApps={mcpApps}
              />
              <HitlApprovalBridge />
              <AgentStreamBridge
                base={base}
                threadId={threadId}
                userId={userId}
                onEvent={handleEvent}
                onToolSummary={handleToolSummary}
                onMcpApp={handleMcpApp}
                onFileReady={handleFileReady}
                onSubagent={handleSubagent}
                onRemoteAgent={handleRemoteAgent}
                onTokenUsage={setTokenUsage}
              />
              <CopilotChat
                agentId="default"
                threadId={threadId}
                labels={{ chatInputPlaceholder: "输入消息，验证 Phase 1 + Phase 2 + Phase 3 全功能..." }}
              />
            </CopilotKitProvider>
          </div>
        </section>

        <section className="pane">
          <div className="pane-header">
            <div className="tabs">
              <button className={`tab ${tab === "multi" ? "active" : ""}`} onClick={() => setTab("multi")}>
                子 Agent 与远程调用 ({subagentTraces.length + remoteTraces.length})
              </button>
              <button className={`tab ${tab === "events" ? "active" : ""}`} onClick={() => setTab("events")}>
                原始事件流 ({events.length})
              </button>
            </div>
          </div>
          <div className="pane-body">
            {tab === "multi" ? (
              <SubagentAndRemotePanel subagentTraces={subagentTraces} remoteTraces={remoteTraces} />
            ) : (
              events.map((ev) => (
                <div key={ev.id} className="event-row">
                  <div className="event-head">
                    <span className="event-type">{ev.type}</span>
                    <span>{ev.ts}</span>
                  </div>
                  <div className="event-payload">{JSON.stringify(ev.payload)}</div>
                </div>
              ))
            )}
          </div>
        </section>
      </main>
    </div>
  );
}
