#!/usr/bin/env node
/**
 * Chrome 90 最低版本兼容性门禁脚本：
 * 扫描 `next build` 产出的 `.next/static/chunks/` JS 与 CSS 文件，拦截会阻断 Chrome 90 解析或导致布局异常的语法特性。
 *
 * Chrome 90（2021-04）完整支持 ES2021 以及 ES2022 中的类字段（含私有静态字段，Chrome 74+）与顶层 await（Chrome 89+），
 * 但不支持以下 ES2022+ 语法：
 *   - 类静态初始化块 `static { ... }`（Chrome 94+）
 *   - 私有字段 `in` 检测 `#x in obj`（Chrome 91+）
 *   - RegExp `/v` 标志（Chrome 112+）
 *   - ES2023+ 新语法（如 import attributes `with { ... }` 等）
 */
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const acorn = require("acorn");

const chunksDir = path.resolve(process.cwd(), ".next/static/chunks");
if (!fs.existsSync(chunksDir)) {
  console.error(`[check-chrome90-compat] 未找到构建产物目录: ${chunksDir}，请先执行 npm run build`);
  process.exit(1);
}

const entries = fs.readdirSync(chunksDir).sort();
const jsFiles = entries.filter((f) => f.endsWith(".js"));
const cssFiles = entries.filter((f) => f.endsWith(".css"));

if (jsFiles.length === 0) {
  console.error(`[check-chrome90-compat] ${chunksDir} 下无 JS chunk，构建可能未完成`);
  process.exit(1);
}

const issues = [];

for (const file of jsFiles) {
  const code = fs.readFileSync(path.join(chunksDir, file), "utf8");
  let ast;
  try {
    ast = acorn.parse(code, { ecmaVersion: 2022, sourceType: "script" });
  } catch (err) {
    try {
      ast = acorn.parse(code, { ecmaVersion: 2022, sourceType: "module" });
    } catch {
      const pos = err.pos ?? 0;
      const snippet = code.slice(Math.max(0, pos - 40), Math.min(code.length, pos + 60)).replace(/\n/g, " ");
      issues.push(`[JS 解析失败 > ES2022] ${file}: ${err.message} | ...${snippet}...`);
      continue;
    }
  }

  const stack = [ast];
  while (stack.length > 0) {
    const node = stack.pop();
    if (!node || typeof node !== "object") continue;

    if (node.type === "StaticBlock") {
      const snippet = code.slice(Math.max(0, node.start - 30), Math.min(code.length, node.end + 20)).replace(/\n/g, " ");
      issues.push(`[JS StaticBlock (Chrome 94+)] ${file}: ...${snippet}...`);
    } else if (
      node.type === "BinaryExpression" &&
      node.operator === "in" &&
      node.left?.type === "PrivateIdentifier"
    ) {
      const snippet = code.slice(node.start, node.end).replace(/\n/g, " ");
      issues.push(`[JS Private 'in' (Chrome 91+)] ${file}: ${snippet}`);
    } else if (node.type === "Literal" && node.regex?.flags?.includes("v")) {
      issues.push(`[JS RegExp /v flag (Chrome 112+)] ${file}: ${code.slice(node.start, node.end)}`);
    }

    for (const key of Object.keys(node)) {
      const val = node[key];
      if (Array.isArray(val)) {
        for (const item of val) {
          if (item && typeof item.type === "string") stack.push(item);
        }
      } else if (val && typeof val.type === "string") {
        stack.push(val);
      }
    }
  }
}

const forbiddenCss = [
  { label: "CSS :has() (Chrome 105+)", re: /:has\(/ },
  { label: "CSS @layer (Chrome 99+)", re: /@layer\b/ },
  { label: "CSS @container (Chrome 105+)", re: /@container\b/ },
  { label: "CSS color-mix() (Chrome 111+)", re: /color-mix\(/ },
  { label: "CSS oklch()/oklab() (Chrome 111+)", re: /okl(?:ch|ab)\(/ },
  { label: "CSS dvh/svh/lvh (Chrome 108+)", re: /\d+[dsl]vh\b/ },
];

for (const file of cssFiles) {
  const css = fs.readFileSync(path.join(chunksDir, file), "utf8");
  for (const rule of forbiddenCss) {
    const match = rule.re.exec(css);
    if (match) {
      const idx = match.index;
      const snippet = css.slice(Math.max(0, idx - 30), Math.min(css.length, idx + 50)).replace(/\n/g, " ");
      issues.push(`[${rule.label}] ${file}: ...${snippet}...`);
    }
  }
}

if (issues.length > 0) {
  console.error(`[check-chrome90-compat] 发现 ${issues.length} 处 Chrome 90 不兼容项：`);
  for (const item of issues) console.error(`  - ${item}`);
  process.exit(1);
}

console.log(
  `[check-chrome90-compat] PASS: 已扫描 ${jsFiles.length} 个 JS chunk、${cssFiles.length} 个 CSS chunk，全部满足 Chrome 90 兼容基线。`,
);
