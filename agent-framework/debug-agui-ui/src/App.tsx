import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  CopilotChat,
  CopilotKitProvider,
  useAgent,
  useInterrupt,
  useRenderTool,
} from "@copilotkit/react-core/v2";
import "@copilotkit/react-core/v2/styles.css";
import {
  fetchJson,
  getBasePath,
  PlatformAguiAgent,
  randomId,
  stopTurn,
  streamAguiEvents,
  uploadFile,
  type RunOptions,
} from "./api";
import {
  PARITY_CASES,
  runParitySuite,
  type ParityCheckResult,
} from "./parity";

interface EventLogEntry {
  id: string;
  ts: string;
  type: string;
  payload: unknown;
}

interface FileAttachment {
  file_id: string;
  file_name: string;
  size: number;
}

interface FileReadyItem {
  file_id: string;
  file_name: string;
  download_url: string;
}

interface ModelOption {
  id: string;
  name?: string;
  modelId?: string;
}

interface ThreadSummary {
  session_id?: string;
  title?: string;
  updated_at?: string;
}

interface ToolSummaryMeta {
  summary?: string;
  preview?: string;
}

function ToolSummaryRenderer({
  summaries,
}: {
  summaries: Record<string, ToolSummaryMeta>;
}) {
  useRenderTool(
    {
      name: "*",
      group: true,
      render: ({ name, toolCallId, parameters, status, result }) => {
        const meta = toolCallId ? summaries[toolCallId] : undefined;
        const label = meta?.summary || name || "tool";
        const done = status === "complete";
        return (
          <div className="tool-summary-card" data-testid="agui-tool-summary">
            <div className="tool-summary-head">
              <span className={`tool-dot ${done ? "done" : "running"}`}>
                {done ? "✓" : "⋯"}
              </span>
              <span className="tool-summary-title">{label}</span>
              <span className="tool-summary-name">{name}</span>
            </div>
            {meta?.preview && (
              <div className="tool-summary-preview" data-testid="agui-tool-preview">
                {meta.preview}
              </div>
            )}
            {(parameters != null || result != null) && (
              <details className="tool-summary-details">
                <summary>参数与返回</summary>
                {parameters != null && (
                  <pre className="tool-summary-pre">
                    {typeof parameters === "string"
                      ? parameters
                      : JSON.stringify(parameters, null, 2)}
                  </pre>
                )}
                {result != null && (
                  <pre className="tool-summary-pre">
                    {typeof result === "string" ? result : JSON.stringify(result, null, 2)}
                  </pre>
                )}
              </details>
            )}
          </div>
        );
      },
    },
    [summaries]
  );
  return null;
}

function InterruptApprovalBridge() {
  useInterrupt({
    render: ({ interrupt, interrupts, resolve, cancel }) => {
      const list = interrupts && interrupts.length > 0 ? interrupts : interrupt ? [interrupt] : [];
      if (list.length === 0) return <></>;
      return (
        <div className="interrupt-box" data-testid="agui-interrupt-card">
          <div>
            <strong>HITL 审批请求 ({list.length})</strong>
          </div>
          {list.map((item) => {
            const meta = (item.metadata ?? {}) as Record<string, unknown>;
            const toolName = String(meta.toolName ?? item.reason ?? "tool");
            return (
              <div key={item.id} style={{ marginTop: 6 }}>
                <div>
                  <code>{toolName}</code> — {item.message ?? item.id}
                </div>
                {meta.toolInput != null && (
                  <pre className="event-payload">
                    {JSON.stringify(meta.toolInput, null, 2)}
                  </pre>
                )}
                <div className="interrupt-actions">
                  <button
                    className="btn"
                    onClick={() => resolve({ approved: true }, item.id)}
                  >
                    批准
                  </button>
                  <button
                    className="btn btn-ghost"
                    onClick={() => resolve({ approved: true, acceptRule: true }, item.id)}
                  >
                    批准并记住规则
                  </button>
                  <button
                    className="btn btn-danger"
                    onClick={() => cancel(item.id)}
                  >
                    拒绝
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      );
    },
  });
  return null;
}

function AgentEventBridge({
  onEvent,
  onFileReady,
  onTokenUsage,
  onToolSummary,
}: {
  onEvent: (entry: EventLogEntry) => void;
  onFileReady: (file: FileReadyItem) => void;
  onTokenUsage: (usage: { input?: number; output?: number; total?: number }) => void;
  onToolSummary: (toolCallId: string, patch: ToolSummaryMeta) => void;
}) {
  const { agent } = useAgent({ agentId: "default" });

  useEffect(() => {
    if (!agent) return;
    const push = (type: string, payload: unknown) => {
      onEvent({
        id: randomId("ev"),
        ts: new Date().toTimeString().slice(0, 8),
        type,
        payload,
      });
    };
    const sub = agent.subscribe({
      onRunStartedEvent: ({ event }) => push("RUN_STARTED", event),
      onTextMessageStartEvent: ({ event }) => push("TEXT_MESSAGE_START", event),
      onTextMessageContentEvent: ({ event }) => push("TEXT_MESSAGE_CONTENT", { delta: event.delta }),
      onTextMessageEndEvent: ({ event }) => push("TEXT_MESSAGE_END", event),
      onReasoningMessageStartEvent: ({ event }) => push("REASONING_MESSAGE_START", event),
      onReasoningMessageContentEvent: ({ event }) =>
        push("REASONING_MESSAGE_CONTENT", { delta: event.delta }),
      onReasoningMessageEndEvent: ({ event }) => push("REASONING_MESSAGE_END", event),
      onToolCallStartEvent: ({ event }) => push("TOOL_CALL_START", event),
      onToolCallArgsEvent: ({ event }) => push("TOOL_CALL_ARGS", { toolCallId: event.toolCallId, delta: event.delta }),
      onToolCallEndEvent: ({ event }) => push("TOOL_CALL_END", event),
      onToolCallResultEvent: ({ event }) => push("TOOL_CALL_RESULT", event),
      onCustomEvent: ({ event }) => {
        push(`CUSTOM:${event.name}`, event.value);
        if (event.name === "tool_call_summary" && event.value && typeof event.value === "object") {
          const v = event.value as Record<string, unknown>;
          if (v.toolCallId && typeof v.summary === "string") {
            onToolSummary(String(v.toolCallId), { summary: v.summary });
          }
        }
        if (event.name === "tool_result_preview" && event.value && typeof event.value === "object") {
          const v = event.value as Record<string, unknown>;
          if (v.toolCallId && typeof v.preview === "string") {
            onToolSummary(String(v.toolCallId), { preview: v.preview });
          }
        }
        if (event.name === "file_ready" && event.value && typeof event.value === "object") {
          const v = event.value as Record<string, unknown>;
          if (v.file_id) {
            onFileReady({
              file_id: String(v.file_id),
              file_name: String(v.file_name ?? "file"),
              download_url: String(v.download_url ?? `/files/${v.file_id}`),
            });
          }
        }
        if (event.name === "token_usage" && event.value && typeof event.value === "object") {
          const v = event.value as Record<string, unknown>;
          const d = (v.delta ?? v) as Record<string, unknown>;
          onTokenUsage({
            input: Number(d.inputTokens ?? 0),
            output: Number(d.outputTokens ?? 0),
            total: Number(d.totalTokens ?? 0),
          });
        }
      },
      onRawEvent: ({ event }) => push("RAW", event),
      onRunFinishedEvent: ({ event }) => push("RUN_FINISHED", event),
      onRunErrorEvent: ({ event }) => push("RUN_ERROR", event),
    });
    return () => {
      sub.unsubscribe();
    };
  }, [agent, onEvent, onFileReady, onTokenUsage, onToolSummary]);

  return null;
}

export default function App() {
  const base = useMemo(() => getBasePath(), []);
  const [threadId, setThreadId] = useState<string>(() => randomId("agui-ui"));
  const [userId, setUserId] = useState<string>("debug-user");
  const [model, setModel] = useState<string>("system");
  const [skillsInput, setSkillsInput] = useState<string>("");
  const [toolsInput, setToolsInput] = useState<string>("");
  const [attachments, setAttachments] = useState<FileAttachment[]>([]);
  const [readyFiles, setReadyFiles] = useState<FileReadyItem[]>([]);
  const [tokenUsage, setTokenUsage] = useState<{ input?: number; output?: number; total?: number }>({});
  const [toolSummaries, setToolSummaries] = useState<Record<string, ToolSummaryMeta>>({});
  const [models, setModels] = useState<ModelOption[]>([]);
  const [threads, setThreads] = useState<ThreadSummary[]>([]);
  const [events, setEvents] = useState<EventLogEntry[]>([]);
  const [tab, setTab] = useState<"events" | "parity" | "inspect">("events");
  const [parityPrompt, setParityPrompt] = useState<string>("请用一句话自我介绍，不要调用任何工具。");
  const [parityResults, setParityResults] = useState<ParityCheckResult[]>(() =>
    PARITY_CASES.map((c) => ({ id: c.id, name: c.name, status: "pending", detail: "" }))
  );
  const [parityRunning, setParityRunning] = useState<boolean>(false);
  const [inspectData, setInspectData] = useState<Record<string, unknown> | null>(null);
  const [stopMessage, setStopMessage] = useState<string>("");
  const fileInputRef = useRef<HTMLInputElement>(null);

  const optionsRef = useRef<RunOptions>({});
  useEffect(() => {
    const parseList = (raw: string): string[] | undefined => {
      const trimmed = raw.trim();
      if (!trimmed) return undefined;
      if (trimmed === "[]") return [];
      return trimmed
        .split(",")
        .map((s) => s.trim())
        .filter(Boolean);
    };
    optionsRef.current = {
      model: model !== "system" ? model : undefined,
      fileIds: attachments.map((a) => a.file_id),
      skills: parseList(skillsInput),
      tools: parseList(toolsInput),
    };
  }, [model, attachments, skillsInput, toolsInput]);

  const loadMetadata = useCallback(async () => {
    try {
      const m = await fetchJson<{ models?: ModelOption[] }>(`${base}/models`, userId);
      setModels(Array.isArray(m.models) ? m.models : []);
    } catch {
    }
    try {
      const t = await fetchJson<ThreadSummary[]>(`${base}/threads`, userId);
      setThreads(Array.isArray(t) ? t.slice(0, 20) : []);
    } catch {
    }
  }, [base, userId]);

  useEffect(() => {
    loadMetadata();
  }, [loadMetadata]);

  const agent = useMemo(() => {
    return new PlatformAguiAgent({
      url: `${base}/agui/runs`,
      threadId,
      headers: userId ? { "X-User-Id": userId } : {},
      getOptions: () => optionsRef.current,
    });
  }, [base, threadId, userId]);

  const handleEvent = useCallback((entry: EventLogEntry) => {
    setEvents((prev) => [entry, ...prev].slice(0, 300));
  }, []);

  const handleFileReady = useCallback((file: FileReadyItem) => {
    setReadyFiles((prev) =>
      prev.some((f) => f.file_id === file.file_id) ? prev : [...prev, file]
    );
  }, []);

  const handleToolSummary = useCallback((toolCallId: string, patch: ToolSummaryMeta) => {
    setToolSummaries((prev) => ({
      ...prev,
      [toolCallId]: { ...prev[toolCallId], ...patch },
    }));
  }, []);

  const handleUpload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
      const res = await uploadFile(base, file, userId);
      setAttachments((prev) => [...prev, res]);
    } catch (err) {
      handleEvent({
        id: randomId("err"),
        ts: new Date().toTimeString().slice(0, 8),
        type: "UPLOAD_ERROR",
        payload: err instanceof Error ? err.message : String(err),
      });
    } finally {
      e.target.value = "";
    }
  };

  const handleStop = async () => {
    const res = await stopTurn(base, threadId, userId);
    setStopMessage(`stop HTTP ${res.status}`);
    setTimeout(() => setStopMessage(""), 3000);
  };

  const handleNewThread = () => {
    setThreadId(randomId("agui-ui"));
    setEvents([]);
    setReadyFiles([]);
    setTokenUsage({});
    setToolSummaries({});
    setInspectData(null);
  };

  const handleRunParity = async () => {
    setParityRunning(true);
    setTab("parity");
    try {
      await runParitySuite(base, userId, parityPrompt, setParityResults);
      loadMetadata();
    } finally {
      setParityRunning(false);
    }
  };

  const handleInspect = async () => {
    setTab("inspect");
    try {
      const [st, hist, replay] = await Promise.all([
        fetchJson<unknown>(`${base}/threads/${encodeURIComponent(threadId)}/status`, userId).catch(
          (e) => ({ error: String(e) })
        ),
        fetchJson<unknown>(`${base}/threads/${encodeURIComponent(threadId)}/history`, userId).catch(
          (e) => ({ error: String(e) })
        ),
        streamAguiEvents(base, threadId, 0, userId).catch((e) => [{ data: { error: String(e) } }]),
      ]);
      setInspectData({
        threadId,
        status: st,
        history: hist,
        aguiReplayFrameCount: replay.length,
        aguiReplayTypes: replay.map((f) => (f.data as Record<string, unknown>).type),
      });
    } catch (err) {
      setInspectData({ error: String(err) });
    }
  };

  const passCount = parityResults.filter((r) => r.status === "pass").length;

  return (
    <div className="layout">
      <header className="topbar">
        <span className="brand">debug-agui</span>
        <span className="badge">CopilotKit v2 + AG-UI</span>
        <label className="ctrl">
          Thread
          <input
            value={threadId}
            onChange={(e) => setThreadId(e.target.value)}
            style={{ width: 170 }}
          />
        </label>
        <select
          value=""
          onChange={(e) => {
            if (e.target.value) setThreadId(e.target.value);
          }}
          style={{ height: 28, fontSize: 12, borderRadius: 6, border: "1px solid #d5dce6" }}
        >
          <option value="">历史会话 ({threads.length})</option>
          {threads.map((t) => (
            <option key={t.session_id} value={t.session_id}>
              {t.title || t.session_id}
            </option>
          ))}
        </select>
        <button className="btn btn-ghost" onClick={handleNewThread}>
          新会话
        </button>
        <label className="ctrl">
          User
          <input
            value={userId}
            onChange={(e) => setUserId(e.target.value)}
            style={{ width: 100 }}
          />
        </label>
        <label className="ctrl">
          Model
          <select value={model} onChange={(e) => setModel(e.target.value)}>
            <option value="system">system</option>
            {models.map((m) => (
              <option key={m.id} value={m.id}>
                {m.name || m.modelId || m.id}
              </option>
            ))}
          </select>
        </label>
        <label className="ctrl">
          Skills
          <input
            placeholder="a,b 或 []"
            value={skillsInput}
            onChange={(e) => setSkillsInput(e.target.value)}
            style={{ width: 88 }}
          />
        </label>
        <label className="ctrl">
          Tools
          <input
            placeholder="echo 或 []"
            value={toolsInput}
            onChange={(e) => setToolsInput(e.target.value)}
            style={{ width: 88 }}
          />
        </label>
        <input
          ref={fileInputRef}
          type="file"
          style={{ display: "none" }}
          onChange={handleUpload}
        />
        <button className="btn btn-ghost" onClick={() => fileInputRef.current?.click()}>
          上传附件
        </button>
        <button className="btn btn-danger" onClick={handleStop}>
          停止本轮
        </button>
        {stopMessage && <span className="badge">{stopMessage}</span>}
      </header>

      <main className="workspace">
        <section className="pane">
          <div className="pane-header">
            <span>CopilotKit AG-UI 对话 ({base || ""}/agui/runs)</span>
            {tokenUsage.total ? (
              <span className="badge">
                Tokens: {tokenUsage.input ?? 0} in / {tokenUsage.output ?? 0} out
              </span>
            ) : null}
          </div>
          {(attachments.length > 0 || readyFiles.length > 0) && (
            <div className="file-strip">
              {attachments.map((a) => (
                <span key={a.file_id} className="chip">
                  📎 {a.file_name}
                  <button
                    onClick={() =>
                      setAttachments((prev) => prev.filter((x) => x.file_id !== a.file_id))
                    }
                  >
                    ×
                  </button>
                </span>
              ))}
              {readyFiles.map((f) => (
                <a
                  key={f.file_id}
                  href={f.download_url.startsWith("http") ? f.download_url : `${base}${f.download_url}`}
                  target="_blank"
                  rel="noreferrer"
                  className="chip"
                >
                  ⬇ {f.file_name}
                </a>
              ))}
            </div>
          )}
          <div className="chat-wrap">
            <CopilotKitProvider
              key={`${base}:${threadId}:${userId}`}
              agents__unsafe_dev_only={{ default: agent }}
            >
              <ToolSummaryRenderer summaries={toolSummaries} />
              <InterruptApprovalBridge />
              <AgentEventBridge
                onEvent={handleEvent}
                onFileReady={handleFileReady}
                onTokenUsage={setTokenUsage}
                onToolSummary={handleToolSummary}
              />
              <CopilotChat
                agentId="default"
                threadId={threadId}
                labels={{
                  chatInputPlaceholder: "输入消息，通过 CopilotKit AG-UI 协议与 Agent 对话...",
                }}
              />
            </CopilotKitProvider>
          </div>
        </section>

        <section className="pane">
          <div className="pane-header">
            <div className="tabs">
              <button
                className={`tab ${tab === "events" ? "active" : ""}`}
                onClick={() => setTab("events")}
              >
                AG-UI 事件流 ({events.length})
              </button>
              <button
                className={`tab ${tab === "parity" ? "active" : ""}`}
                onClick={() => setTab("parity")}
              >
                对等验证 ({passCount}/{PARITY_CASES.length})
              </button>
              <button
                className={`tab ${tab === "inspect" ? "active" : ""}`}
                onClick={handleInspect}
              >
                跨面检查
              </button>
            </div>
            <button
              className="btn"
              disabled={parityRunning}
              onClick={handleRunParity}
              data-testid="run-parity-btn"
            >
              {parityRunning ? "验证中..." : "一键全功能对等验证"}
            </button>
          </div>

          <div className="pane-body">
            {tab === "events" && (
              <>
                <div style={{ display: "flex", justifyContent: "flex-end", marginBottom: 8 }}>
                  <button className="btn btn-ghost" onClick={() => setEvents([])}>
                    清空事件
                  </button>
                </div>
                {events.length === 0 ? (
                  <div style={{ color: "#94a3b8" }}>发送消息后将在此实时显示 AG-UI 原始事件帧。</div>
                ) : (
                  events.map((ev) => (
                    <div key={ev.id} className="event-row">
                      <div className="event-head">
                        <span className={`event-type ${ev.type.includes("ERROR") ? "err" : ""}`}>
                          {ev.type}
                        </span>
                        <span>{ev.ts}</span>
                      </div>
                      <div className="event-payload">
                        {typeof ev.payload === "string"
                          ? ev.payload
                          : JSON.stringify(ev.payload)}
                      </div>
                    </div>
                  ))
                )}
              </>
            )}

            {tab === "parity" && (
              <>
                <div style={{ display: "flex", gap: 8, marginBottom: 10 }}>
                  <input
                    value={parityPrompt}
                    onChange={(e) => setParityPrompt(e.target.value)}
                    style={{
                      flex: 1,
                      height: 30,
                      padding: "0 8px",
                      borderRadius: 6,
                      border: "1px solid #d5dce6",
                      fontSize: 12,
                    }}
                  />
                </div>
                {parityResults.map((r) => (
                  <div key={r.id} className="parity-card" data-testid={`parity-${r.id}`}>
                    <div className="parity-head">
                      <span>
                        {r.id} · {r.name}
                      </span>
                      <span className={`status-pill status-${r.status}`}>
                        {r.status.toUpperCase()}
                        {r.durationMs != null ? ` (${r.durationMs}ms)` : ""}
                      </span>
                    </div>
                    {r.detail && <div className="parity-detail">{r.detail}</div>}
                  </div>
                ))}
              </>
            )}

            {tab === "inspect" && (
              <>
                <div style={{ display: "flex", gap: 8, marginBottom: 8 }}>
                  <button className="btn btn-ghost" onClick={handleInspect}>
                    刷新 /status + /history + /agui/events
                  </button>
                </div>
                <pre className="pre-json">
                  {inspectData
                    ? JSON.stringify(inspectData, null, 2)
                    : "点击「跨面检查」查看当前会话的 /status、/history 与 AG-UI 回放帧。"}
                </pre>
              </>
            )}
          </div>
        </section>
      </main>
    </div>
  );
}
