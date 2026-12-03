"use client";
// 单条消息渲染（事件渲染核心）：
// - 工具调用事件 → deer-flow 风格状态步骤（执行中 spinner+流光 / 成功 ✓ / 非成功终态）
// - 助手流式文本 → 头像 + Markdown + 打字光标；空内容时打字点 + 流光"思考中…"
// - file_ready / 历史产出文件 → 文件卡片（图片内联预览）；系统消息 → 语义横幅
import { formatShortDateTime } from "@/lib/time";
import { memo, useState } from "react";
import Markdown from "./Markdown";
import type { ChatMsg, FileCard } from "./types";
import StageTimeline from "./StageTimeline";
import ToolStep from "./ToolStep";
import { isSafeFileDownloadUrl, isSafeInlineImageUrl } from "@/lib/assistant-events";
import { isArchivableFile } from "@/lib/artifact-preview";
import { sameToolsList } from "@/lib/stage-progress";
import { IconAlert, IconChevronDown, IconDownload, IconFileText, IconImage, IconSparkles } from "./icons";

// 系统横幅：⚠️ 开头按警示渲染，其余为中性提示
function SystemBanner({ content }: { content: string }) {
  const warn = content.includes("⚠");
  return warn ? (
    <div className="mx-auto flex max-w-xl items-start gap-2 rounded-xl border border-amber-200/80 bg-amber-50/80 px-3 py-2 text-xs leading-relaxed text-amber-800">
      <IconAlert className="mt-0.5 size-3.5 shrink-0 text-amber-500" />
      <span>{content}</span>
    </div>
  ) : (
    <div className="mx-auto max-w-xl rounded-xl border border-gray-200/80 bg-gray-50/80 px-3 py-2 text-center text-xs text-gray-500">
      {content}
    </div>
  );
}

// 思考中指示：三个错峰弹跳圆点 + 流光文字（e2e 以"思考中"判定流未结束，文案保持前缀）
function Thinking() {
  return (
    <div className="flex items-center gap-2.5 py-1">
      <span className="flex items-center gap-1">
        <span className="typing-dot size-1.5 rounded-full bg-blue-400" />
        <span className="typing-dot size-1.5 rounded-full bg-blue-400" style={{ animationDelay: "0.2s" }} />
        <span className="typing-dot size-1.5 rounded-full bg-blue-400" style={{ animationDelay: "0.4s" }} />
      </span>
      <span className="shimmer-text text-xs">思考中…</span>
    </div>
  );
}

// 产出文件卡片：图片内联预览；普通文件给下载按钮
function FileCards({
  files,
  agentBase,
  onPreviewFile,
  archiveUrl,
}: {
  files: NonNullable<ChatMsg["files"]>;
  agentBase: string;
  onPreviewFile?: (file: FileCard) => void;
  archiveUrl?: string | null;
}) {
  return (
    <div className="space-y-2">
      {files.filter((f) => isArchivableFile(f)).length >= 2 && archiveUrl && (
        <div className="flex items-center">
          <a
            href={archiveUrl}
            download
            data-testid="files-archive-download"
            className="inline-flex items-center gap-1 rounded-md border border-blue-200 bg-blue-50/70 px-2.5 py-1 text-[11px] font-medium text-blue-700 transition hover:bg-blue-100"
          >
            <IconDownload className="size-3" />
            打包下载会话产物
          </a>
        </div>
      )}
      {files.map((f, i) => {
        const isImage = f.mime_type?.startsWith("image/");
        const trimmedUrl = (f.download_url ?? "").trim();
        const canDownload = isSafeFileDownloadUrl(trimmedUrl);
        const inlinePreview = isImage && isSafeInlineImageUrl(trimmedUrl);
        const resolvedUrl = trimmedUrl.startsWith("/files/") ? `${agentBase}${trimmedUrl}` : trimmedUrl;
        return (
          <div key={f.file_id || i} data-testid="file-card" className="max-w-md">
            <div className="flex items-center gap-3 rounded-xl border border-blue-100/90 bg-gradient-to-r from-blue-50/90 to-indigo-50/60 p-2.5 shadow-sm">
              <span className="flex size-9 shrink-0 items-center justify-center rounded-lg border border-blue-100 bg-white text-blue-600">
                {isImage ? <IconImage className="size-[18px]" /> : <IconFileText className="size-[18px]" />}
              </span>
              {onPreviewFile && (canDownload || inlinePreview) ? (
                <button
                  type="button"
                  onClick={() => onPreviewFile(f)}
                  className="min-w-0 flex-1 text-left"
                >
                  <p className="truncate text-sm font-medium text-gray-800 hover:text-blue-700">{f.file_name}</p>
                  <p className="text-[11px] text-gray-500">
                    {f.size > 0 ? `${(f.size / 1024).toFixed(1)} KB · ` : ""}{f.mime_type}
                  </p>
                </button>
              ) : (
                <div className="min-w-0 flex-1">
                  <p className="truncate text-sm font-medium text-gray-800">{f.file_name}</p>
                  <p className="text-[11px] text-gray-500">
                    {f.size > 0 ? `${(f.size / 1024).toFixed(1)} KB · ` : ""}{f.mime_type}
                  </p>
                </div>
              )}
              {onPreviewFile && canDownload && (
                <button
                  type="button"
                  onClick={() => onPreviewFile(f)}
                  data-testid="file-preview"
                  className="inline-flex shrink-0 items-center rounded-lg border border-blue-200 bg-white px-2 py-1.5 text-xs text-blue-700 transition hover:bg-blue-50"
                >
                  预览
                </button>
              )}
              {canDownload && (
                <a href={resolvedUrl}
                  download={f.file_name} data-testid="file-download"
                  className="inline-flex shrink-0 items-center gap-1 rounded-lg bg-blue-600 px-2.5 py-1.5 text-xs text-white shadow-sm transition hover:bg-blue-700">
                  <IconDownload className="size-3.5" />下载
                </a>
              )}
            </div>
            {inlinePreview && (
              <img src={resolvedUrl} alt={f.file_name} className="mt-1.5 max-h-44 rounded-xl border border-gray-200 shadow-sm" />
            )}
          </div>
        );
      })}
    </div>
  );
}

function ContextCard({ msg }: { msg: ChatMsg }) {
  const [open, setOpen] = useState(true);
  const time = formatShortDateTime(msg.context?.updatedAt);
  return (
    <div data-testid="context-card" className="mx-auto w-full max-w-2xl rounded-xl border border-gray-200/80 bg-white/60 shadow-sm">
      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="flex w-full items-center gap-2 px-3 py-2 text-left text-xs text-gray-600">
        <IconFileText className="size-3.5 shrink-0 text-blue-500" />
        <span data-testid="context-card-title" className="truncate font-medium">{msg.context?.title ?? "会话上下文"}</span>
        {time && <span className="shrink-0 text-[11px] text-gray-400">{time}</span>}
        <IconChevronDown className={`ml-auto size-3 shrink-0 text-gray-400 transition-transform ${open ? "rotate-180" : ""}`} />
      </button>
      {open && (
        <pre data-testid="context-card-content" className="chat-scroll mx-3 mb-2 max-h-64 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed text-gray-700">
          {msg.content}
        </pre>
      )}
    </div>
  );
}

function MessageItem({ msg, agentBase = "/agent/release-agent", tools = [], onPreviewFile, archiveUrl }: { msg: ChatMsg; agentBase?: string; tools?: ChatMsg[]; onPreviewFile?: (file: FileCard) => void; archiveUrl?: string | null }) {
  if (msg.role === "context") return <ContextCard msg={msg} />;
  if (msg.role === "tool") return <ToolStep msg={msg} />;
  if (msg.role === "system") return <SystemBanner content={msg.content} />;
  if (msg.role === "user") {
    // 结构约定：.justify-end > div 为用户气泡（e2e file-support 依赖该选择器）
    return (
      <div className="flex justify-end">
        <div className="max-w-[80%] whitespace-pre-wrap break-words rounded-2xl rounded-br-md bg-gradient-to-br from-blue-600 to-indigo-600 px-4 py-2.5 text-sm leading-relaxed text-white shadow-md shadow-blue-500/20">
          {msg.content}
        </div>
      </div>
    );
  }
  return (
    <div className="flex gap-3">
      <span className="mt-0.5 flex size-7 shrink-0 items-center justify-center rounded-lg bg-gradient-to-br from-blue-600 to-indigo-600 text-white shadow-sm shadow-blue-500/30">
        <IconSparkles className="size-4" />
      </span>
      <div className="min-w-0 flex-1 space-y-2">
        {(msg.stages?.length || msg.turnSummary) && (
          <StageTimeline
            stages={msg.stages ?? []}
            turnSummary={msg.turnSummary}
            running={!!msg.pending}
            hasContent={!!msg.content || !!(msg.blocks && msg.blocks.length > 0)}
            tools={tools}
          />
        )}
        {msg.blocks && msg.blocks.length > 0 ? (
          <div data-testid="assistant-msg" className="space-y-2 text-sm leading-relaxed text-gray-800">
            {msg.blocks.map((block, idx) =>
              block.type === "text" ? (
                <div key={idx}>
                  <Markdown text={block.text} />
                  {msg.pending && idx === msg.blocks!.length - 1 && (
                    <span className="ml-0.5 inline-block h-4 w-[2px] animate-pulse rounded bg-blue-500 align-text-bottom" />
                  )}
                </div>
              ) : (
                <FileCards key={block.file.file_id || idx} files={[block.file]} agentBase={agentBase} onPreviewFile={onPreviewFile} />
              ),
            )}
          </div>
        ) : (
          <div data-testid="assistant-msg" className="text-sm leading-relaxed text-gray-800">
            {msg.content ? (
              <>
                <Markdown text={msg.content} />
                {msg.pending && <span className="ml-0.5 inline-block h-4 w-[2px] animate-pulse rounded bg-blue-500 align-text-bottom" />}
              </>
            ) : msg.pending ? (
              <Thinking />
            ) : null}
          </div>
        )}
        {(() => {
          const blockFileIds = new Set(
            (msg.blocks ?? [])
              .filter((b): b is Extract<NonNullable<ChatMsg["blocks"]>[number], { type: "image" }> => b.type === "image")
              .map((b) => b.file.file_id),
          );
          const remainingFiles = (msg.files ?? []).filter((f) => !blockFileIds.has(f.file_id));
          return remainingFiles.length > 0 ? <FileCards files={remainingFiles} agentBase={agentBase} onPreviewFile={onPreviewFile} archiveUrl={archiveUrl} /> : null;
        })()}
      </div>
    </div>
  );
}

export default memo(MessageItem, (prev, next) =>
  prev.msg === next.msg &&
  prev.agentBase === next.agentBase &&
  sameToolsList(prev.tools, next.tools) &&
  prev.onPreviewFile === next.onPreviewFile &&
  prev.archiveUrl === next.archiveUrl,
);
