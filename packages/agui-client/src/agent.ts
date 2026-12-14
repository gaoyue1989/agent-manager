import { HttpAgent } from "@ag-ui/client";
import type { AguiRunOptions } from "./events.js";

export interface PlatformAguiAgentConfig {
  url: string;
  threadId?: string;
  headers?: Record<string, string>;
  options?: AguiRunOptions;
  getOptions?: () => AguiRunOptions;
}

export function buildForwardedProps(
  options: AguiRunOptions | undefined,
  baseProps?: unknown
): Record<string, unknown> {
  const base =
    baseProps && typeof baseProps === "object"
      ? ({ ...(baseProps as Record<string, unknown>) })
      : {};
  if (!options) return base;
  if (options.model && options.model !== "system") {
    base.model = options.model;
  }
  if (options.fileIds && options.fileIds.length > 0) {
    base.fileIds = options.fileIds;
  }
  if (options.skills !== undefined) {
    base.skills = options.skills;
  }
  if (options.tools !== undefined) {
    base.tools = options.tools;
  }
  if (typeof options.systemPrompt === "string" && options.systemPrompt.trim().length > 0) {
    base.systemPrompt = options.systemPrompt;
  }
  return base;
}

export class PlatformAguiAgent extends HttpAgent {
  private readonly getOptions: () => AguiRunOptions;

  constructor(config: PlatformAguiAgentConfig) {
    super({
      url: config.url,
      threadId: config.threadId,
      headers: config.headers,
    });
    const staticOptions = config.options;
    this.getOptions = config.getOptions ?? (() => staticOptions ?? {});
  }

  override run(input: Parameters<HttpAgent["run"]>[0]) {
    const forwardedProps = buildForwardedProps(this.getOptions(), input.forwardedProps);
    return super.run({ ...input, forwardedProps });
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
