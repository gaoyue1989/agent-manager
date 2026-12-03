#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const MARKER_PATTERN = /^<!-- review:(\S+)(?:[ \t]+path="([^"]*)")?(?:[ \t]+line="(\d+)")?[ \t]*-->[ \t]*$/gm;
const LOOSE_MARKER_PATTERN = /<!-- review:(\S*)[^\n]*/;
const NEW_FILE_PATTERN = /^\+\+\+ (.+)$/;
const HUNK_PATTERN = /^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/;

export function parseSpec(markdown) {
  const markers = [...markdown.matchAll(MARKER_PATTERN)];
  const segments = markers.map((marker, index) => ({
    kind: marker[1],
    path: marker[2],
    line: marker[3],
    text: markdown.slice(marker.index + marker[0].length, markers[index + 1]?.index ?? markdown.length).trim(),
  }));
  for (const segment of segments) {
    if (segment.kind !== "body" && segment.kind !== "comment") {
      throw new Error(`未知的 review 标记：${segment.text.match(LOOSE_MARKER_PATTERN)?.[0] ?? `review:${segment.kind}`}`);
    }
    const loose = segment.text.match(LOOSE_MARKER_PATTERN);
    if (loose) {
      throw new Error(`无法解析的 review 标记：${loose[0]}`);
    }
  }
  const bodySegments = segments.filter(segment => segment.kind === "body");
  if (bodySegments.length !== 1) {
    throw new Error("spec 必须有且只有一个 <!-- review:body --> 段");
  }
  if (bodySegments[0].text.length === 0) {
    throw new Error("review body 不能为空");
  }
  const comments = segments.filter(segment => segment.kind === "comment").map(segment => {
    if (!segment.path || !segment.line) {
      throw new Error(`行级评论标记必须同时给出 path="…" 与 line="…"：<!-- review:comment path="${segment.path ?? ""}" line="${segment.line ?? ""}" -->`);
    }
    const line = Number(segment.line);
    if (!Number.isInteger(line) || line <= 0) {
      throw new Error(`${segment.path}:${segment.line} 的行号必须是正整数`);
    }
    if (segment.text.length === 0) {
      throw new Error(`行级评论正文不能为空：${segment.path}:${line}`);
    }
    return { path: segment.path, line, body: segment.text };
  });
  return { body: bodySegments[0].text, comments };
}

function toNewPath(newFileHeader) {
  if (newFileHeader === "/dev/null") {
    return null;
  }
  const unquoted = newFileHeader.replace(/^"|"$/g, "");
  return unquoted.startsWith("b/") ? unquoted.slice(2) : unquoted;
}

export function commentableLines(unifiedDiff) {
  const result = new Map();
  let currentPath = null;
  let remainingOld = 0;
  let remainingNew = 0;
  for (const line of unifiedDiff.split("\n")) {
    if (remainingOld > 0 || remainingNew > 0) {
      if (line.startsWith("+")) {
        remainingNew -= 1;
      } else if (line.startsWith("-")) {
        remainingOld -= 1;
      } else if (!line.startsWith("\\")) {
        remainingOld -= 1;
        remainingNew -= 1;
      }
      continue;
    }
    const newFile = line.match(NEW_FILE_PATTERN);
    if (newFile) {
      currentPath = toNewPath(newFile[1]);
      continue;
    }
    const hunk = line.match(HUNK_PATTERN);
    if (!hunk || currentPath === null) {
      continue;
    }
    remainingOld = Number(hunk[2] ?? 1);
    remainingNew = Number(hunk[4] ?? 1);
    if (remainingNew === 0) {
      continue;
    }
    const start = Number(hunk[3]);
    const lines = result.get(currentPath) ?? new Set();
    for (let number = start; number < start + remainingNew; number += 1) {
      lines.add(number);
    }
    result.set(currentPath, lines);
  }
  return result;
}

function commentableHint(lines, target) {
  const sorted = [...lines].sort((a, b) => a - b);
  const ranges = [];
  let rangeStart = sorted[0];
  let previous = sorted[0];
  let nearest = sorted[0];
  for (const number of sorted) {
    if (Math.abs(number - target) < Math.abs(nearest - target)) {
      nearest = number;
    }
    if (number > previous + 1) {
      ranges.push(rangeStart === previous ? `${rangeStart}` : `${rangeStart}-${previous}`);
      rangeStart = number;
    }
    previous = number;
  }
  ranges.push(rangeStart === previous ? `${rangeStart}` : `${rangeStart}-${previous}`);
  return `可评论行 ${ranges.join(", ")}，最近的是第 ${nearest} 行`;
}

export function validateComments(spec, commentable) {
  const violations = [];
  for (const comment of spec.comments) {
    const lines = commentable.get(comment.path);
    if (!lines) {
      violations.push(`${comment.path}:${comment.line} 所在文件不在本 PR 的 diff 里；存量代码的问题请写进 body，用 path:line 文本引用`);
      continue;
    }
    if (!lines.has(comment.line)) {
      violations.push(`${comment.path}:${comment.line} 不在 diff hunk 内；${commentableHint(lines, comment.line)}`);
    }
  }
  return violations;
}

export function buildPayload(spec, headSha, event) {
  return {
    commit_id: headSha,
    event,
    body: spec.body,
    comments: spec.comments.map(comment => ({
      path: comment.path,
      line: comment.line,
      side: "RIGHT",
      body: comment.body,
    })),
  };
}

const VALUE_OPTIONS = { "--repo": "repo", "--base": "base", "--event": "event", "--repo-dir": "repoDir" };

function parseArgs(argv) {
  const options = { dryRun: false, fetch: true, base: "master", event: "COMMENT", repoDir: "." };
  const positional = [];
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--dry-run") {
      options.dryRun = true;
    } else if (arg === "--no-fetch") {
      options.fetch = false;
    } else if (Object.hasOwn(VALUE_OPTIONS, arg)) {
      const value = argv[index + 1];
      if (value === undefined) {
        throw new Error(`${arg} 缺少参数值`);
      }
      options[VALUE_OPTIONS[arg]] = value;
      index += 1;
    } else {
      positional.push(arg);
    }
  }
  if (positional.length !== 2) {
    throw new Error("用法：node post-review.mjs <pr编号> <spec.md> [--repo owner/name] [--base master] [--event COMMENT] [--dry-run] [--no-fetch] [--repo-dir <git目录>]");
  }
  return { pr: positional[0], specPath: positional[1], options };
}

function gh(args, input) {
  return execFileSync("gh", args, { encoding: "utf-8", input });
}

function git(options, args) {
  return execFileSync("git", args, { cwd: options.repoDir, encoding: "utf-8" });
}

function main(argv) {
  const { pr, specPath, options } = parseArgs(argv);
  if (!/^\d+$/.test(String(pr))) {
    throw new Error(`非法 PR 号：${pr}`);
  }
  const repo = options.repo ?? gh(["repo", "view", "--json", "nameWithOwner", "--jq", ".nameWithOwner"]).trim();
  const pull = JSON.parse(gh(["pr", "view", pr, "--repo", repo, "--json", "state,headRefOid,headRefName"]));
  if (pull.state !== "OPEN") {
    throw new Error(`PR #${pr} 不是 open 状态（${pull.state}）`);
  }
  if (!/^[0-9a-f]{40}$/i.test(String(pull.headRefOid ?? ""))) {
    throw new Error(`非法 headRefOid：${pull.headRefOid}`);
  }
  if (options.fetch) {
    git(options, ["fetch", "origin", "--", `refs/pull/${pr}/head`]);
  }
  try {
    git(options, ["cat-file", "-e", `${pull.headRefOid}^{commit}`]);
  } catch {
    throw new Error(`本地没有提交 ${pull.headRefOid.slice(0, 8)}，请先 git fetch origin -- refs/pull/${pr}/head`);
  }
  const baseSha = git(options, ["merge-base", `origin/${options.base}`, pull.headRefOid]).trim();
  const unifiedDiff = git(options, ["-c", "core.quotepath=false", "diff", "--no-color", "--no-ext-diff", "-U3", baseSha, pull.headRefOid]);
  const spec = parseSpec(readFileSync(specPath, "utf-8"));
  const violations = validateComments(spec, commentableLines(unifiedDiff));
  if (violations.length > 0) {
    for (const violation of violations) {
      console.error(`✗ ${violation}`);
    }
    process.exitCode = 1;
    return;
  }
  console.error(`✓ head ${pull.headRefOid.slice(0, 8)}：body ${spec.body.length} 字，行级评论 ${spec.comments.length} 条，行号全部落在 diff hunk 内`);
  if (options.dryRun) {
    return;
  }
  const payload = buildPayload(spec, pull.headRefOid, options.event);
  let review;
  try {
    review = JSON.parse(gh(["api", "-X", "POST", `repos/${repo}/pulls/${pr}/reviews`, "--input", "-"], JSON.stringify(payload)));
  } catch (error) {
    throw new Error(`发布 review 失败：${error.stderr ?? error.message}`);
  }
  const landed = JSON.parse(gh(["api", `repos/${repo}/pulls/${pr}/reviews/${review.id}/comments?per_page=100`]));
  console.log(review.html_url);
  console.error(`已落地行级评论 ${landed.length} 条（event=${options.event}）`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    main(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
