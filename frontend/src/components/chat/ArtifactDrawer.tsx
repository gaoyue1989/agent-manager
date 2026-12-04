"use client";

import { useEffect, useMemo, useRef, useState } from "react";
import SyntaxHighlighter from "react-syntax-highlighter/dist/esm/prism";
import { oneLight } from "react-syntax-highlighter/dist/esm/styles/prism";
import Markdown from "./Markdown";
import type { FileCard } from "./types";
import {
  buildArchiveUrl,
  isArchivableFile,
  classifyArtifactPreview,
  getExtension,
  isSameOriginArtifactUrl,
  parseDelimitedPreview,
  PREVIEW_MAX_BYTES,
  resolveArtifactUrl,
  resolveCodeLanguage,
} from "@/lib/artifact-preview";
import { isSafeFileDownloadUrl, isSafeInlineImageUrl } from "@/lib/assistant-events";
import { copyToClipboard } from "@/lib/clipboard";
import { IconCheck, IconDownload, IconFileText, IconImage, IconLoader, IconX } from "./icons";

type Props = {
  files: FileCard[];
  activeFileId: string | null;
  agentBase: string;
  sessionId: string;
  onSelectFile: (fileId: string) => void;
  onClose: () => void;
};

async function readPreviewBytes(res: Response, maxBytes: number): Promise<{ bytes: Uint8Array; hitCap: boolean }> {
  const reader = res.body?.getReader();
  if (!reader) {
    const buf = new Uint8Array(await res.arrayBuffer());
    if (buf.byteLength > maxBytes) {
      return { bytes: buf.subarray(0, maxBytes), hitCap: true };
    }
    return { bytes: buf, hitCap: false };
  }
  const chunks: Uint8Array[] = [];
  let total = 0;
  let hitCap = false;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    if (!value || value.byteLength === 0) continue;
    if (total + value.byteLength > maxBytes) {
      const remaining = maxBytes - total;
      if (remaining > 0) {
        chunks.push(value.subarray(0, remaining));
        total += remaining;
      }
      hitCap = true;
      await reader.cancel().catch(() => {});
      break;
    }
    chunks.push(value);
    total += value.byteLength;
  }
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const c of chunks) {
    merged.set(c, offset);
    offset += c.byteLength;
  }
  return { bytes: merged, hitCap };
}

export default function ArtifactDrawer({
  files,
  activeFileId,
  agentBase,
  sessionId,
  onSelectFile,
  onClose,
}: Props) {
  const [tab, setTab] = useState<"preview" | "list">("preview");
  const [showSource, setShowSource] = useState(false);
  const [textContent, setTextContent] = useState<string | null>(null);
  const [truncatedBytes, setTruncatedBytes] = useState(false);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const activeFile = useMemo(
    () => files.find((f) => f.file_id === activeFileId) ?? files[files.length - 1] ?? null,
    [files, activeFileId],
  );

  const kind = activeFile ? classifyArtifactPreview(activeFile.file_name, activeFile.mime_type) : "binary";
  const safeValidator = kind === "image" ? isSafeInlineImageUrl : isSafeFileDownloadUrl;
  const inlineUrl = activeFile ? resolveArtifactUrl(activeFile.download_url, agentBase, true, safeValidator) : null;
  const downloadUrl = activeFile ? resolveArtifactUrl(activeFile.download_url, agentBase, false, isSafeFileDownloadUrl) : null;
  const archivableCount = files.filter((f) => isArchivableFile(f)).length;
  const archiveUrl = archivableCount >= 2 ? buildArchiveUrl(agentBase, sessionId) : null;
  const isSameOriginPdf = kind === "pdf" && Boolean(inlineUrl && isSameOriginArtifactUrl(inlineUrl));

  const needsTextFetch = Boolean(
    activeFile &&
      inlineUrl &&
      (kind === "markdown" || kind === "code" || kind === "text" || kind === "csv" || (kind === "html" && showSource)),
  );

  useEffect(() => {
    setShowSource(false);
    setCopied(false);
    if (copyTimerRef.current) {
      clearTimeout(copyTimerRef.current);
      copyTimerRef.current = null;
    }
  }, [activeFile?.file_id]);

  useEffect(() => {
    return () => {
      if (copyTimerRef.current) clearTimeout(copyTimerRef.current);
    };
  }, []);

  useEffect(() => {
    setTextContent(null);
    setTruncatedBytes(false);
    setLoadError(null);
    if (!needsTextFetch || !inlineUrl) {
      setLoading(false);
      return;
    }
    const ctrl = new AbortController();
    setLoading(true);
    const sameOrigin = isSameOriginArtifactUrl(inlineUrl);
    const useRange = sameOrigin && (activeFile?.size ?? 0) > 0;
    const init: RequestInit = useRange
      ? { signal: ctrl.signal, headers: { Range: `bytes=0-${PREVIEW_MAX_BYTES - 1}` } }
      : { signal: ctrl.signal };
    fetch(inlineUrl, init)
      .then(async (res) => {
        if (res.status === 416 && (activeFile?.size ?? 0) === 0) {
          if (ctrl.signal.aborted) return;
          setTextContent("");
          setTruncatedBytes(false);
          return;
        }
        if (!res.ok && res.status !== 206) {
          throw new Error(`HTTP ${res.status}`);
        }
        const contentRange = res.headers.get("Content-Range") ?? "";
        const match = /bytes\s+\d+-(\d+)\/(\d+)/i.exec(contentRange);
        const rangeTruncated = match ? Number(match[1]) + 1 < Number(match[2]) : false;
        const { bytes, hitCap } = await readPreviewBytes(res, PREVIEW_MAX_BYTES);
        if (ctrl.signal.aborted) return;
        const isTruncated = rangeTruncated || hitCap;
        const text = new TextDecoder("utf-8").decode(bytes, { stream: isTruncated });
        if (ctrl.signal.aborted) return;
        setTextContent(text);
        setTruncatedBytes(isTruncated);
      })
      .catch((err) => {
        if (!ctrl.signal.aborted) {
          setLoadError(err instanceof Error ? err.message : "加载失败");
        }
      })
      .finally(() => {
        if (!ctrl.signal.aborted) {
          setLoading(false);
        }
      });
    return () => ctrl.abort();
  }, [needsTextFetch, inlineUrl]);

  const tableData = useMemo(() => {
    if (kind !== "csv" || textContent === null || !activeFile) return null;
    const ext = getExtension(activeFile.file_name);
    const mime = (activeFile.mime_type ?? "").toLowerCase().split(";")[0].trim();
    const delim = ext === "tsv" || mime === "text/tab-separated-values" ? "\t" : ",";
    const parsed = parseDelimitedPreview(textContent, delim);
    if (truncatedBytes && !parsed.truncatedRows && parsed.rows.length > 1) {
      return { rows: parsed.rows.slice(0, -1), truncatedRows: parsed.truncatedRows };
    }
    return parsed;
  }, [kind, textContent, activeFile, truncatedBytes]);

  const handleCopy = async () => {
    if (!textContent) return;
    const res = await copyToClipboard(textContent);
    if (!res.ok) {
      setCopied(false);
      return;
    }
    setCopied(true);
    if (copyTimerRef.current) clearTimeout(copyTimerRef.current);
    copyTimerRef.current = setTimeout(() => {
      setCopied(false);
      copyTimerRef.current = null;
    }, 1500);
  };

  return (
    <aside
      data-testid="artifact-drawer"
      className="flex w-[440px] max-w-[50vw] shrink-0 flex-col border-l border-gray-200/80 bg-white/95 backdrop-blur"
    >
      <div className="flex items-center gap-2 border-b border-gray-100 px-4 py-2.5">
        <div className="flex items-center gap-1 rounded-lg bg-gray-100/80 p-0.5 text-xs">
          <button
            type="button"
            onClick={() => setTab("preview")}
            className={`rounded-md px-2.5 py-1 transition ${
              tab === "preview" ? "bg-white font-medium text-gray-800 shadow-sm" : "text-gray-500 hover:text-gray-700"
            }`}
          >
            预览
          </button>
          <button
            type="button"
            onClick={() => setTab("list")}
            className={`rounded-md px-2.5 py-1 transition ${
              tab === "list" ? "bg-white font-medium text-gray-800 shadow-sm" : "text-gray-500 hover:text-gray-700"
            }`}
          >
            全部产物 ({files.length})
          </button>
        </div>
        {archiveUrl && (
          <a
            href={archiveUrl}
            download
            data-testid="artifact-archive-download"
            className="ml-auto inline-flex items-center gap-1 rounded-md border border-gray-200 px-2 py-1 text-[11px] text-gray-600 transition hover:border-blue-300 hover:text-blue-600"
          >
            <IconDownload className="size-3" />
            打包下载
          </a>
        )}
        <button
          type="button"
          onClick={onClose}
          aria-label="关闭产物面板"
          className={`${archiveUrl ? "" : "ml-auto"} rounded-md p-1 text-gray-400 transition hover:bg-gray-100 hover:text-gray-600`}
        >
          <IconX className="size-4" />
        </button>
      </div>

      {tab === "list" ? (
        <div className="flex-1 overflow-y-auto p-3">
          <ul className="space-y-1.5">
            {files.map((f) => {
              const selected = activeFile?.file_id === f.file_id;
              const isImg = f.mime_type?.startsWith("image/");
              return (
                <li key={f.file_id}>
                  <button
                    type="button"
                    onClick={() => {
                      onSelectFile(f.file_id);
                      setTab("preview");
                    }}
                    className={`flex w-full items-center gap-2.5 rounded-lg px-3 py-2 text-left transition ${
                      selected ? "bg-blue-50 text-blue-700" : "hover:bg-gray-50 text-gray-700"
                    }`}
                  >
                    <span className="flex size-7 shrink-0 items-center justify-center rounded-md bg-white text-blue-600 shadow-sm">
                      {isImg ? <IconImage className="size-4" /> : <IconFileText className="size-4" />}
                    </span>
                    <span className="min-w-0 flex-1">
                      <span className="block truncate text-xs font-medium">{f.file_name}</span>
                      <span className="block text-[11px] text-gray-400">
                        {f.size > 0 ? `${(f.size / 1024).toFixed(1)} KB · ` : ""}
                        {f.mime_type || "file"}
                      </span>
                    </span>
                  </button>
                </li>
              );
            })}
          </ul>
        </div>
      ) : !activeFile ? (
        <div className="flex flex-1 items-center justify-center text-xs text-gray-400">暂无产物</div>
      ) : (
        <>
          <div className="flex items-center gap-2 border-b border-gray-100 bg-gray-50/60 px-4 py-2">
            <div className="min-w-0 flex-1">
              <p className="truncate text-xs font-medium text-gray-800">{activeFile.file_name}</p>
              <p className="text-[11px] text-gray-400">
                {activeFile.size > 0 ? `${(activeFile.size / 1024).toFixed(1)} KB · ` : ""}
                {activeFile.mime_type}
              </p>
            </div>
            {(kind === "markdown" || kind === "html") && (
              <button
                type="button"
                onClick={() => setShowSource((v) => !v)}
                className="rounded-md border border-gray-200 bg-white px-2 py-1 text-[11px] text-gray-600 hover:border-blue-300 hover:text-blue-600"
              >
                {showSource ? "渲染" : "源码"}
              </button>
            )}
            {textContent !== null && (
              <button
                type="button"
                onClick={handleCopy}
                className="inline-flex items-center gap-1 rounded-md border border-gray-200 bg-white px-2 py-1 text-[11px] text-gray-600 hover:border-blue-300 hover:text-blue-600"
              >
                {copied && <IconCheck className="size-3 text-emerald-600" />}
                {copied ? "已复制" : "复制"}
              </button>
            )}
            {downloadUrl && (
              <a
                href={downloadUrl}
                download={activeFile.file_name}
                className="inline-flex items-center gap-1 rounded-md bg-blue-600 px-2.5 py-1 text-[11px] text-white hover:bg-blue-700"
              >
                <IconDownload className="size-3" />
                下载
              </a>
            )}
          </div>

          {truncatedBytes && (
            <div className="border-b border-amber-100 bg-amber-50 px-4 py-1.5 text-[11px] text-amber-700">
              文件较大，当前仅预览前 512 KB，完整内容请点击右上角下载。
            </div>
          )}

          <div className="flex-1 overflow-auto">
            {loading ? (
              <div className="flex h-full items-center justify-center">
                <IconLoader className="size-5 animate-spin text-gray-300" />
              </div>
            ) : loadError ? (
              <div className="flex h-full flex-col items-center justify-center gap-2 p-6 text-center text-xs text-gray-500">
                <p>预览加载失败：{loadError}</p>
              </div>
            ) : kind === "pdf" && isSameOriginPdf && inlineUrl ? (
              <iframe src={inlineUrl} title={activeFile.file_name} className="h-full w-full border-0" />
            ) : kind === "pdf" && downloadUrl ? (
              <div className="flex h-full flex-col items-center justify-center gap-3 p-6 text-center">
                <IconFileText className="size-10 text-gray-300" />
                <p className="text-xs text-gray-500">外部 PDF 链接不支持内嵌预览，请在新标签页打开或下载查看</p>
                <a
                  href={downloadUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex items-center gap-1.5 rounded-lg bg-blue-600 px-3 py-1.5 text-xs text-white hover:bg-blue-700"
                >
                  新标签打开
                </a>
              </div>
            ) : kind === "image" && inlineUrl ? (
              <div className="flex min-h-full items-center justify-center bg-gray-50/50 p-4">
                <img src={inlineUrl} alt={activeFile.file_name} className="max-h-full max-w-full rounded-lg shadow-sm" />
              </div>
            ) : kind === "html" && !showSource && inlineUrl ? (
              <iframe sandbox="" src={inlineUrl} title={activeFile.file_name} className="h-full w-full border-0 bg-white" />
            ) : kind === "markdown" && !showSource && textContent !== null ? (
              <div className="p-4 text-sm leading-relaxed text-gray-800">
                <Markdown text={textContent} />
              </div>
            ) : kind === "csv" && tableData && tableData.rows.length > 0 ? (
              <div className="p-3">
                <div className="overflow-x-auto rounded-lg border border-gray-200">
                  <table className="min-w-full divide-y divide-gray-200 text-xs">
                    <thead className="bg-gray-50">
                      <tr>
                        {tableData.rows[0].map((cell, ci) => (
                          <th key={ci} className="whitespace-nowrap px-3 py-2 text-left font-medium text-gray-700">
                            {cell}
                          </th>
                        ))}
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-gray-100 bg-white">
                      {tableData.rows.slice(1).map((row, ri) => (
                        <tr key={ri} className="hover:bg-gray-50/70">
                          {row.map((cell, ci) => (
                            <td key={ci} className="whitespace-nowrap px-3 py-1.5 text-gray-600">
                              {cell}
                            </td>
                          ))}
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                {tableData.truncatedRows && (
                  <p className="mt-2 text-center text-[11px] text-gray-400">仅展示前 500 行，完整数据请下载查看</p>
                )}
              </div>
            ) : kind === "csv" && textContent !== null ? (
              <div className="flex h-full items-center justify-center p-6 text-xs text-gray-400">文件内容为空</div>
            ) : (kind === "code" || kind === "text" || showSource) && textContent !== null ? (
              <SyntaxHighlighter
                language={resolveCodeLanguage(activeFile.file_name)}
                style={oneLight}
                showLineNumbers
                customStyle={{ margin: 0, minHeight: "100%", fontSize: "12px", background: "transparent" }}
              >
                {textContent}
              </SyntaxHighlighter>
            ) : (
              <div className="flex h-full flex-col items-center justify-center gap-3 p-6 text-center">
                <IconFileText className="size-10 text-gray-300" />
                <p className="text-xs text-gray-500">该格式暂不支持在线预览，请下载到本地查看</p>
                {downloadUrl && (
                  <a
                    href={downloadUrl}
                    download={activeFile.file_name}
                    className="inline-flex items-center gap-1.5 rounded-lg bg-blue-600 px-3 py-1.5 text-xs text-white hover:bg-blue-700"
                  >
                    <IconDownload className="size-3.5" />
                    下载文件
                  </a>
                )}
              </div>
            )}
          </div>
        </>
      )}
    </aside>
  );
}
