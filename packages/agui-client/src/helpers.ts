import type {
  AguiReplayFrame,
  AguiReplayOptions,
  AguiRequestOptions,
  AguiResumeItem,
  AguiResumePayload,
  HitlResumeDecision,
  StopAguiTurnResult,
  UploadedAguiFile,
} from "./events.js";

function normalizeBase(base: string): string {
  return base.replace(/\/+$/, "");
}

function buildHeaders(options?: AguiRequestOptions): Record<string, string> {
  const headers: Record<string, string> = {};
  if (options?.userId) {
    headers["X-User-Id"] = options.userId;
  }
  if (options?.headers) {
    for (const [k, v] of Object.entries(options.headers)) {
      headers[k] = v;
    }
  }
  return headers;
}

export function buildHitlResumePayload(
  decisions: HitlResumeDecision | HitlResumeDecision[]
): AguiResumeItem[] {
  const list = Array.isArray(decisions) ? decisions : [decisions];
  return list.map((item) => {
    const interruptId = typeof item.interruptId === "string" ? item.interruptId.trim() : "";
    if (!interruptId) {
      throw new Error("interruptId is required");
    }
    const payload: AguiResumePayload = {
      approved: Boolean(item.approved),
    };
    if (item.editedArgs !== undefined) {
      payload.editedArgs = item.editedArgs;
    }
    if (item.reason !== undefined) {
      payload.reason = item.reason;
    }
    if (item.acceptRule !== undefined) {
      payload.acceptRule = Boolean(item.acceptRule);
    }
    return {
      interruptId,
      status: item.status ?? "resolved",
      payload,
    };
  });
}

export async function replayAguiEvents(
  base: string,
  threadId: string,
  options: AguiReplayOptions = {}
): Promise<AguiReplayFrame[]> {
  const fetchFn = options.fetchImpl ?? fetch;
  const afterSeq = options.afterSeq ?? 0;
  const params = new URLSearchParams({ afterSeq: String(afterSeq) });
  if (options.runId) {
    params.set("runId", options.runId);
  }
  const url = `${normalizeBase(base)}/agui/threads/${encodeURIComponent(threadId)}/events?${params.toString()}`;
  const resp = await fetchFn(url, {
    method: "GET",
    headers: {
      Accept: "text/event-stream",
      ...buildHeaders(options),
    },
    signal: options.signal,
  });
  if (!resp.ok || !resp.body) {
    throw new Error(`AG-UI replay failed (HTTP ${resp.status})`);
  }
  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  const frames: AguiReplayFrame[] = [];
  let buffer = "";
  let currentSeq: number | undefined;
  let dataLines: string[] = [];
  const flushEvent = () => {
    if (dataLines.length === 0) {
      currentSeq = undefined;
      return;
    }
    const payload = dataLines.join("\n").trim();
    const seq = currentSeq;
    dataLines = [];
    currentSeq = undefined;
    if (!payload) return;
    try {
      const data = JSON.parse(payload) as Record<string, unknown>;
      const frame: AguiReplayFrame = { seq, data };
      frames.push(frame);
      if (options.onFrame) options.onFrame(frame);
    } catch {
    }
  };
  const consumeLine = (rawLine: string) => {
    const line = rawLine.replace(/\r$/, "");
    if (!line) {
      flushEvent();
      return;
    }
    if (line.startsWith(":")) return;
    if (line.startsWith("id:")) {
      const parsed = Number.parseInt(line.slice(3).trim(), 10);
      if (!Number.isNaN(parsed)) currentSeq = parsed;
      return;
    }
    if (line.startsWith("data:")) {
      const chunk = line.slice(5);
      dataLines.push(chunk.startsWith(" ") ? chunk.slice(1) : chunk);
    }
  };
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split("\n");
    buffer = lines.pop() ?? "";
    for (const line of lines) {
      consumeLine(line);
    }
  }
  buffer += decoder.decode();
  if (buffer.length > 0) {
    for (const line of buffer.split("\n")) {
      consumeLine(line);
    }
  }
  flushEvent();
  return frames;
}

export async function stopAguiTurn(
  base: string,
  threadId: string,
  options: AguiRequestOptions = {}
): Promise<StopAguiTurnResult> {
  const fetchFn = options.fetchImpl ?? fetch;
  const url = `${normalizeBase(base)}/threads/${encodeURIComponent(threadId)}/stop`;
  const resp = await fetchFn(url, {
    method: "POST",
    headers: buildHeaders(options),
    signal: options.signal,
  });
  let body: unknown;
  const text = await resp.text().catch(() => "");
  if (text) {
    try {
      body = JSON.parse(text);
    } catch {
      body = text;
    }
  }
  return {
    status: resp.status,
    ok: resp.ok,
    body,
  };
}

export interface UploadAguiFileOptions extends AguiRequestOptions {
  sessionId?: string;
  fileName?: string;
}

export async function uploadAguiFile(
  base: string,
  file: Blob | File,
  options: UploadAguiFileOptions = {}
): Promise<UploadedAguiFile> {
  const fetchFn = options.fetchImpl ?? fetch;
  const form = new FormData();
  if (options.fileName) {
    form.append("file", file, options.fileName);
  } else {
    form.append("file", file);
  }
  if (options.userId) {
    form.append("userId", options.userId);
  }
  if (options.sessionId) {
    form.append("sessionId", options.sessionId);
  }
  const url = `${normalizeBase(base)}/files/upload`;
  const resp = await fetchFn(url, {
    method: "POST",
    headers: buildHeaders(options),
    body: form,
    signal: options.signal,
  });
  if (!resp.ok) {
    throw new Error(`AG-UI file upload failed (HTTP ${resp.status})`);
  }
  return (await resp.json()) as UploadedAguiFile;
}
