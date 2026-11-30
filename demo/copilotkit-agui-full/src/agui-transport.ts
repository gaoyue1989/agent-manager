import { HttpAgent } from "@copilotkit/react-core/v2";

export interface RunOptions {
  model?: string;
  fileIds?: string[];
  skills?: string[];
  tools?: string[];
}

export interface ThreadSummary {
  session_id: string;
  title?: string;
  updated_at?: string;
}

export interface ModelOption {
  id: string;
  name?: string;
  modelId?: string;
}

export interface HistoryMessage {
  id: string;
  role: "user" | "assistant";
  content: string;
}

export interface ReplayFrame {
  seq?: number;
  data: Record<string, unknown>;
}

export function randomId(prefix: string): string {
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

export class PlatformAguiAgent extends HttpAgent {
  private readonly getOptions: () => RunOptions;

  constructor(config: {
    url: string;
    threadId: string;
    headers?: Record<string, string>;
    getOptions: () => RunOptions;
  }) {
    super({
      url: config.url,
      threadId: config.threadId,
      headers: config.headers,
    });
    this.getOptions = config.getOptions;
  }

  override run(input: Parameters<HttpAgent["run"]>[0]) {
    const opts = this.getOptions();
    const extra: Record<string, unknown> = {};
    if (opts.model && opts.model !== "system") extra.model = opts.model;
    if (opts.fileIds && opts.fileIds.length > 0) extra.fileIds = opts.fileIds;
    if (opts.skills) extra.skills = opts.skills;
    if (opts.tools) extra.tools = opts.tools;
    const baseProps =
      input.forwardedProps && typeof input.forwardedProps === "object"
        ? (input.forwardedProps as Record<string, unknown>)
        : {};
    return super.run({ ...input, forwardedProps: { ...baseProps, ...extra } });
  }

  override clone(): PlatformAguiAgent {
    const cloned = super.clone() as PlatformAguiAgent;
    Object.defineProperty(cloned, "getOptions", {
      value: this.getOptions,
      enumerable: false,
      configurable: true,
    });
    return cloned;
  }
}

function authHeaders(userId: string): Record<string, string> {
  return userId ? { "X-User-Id": userId } : {};
}

export async function fetchModels(base: string, userId: string): Promise<ModelOption[]> {
  const resp = await fetch(`${base}/models`, { headers: authHeaders(userId) });
  if (!resp.ok) return [];
  const data = (await resp.json()) as { models?: ModelOption[] };
  return Array.isArray(data.models) ? data.models : [];
}

export async function fetchThreads(base: string, userId: string): Promise<ThreadSummary[]> {
  const resp = await fetch(`${base}/threads`, { headers: authHeaders(userId) });
  if (!resp.ok) return [];
  const list = (await resp.json()) as ThreadSummary[];
  return Array.isArray(list) ? list.slice(0, 20) : [];
}

export async function fetchHistoryMessages(
  base: string,
  threadId: string,
  userId: string
): Promise<HistoryMessage[]> {
  const resp = await fetch(`${base}/threads/${encodeURIComponent(threadId)}/history`, {
    headers: authHeaders(userId),
  });
  if (!resp.ok) return [];
  const data = (await resp.json()) as { messages?: Array<{ role?: string; content?: string }> };
  return (data.messages ?? [])
    .filter((m) => (m.role === "user" || m.role === "assistant") && typeof m.content === "string")
    .map((m, idx) => ({
      id: `hist-${threadId}-${idx}`,
      role: m.role as "user" | "assistant",
      content: m.content ?? "",
    }));
}

export async function uploadFile(
  base: string,
  file: File,
  userId: string
): Promise<{ file_id: string; file_name: string; size: number }> {
  const form = new FormData();
  form.append("file", file);
  const resp = await fetch(`${base}/files/upload`, {
    method: "POST",
    headers: authHeaders(userId),
    body: form,
  });
  if (!resp.ok) {
    throw new Error(`Upload failed (${resp.status})`);
  }
  return (await resp.json()) as { file_id: string; file_name: string; size: number };
}

export async function stopTurn(base: string, threadId: string, userId: string): Promise<number> {
  const resp = await fetch(`${base}/threads/${encodeURIComponent(threadId)}/stop`, {
    method: "POST",
    headers: authHeaders(userId),
  });
  return resp.status;
}

export async function replayAguiEvents(
  base: string,
  threadId: string,
  afterSeq: number,
  userId: string,
  onFrame?: (frame: ReplayFrame) => void
): Promise<ReplayFrame[]> {
  const resp = await fetch(
    `${base}/agui/threads/${encodeURIComponent(threadId)}/events?afterSeq=${afterSeq}`,
    { headers: authHeaders(userId) }
  );
  if (!resp.ok || !resp.body) {
    throw new Error(`Replay failed (${resp.status})`);
  }
  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  const frames: ReplayFrame[] = [];
  let buffer = "";
  let currentSeq: number | undefined;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split("\n");
    buffer = lines.pop() ?? "";
    for (const rawLine of lines) {
      const line = rawLine.replace(/\r$/, "");
      if (line.startsWith("id:")) {
        const parsed = parseInt(line.slice(3).trim(), 10);
        if (!Number.isNaN(parsed)) currentSeq = parsed;
      } else if (line.startsWith("data:")) {
        const payload = line.slice(5).trim();
        if (!payload) continue;
        try {
          const data = JSON.parse(payload) as Record<string, unknown>;
          const frame: ReplayFrame = { seq: currentSeq, data };
          frames.push(frame);
          if (onFrame) onFrame(frame);
        } catch {
        }
      }
    }
  }
  return frames;
}
