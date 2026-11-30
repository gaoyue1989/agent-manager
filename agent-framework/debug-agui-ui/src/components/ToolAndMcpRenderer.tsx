import { useRenderTool } from "@copilotkit/react-core/v2";
import { McpAppCard, type McpAppMeta } from "./McpAppCard";

export interface ToolSummaryMeta {
  summary?: string;
  preview?: string;
}

interface Props {
  base: string;
  userId: string;
  threadId: string;
  summaries: Record<string, ToolSummaryMeta>;
  mcpApps: Record<string, McpAppMeta>;
}

export function ToolAndMcpRenderer({ base, userId, threadId, summaries, mcpApps }: Props) {
  useRenderTool(
    {
      name: "*",
      group: true,
      render: ({ name, toolCallId, parameters, status, result }) => {
        const meta = toolCallId ? summaries[toolCallId] : undefined;
        const appMeta = toolCallId ? mcpApps[toolCallId] : undefined;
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
            {appMeta && (
              <McpAppCard
                base={base}
                userId={userId}
                threadId={threadId}
                meta={appMeta}
                toolInput={parameters}
                toolResult={result}
              />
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
    [base, userId, threadId, summaries, mcpApps]
  );
  return null;
}
