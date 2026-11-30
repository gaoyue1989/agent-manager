import { HttpAgent } from "@copilotkit/react-core/v2";

export interface RunOptions {
  model?: string;
  fileIds?: string[];
  skills?: string[];
  tools?: string[];
}

export interface SseFrame {
  seq?: number;
  data: Record<string, unknown>;
}

export function getBasePath(): string {
  if (typeof window === "undefined") return "";
  return window.location.pathname.replace(/\/debug-agui\/?.*$/, "");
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
    const merged = {
      ...(input.forwardedProps && typeof input.forwardedProps === "object"
        ? (input.forwardedProps as Record<string, unknown>)
        : {}),
      ...extra,
    };
    return super.run({ ...input, forwardedProps: merged });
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

export async function fetchJson<T>(url: string, userId: string): Promise<T> {
  const resp = await fetch(url, { headers: authHeaders(userId) });
  if (!resp.ok) {
    throw new Error(`HTTP ${resp.status}`);
  }
  return (await resp.json()) as T;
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
    const txt = await resp.text();
    throw new Error(`Upload failed (${resp.status}): ${txt}`);
  }
  return (await resp.json()) as { file_id: string; file_name: string; size: number };
}

export async function stopTurn(
  base: string,
  threadId: string,
  userId: string
): Promise<{ ok: boolean; status: number; body: unknown }> {
  const resp = await fetch(`${base}/threads/${encodeURIComponent(threadId)}/stop`, {
    method: "POST",
    headers: authHeaders(userId),
  });
  let body: unknown = null;
  try {
    body = await resp.json();
  } catch {
    body = await resp.text();
  }
  return { ok: resp.ok, status: resp.status, body };
}

export async function readSse(
  url: string,
  init: RequestInit,
  onFrame?: (frame: SseFrame) => void
): Promise<SseFrame[]> {
  const resp = await fetch(url, init);
  if (!resp.ok || !resp.body) {
    const text = await resp.text().catch(() => "");
    throw new Error(`HTTP ${resp.status}${text ? `: ${text}` : ""}`);
  }
  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  const frames: SseFrame[] = [];
  let buffer = "";
  let currentSeq: number | undefined;
  try {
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
            const frame: SseFrame = { seq: currentSeq, data };
            frames.push(frame);
            if (onFrame) onFrame(frame);
          } catch {
          }
        }
      }
    }
  } catch (err) {
    if ((err as Error)?.name !== "AbortError") {
      throw err;
    }
  }
  return frames;
}

export function streamAguiRun(
  base: string,
  body: Record<string, unknown>,
  userId: string,
  options?: { signal?: AbortSignal; onFrame?: (f: SseFrame) => void }
): Promise<SseFrame[]> {
  return readSse(
    `${base}/agui/runs`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json", ...authHeaders(userId) },
      body: JSON.stringify(body),
      signal: options?.signal,
    },
    options?.onFrame
  );
}

export function streamAguiEvents(
  base: string,
  threadId: string,
  afterSeq: number,
  userId: string,
  onFrame?: (f: SseFrame) => void
): Promise<SseFrame[]> {
  return readSse(
    `${base}/agui/threads/${encodeURIComponent(threadId)}/events?afterSeq=${afterSeq}`,
    {
      method: "GET",
      headers: authHeaders(userId),
    },
    onFrame
  );
}

export function streamNativeChat(
  base: string,
  body: Record<string, unknown>,
  userId: string,
  onFrame?: (f: SseFrame) => void
): Promise<SseFrame[]> {
  return readSse(
    `${base}/threads/chat`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json", ...authHeaders(userId) },
      body: JSON.stringify(body),
    },
    onFrame
  );
}
