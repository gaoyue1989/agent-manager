#!/usr/bin/env node
/**
 * mock LLM 回放引擎（e2e-ci-plan §4.1.2）：响应体一律来自真实 LLM 录制件回放，
 * 场景标记只做路由；slow/hang 是回放时序包装，不改写 chunk 内容。
 *
 * 端点：
 *   POST /v1/chat/completions   回放（stream: 逐 chunk 原文重发；非 stream: body 原文）
 *   GET  /stats                 调用记录（messages 摘要 + systemContent，M5/S3/F2 断言依据）
 *   POST /reset                 清空调用记录与会话内调用游标
 *   GET  /health
 *
 * 环境：
 *   MOCK_LLM_PORT=18081  MOCK_LLM_FIXTURES=<fixtures/llm 目录>
 *   MOCK_LLM_ALLOW_SYNTH=1（仅本地排障：缺夹具时回落合成响应并打标 synthesized）
 */
import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const PORT = Number(process.env.MOCK_LLM_PORT ?? 18081);
const FIXTURES = process.env.MOCK_LLM_FIXTURES
  ?? path.join(path.dirname(fileURLToPath(import.meta.url)), 'fixtures', 'llm');
const ALLOW_SYNTH = process.env.MOCK_LLM_ALLOW_SYNTH === '1';

// 场景标记 → 夹具名（e2e-ci-plan §4.1.3 场景路由表）
const MARKER_MAP = {
  'plain': 'plain', 'remember': 'remember', 'recall': 'recall',
  'tool:echo': 'tool-echo', 'tool:time': 'tool-time', 'tool:write': 'tool-write', 'tool:read': 'tool-read',
  'file:deliver': 'file-deliver', 'file:present': 'file-present',
  'oaf:package': 'oaf-package', 'tool:mcp_echo': 'tool-mcp-echo',
  'hitl:submit': 'hitl-submit', 'mcpapp:form': 'mcpapp-form',
  'execute': 'execute', 'execute:fail': 'execute-fail',
  'execute:sleep': 'execute-sleep',   // 并发探针（X20）：execute 真实 sleep {{secs}} 秒
  'tool:write:sb': 'sandbox-write', 'tool:read:sb': 'sandbox-read',
  'sbx-env': 'sandbox-env',   // 沙箱环境变量接口（X-ENV 组）：execute 读 $EXECD_ENVS 注入变量
  'plugin:echo': 'plugin-echo',   // 工具插件冒烟（plugin-smoke.sh）：调插件工具 echo_query
  'proto:lead-spawn': 'proto-lead-spawn',     // 协议多副本 P 组（api-protocol-multi）：lead 调 agent_spawn
  'proto:member-echo': 'proto-member-echo',   // 协议多副本 P 组：member 调 bench_echo 回显
  'direct:render': 'direct-render', 'direct:fail': 'direct-fail', 'direct:empty': 'direct-empty',
  'direct:plain': 'direct-plain', 'direct:submit': 'direct-submit', 'direct:mixed': 'direct-mixed',
  'direct:image': 'direct-image',   // DR9 纯图片直返（issue #492）
  'direct:two-part': 'direct-two-part',   // DR10 多 text 块直返（issue #494）
  'structured': 'structured',               // outputSchema fallback：隐藏 generate_response 工具调用
  'hitl:structured-submit': 'hitl-structured', // ST2（HITL×structured）：挂起轮 submit_application，恢复轮 generate_response
};

// 需要运行时参数的场景：tool_call arguments 整体重写为指定 JSON（{{appId}} → 标记参数）。
// 录制件中 app id 被切分在多个 chunk 片段里，字符串替换不可行，必须在组装语义层整体覆盖。
const ARGS_OVERRIDE = {
  'hitl-submit': '{"application_id": "{{appId}}"}',
  'mcpapp-form': '{"application_id": "{{appId}}"}',
  // X21（issue #345）：present_file 目标路径运行时注入——同一录制件 present 任意沙箱路径
  'file-present': '{"file_path": "{{appId}}"}',
  // ST1：generate_response 隐藏工具的 arguments 固定 JSON（SDK 把用户 schema 包在 response 属性下）；
  // 同时换取每次回放唯一 tool_call id（同会话多轮回放共用冻结 id 会被 SDK 短路复用既有 tool_result，fallback 轮空转）
  'structured': '{"response": {"city": "上海"}}',
  // ST2（HITL×structured）：按调用槽位分别覆盖——0=ask 轮 submit_application（hitl-submit 同形态，
  // 录制件 id 切分在多 chunk 需整体覆盖），1=恢复轮 generate_response。字符串形态仍按原语义作用于全部槽位
  'hitl-structured': { calls: ['{"application_id": "{{appId}}"}', '{"response": {"city": "上海"}}'] },
};

/** 槽位形态取本次回放调用的覆盖 JSON；字符串/未注册返回原值或 null */
function argsOverrideFor(name, callIdx) {
  const o = ARGS_OVERRIDE[name];
  if (typeof o === 'string') return o;
  if (o && Array.isArray(o.calls)) return o.calls[Math.min(callIdx, o.calls.length - 1)] ?? null;
  return null;
}

const cache = new Map(); // name → { mtime, fx }
function fixtureOf(name) {
  const file = path.join(FIXTURES, `${name}.json`);
  if (!fs.existsSync(file)) { cache.delete(name); return null; }
  const mtime = fs.statSync(file).mtimeMs;
  const hit = cache.get(name);
  if (hit && hit.mtime === mtime) return hit.fx; // mtime 变化即重读（录制/策展后无需重启 mock）
  const fx = JSON.parse(fs.readFileSync(file, 'utf8'));
  cache.set(name, { mtime, fx });
  return fx;
}

const stats = { calls: [], count: 0 };
const sessionCursor = new Map(); // sessionKey → 已回放调用数（仅日志观察用，索引按请求形状推导）

function textOfContent(content) {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) return content.map(c => (typeof c === 'text' ? c.text : c?.text ?? '')).join('');
  return '';
}

/** 请求形状 → 夹具调用索引：末条 user → 0；末条 tool → tool 消息条数（≥1） */
function callIndex(messages) {
  const last = messages[messages.length - 1];
  if (!last || last.role === 'user' || last.role === 'system') return 0;
  const n = messages.filter(m => m.role === 'tool').length;
  return Math.max(1, n);
}

/** bench mock MCP 基地址（oaf-package 夹具 {{BENCH_MCP_BASE}} 占位符替换用） */
const BENCH_MCP_BASE = process.env.BENCH_MCP_BASE || `http://127.0.0.1:${process.env.BENCH_MCP_PORT || '18082'}`;

function route(reqBody) {
  const messages = reqBody.messages ?? [];
  // 场景标记随消息携带：优先最后一条 user 消息；多轮对话（tool 轮续推）无 user 消息时
  // 回落扫描全部 user 消息——会话级场景保持一致（proto 委派链路第二轮为 tool 结果续推）
  let marker = null, arg = null;
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role !== 'user') continue;
    const m = String(textOfContent(messages[i].content)).match(/\[E2E:([a-zA-Z:_-]+)\](?:\(([^)]*)\))?/);
    if (m) { marker = m[1]; arg = m[2] ?? null; break; }
  }
  if (!marker) {
    for (const msg of messages) {
      if (msg.role !== 'user') continue;
      const m = String(textOfContent(msg.content)).match(/\[E2E:([a-zA-Z:_-]+)\](?:\(([^)]*)\))?/);
      if (m) { marker = m[1]; arg = m[2] ?? null; break; }
    }
  }
  const deniedResume = (() => {
    const last = messages[messages.length - 1];
    return last?.role === 'tool' && String(textOfContent(last.content)).includes('Permission denied');
  })();
  const systemContent = messages.filter(m => m.role === 'system').map(m => textOfContent(m.content)).join('\n');
  return { messages, marker, arg, deniedResume, systemContent };
}

function substitute(chunk, placeholders, arg) {
  let out = chunk;
  for (const p of placeholders) {
    if (!p) continue; // 空占位符（录制期 strip 的产物）会污染 split('')，跳过
    out = out.split(p).join(arg ?? '');
  }
  return out;
}

/**
 * tool_call arguments 整体覆盖：首个携带 arguments 的 chunk 写入完整 JSON，
 * 同一 tool_call 的后续参数片段清空（OpenAI 增量协议下语义等价于一次完整传参）。
 */
function applyArgsOverride(chunks, json) {
  const escaped = JSON.stringify(json).slice(1, -1); // 去 JSON.stringify 外层引号，得到字符串字面量内容
  let done = false;
  return chunks.map(ch => ch.replace(/("arguments":")((?:[^"\\]|\\.)*)(")/g, (m, pre, body, post) => {
    if (done) return pre + post;
    done = true;
    return pre + escaped + post;
  }));
}

function synthChunks(text) {
  const mk = content => JSON.stringify({ id: 'synth', object: 'chat.completion.chunk', choices: [{ index: 0, delta: { content }, finish_reason: null }] });
  return [mk(text), JSON.stringify({ id: 'synth', object: 'chat.completion.chunk', choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] }), '[DONE]'];
}

const server = http.createServer((req, res) => {
  if (req.method === 'GET' && req.url === '/health') { res.writeHead(200, { 'content-type': 'application/json' }); return res.end('{"status":"healthy"}'); }
  if (req.method === 'GET' && req.url === '/stats') {
    res.writeHead(200, { 'content-type': 'application/json' });
    return res.end(JSON.stringify({ count: stats.count, calls: stats.calls }));
  }
  if (req.method === 'POST' && req.url === '/reset') {
    stats.calls = []; stats.count = 0; sessionCursor.clear();
    res.writeHead(200, { 'content-type': 'application/json' }); return res.end('{"status":"reset"}');
  }
  if (req.method === 'POST' && req.url === '/v1/chat/completions') {
    const cs = []; let size = 0;
    req.on('data', c => { size += c.length; if (size < 8 * 1024 * 1024) cs.push(c); });
    req.on('end', () => {
      let reqBody = {};
      try { reqBody = JSON.parse(Buffer.concat(cs).toString()); } catch { /* 保持空 */ }
      const { messages, marker, arg, deniedResume, systemContent } = route(reqBody);

      const name = MARKER_MAP[marker];
      // jar 后台调用（记忆提取/会话标题等）：无 system 消息，或 system 提示为
      // 记忆提取（MemoryFlushMiddleware，判据与 record-llm.mjs/normalize-fixtures.mjs
      // 一致：system 含 "memory extraction assistant"——该调用必带 system 消息，
      // 只按"无 system"识别会漏判成 500 → SDK 退避重试，重试帧迟到落进 stats
      // 尾部，污染"最后一条调用"型断言）。这类调用若回放 fixture 会偷走主对话
      // 的调用序——一律合成良性响应。
      const isBackground = !messages.some(m => m.role === 'system')
        || String(systemContent).includes('memory extraction assistant');
      stats.count += 1;
      stats.calls.push({
        scenario: isBackground ? 'background-synth' : (name ?? marker), arg,
        model: reqBody.model ?? null,
        msgCount: messages.length,
        roles: messages.map(m => m.role),
        dialogue: messages.filter(m => m.role === 'user' || m.role === 'assistant').map(m => ({ role: m.role, text: textOfContent(m.content) })),
        systemContent,
        toolCallNames: messages.flatMap(m => (m.tool_calls ?? []).map(t => t?.function?.name)).filter(Boolean),
        toolNames: (reqBody.tools ?? []).map(t => t?.function?.name).filter(Boolean),
        hasImageBlock: JSON.stringify(messages).includes('"image_url"') || JSON.stringify(messages).includes('data:image'),
        // 采样参数在 LLM 请求体中的实际落点（MOD6/MOD7 方言矩阵断言面：
        // ChatModelFactory.applyDialect 四分支——vllm/sglang 合并走 chat_template_kwargs、
        // glm 走 thinking、openai 兜底走顶层一等字段、deepseek 不下发）
        sampling: {
          chat_template_kwargs: reqBody.chat_template_kwargs ?? null,
          thinking: reqBody.thinking ?? null,
          reasoning_effort: reqBody.reasoning_effort ?? null,
          frequency_penalty: reqBody.frequency_penalty ?? null,
        },
        // 结构化输出 wire 形态（ST 组断言面：always 下发 response_format；without_tools 不下发）
        response_format: reqBody.response_format ?? null,
        at: Date.now(),
      });
      if (isBackground) {
        const body = { id: 'memsynth', object: 'chat.completion', model: reqBody.model ?? 'e2e-mock-model', choices: [{ index: 0, message: { role: 'assistant', content: '(无新增记忆)' }, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 } };
        if (reqBody.stream === false) { res.writeHead(200, { 'content-type': 'application/json' }); return res.end(JSON.stringify(body)); }
        res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
        res.write(`data: ${JSON.stringify({ id: 'memsynth', object: 'chat.completion.chunk', choices: [{ index: 0, delta: { role: 'assistant', content: '(无新增记忆)' }, finish_reason: null }] })}\n\n`);
        res.write(`data: ${JSON.stringify({ id: 'memsynth', object: 'chat.completion.chunk', choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] })}\n\n`);
        return res.end('data: [DONE]\n\n');
      }

      const sendSSE = async chunks => {
        res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' });
        for (const payload of chunks) {
          res.write(`data: ${payload}\n\n`);
          await new Promise(r => setTimeout(r, 5));
        }
        res.end();
      };

      // slow / hang：plain 夹具的时序包装（不改写内容）
      if (marker === 'slow' || marker === 'hang') {
        const fx = fixtureOf('plain');
        let chunks = (fx?.calls?.[0]?.chunks ?? synthChunks('mock slow/hang 需要夹具')).slice();
        if (marker === 'hang') {
          // 放 2 个 delta 后挂起：保持连接不结束
          res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' });
          chunks.slice(0, 2).forEach(p => res.write(`data: ${p}\n\n`));
          return; // 有意不 end
        }
        const [, chunkMs] = (arg ?? '').split(','); // slow(text,chunkMs,n)：第 2 槽为每 chunk 延迟
        const d = Number(chunkMs) || 150;
        res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' });
        (async () => {
          for (const p of chunks) { res.write(`data: ${p}\n\n`); await new Promise(r => setTimeout(r, d)); }
          res.end();
        })();
        return;
      }

      if (!name) {
        const msg = `missing scenario marker: ${marker ?? '(none)'}`;
        if (!ALLOW_SYNTH) { res.writeHead(500, { 'content-type': 'application/json' }); return res.end(JSON.stringify({ error: msg })); }
        return sendSSE(synthChunks('(synth) ' + msg));
      }
      const fx = fixtureOf(name);
      if (!fx) {
        const msg = `missing fixture: ${name}.json`;
        if (!ALLOW_SYNTH) { res.writeHead(500, { 'content-type': 'application/json' }); return res.end(JSON.stringify({ error: msg })); }
        return sendSSE(synthChunks('(synth) ' + msg));
      }

      // 变体选择：拒绝恢复（末条 tool 含 Permission denied）→ variants.denied
      const callIdx = callIndex(messages);
      let call;
      if (deniedResume && fx.variants?.denied?.chunks) call = fx.variants.denied;
      else {
        const calls = fx.calls ?? [];
        call = calls[Math.min(callIdx, calls.length - 1)];
      }
      if (!call) { res.writeHead(500, { 'content-type': 'application/json' }); return res.end(JSON.stringify({ error: `fixture ${name} 无可回放调用` })); }

      // 占位符替换（录制件改写留下的 {{xxx}}）
      const placeholders = fx.rewrites ?? [];
      const argValue = arg ?? '';
      let chunks = call.chunks ?? [];
      chunks = chunks
        .map(c => (placeholders.length ? substitute(c, placeholders, argValue) : c))
        .map(c => c.split('{{BENCH_MCP_BASE}}').join(BENCH_MCP_BASE));
      const overrideJson = argsOverrideFor(name, callIdx);
      if (overrideJson) {
        chunks = applyArgsOverride(chunks, overrideJson.replace('{{appId}}', argValue));
        // 录制件冻结的 tool_call id 在同会话多次回放时与历史重复——SDK 对重复 id 的
        // tool_use 短路复用既有 tool_result（工具不再执行，X23 实测钉死）。运行时参数
        // 场景每次请求换新 id（OpenAI 增量协议下 assistant 消息 id 本就要求唯一）。
        chunks = chunks.map(ch => ch.replace(/"id":"(call_[0-9a-zA-Z]+)"/g,
          (m, id) => '"id":"' + 'call_replay' + crypto.randomBytes(6).toString('hex') + '"'));
      }
      if (reqBody.stream === false) {
        const body = JSON.stringify(call.body ?? {});
        res.writeHead(200, { 'content-type': 'application/json' });
        return res.end(placeholders.length ? substitute(body, placeholders, argValue) : body);
      }
      return sendSSE(chunks);
    });
    return;
  }
  res.writeHead(404, { 'content-type': 'application/json' }); res.end('{"error":"not found"}');
});

server.listen(PORT, '127.0.0.1', () => console.log(`[mock-llm] :${PORT} fixtures=${FIXTURES} allowSynth=${ALLOW_SYNTH}`));
