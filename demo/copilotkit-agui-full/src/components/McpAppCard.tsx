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
          const data = (await resp.json()) as { html?: string; content?: string };
          return data.html ?? data.content ?? "";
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
        try {
          const resp = await fetch(
            `${base}/mcp/${encodeURIComponent(meta.server)}/tools/${encodeURIComponent(params.name || "")}`,
            {
              method: "POST",
              headers: {
                "Content-Type": "application/json",
                ...(userId ? { "X-User-Id": userId } : {}),
              },
              body: JSON.stringify(params.arguments ?? {}),
            }
          );
          const result = await resp.json();
          postToApp({ id, result });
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
          await fetch(`${base}/mcp/ui-context`, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              ...(userId ? { "X-User-Id": userId } : {}),
            },
            body: JSON.stringify({ sessionId: threadId, ...params }),
          });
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
