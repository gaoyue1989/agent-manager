"use client";
import { useState } from "react";
import type { ChatMsg } from "./types";
import { toolStatus } from "@/lib/assistant-events";
import { IconAlert, IconCheck, IconChevronDown, IconLoader, IconMinus, IconShieldCheck, IconX } from "./icons";

const STEP_TONE: Record<string, string> = {
  running: "border-blue-200/80 bg-blue-50/70 text-gray-700 shadow-blue-100/60",
  awaiting: "border-amber-200/80 bg-amber-50/70 text-gray-700 shadow-amber-100/60",
  success: "border-gray-200/80 bg-white text-gray-600 shadow-gray-100/60",
  error: "border-red-200/80 bg-red-50/60 text-gray-700 shadow-red-100/50",
  denied: "border-amber-200/80 bg-amber-50/60 text-gray-700 shadow-amber-100/50",
  interrupted: "border-amber-200/80 bg-amber-50/60 text-gray-700 shadow-amber-100/50",
  unknown: "border-gray-200/70 bg-gray-50/70 text-gray-500 shadow-gray-100/50",
};

const STEP_LABEL: Record<string, string> = {
  running: "执行中…",
  awaiting: "待确认",
  error: "执行失败",
  denied: "已被拒绝",
  interrupted: "已中断",
  unknown: "无执行状态",
};

export default function ToolStep({ msg, compact = false }: { msg: ChatMsg; compact?: boolean }) {
  const status = toolStatus(msg);
  const hasOutput = !!msg.output;
  const [open, setOpen] = useState(false);
  return (
    <div className={compact ? "" : "pl-10"} data-testid="tool-step" data-status={status}>
      <button
        type="button"
        disabled={!hasOutput}
        onClick={() => hasOutput && setOpen((v) => !v)}
        aria-expanded={hasOutput ? open : undefined}
        className={`inline-flex max-w-full items-center gap-2 rounded-full border px-3 py-1.5 text-xs shadow-sm ${STEP_TONE[status]} ${hasOutput ? "cursor-pointer transition hover:shadow" : "cursor-default"}`}
      >
        {status === "running" ? (
          <IconLoader className="size-3.5 shrink-0 animate-spin text-blue-500" />
        ) : status === "awaiting" ? (
          <IconShieldCheck className="size-3.5 shrink-0 text-amber-500" />
        ) : status === "success" ? (
          <IconCheck className="size-3.5 shrink-0 text-emerald-500" />
        ) : status === "error" ? (
          <IconX className="size-3.5 shrink-0 text-red-500" />
        ) : status === "denied" || status === "interrupted" ? (
          <IconAlert className="size-3.5 shrink-0 text-amber-500" />
        ) : (
          <IconMinus className="size-3.5 shrink-0 text-gray-400" />
        )}
        <span className={`truncate font-mono ${status === "running" ? "shimmer-text" : ""}`}>{msg.content}</span>
        {STEP_LABEL[status] && (
          <span
            className={`shrink-0 text-[11px] ${
              status === "running"
                ? "text-blue-500/80"
                : status === "error"
                  ? "text-red-600"
                  : status === "unknown"
                    ? "text-gray-400"
                    : "text-amber-600"
            }`}
          >
            {STEP_LABEL[status]}
          </span>
        )}
        {hasOutput && <IconChevronDown className={`size-3 shrink-0 text-gray-400 transition-transform ${open ? "rotate-180" : ""}`} />}
      </button>
      {hasOutput && open && (
        <div className="mt-1.5 max-w-2xl rounded-lg border border-gray-200 bg-gray-50/80 p-2.5">
          <pre className="chat-scroll max-h-64 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed text-gray-700">
            {msg.output}
          </pre>
          {msg.output_truncated && (
            <p className="mt-1.5 border-t border-gray-200 pt-1 text-[11px] text-gray-400">
              内容已截断（完整 {msg.output_full_length?.toLocaleString() ?? "?"} 字符，可通过 AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS 调整上限）
            </p>
          )}
        </div>
      )}
    </div>
  );
}
