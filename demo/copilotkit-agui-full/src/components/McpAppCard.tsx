import { useEffect, useRef, useState } from "react";

export interface McpAppMeta {
  toolCallId: string;
  toolName: string;
  server: string;
  resourceUri: string;
}

interface Props {
  base: string;
  userId: string;
  threadId: string;
  meta: McpAppMeta;
  toolInput?: unknown;
  toolResult?: unknown;
}

function escapeAttr(v: string): string {
  return v.replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

function injectCspMeta(html: string, csp: unknown): string {
  const value =
    typeof csp === "string"
      ? csp
      : csp && typeof csp === "object" && typeof (csp as { default?: unknown }).default === "string"
        ? String((csp as { default?: string }).default)
        : "";
  if (!value) return html;
  const metaTag = `<meta http-equiv="Content-Security-Policy" content="${escapeAttr(value)}">`;
  const headMatch = html.match(/<head[^>]*>/i);
  if (headMatch && headMatch.index != null) {
    const idx = headMatch.index + headMatch[0].length;
    return html.slice(0, idx) + metaTag + html.slice(idx);
  }
  return metaTag + html;
}

export function McpAppCard({ base, userId, threadId, meta, toolInput, toolResult }: Props) {
  const iframeRef = useRef<HTMLIFrameElement>(null);
  const [srcdoc, setSrcdoc] = useState<string>("");
  const [error, setError] = useState<string>("");
  const [height, setHeight] = useState<number>(280);
  const initializedRef = useRef(false);

  useEffect(() => {
    let active = true;
    const url = `${base}/mcp/${encodeURIComponent(meta.server)}/resources/ui?uri=${encodeURIComponent(meta.resourceUri)}`;
    fetch(url, { headers: userId ? { "X-User-Id": userId } : {} })
      .then(async (resp) => {
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        const ct = resp.headers.get("content-type") || "";
        if (ct.includes("application/json")) {
          const data = (await resp.json()) as { html?: string; content?: string; csp?: unknown };
          const rawHtml = data.html ?? data.content ?? "";
          return injectCspMeta(rawHtml, data.csp);
        }
        return await resp.text();
      })
      .then((html) => {
        if (active) setSrcdoc(html);
      })
      .catch((err) => {
        if (active) setError(err instanceof Error ? err.message : String(err));
      });
    return () => {
      active = false;
    };
  }, [base, userId, meta.server, meta.resourceUri]);

  useEffect(() => {
    const postToApp = (msg: Record<string, unknown>) => {
      iframeRef.current?.contentWindow?.postMessage({ jsonrpc: "2.0", ...msg }, "*");
    };

    const onMessage = async (e: MessageEvent) => {
      if (!iframeRef.current || e.source !== iframeRef.current.contentWindow) return;
      const data = e.data as Record<string, unknown> | null;
      if (!data || data.jsonrpc !== "2.0") return;

      const method = typeof data.method === "string" ? data.method : "";
      const id = data.id;

      if (method === "ui/initialize" && id != null) {
        postToApp({
          id,
          result: {
            protocolVersion: "2026-01-26",
            hostInfo: { name: "copilotkit-agui-host", version: "1.0.0" },
            hostCapabilities: { serverTools: {}, updateModelContext: {} },
            hostContext: { theme: "light", displayMode: "inline" },
          },
        });
        return;
      }

      if (method === "ui/notifications/initialized") {
        initializedRef.current = true;
        if (toolInput !== undefined) {
          postToApp({ method: "ui/notifications/tool-input", params: { arguments: toolInput } });
        }
        if (toolResult !== undefined) {
          postToApp({ method: "ui/notifications/tool-result", params: { content: toolResult } });
        }
        return;
      }

      if (method === "ui/notifications/size-changed") {
        const params = data.params as { height?: number } | undefined;
        if (params?.height && params.height > 80 && params.height < 1200) {
          setHeight(params.height);
        }
        return;
      }

      if (method === "tools/call" && id != null) {
        const params = (data.params ?? {}) as { name?: string; arguments?: Record<string, unknown> };
        const toolName = params.name || "";
        const callUrl = `${base}/mcp/${encodeURIComponent(meta.server)}/tools/${encodeURIComponent(toolName)}`;
        const headers: Record<string, string> = {
          "Content-Type": "application/json",
          ...(userId ? { "X-User-Id": userId } : {}),
        };
        const invoke = (confirmed: boolean) =>
          fetch(callUrl, {
            method: "POST",
            headers,
            body: JSON.stringify({ arguments: params.arguments ?? {}, confirmed }),
          });
        try {
          let resp = await invoke(false);
          let payload = await resp.json().catch(() => ({} as Record<string, unknown>));
          if (resp.status === 403 && payload && (payload as { needsConfirm?: boolean }).needsConfirm) {
            const approved = typeof window !== "undefined" && typeof window.confirm === "function"
              ? window.confirm(`MCP App 请求调用工具 ${meta.server}/${toolName}，是否确认执行？`)
              : false;
            if (!approved) {
              postToApp({ id, error: { code: -32001, message: "用户拒绝执行工具调用" } });
              return;
            }
            resp = await invoke(true);
            payload = await resp.json().catch(() => ({} as Record<string, unknown>));
          }
          if (!resp.ok) {
            const msg = String((payload as { message?: string; error?: string })?.message || (payload as { error?: string })?.error || `HTTP ${resp.status}`);
            postToApp({ id, error: { code: -32000, message: msg } });
            return;
          }
          postToApp({ id, result: payload });
        } catch (err) {
          postToApp({
            id,
            error: { code: -32000, message: err instanceof Error ? err.message : String(err) },
          });
        }
        return;
      }

      if (method === "ui/update-model-context" && id != null) {
        const params = (data.params ?? {}) as Record<string, unknown>;
        try {
          const resp = await fetch(`${base}/mcp/ui-context`, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              ...(userId ? { "X-User-Id": userId } : {}),
            },
            body: JSON.stringify({ ...params, sessionId: threadId }),
          });
          if (!resp.ok) {
            const payload = await resp.json().catch(() => ({} as Record<string, unknown>));
            const msg = String((payload as { message?: string; error?: string })?.message || (payload as { error?: string })?.error || `HTTP ${resp.status}`);
            postToApp({ id, error: { code: -32000, message: msg } });
            return;
          }
          postToApp({ id, result: { ok: true } });
        } catch (err) {
          postToApp({
            id,
            error: { code: -32000, message: err instanceof Error ? err.message : String(err) },
          });
        }
      }
    };

    window.addEventListener("message", onMessage);
    return () => window.removeEventListener("message", onMessage);
  }, [base, userId, threadId, meta.server, toolInput, toolResult]);

  useEffect(() => {
    if (!initializedRef.current || toolResult === undefined) return;
    iframeRef.current?.contentWindow?.postMessage(
      { jsonrpc: "2.0", method: "ui/notifications/tool-result", params: { content: toolResult } },
      "*"
    );
  }, [toolResult]);

  if (error) {
    return (
      <div className="mcp-app-error" data-testid="mcp-app-error">
        MCP App 加载失败 ({meta.server} / {meta.resourceUri}): {error}
      </div>
    );
  }

  return (
    <div className="mcp-app-card" data-testid="mcp-app-card">
      <div className="mcp-app-bar">
        <span>MCP App · {meta.server}</span>
        <code>{meta.resourceUri}</code>
      </div>
      {srcdoc ? (
        <iframe
          ref={iframeRef}
          title={meta.toolName}
          sandbox="allow-scripts"
          srcDoc={srcdoc}
          style={{ width: "100%", height, border: "none", display: "block" }}
        />
      ) : (
        <div className="mcp-app-loading">加载卡片资源中...</div>
      )}
    </div>
  );
}
