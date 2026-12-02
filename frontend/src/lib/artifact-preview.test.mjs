import test from "node:test";
import assert from "node:assert/strict";
import { isSafeFileDownloadUrl } from "./assistant-events.ts";
import {
  buildArchiveUrl,
  classifyArtifactPreview,
  isSameOriginArtifactUrl,
  parseDelimitedPreview,
  resolveArtifactUrl,
  resolveCodeLanguage,
} from "./artifact-preview.ts";

test("classifyArtifactPreview routes pdf, markdown, html, csv, code, image and binary", () => {
  assert.equal(classifyArtifactPreview("report.pdf", "application/pdf"), "pdf");
  assert.equal(classifyArtifactPreview("report.pdf", "text/html"), "html");
  assert.equal(classifyArtifactPreview("report.pdf", "image/svg+xml"), "html");
  assert.equal(classifyArtifactPreview("notes.md", "text/markdown"), "markdown");
  assert.equal(classifyArtifactPreview("page.html", "text/html"), "html");
  assert.equal(classifyArtifactPreview("icon.svg", "image/svg+xml"), "html");
  assert.equal(classifyArtifactPreview("data.csv", "text/csv"), "csv");
  assert.equal(classifyArtifactPreview("app.py", "text/x-python"), "code");
  assert.equal(classifyArtifactPreview("photo.png", "image/png"), "image");
  assert.equal(classifyArtifactPreview("photo.webp"), "image");
  assert.equal(classifyArtifactPreview("pkg.zip", "application/zip"), "binary");
  assert.equal(resolveCodeLanguage("main.tsx"), "tsx");
  assert.equal(resolveCodeLanguage("diagram.svg"), "xml");
});

test("resolveArtifactUrl rejects unsafe urls and appends inline param only on same-origin", () => {
  assert.equal(isSameOriginArtifactUrl("/files/f1"), true);
  assert.equal(isSameOriginArtifactUrl("/agent/a/files/f1"), true);
  assert.equal(isSameOriginArtifactUrl("https://oss.example.com/a.pdf?Signature=abc"), false);
  assert.equal(resolveArtifactUrl("/files/f1", "/agent/a", true, isSafeFileDownloadUrl), "/agent/a/files/f1?inline=1");
  assert.equal(resolveArtifactUrl("/files/f1#page=2", "/agent/a", true, isSafeFileDownloadUrl), "/agent/a/files/f1?inline=1#page=2");
  assert.equal(resolveArtifactUrl("https://oss.example.com/a.pdf?Signature=abc", "/agent/a", true, isSafeFileDownloadUrl), "https://oss.example.com/a.pdf?Signature=abc");
  assert.equal(resolveArtifactUrl("/files/f1", "/agent/a", false, isSafeFileDownloadUrl), "/agent/a/files/f1");
  assert.equal(resolveArtifactUrl("//evil.example/files/f1", "/agent/a", true, isSafeFileDownloadUrl), null);
  assert.equal(resolveArtifactUrl("/files/../secret", "/agent/a", true, isSafeFileDownloadUrl), null);
  assert.equal(buildArchiveUrl("/agent/a", "sid-1"), "/agent/a/threads/sid-1/files/archive");
  assert.equal(buildArchiveUrl("/agent/a", "sid-1", "r-1"), "/agent/a/threads/sid-1/files/archive?replyId=r-1");
});

test("parseDelimitedPreview handles BOM, quoted fields and row cap", () => {
  const csv = '\uFEFF"name",note\n"Alice","hello, ""world"""\nBob,ok\n';
  const parsed = parseDelimitedPreview(csv, ",", 2);
  assert.equal(parsed.truncatedRows, true);
  assert.equal(parsed.rows.length, 2);
  assert.deepEqual(parsed.rows[0], ["name", "note"]);
  assert.deepEqual(parsed.rows[1], ["Alice", 'hello, "world"']);
});
