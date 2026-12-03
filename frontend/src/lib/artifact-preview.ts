export type ArtifactPreviewKind =
  | "pdf"
  | "image"
  | "markdown"
  | "html"
  | "csv"
  | "code"
  | "text"
  | "binary";

export const PREVIEW_MAX_BYTES = 512 * 1024;
export const MAX_TABLE_PREVIEW_ROWS = 500;

const CODE_EXT_LANG: Record<string, string> = {
  py: "python",
  js: "javascript",
  mjs: "javascript",
  jsx: "jsx",
  ts: "typescript",
  tsx: "tsx",
  java: "java",
  go: "go",
  rs: "rust",
  sh: "bash",
  bash: "bash",
  sql: "sql",
  json: "json",
  yaml: "yaml",
  yml: "yaml",
  xml: "xml",
  svg: "xml",
  css: "css",
  html: "html",
  htm: "html",
  c: "c",
  cpp: "cpp",
  h: "c",
};

const IMAGE_EXTS = new Set(["png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "avif"]);

export function getExtension(fileName: string): string {
  const base = (fileName || "").split(/[\\/]/).pop() ?? "";
  const dot = base.lastIndexOf(".");
  if (dot <= 0 || dot === base.length - 1) return "";
  return base.slice(dot + 1).toLowerCase();
}

export function resolveCodeLanguage(fileName: string): string {
  return CODE_EXT_LANG[getExtension(fileName)] ?? "text";
}

export function isSameOriginArtifactUrl(url: string): boolean {
  const trimmed = (url ?? "").trim();
  if (!trimmed || trimmed.startsWith("//")) return false;
  if (trimmed.startsWith("/files/")) return true;
  if (trimmed.startsWith("/agent/")) {
    const pathOnly = trimmed.split(/[?#]/)[0];
    return pathOnly.includes("/files/");
  }
  return false;
}

export function classifyArtifactPreview(fileName: string, mimeType?: string): ArtifactPreviewKind {
  const mime = (mimeType ?? "").toLowerCase().split(";")[0].trim();
  const ext = getExtension(fileName);

  if (mime === "text/html" || mime === "application/xhtml+xml" || mime === "image/svg+xml") return "html";
  if (mime === "application/pdf" || ((!mime || mime === "application/octet-stream") && ext === "pdf")) return "pdf";
  if (mime.startsWith("image/") || (!mime && IMAGE_EXTS.has(ext)) || (mime === "application/octet-stream" && IMAGE_EXTS.has(ext))) {
    return "image";
  }
  if (ext === "svg" && (!mime || mime === "application/octet-stream" || mime === "text/plain")) return "html";
  if ((ext === "html" || ext === "htm") && (!mime || mime === "application/octet-stream" || mime === "text/plain")) return "html";
  if (mime === "text/markdown" || ext === "md" || ext === "markdown") return "markdown";
  if (mime === "text/csv" || mime === "text/tab-separated-values" || ext === "csv" || ext === "tsv") {
    return "csv";
  }
  if (ext in CODE_EXT_LANG || mime === "application/json" || mime === "application/xml" || mime === "text/xml") {
    return "code";
  }
  if (mime.startsWith("text/") || ext === "txt" || ext === "log") return "text";
  return "binary";
}

export function resolveArtifactUrl(
  downloadUrl: string,
  agentBase: string,
  inline: boolean,
  isSafeUrl: (url: string) => boolean,
): string | null {
  const trimmed = (downloadUrl ?? "").trim();
  if (!isSafeUrl(trimmed)) return null;
  const resolved = trimmed.startsWith("/files/") ? `${agentBase}${trimmed}` : trimmed;
  if (!inline || !isSameOriginArtifactUrl(resolved)) return resolved;
  const hashIdx = resolved.indexOf("#");
  const base = hashIdx >= 0 ? resolved.slice(0, hashIdx) : resolved;
  const fragment = hashIdx >= 0 ? resolved.slice(hashIdx) : "";
  const sep = base.includes("?") ? "&" : "?";
  return `${base}${sep}inline=1${fragment}`;
}

export function isArchivableFile(f: { download_url?: string; storage_type?: string } | null | undefined): boolean {
  if (!f) return false;
  if (f.storage_type === "external") return false;
  const u = (f.download_url ?? "").trim();
  if (!u || /^data:/i.test(u)) return false;
  if (/^https?:\/\//i.test(u)) return false;
  return true;
}

export function buildArchiveUrl(agentBase: string, sessionId: string, replyId?: string): string | null {
  const sid = (sessionId ?? "").trim();
  if (!sid) return null;
  const base = `${agentBase}/threads/${encodeURIComponent(sid)}/files/archive`;
  const rid = (replyId ?? "").trim();
  return rid ? `${base}?replyId=${encodeURIComponent(rid)}` : base;
}

export function parseDelimitedPreview(text: string, delimiter: string, maxRows = MAX_TABLE_PREVIEW_ROWS): {
  rows: string[][];
  truncatedRows: boolean;
} {
  const clean = text.replace(/^\uFEFF/, "");
  const rows: string[][] = [];
  let row: string[] = [];
  let cell = "";
  let inQuotes = false;
  let truncatedRows = false;

  for (let i = 0; i < clean.length; i++) {
    const ch = clean[i];
    if (inQuotes) {
      if (ch === '"') {
        if (clean[i + 1] === '"') {
          cell += '"';
          i++;
        } else {
          inQuotes = false;
        }
      } else {
        cell += ch;
      }
      continue;
    }
    if (ch === '"' && cell.length === 0) {
      inQuotes = true;
    } else if (ch === delimiter) {
      row.push(cell);
      cell = "";
    } else if (ch === "\n" || ch === "\r") {
      if (ch === "\r" && clean[i + 1] === "\n") i++;
      row.push(cell);
      cell = "";
      if (row.some((c) => c.length > 0)) {
        if (rows.length >= maxRows) {
          truncatedRows = true;
          return { rows, truncatedRows };
        }
        rows.push(row);
      }
      row = [];
    } else {
      cell += ch;
    }
  }
  if (cell.length > 0 || row.length > 0) {
    row.push(cell);
    if (rows.length >= maxRows) {
      truncatedRows = true;
    } else if (row.some((c) => c.length > 0)) {
      rows.push(row);
    }
  }
  return { rows, truncatedRows };
}
