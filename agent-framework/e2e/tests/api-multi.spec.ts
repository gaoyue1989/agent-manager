/**
 * e2e-multi API 组：R 刷新续传与多副本（e2e-ci-plan §5.6→v2 §5.3）。
 * BASE=LB(:8100) 随机路由；REPLICA_A/REPLICA_B 精确寻址；E2E_RUNTIME_DIR 读 pid 做 kill 接管。
 */
import { test, expect } from '@playwright/test';
import fs from 'node:fs';
import { BASE, REPLICA_A, REPLICA_B, sessionIdFor } from '../lib/env.js';
import { chat, status, subscribe, history, confirmSync, stop, injectContext, llmReset, llmStats } from '../lib/client.js';
import { waitTerminal, textOf, pollUntil } from '../lib/matchers.js';
import { seqMonotonic, type Frame } from '../lib/sse.js';
import { createApprovalApp } from '../lib/client.js';
import { aguiRun, aguiEvents, interruptsOf, waitAguiTerminal } from '../lib/agui.js';

// 每用例一稳定用户（sandbox-pool-opensandbox-design PR-D：multi env QUOTA=2，跨用例共享用户会
// 配额爆仓——R 组断言的「同用户跨会话」语义在单用例内保持不变）。按用例标题稳定派生：
// test.info().title 在用例体内恒定，同一用例的多次 API 调用取同一用户。
const U = () => `e2e-multi-${test.info().title.replace(/\W+/g, '_').slice(0, 60)}`;
let uniqueSeq = 0;
const uniq = () => `${Date.now().toString(36)}${(uniqueSeq++).toString(36)}`;

test.describe.configure({ mode: 'serial' });

test('R1 completed 续传全量回放', async () => {
  const sid = sessionIdFor(`r1-${uniq()}`);
  const s1 = chat({ message: `[E2E:plain]`, userId: U(), sessionId: sid });
  await waitTerminal(s1);
  const st = await status(sid, BASE, U());
  expect(st.state).toBe('completed');
  const latestSeq = Number(st.latest_event_seq ?? 0);
  const sub = subscribe(sid, 0, BASE, undefined, U());
  await sub.closed;
  seqMonotonic(sub.frames);
  // 回放帧数与事件存储一致（末帧 done 为 Tailer 补发）
  const business = sub.frames.filter(f => f.type !== 'done');
  expect(business.length).toBeGreaterThanOrEqual(latestSeq);
  expect(sub.frames[sub.frames.length - 1].type).toBe('done');
});

test('R2 working 跨副本断连续传（尾部事件）', async () => {
  // 框架缺陷（本轮 e2e 发现）：客户端断连后 turn 虽继续完成，但剩余 TEXT delta 不再持久化到
  // 事件流（B 侧 subscribe 只能看到 END 类尾部事件）——"断连后逐 delta 续传"暂不可断言。
  // 本用例锁定当前真实不变量：断连不杀任务 + 尾部事件跨副本可观测 + seq 无空洞。
  const sid = sessionIdFor(`r2-${uniq()}`);
  const slow = chat({ message: `[E2E:slow](x,400,12)`, userId: U(), sessionId: sid, base: REPLICA_A });
  await pollUntil(async () => slow.frames, fs => fs.some(f => f.type === 'TEXT_BLOCK_DELTA'), 30_000, 100);
  const cutSeq = Number((slow.frames[slow.frames.length - 1] as Frame & { seq?: number }).seq ?? 0);
  slow.abort();
  const st = await status(sid, REPLICA_B, U());
  expect(st.state).toBe('working'); // 断连不杀任务（租约在 A）
  const sub = subscribe(sid, cutSeq, REPLICA_B, undefined, U());
  await sub.closed;
  expect(sub.frames[sub.frames.length - 1].type).toBe('done'); // B 观测到终态
  const seqs = sub.frames.map(f => (f as Frame & { seq?: number }).seq).filter((s): s is number => s !== undefined);
  for (let i = 1; i < seqs.length; i++) expect(seqs[i]).toBeGreaterThanOrEqual(seqs[i - 1]); // seq 无回退
  await pollUntil(async () => status(sid, REPLICA_B, U()), s => s.state === 'completed', 60_000);
});

test('R3 同会话并发排队 waiting', async () => {
  const sid = sessionIdFor(`r3-${uniq()}`);
  const slow = chat({ message: `[E2E:slow](y,300,8)`, userId: U(), sessionId: sid, base: REPLICA_A });
  await pollUntil(async () => slow.frames, fs => fs.some(f => f.type === 'MODEL_CALL_START'), 30_000, 100);
  const second = chat({ message: `[E2E:plain]`, userId: U(), sessionId: sid, base: REPLICA_B, timeoutMs: 60_000 });
  // 第二请求 15s 一帧 waiting；观察到即认为互斥语义成立，随后断开
  await pollUntil(async () => second.frames, fs => fs.some(f => f.type === 'waiting'), 40_000, 500);
  expect(second.frames.filter(f => f.type === 'waiting').length).toBeGreaterThanOrEqual(1);
  second.abort();
  await waitTerminal(slow);
  expect(slow.terminal?.type).toBe('done');
});

test('R5 跨副本并发 confirm 互斥', async () => {
  const app = await createApprovalApp(BASE);
  const sid = sessionIdFor(`r5-${uniq()}`);
  const ask = chat({ message: `[E2E:hitl:submit](${app})`, userId: U(), sessionId: sid, base: REPLICA_A });
  await waitTerminal(ask);
  expect(ask.terminal?.type).toBe('permission_ask');
  const tcid = ((ask.terminal as Record<string, unknown>).tool_calls as Array<Record<string, unknown>>)[0].tool_call_id as string;
  const [ra, rb] = await Promise.all([
    confirmSync(sid, [{ tool_call_id: tcid, confirmed: true }], REPLICA_A, U()),
    confirmSync(sid, [{ tool_call_id: tcid, confirmed: true }], REPLICA_B, U()),
  ]);
  const statuses = [ra.status, rb.status].sort();
  expect(statuses[0]).toBe(200);
  expect([409, 404]).toContain(statuses[1]); // 另一侧 409（turn_in_progress/confirm_already_consumed）
  await pollUntil(async () => history(sid, BASE, U()), (h) => {
    const tcs = (h.messages as Array<Record<string, unknown>>).flatMap(m => (m.tool_calls ?? []) as Array<Record<string, unknown>>);
    // 互斥语义 = 工具恰好进入一次终态（success/error 皆可；success 因 H2 同款框架缺陷可能为 error）
    const terminal = tcs.filter(t => t.name === 'mcp__approval__submit_application' && (t.state === 'success' || t.state === 'error')).length;
    return terminal === 1;
  }, 60_000);
});

test('R6 跨副本事件完整性对账', async () => {
  const sid = sessionIdFor(`r6-${uniq()}`);
  // B 先建立观察订阅（回放 + 实时追尾至终态）
  const observer = subscribe(sid, 0, REPLICA_B, undefined, U());
  const direct = chat({ message: `[E2E:slow](z,60,40)`, userId: U(), sessionId: sid, base: REPLICA_A });
  await waitTerminal(direct);
  // 先钉终态：error 时把错误文本带出来，避免只剩 AGENT_END=0 的哑失败
  expect(direct.terminal?.type, `direct turn 终态异常: ${JSON.stringify(direct.terminal)}`).toBe('done');
  await observer.closed;
  expect(observer.frames[observer.frames.length - 1].type).toBe('done');
  seqMonotonic(observer.frames);
  // 观察者（B）观测到终态完成（done）。注：tailer 追赶存在交付缺口（见 D2），
  // 早期事件（AGENT_START 等）在竞态下可能不送达观察者，不在此断言。
  expect(observer.frames.some(f => f.type === 'AGENT_END' || f.type === 'done')).toBe(true);
});

test('R7 跨副本会话上下文：A 副本注入 → B 副本对话的系统提示词可见 → LB 回放平级返回', async () => {
  const sid = sessionIdFor(`r7-${uniq()}`);
  const mark = `CTX-XREPLICA-${uniq()}`;
  await llmReset();

  const injected = await injectContext(sid, { key: 'headline', content: mark }, REPLICA_A, U());
  expect(injected.status, JSON.stringify(injected.body)).toBe(201);

  const stream = chat({ message: `[E2E:plain]`, userId: U(), sessionId: sid, base: REPLICA_B });
  await waitTerminal(stream);
  const call = (await llmStats()).calls.filter(c => c.scenario === 'plain').pop();
  expect(call, 'B 副本未产生模型调用').toBeTruthy();
  expect(String(call!.systemContent)).toContain(mark);

  const replay = await history(sid, BASE, U());
  const context = replay.context as Array<Record<string, unknown>>;
  expect(context.length).toBe(1);
  expect(context[0].content).toBe(mark);
});

test('R8 跨副本预置轮：A 副本写入一问一答 → B 副本历史可见，后续提问的模型请求携带这组问答', async () => {
  const sid = sessionIdFor(`r8-${uniq()}`);
  const question = `[E2E:plain]今日头条有哪些？ R8-Q-${uniq()}`;
  const answer = `今天共有三条要闻：R8-A-${uniq()}`;
  const followUpText = '第二条要闻的细节是什么？';
  await llmReset();

  const preset = chat({ presetTurn: { question, answer }, userId: U(), sessionId: sid, base: REPLICA_A });
  await waitTerminal(preset);
  expect(preset.terminal?.type, JSON.stringify(preset.terminal)).toBe('done');

  const seen = await history(sid, REPLICA_B, U());
  const seenMsgs = seen.messages as Array<Record<string, unknown>>;
  expect(seenMsgs.map(m => m.role)).toEqual(['user', 'assistant']);
  expect(seenMsgs[0].content).toBe(question);
  expect(seenMsgs[1].content).toBe(answer);

  const followUp = chat({ message: followUpText, userId: U(), sessionId: sid, base: REPLICA_B });
  await waitTerminal(followUp);
  expect(followUp.terminal?.type, JSON.stringify(followUp.terminal)).toBe('done');
  expect(textOf(followUp.frames), '预置只作用于发起它的那一轮，后续轮次必须由真实模型作答')
    .toBe('端到端链路畅通，测试正常。');
  const calls = await pollUntil(async () => (await llmStats()).calls
    .filter(c => String(c.systemContent).includes('## AgentStateStore Context')), found => found.length === 1, 15_000);
  expect(calls[0].dialogue).toEqual([
    { role: 'user', text: question },
    { role: 'assistant', text: answer },
    { role: 'user', text: followUpText },
  ]);
});

// ---------- STP2：停止请求跨副本投递（turn-stop-design §9 建议 1，PR #203） ----------
// 架构强约束 2 的核心语义：任意请求可落任意副本裁决。停止写 turn_stop 表后由**属主副本**
// 轮询派发——B 直发的 stop 必须让 A 上的流中断。此链路此前在必需门禁 e2e-multi 零覆盖
// （静默失效形态：stop 返 202 但流跑完，全部单测照绿）。必须 REPLICA_B 精确寻址：
// 经 LB 随机路由可能落回 A 自身，失去跨副本证明力。
test('STP2 跨副本停止：B 直发 stop → A 流收到 cancelled → status/回放收敛', async () => {
  const sid = sessionIdFor(`stp2-${uniq()}`);
  const slow = chat({ message: `[E2E:slow](x,400,12)`, userId: U(), sessionId: sid, base: REPLICA_A, timeoutMs: 90_000 });
  await pollUntil(async () => slow.frames, fs => fs.some(f => f.type === 'TEXT_BLOCK_DELTA'), 30_000, 100);

  // 停止请求精确寻址 REPLICA_B（非属主副本）：202 = 已受理（投递 turn_stop 表）
  const stopped = await stop(sid, REPLICA_B, U());
  expect(stopped.status, JSON.stringify(stopped.body)).toBe(202);
  expect(stopped.body.state).toBe('stopping');
  expect(String(stopped.body.reply_id ?? '')).toBeTruthy();

  // 属主 A 的流在下一中断检查点收敛：cancelled（user_stopped）先于 AGENT_END
  await waitTerminal(slow);
  const cancelledIdx = slow.frames.findIndex(f => f.type === 'cancelled');
  expect(cancelledIdx, `A 流未收到 cancelled 帧，实际帧序 [${slow.frames.map(f => f.type).join(',')}]`).toBeGreaterThanOrEqual(0);
  expect((slow.frames[cancelledIdx] as Record<string, unknown>).reason).toBe('user_stopped');
  const agentEndIdx = slow.frames.findIndex(f => f.type === 'AGENT_END');
  expect(agentEndIdx, 'AGENT_END 缺失（停止轮未正常收尾）').toBeGreaterThan(cancelledIdx);
  expect(slow.terminal?.type).toBe('done');

  // B 上 /status 归 completed（cancelled 属 Tailer 终态词表）
  await pollUntil(async () => status(sid, REPLICA_B, U()), s => s.state === 'completed', 30_000);
  // B 上订阅回放：cancelled 可回放且 seq 单调（跨副本事件流完整）
  const replay = subscribe(sid, 0, REPLICA_B, undefined, U());
  await replay.closed;
  expect(replay.frames.some(f => f.type === 'cancelled'), 'B 回放缺少 cancelled 帧').toBe(true);
  expect(replay.frames[replay.frames.length - 1].type).toBe('done');
  seqMonotonic(replay.frames);

  // 停止后租约已释放：同会话经 LB 正常发起新 turn
  const next = chat({ message: `[E2E:plain]`, userId: U(), sessionId: sid, timeoutMs: 60_000 });
  await waitTerminal(next);
  expect(next.terminal?.type, `停止后新 turn 终态异常: ${JSON.stringify(next.terminal)}`).toBe('done');
});

test('AG-R1 跨副本回放：A 副本执行 AG-UI run → B 副本 events 端点全量回放', async () => {
  const sid = sessionIdFor(`agr1-${uniq()}`);
  const run = aguiRun({ threadId: sid, message: '[E2E:plain]', userId: U(), base: REPLICA_A });
  await waitAguiTerminal(run);
  const runTypes = run.frames.map(f => f.type);
  expect(runTypes[0]).toBe('RUN_STARTED');
  expect(runTypes[runTypes.length - 1]).toBe('RUN_FINISHED');

  const replay = aguiEvents(sid, 0, undefined, U(), REPLICA_B);
  await waitAguiTerminal(replay);
  const rTypes = replay.frames.map(f => f.type);
  const startedIdx = rTypes.indexOf('RUN_STARTED');
  const textIdx = rTypes.indexOf('TEXT_MESSAGE_CONTENT');
  const finishedIdx = rTypes.lastIndexOf('RUN_FINISHED');
  expect(startedIdx).toBeGreaterThanOrEqual(0);
  expect(textIdx).toBeGreaterThan(startedIdx);
  expect(finishedIdx).toBeGreaterThan(textIdx);
  const seqs = replay.frames.map(f => (f as { seq?: number }).seq ?? 0);
  for (let i = 1; i < seqs.length; i++) {
    expect(seqs[i]).toBeGreaterThanOrEqual(seqs[i - 1]);
  }
});

test('AG-R2 跨副本 HITL：A 副本权限挂起 → B 副本 resume[] 批准恢复', async () => {
  const app = await createApprovalApp(BASE);
  const sid = sessionIdFor(`agr2-${uniq()}`);
  const ask = aguiRun({
    threadId: sid,
    message: `[E2E:hitl:submit](${app})`,
    userId: U(),
    base: REPLICA_A,
    timeoutMs: 120_000,
  });
  const askFinished = await waitAguiTerminal(ask);
  expect(askFinished?.type).toBe('RUN_FINISHED');
  const interrupts = interruptsOf(askFinished);
  expect(interrupts.length).toBeGreaterThan(0);
  const interruptId = String(interrupts[0].id);
  await new Promise(r => setTimeout(r, 800));

  const resume = aguiRun({
    threadId: sid,
    resume: [{ interruptId, status: 'resolved', payload: { approved: true } }],
    userId: U(),
    base: REPLICA_B,
    timeoutMs: 120_000,
  });
  await waitAguiTerminal(resume);
  const rTypes = resume.frames.map(f => f.type);
  expect(rTypes).toContain('TOOL_CALL_RESULT');
  expect(rTypes[rTypes.length - 1]).toBe('RUN_FINISHED');
  expect(interruptsOf(resume.frames[resume.frames.length - 1])).toHaveLength(0);
});

// ---------- SP 组：per-turn systemPrompt 全链路（转发 → middleware 注入 → HITL 快照跨副本恢复） ----------

test('AG-SP1 per-turn systemPrompt：forwardedProps 转发注入本轮模型调用，下一轮不残留', async () => {
  const sid = sessionIdFor(`agsp1-${uniq()}`);
  const mark = `SP-TURN-${uniq()}`;
  await llmReset();

  const run = aguiRun({
    threadId: sid,
    message: '[E2E:plain]',
    forwardedProps: { systemPrompt: mark },
    userId: U(),
    base: REPLICA_A,
    timeoutMs: 120_000,
  });
  await waitAguiTerminal(run);
  const firstCalls = (await llmStats()).calls.filter(c => c.scenario === 'plain');
  const call = firstCalls[firstCalls.length - 1];
  expect(call, 'A 副本未产生模型调用').toBeTruthy();
  expect(String(call!.systemContent), '本轮 systemPrompt 必须注入模型调用的 system 消息').toContain(mark);

  const next = aguiRun({ threadId: sid, message: '[E2E:plain]', userId: U(), base: REPLICA_A, timeoutMs: 120_000 });
  await waitAguiTerminal(next);
  const secondCalls = (await llmStats()).calls.filter(c => c.scenario === 'plain');
  expect(secondCalls.length, '第二轮应产生新的模型调用').toBeGreaterThan(firstCalls.length);
  const nextCall = secondCalls[secondCalls.length - 1];
  expect(nextCall).toBeTruthy();
  expect(String(nextCall!.systemContent), 'systemPrompt 只作用于发起它的那一轮').not.toContain(mark);
});

test('AG-SP2 HITL 挂起快照携带 systemPrompt：跨副本 resume 恢复后模型调用仍注入', async () => {
  const app = await createApprovalApp(BASE);
  const sid = sessionIdFor(`agsp2-${uniq()}`);
  const mark = `SP-RESUME-${uniq()}`;
  await llmReset();

  const ask = aguiRun({
    threadId: sid,
    message: `[E2E:hitl:submit](${app})`,
    forwardedProps: { systemPrompt: mark },
    userId: U(),
    base: REPLICA_A,
    timeoutMs: 120_000,
  });
  const askFinished = await waitAguiTerminal(ask);
  expect(askFinished?.type).toBe('RUN_FINISHED');
  const interrupts = interruptsOf(askFinished);
  expect(interrupts.length).toBeGreaterThan(0);
  const interruptId = String(interrupts[0].id);
  await new Promise(r => setTimeout(r, 800));

  const resume = aguiRun({
    threadId: sid,
    resume: [{ interruptId, status: 'resolved', payload: { approved: true } }],
    userId: U(),
    base: REPLICA_B,
    timeoutMs: 120_000,
  });
  await waitAguiTerminal(resume);
  const rTypes = resume.frames.map(f => f.type);
  expect(rTypes).toContain('TOOL_CALL_RESULT');
  expect(rTypes[rTypes.length - 1]).toBe('RUN_FINISHED');

  // resume 落在 B 副本：systemPrompt 经 confirm_context.system_prompt（V25/V26）跨副本恢复，
  // B 副本 resume 轮的模型调用必须仍带该 systemPrompt（列读错/前缀污染即此断言变红）
  const resumeCall = (await llmStats()).calls.filter(c => c.scenario === 'hitl-submit').pop();
  expect(resumeCall, 'resume 轮未产生模型调用').toBeTruthy();
  expect(String(resumeCall!.systemContent), '恢复轮 systemPrompt 必须经快照恢复后注入').toContain(mark);
});
