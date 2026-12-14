export const AGUI_CUSTOM_EVENT_NAMES = {
  TOKEN_USAGE: "token_usage",
  TOOL_CALL_SUMMARY: "tool_call_summary",
  TOOL_RESULT_PREVIEW: "tool_result_preview",
  FILE_READY: "file_ready",
  MCP_APP_UI: "mcp_app_ui",
  REMOTE_AGENT_EVENT: "remote_agent_event",
  PLATFORM_CONTROL: "platform.control",
  SUBAGENT_EXPOSED: "subagent_exposed",
  CONFIRM_ROUTED: "confirm_routed",
} as const;

export type AguiCustomEventName =
  (typeof AGUI_CUSTOM_EVENT_NAMES)[keyof typeof AGUI_CUSTOM_EVENT_NAMES];

export type SessionProtocol = "agui" | "native";

export interface AguiRunOptions {
  model?: string;
  fileIds?: string[];
  skills?: string[];
  tools?: string[];
  systemPrompt?: string;
}

export interface AguiRequestOptions {
  userId?: string;
  headers?: Record<string, string>;
  signal?: AbortSignal;
  fetchImpl?: typeof fetch;
}

export interface AguiReplayOptions extends AguiRequestOptions {
  afterSeq?: number;
  runId?: string;
  onFrame?: (frame: AguiReplayFrame) => void;
}

export interface AguiReplayFrame {
  seq?: number;
  data: Record<string, unknown>;
}

export interface AguiCustomEvent<T = Record<string, unknown>> {
  type: "CUSTOM";
  name: AguiCustomEventName | string;
  value: T;
  timestamp?: number;
}

export interface TokenUsagePayload {
  inputTokens?: number;
  outputTokens?: number;
  totalTokens?: number;
  [key: string]: unknown;
}

export interface ToolCallSummaryPayload {
  toolCallId?: string;
  summary?: string;
  [key: string]: unknown;
}

export interface ToolResultPreviewPayload {
  toolCallId?: string;
  preview?: string;
  [key: string]: unknown;
}

export interface FileReadyPayload {
  file_id: string;
  file_name: string;
  mime_type?: string;
  size?: number;
  download_url?: string;
  [key: string]: unknown;
}

export interface McpAppUiPayload {
  toolCallId?: string;
  toolName?: string;
  server?: string;
  resourceUri?: string;
  [key: string]: unknown;
}

export interface RemoteAgentEventPayload {
  source?: string;
  event?: Record<string, unknown>;
  [key: string]: unknown;
}

export interface PlatformControlPayload {
  kind: "cancelled" | "interrupted" | string;
  reason?: string;
  [key: string]: unknown;
}

export interface SubagentExposedPayload {
  [key: string]: unknown;
}

export interface ConfirmRoutedPayload {
  task_id?: string;
  [key: string]: unknown;
}

export interface HitlResumeDecision {
  interruptId: string;
  approved: boolean;
  status?: "resolved" | "rejected";
  editedArgs?: Record<string, unknown>;
  reason?: string;
  acceptRule?: boolean;
}

export interface AguiResumePayload {
  approved: boolean;
  editedArgs?: Record<string, unknown>;
  reason?: string;
  acceptRule?: boolean;
}

export interface AguiResumeItem {
  interruptId: string;
  status: "resolved" | "rejected";
  payload: AguiResumePayload;
}

export interface UploadedAguiFile {
  file_id: string;
  file_name: string;
  mime_type?: string;
  size: number;
}

export interface StopAguiTurnResult {
  status: number;
  ok: boolean;
  body?: unknown;
}
