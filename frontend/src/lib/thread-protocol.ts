export type ThreadProtocol = "agui" | "native";

export function normalizeThreadProtocol(protocol: unknown): ThreadProtocol {
  return typeof protocol === "string" && protocol.trim().toLowerCase() === "agui"
    ? "agui"
    : "native";
}

export function isAguiProtocol(protocol: unknown): boolean {
  return normalizeThreadProtocol(protocol) === "agui";
}

export function buildAguiRunsEndpoint(endpoint: string | null | undefined, shortName: string | null | undefined): string {
  const base = (endpoint && endpoint.trim()) || `http://{INGRESS_HOST}/agent/${shortName || "your-agent"}`;
  return `${base.replace(/\/+$/, "")}/agui/runs`;
}

export function buildAguiClientSnippet(
  endpoint: string | null | undefined,
  shortName: string | null | undefined,
  keyPrefix?: string
): string {
  const runsUrl = buildAguiRunsEndpoint(endpoint, shortName);
  const tokenHint = keyPrefix ? `${keyPrefix}...` : "ak-...";
  return [
    `import { PlatformAguiAgent } from "@oaf/agui-client";`,
    ``,
    `const agent = new PlatformAguiAgent({`,
    `  url: "${runsUrl}",`,
    `  threadId: "agui-session-001",`,
    `  headers: {`,
    `    "X-User-Id": "u-1001",`,
    `    Authorization: "Bearer ${tokenHint}",`,
    `  },`,
    `  getOptions: () => ({`,
    `    model: "system",`,
    `  }),`,
    `});`,
  ].join("\n");
}
