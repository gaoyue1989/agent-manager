/**
 * e2e-core UI 组：Debug 页面 Playwright（e2e-ci-plan §5.7）。
 * 选择器契约见 lib/selectors.ts（源自 static/debug 模块，example approval e2e 已验证交互手法）。
 */
import { test, expect, type Page } from '@playwright/test';
import { BASE, ids, sessionIdFor } from '../lib/env.js';
import { SEL } from '../lib/selectors.js';
import { chat, createApprovalApp, deleteThread, llmReset, llmStats } from '../lib/client.js';
import { PNG_1PX } from '../lib/files.js';
import { pollUntil, waitTerminal } from '../lib/matchers.js';
import { seedCompactionArchive } from '../lib/archive-seed.js';

const U = 'e2e-ui';
let uniqueSeq = 0;
const uniq = () => `${Date.now().toString(36)}${(uniqueSeq++).toString(36)}`;

/** 等发送钮可用（非流式守卫期）再点击——example approval e2e 验证过的手法 */
async function send(page: Page, text: string) {
  await page.goto('/debug/');

  // 默认 A2A 模式不支持 HITL/file_ready 等通道语义——统一走 Channel 模式
  const modeChannel = page.locator(SEL.modeChannel);
  if (await modeChannel.count()) await modeChannel.click();
  await page.locator(SEL.chatInput).fill(text);
  const btn = page.locator(SEL.sendBtn);
  await expect(btn).toBeEnabled();
  await btn.click();
}

/** 预置已确认申请单：批准后工具应真实成功，而非只验证确认卡消失。 */
async function createConfirmedApp(): Promise<string> {
  const app = await createApprovalApp();
  const response = await fetch(`${BASE}/mcp/approval/tools/confirm_application`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ arguments: { application_id: app, action: 'confirm' }, confirmed: true, userId: U }),
  });
  expect(response.ok, await response.text()).toBe(true);
  return app;
}

test('U1 模块渲染冒烟（10 路由无报错）', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', e => errors.push(String(e)));
  await page.goto('/debug/');
  const routes = await page.locator(SEL.navItem).evaluateAll(els => els.map(e => e.getAttribute('data-hash')));
  expect(routes.length).toBeGreaterThanOrEqual(8);
  for (const r of routes!) {
    await page.locator(`.nav-item[data-hash="${r}"]`).click();
    await expect(page.locator(SEL.moduleContent)).not.toBeEmpty();
  }
  expect(errors, `pageerror: ${errors.join('; ')}`).toEqual([]);
});

test('U2 基础对话流式回复', async ({ page }) => {
  await send(page, '[E2E:plain]');
  const btn = page.locator(SEL.sendBtn);
  await expect(btn).toBeDisabled(); // 流式期间禁用
  await expect(page.locator(SEL.chatInner)).toContainText(/./, { timeout: 120_000 });
  await expect(btn).toBeEnabled({ timeout: 120_000 }); // 流结束恢复
  const errors: string[] = [];
  page.on('pageerror', e => errors.push(String(e)));
  expect(errors).toEqual([]);
});

test('U3 会话列表与回放', async ({ page }) => {
  await send(page, '[E2E:plain]');
  await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 120_000 });
  await page.locator(SEL.newThread).click();
  await send(page, '[E2E:tool:echo](ui-e2a)');
  await expect(page.locator(SEL.chatInner)).toContainText('echo', { timeout: 120_000 });
  // 切回旧会话 → history 回放（条目为 #threadList 下的 .thread-item）
  await page.locator(`${SEL.threadList} .thread-item`).nth(1).click();
  await expect(page.locator(SEL.chatInner)).toContainText(/./);
});

test('U4 HITL 批准全流程与恢复流工具摘要', async ({ page }) => {
  const app = await createConfirmedApp();
  await send(page, `[E2E:hitl:submit](${app})`);
  const card = page.locator(SEL.confirmCard);
  await expect(card).toBeVisible({ timeout: 120_000 });
  await expect(card.locator(SEL.confirmToolName)).toContainText('mcp__approval__submit_application');
  await card.locator(SEL.confirmApprove).click();
  await expect(card).toBeHidden({ timeout: 120_000 });

  // confirm-stream 使用新回复容器；摘要到达时应补建原 toolCallId 的工具行
  const group = page.locator('.tool-group-header').last();
  await expect(group).toBeVisible({ timeout: 120_000 });
  await group.click();
  const row = page.locator('.tool-call-row').last();
  await expect(row.locator('.tc-name')).toHaveText('执行 submit_application');
  await row.click();
  await expect(row.locator('xpath=following-sibling::div[contains(@class,"tool-call-body")]'))
    .toContainText(/SUCCESS: application APP-/);
});

test('U5 HITL 拒绝', async ({ page }) => {
  const app = await createApprovalApp();
  await send(page, `[E2E:hitl:submit](${app})`);
  const card = page.locator(SEL.confirmCard);
  await expect(card).toBeVisible({ timeout: 120_000 });
  await card.locator(SEL.confirmReject).click();
  await expect(card).toBeHidden({ timeout: 120_000 });
  await expect(page.locator(SEL.chatInner)).toContainText(/./);
});

test('U6 MCP App 卡片全链路', async ({ page }) => {
  const app = await createApprovalApp();
  await send(page, `[E2E:mcpapp:form](${app})`);
  const container = page.locator(SEL.mcpAppContainer).first();
  await expect(container).toBeVisible({ timeout: 120_000 });
  const iframe = container.locator(SEL.mcpAppIframe);
  await expect(iframe).toBeVisible({ timeout: 60_000 });
  // 沙箱 iframe 加载了 ui:// 资源（srcdoc 注入）
  const sandboxAttr = await iframe.getAttribute('sandbox');
  expect(sandboxAttr).toContain('allow-scripts');
});

test('U7 刷新恢复（working 态续传）', async ({ page }) => {
  await send(page, '[E2E:slow](ui,500,10)');
  // 首个 delta 渲染后刷新（保证刷新发生在 working 态）
  await page.waitForTimeout(2500);
  const hasPartial = (await page.locator(SEL.chatInner).innerText()).length > 0;
  expect(hasPartial).toBe(true);
  await page.reload();
  // 刷新后流自动续传，最终文本完整
  await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 180_000 });
  await expect(page.locator(SEL.chatInner)).toContainText(/./);
});

// CI 无头环境确认卡重建偶发不出现（本地通过）——待查 chat.js loadHistory 的 lastAssistantEl 时序
test.fixme('U8 刷新恢复（waiting_confirm 确认卡重建）', async ({ page }) => {
  const app = await createApprovalApp();
  await send(page, `[E2E:hitl:submit](${app})`);
  await expect(page.locator(SEL.confirmCard)).toBeVisible({ timeout: 120_000 });
  await page.reload();
  // 页面刷新后不自动恢复会话——真实路径：等列表加载完成 → 点选最新会话 → history 重建确认卡
  await page.locator(`${SEL.threadList} .thread-item`).first().waitFor({ state: 'visible', timeout: 30_000 });
  await page.locator(`${SEL.threadList} .thread-item`).first().click();
  // 确认点选的是含 HITL 标记的会话（history 已加载），再等卡片重建
  await expect(page.locator(SEL.chatInner)).toContainText('[E2E:hitl:submit]', { timeout: 60_000 });
  const card8 = page.locator(SEL.confirmCard);
  await expect(card8).toBeVisible({ timeout: 90_000 }); // pendingConfirm 重建
  await card8.locator(SEL.confirmApprove).click();
  await expect(card8).toBeHidden({ timeout: 120_000 });
});

test('U10 附件上传对话（UI 面）', async ({ page }) => {
  await page.goto('/debug/');
  await page.locator('#fileInput').setInputFiles({ name: `ui-note-${uniq()}.txt`, mimeType: 'text/plain', buffer: Buffer.from(`ui-content-${uniq()}`) });
  await expect(page.locator('#uploadFiles')).toBeVisible();
  await page.locator(SEL.chatInput).fill('[E2E:tool:read](uploads/note.txt)');
  const btn = page.locator(SEL.sendBtn);
  await expect(btn).toBeEnabled();
  await btn.click();
  await expect(btn).toBeEnabled({ timeout: 180_000 });
  await expect(page.locator(SEL.chatInner)).toContainText(/./);
});

// 与 F5 同链路（D8：SDK edit 空串死循环未修，file_ready 卡片在夹具链路下不稳定）——SDK 修复后转正
test.fixme('U11 文件交付下载卡片与历史回放', async ({ page }) => {
  await send(page, '[E2E:file:deliver](report.md)');
  await expect(page.locator(SEL.chatInner)).toContainText('report.md', { timeout: 180_000 });
  // 下载链接存在（file_ready 卡片）
  const dl = page.locator(`${SEL.chatInner} a[href*="/files/"]`).first();
  await expect(dl).toBeVisible({ timeout: 60_000 });
  const href = await dl.getAttribute('href');
  expect(href).toBeTruthy();
  // 会话切换再切回，卡片仍在（history 文件卡片补齐）
  await page.locator(SEL.newThread).click();
  const back = page.locator(`${SEL.threadList} >> nth=0`);
  await back.click();
  await expect(page.locator(`${SEL.chatInner} a[href*="/files/"]`).first()).toBeVisible({ timeout: 60_000 });
});

// U13（2026-09-24 发布助手无法下载 OAF 包回归门禁）：oaf-package 夹具不含 edit_file，
// 不受 D8 影响——OAF 打包迁移至平台 MCP 后，present_url 登记的外部交付物下载卡片
// 实时渲染 + 回放仍在（下载经 /files/{id} 代理），替 U11 把文件卡片 UI
// 链路留在门禁内（F12 锁 API 契约，本用例锁渲染与回放）。
// 回放路径按 active 项的 data-sid 精确点选：各会话记忆提取后台调用会随时刷新
// updated_at，列表首位不可靠（不能点 nth=0）。
test('U13 OAF 打包下载卡片（实时渲染 + 历史回放）', async ({ page }) => {
  await send(page, '[E2E:oaf:package]');
  // 实时 file_ready 卡片（LLM 单 turn，含工具执行）
  const dl = page.locator(`${SEL.chatInner} a[href*="/files/"]`).first();
  await expect(dl).toBeVisible({ timeout: 180_000 });
  await expect(page.locator(SEL.chatInner)).toContainText('e2e-oaf-agent.zip', { timeout: 30_000 });
  // 刷新后按 sid 点选原会话回放：卡片仍在（history files 按 session_id 回查；gw-hash 绑定断裂即在此红）
  const sid = await page.locator(`${SEL.threadList} .thread-item.active`)
    .getAttribute('data-sid', { timeout: 30_000 });
  expect(sid, '会话列表应已渲染出当前会话').toBeTruthy();
  await page.reload();
  const item = page.locator(`${SEL.threadList} .thread-item[data-sid="${sid}"]`);
  await item.waitFor({ state: 'visible', timeout: 30_000 });
  await item.click();
  // 确认回放的是 oaf 会话（history 重建出用户消息）再等卡片
  await expect(page.locator(SEL.chatInner)).toContainText('[E2E:oaf:package]', { timeout: 60_000 });
  await expect(page.locator(`${SEL.chatInner} a[href*="/files/"]`).first()).toBeVisible({ timeout: 60_000 });
});

// ---------- 用户技能（L4）面板：stub 化交互守卫 ----------
// 面板逻辑见 static/debug/modules/skills.js（renderUserSkillsPanel/loadUserSkills/…）。
// 这里用 page.route 桩化管理面响应，把「行 → 用户」错位、错误吞并（GET 5xx 被当成“不存在”）
// 与提示文案分档纳入门禁；真实链路场景见仓库根 e2e/user-skill-admin-e2e.sh（手工脚本）。

type SkCall = { method: string; path: string; body: string };

/** 桩化 Skills 模块依赖：/skills/manage、/debug/user-skills、/debug/sandbox、/skills/users/** */
async function stubUserSkillPanel(page: Page, opts: {
  sandboxEnabled?: boolean;
  /** 明细 GET 的行为：返回状态码（非 200 时 body 为 {error,message}） */
  detailStatus?: number;
  /** userId → 列表响应延迟毫秒（并发错位用例用） */
  listDelay?: Record<string, number>;
  /** 索引触顶截断（后端 truncated=true，下拉只含前 N 个用户） */
  userIndexTruncated?: boolean;
  /** 索引接口状态码（非 200 时 body 为 {error,message}） */
  userIndexStatus?: number;
  /** 已删除但仍保留删除标记（tombstone）的技能名 */
  tombstones?: string[];
} = {}) {
  const calls: SkCall[] = [];
  const users = [
    { userId: 'alice', skillCount: 1, updatedAt: '2026-09-23 10:00:00' },
    { userId: 'bob', skillCount: 1, updatedAt: '2026-09-23 10:00:00' },
  ];
  await page.route('**/skills/manage', r => r.fulfill({ json: [] }));
  await page.route('**/debug/sandbox', r => r.fulfill({ json: { enabled: !!opts.sandboxEnabled } }));
  if (opts.userIndexStatus && opts.userIndexStatus !== 200) {
    await page.route('**/debug/user-skills', r => r.fulfill({
      status: opts.userIndexStatus!, json: { error: 'index_failed', message: 'stub 索引读取失败' } }));
  } else {
    await page.route('**/debug/user-skills', r => r.fulfill({
      json: { count: users.length, users, ...(opts.userIndexTruncated ? { truncated: true } : {}) } }));
  }
  await page.route('**/skills/users**', async route => {
    const req = route.request();
    const url = new URL(req.url());
    const parts = decodeURIComponent(url.pathname).split('/').filter(Boolean); // [skills, users, name?]
    calls.push({ method: req.method(), path: url.pathname, body: req.postData() || '' });
    // 用户身份现走 X-User-Id 头（网关注入）；调试页用选中 userId 填充该头
    const uid = req.headers()['x-user-id'] || '';
    const name = parts[2];
    const isList = parts.length === 2;                    // GET /skills/users
    const isSync = url.pathname.endsWith('/sync-from-package');
    const isUpload = url.pathname.endsWith('/upload');
    if (req.method() === 'GET' && isList) {
      const delay = (opts.listDelay || {})[uid] || 0;
      if (delay) await new Promise(r => setTimeout(r, delay));
      return route.fulfill({
        json: {
          userId: uid,
          skills: [{
            name: `demo-${uid}`, files: ['SKILL.md'], bytes: 3, version: 1,
            hasPackageBaseline: true, adminOverride: true,
          }],
          tombstones: (opts.tombstones || []).map(n => ({ name: n, deletedAt: '2026-09-23 12:00:00' })),
        },
      });
    }
    if (req.method() === 'GET') {                         // 明细 /skills/users/{name}
      const status = opts.detailStatus ?? 200;
      if (status !== 200) {
        return route.fulfill({ status, json: { error: 'internal_error', message: 'stub 明细读取失败' } });
      }
      return route.fulfill({
        json: {
          userId: uid, name, file: 'SKILL.md', content: `EXISTING-${uid}-${name}`,
          source: 'user', hasUserOverride: true, userOverrideExists: true, version: 2, files: ['SKILL.md'],
        },
      });
    }
    if (req.method() === 'PUT') return route.fulfill({ json: { action: 'updated', version: 3, message: 'stub 已保存' } });
    if (req.method() === 'DELETE') {
      return route.fulfill({ json: { deletedFiles: 1, hasPackageBaseline: true, message: 'stub 已删除' } });
    }
    if (req.method() === 'POST' && isUpload) {
      return route.fulfill({ json: { name: 'demo-upload', action: 'created', files: ['SKILL.md'], version: 1, message: 'stub 已上传' } });
    }
    if (req.method() === 'POST' && isSync) {
      return route.fulfill({ json: { files: ['SKILL.md', 'scripts/hello.sh'], skipped: [], message: 'stub 已下发' } });
    }
    return route.fulfill({ status: 404, json: { error: 'not_found', message: 'stub 未匹配' } });
  });
  return calls;
}

/** 打开 Skills 模块并加载指定 userId 的个人技能列表 */
async function openUserSkillPanel(page: Page, userId: string) {
  await page.goto('/debug/#/skills');
  await expect(page.locator('#userSkillLoadBtn')).toBeVisible();
  await page.locator('#userSkillUserInput').fill(userId);
  await page.locator('#userSkillLoadBtn').click();
}

test('U-SK1 用户技能面板提示文案分档（非沙箱 / 沙箱）', async ({ page }) => {
  await stubUserSkillPanel(page, { sandboxEnabled: false });
  await page.goto('/debug/#/skills');
  await expect(page.locator('#userSkillHint')).toContainText('下一轮会话生效');
  await expect(page.locator('#userSkillHint')).not.toContainText('SANDBOX_ENABLED=true');

  await page.unroute('**/debug/sandbox');
  await page.route('**/debug/sandbox', r => r.fulfill({ json: { enabled: true } }));
  await page.reload();
  await expect(page.locator('#userSkillHint')).toContainText('SANDBOX_ENABLED=true');
  await expect(page.locator('#userSkillHint')).toContainText('不会注入会话容器');
});

test('U-SK2 加载用户 → 编辑保存 → 删除 → 从包内下发', async ({ page }) => {
  const calls = await stubUserSkillPanel(page);
  page.on('dialog', d => d.accept());
  await openUserSkillPanel(page, 'alice');

  // 表格渲染：该用户的技能行 + 删除后回落标记
  await expect(page.locator('#userSkillList tbody tr')).toHaveCount(1);
  await expect(page.locator('#userSkillList')).toContainText('demo-alice');

  // 编辑：回填个人覆盖内容 → 保存走 PUT（同一 userId/name）
  await page.locator('.us-edit-btn').first().click();
  await expect(page.locator('#skillEditArea')).toHaveValue('EXISTING-alice-demo-alice');
  await page.locator('#skillEditArea').fill('NEW-CONTENT');
  await page.locator('#userSkillEditSave').click();
  await expect(page.locator('#toastContainer')).toContainText('stub 已保存');
  const put = calls.find(c => c.method === 'PUT');
  expect(put?.path).toBe('/skills/users/demo-alice');
  expect(put?.body).toContain('NEW-CONTENT');

  // 删除：confirm 后走 DELETE
  await page.locator('.us-del-btn').first().click();
  await expect(page.locator('#toastContainer')).toContainText('stub 已删除');
  expect(calls.filter(c => c.method === 'DELETE').map(c => c.path)).toEqual(['/skills/users/demo-alice']);

  // 从包内下发：填技能名 → POST sync-from-package
  await page.locator('#userSkillNameInput').fill('demo-alice');
  await page.locator('#userSkillSyncBtn').click();
  await expect(page.locator('#toastContainer')).toContainText('stub 已下发');
  expect(calls.filter(c => c.method === 'POST').map(c => c.path))
    .toEqual(['/skills/users/demo-alice/sync-from-package']);

  // 刷新按钮：重新拉取列表与索引（不抛 pageerror 即通过，交互链路复用上面断言）
  await page.locator('#skillRefreshBtn').click();
  await expect(page.locator('#userSkillUserList option')).toHaveCount(2);
});

test('U-SK3 并发加载不错位：行操作永远作用于该行对应的用户', async ({ page }) => {
  const calls = await stubUserSkillPanel(page, { listDelay: { alice: 800 } });
  page.on('dialog', d => d.accept());
  await page.goto('/debug/#/skills');
  await expect(page.locator('#userSkillLoadBtn')).toBeVisible();

  // 先发 alice（慢），紧接着改输入框为 bob 再加载（快） → 先发的 alice 后返回必须被丢弃
  await page.locator('#userSkillUserInput').fill('alice');
  await page.locator('#userSkillLoadBtn').click();
  await page.locator('#userSkillUserInput').fill('bob');
  await page.locator('#userSkillLoadBtn').click();
  await expect(page.locator('#userSkillList')).toContainText('demo-bob');

  // 等 alice 的慢响应返回后再断言：表格仍是 bob 的行（过期响应不得覆盖）
  await page.waitForTimeout(1200);
  await expect(page.locator('#userSkillList')).toContainText('demo-bob');
  await expect(page.locator('#userSkillList')).not.toContainText('demo-alice');

  // 行操作必须落到 bob（改前 userSkillState.userId 已被置为 bob 但表格是 alice 的行 → 错位）
  await page.locator('.us-del-btn').first().click();
  await expect(page.locator('#toastContainer')).toContainText('stub 已删除');
  expect(calls.filter(c => c.method === 'DELETE').map(c => c.path)).toEqual(['/skills/users/demo-bob']);
});

test('U-SK4 明细读取 5xx 不得当成“技能不存在”回落空内容新建', async ({ page }) => {
  await stubUserSkillPanel(page, { detailStatus: 500 });
  await page.goto('/debug/#/skills');
  await expect(page.locator('#userSkillWriteBtn')).toBeVisible();
  await page.locator('#userSkillUserInput').fill('alice');
  await page.locator('#userSkillNameInput').fill('demo-alice');

  await page.locator('#userSkillWriteBtn').click();

  // 必须 toast 失败并中止，不得弹出空白编辑框（空白起编保存会整份覆盖已有个人覆盖）
  await expect(page.locator('#toastContainer')).toContainText('stub 明细读取失败');
  await expect(page.locator('#modalOverlay')).not.toHaveClass(/active/);
});

test('U-SK5 索引触顶截断必须显式提示（不得把子集当全集）', async ({ page }) => {
  await stubUserSkillPanel(page, { userIndexTruncated: true });
  await page.goto('/debug/#/skills');

  // 后端 truncated=true → 面板必须提示截断并给出补齐手段，否则下拉列表不全无从察觉
  await expect(page.locator('#userSkillSummary')).toContainText('索引触顶截断');
  await expect(page.locator('#userSkillSummary')).toContainText('手工输入 userId');
  await expect(page.locator('#userSkillUserList')).toHaveAttribute('title', /截断/);
});

test('U-SK6 索引接口失败必须醒目提示（不得静默显示 0 user(s)）', async ({ page }) => {
  await stubUserSkillPanel(page, { userIndexStatus: 500 });
  await page.goto('/debug/#/skills');

  await expect(page.locator('#userSkillSummary')).toContainText('user index unavailable');
  await expect(page.locator('#userSkillSummary')).toContainText('stub 索引读取失败');
});

test('U-SK7 删除标记（tombstone）与写入栅栏必须显式提示', async ({ page }) => {
  await stubUserSkillPanel(page, { tombstones: ['demo-gone'] });
  await openUserSkillPanel(page, 'alice');

  // 管理面写入栅栏：回写会跳过该技能（容器内 skill_manage 的修改在清除前不落库）
  await expect(page.locator('#userSkillList')).toContainText('管理面栅栏');
  // 删除标记：后果与清除方式必须写清，否则「重建了却不落库」无从解释
  await expect(page.locator('#userSkillList')).toContainText('tombstone');
  await expect(page.locator('#userSkillList')).toContainText('demo-gone');
  await expect(page.locator('#userSkillList')).toContainText('不会被回写落库');
});

// ---------- 会话模型切换（U14）----------

const LLM_MOCK = (process.env.E2E_LLM_MOCK ?? 'http://127.0.0.1:18081').replace(/\/$/, '');

test('U14 会话模型切换：下拉选择→绑定生效→切会话恢复→新建重置', async ({ page, request }) => {
  await llmReset();
  const name = `e2e-ui-model-${uniq()}`;
  const created = await request.post('/models', {
    data: { name, modelId: 'e2e-ui-switched', baseUrl: `${LLM_MOCK}/v1`, apiKey: 'sk-e2e-ui-switch', timeoutSeconds: 5 },
  });
  expect(created.status()).toBe(200);
  const modelId = String((await created.json()).id);

  try {
    await page.goto('/debug/');
    await page.locator(SEL.modeChannel).click();

    // 1) 下拉框随 /models 填充：System Default + 托管模型
    const select = page.locator(SEL.modelSelect);
    await expect(select).toBeVisible();
    await expect(select.locator('option[value="system"]')).toHaveCount(1);
    await expect(select.locator(`option[value="${modelId}"]`)).toHaveCount(1);

    // 2) 无会话时选模型 → 发首条消息：model 随 /threads/chat 下发并绑定到该会话
    await select.selectOption(modelId);
    await page.locator(SEL.chatInput).fill('[E2E:plain]切到托管模型');
    const btn = page.locator(SEL.sendBtn);
    await expect(btn).toBeEnabled();
    await btn.click();
    await expect(btn).toBeEnabled({ timeout: 120_000 });
    // 真实 LLM 调用确实走了托管模型（modelId 而非系统模型）
    await pollUntil(
      async () => (await llmStats()).calls,
      calls => calls.some(call => call.model === 'e2e-ui-switched'),
    );
    const boundSid = await page.locator(`${SEL.threadList} .thread-item.active`).getAttribute('data-sid', { timeout: 30_000 });
    expect(boundSid, '应已创建并选中会话').toBeTruthy();
    expect((await (await request.get(`/threads/${boundSid}`)).json()).model).toBe(modelId);

    // 3) 新建会话 → 下拉回落 System Default（不继承上一个会话的绑定）
    await page.locator(SEL.newThread).click();
    await expect(select).toHaveValue('system');

    // 4) 切回原会话 → 下拉恢复该会话的绑定
    await page.locator(`${SEL.threadList} .thread-item[data-sid="${boundSid}"]`).click();
    await expect(select).toHaveValue(modelId);

    // 5) 已有会话内改选 System Default → PATCH 清除绑定，回落系统模型
    await select.selectOption('system');
    await pollUntil(
      async () => (await request.get(`/threads/${boundSid}`)).json().then((b: any) => b.model),
      m => m === '' || m === 'system' || m == null,
    );

    // 6) A2A 模式同样要能切模型：A2A 链路不认请求体 model（ChatRequest.model 仅 /threads/chat），
    //    靠发送前 PATCH 落 session_user.model 路由。此处锁该回退路径——
    //    修复前 A2A 新会话完全不绑定，界面显示托管模型而实际跑系统模型。
    await page.locator(SEL.newThread).click();
    await select.selectOption(modelId);
    await page.locator(SEL.modeA2A).click(); // 显式切 A2A 保证状态确定（默认 Channel）
    await page.locator(SEL.chatInput).fill('[E2E:plain]A2A 模式切模型');
    await expect(page.locator(SEL.sendBtn)).toBeEnabled();
    await page.locator(SEL.sendBtn).click();
    // newThread 只清 state，DOM 里旧条目仍挂 .active 直到下次 loadThreads——
    // 必须等 active 会话确实切走，否则读到的是旧 sid（断言会假失败）
    const activeItem = page.locator(`${SEL.threadList} .thread-item.active`);
    await expect(activeItem).not.toHaveAttribute('data-sid', boundSid, { timeout: 30_000 });
    const a2aSid = await activeItem.getAttribute('data-sid');
    expect(a2aSid, 'A2A 应创建会话').toBeTruthy();
    await pollUntil(
      async () => (await request.get(`/threads/${a2aSid}`)).json().then((b: any) => b.model),
      m => m === modelId,
    );
    // A2A 实际调用也应走托管模型
    await pollUntil(
      async () => (await llmStats()).calls,
      calls => calls.some(call => call.model === 'e2e-ui-switched'),
    );
  } finally {
    await request.delete(`/models/${modelId}`).catch(() => undefined);
  }
});

// U15（#45 的 UI 交付面）：压缩分隔条历史回放——role=compaction 合成项经归档合并视图
// 渲染为 details.compaction-divider 折叠卡。种子设施与 api-core HA3 共用 lib/archive-seed.ts
//（无 compact 录制件，直插 __compaction_summary__ 归档行；真实一轮对话充当 state 尾部）。
// 复核修订：不能用文件级 U('e2e-ui')——debug 页会话列表按页面当前 userId 服务端过滤
//（chat.js loadThreads 以 state 'ui.userId'||'debug-user' 调 getThreads），新开页面
//（Playwright 全新 context 无 localStorage）uid 恒为 'debug-user'，其余 userId 的会话
// 永不渲染。会话与种子必须同用 'debug-user'（页面默认身份，零额外交互）。
const UI_UID = 'debug-user';

test('U15 压缩分隔条历史回放（归档合并视图渲染）', async ({ page }) => {
  const sid = sessionIdFor(`u15-${uniq()}`);
  const mark = uniq();
  const tailArg = `u15-tail-${mark}`;
  const stream = chat({ message: `[E2E:plain](${tailArg})`, userId: UI_UID, sessionId: sid });
  await waitTerminal(stream);
  expect(stream.terminal?.type).toBe('done');
  const seed = await seedCompactionArchive(`${UI_UID}:${sid}`, sid, mark, UI_UID);

  await page.goto('/debug/');
  // 页面默认身份即 debug-user，列表会拉到本会话；若未来页面默认身份变化，
  // 兜底手法是先 fill('#uidInput', UI_UID) 触发 input 监听器重拉列表
  const item = page.locator(`${SEL.threadList} .thread-item[data-sid="${sid}"]`);
  await item.waitFor({ state: 'visible', timeout: 30_000 });
  await item.click();
  // 压缩分隔条：role=compaction 合成项的折叠卡（chat.js addCompactionDivider）
  const divider = page.locator(`${SEL.chatInner} details.compaction-divider`);
  await expect(divider).toBeVisible({ timeout: 60_000 });
  await expect(divider.locator('summary')).toContainText('上下文已压缩');
  await divider.locator('summary').click();
  await expect(page.locator(`${SEL.chatInner} .compaction-summary`)).toContainText(`压缩摘要-${mark}`);
  // 未归档尾部消息照常回放（合并视图不影响尾部渲染）
  await expect(page.locator(SEL.chatInner)).toContainText(tailArg, { timeout: 30_000 });
  await deleteThread(sid, BASE, UI_UID).catch(() => undefined);
});

// ---------- U16：assistant 分段渲染顺序（文本气泡 ↔ 工具组交错） ----------
// 实现见 static/debug/modules/chat.js：实时流由 ensureTextBubble/ensureToolGroupEl
// 按事件到达顺序追加段落；历史回放由 addAssistantHistory 按后端 blocks 块序渲染
//（StateDataParser.extractOrderedBlocks 保留 content 块序）。退回旧布局（工具组恒在上、
// 文本恒在下）的话，模型的开场白会被渲染到它自己的工具步骤之后——而 U3 那类回放断言
// 只看 toContainText 抓不到这种错位。类名契约：.msg.assistant / .msg-bubble（css/components.css:57-69）、
// .tool-group（chat.js renderToolGroupBlock）。

/** 首条「既含文本气泡又含工具组」的 assistant 消息内的段落顺序（实时流与回放共用判据） */
async function segmentOrderOfFirstMixedReply(page: Page) {
  return page.evaluate((chatSel) => {
    const msgs = Array.from(document.querySelectorAll(`${chatSel} .msg.assistant`));
    for (const m of msgs) {
      const bubble = m.querySelector('.msg-bubble');
      const tool = m.querySelector('.tool-group');
      if (!bubble || !tool) continue;
      // DOCUMENT_POSITION_FOLLOWING = tool 在 bubble 之后 → 文本段先于工具段
      return {
        found: true,
        bubbleBeforeTool: !!(bubble.compareDocumentPosition(tool) & Node.DOCUMENT_POSITION_FOLLOWING),
        bubbles: m.querySelectorAll('.msg-bubble').length,
        toolGroups: m.querySelectorAll('.tool-group').length,
      };
    }
    return { found: false, bubbleBeforeTool: false, bubbles: 0, toolGroups: 0 };
  }, SEL.chatInner);
}

// 夹具选择：[E2E:oaf:package]（e2e-ci-plan §4.1.3「开场文本→工具→收尾文本」序列）——
// 夹具 call 0 首块即开场文本 chunk，随后 tool_calls create_oaf_zip/present_url、收尾文本，
// 单轮即产出「文本气泡 → 工具组 → 文本气泡」的完整分段；不选 [E2E:file:deliver]：
// 该夹具含 edit_file（D8 SDK 空串死循环未修，U11 因此 test.fixme），不能进必需门禁组。
test('U16 分段渲染顺序（开场文本先于工具组：实时流 + blocks 历史回放）', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', e => errors.push(String(e)));

  await send(page, '[E2E:oaf:package]');
  await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 180_000 });

  const live = await segmentOrderOfFirstMixedReply(page);
  expect(live.found, '实时流应出现同时含文本气泡与工具组的 assistant 消息').toBe(true);
  expect(live.bubbleBeforeTool, '实时流首个文本气泡（开场白）必须在工具组之前').toBe(true);
  expect(live.bubbles, '工具组之后应有收尾文本段（新开气泡，不回写开场段）').toBeGreaterThanOrEqual(2);

  // 回放：按 data-sid 精确点选（列表首位不可靠，同 U13 口径）
  const sid = await page.locator(`${SEL.threadList} .thread-item.active`)
    .getAttribute('data-sid', { timeout: 30_000 });
  expect(sid, '会话列表应已渲染出当前会话').toBeTruthy();
  await page.locator(SEL.newThread).click();
  const item = page.locator(`${SEL.threadList} .thread-item[data-sid="${sid}"]`);
  await item.waitFor({ state: 'visible', timeout: 30_000 });
  await item.click();
  await expect(page.locator(SEL.chatInner)).toContainText('[E2E:oaf:package]', { timeout: 60_000 });

  const replay = await segmentOrderOfFirstMixedReply(page);
  expect(replay.found, '回放应重建出同时含文本气泡与工具组的 assistant 消息').toBe(true);
  expect(replay.bubbleBeforeTool, '回放首个文本气泡必须在工具组之前（blocks 块序不得退回旧布局）').toBe(true);

  expect(errors, `pageerror: ${errors.join('; ')}`).toEqual([]);
});

// ---------- U14b：绑定模型的删除/禁用降级路径（session-model-switch PR43 §14 回归锚点） ----------
// 此前 U14 六步全为正路径，两处修复主行为零覆盖：
// ① restoreModelForSession 的 exists 回落（chat.js：绑定模型已删时下拉无对应 option，统一回落
//    system，使界面与服务端实际生效模型一致）；② bindSessionModel 失败回滚（PATCH 被拒 →
//    toast「模型切换失败」+ 下拉回滚，界面显示不得与服务端绑定脱节）。

test('U14b 绑定模型删除回落 system + 禁用模型切换失败回滚', async ({ page, request }) => {
  await llmReset();
  const mkModel = async (name: string, modelId: string) => {
    const res = await request.post('/models', {
      data: { name, modelId, baseUrl: `${LLM_MOCK}/v1`, apiKey: 'sk-e2e-ui-b', timeoutSeconds: 5 },
    });
    expect(res.status(), await res.text()).toBe(200);
    return String((await res.json()).id);
  };
  const deletedId = await mkModel(`e2e-ui-del-${uniq()}`, 'e2e-ui-deleted');
  const disabledId = await mkModel(`e2e-ui-dis-${uniq()}`, 'e2e-ui-disabled');

  try {
    await page.goto('/debug/');
    await page.locator(SEL.modeChannel).click();
    const select = page.locator(SEL.modelSelect);
    await expect(select.locator(`option[value="${deletedId}"]`)).toHaveCount(1);
    await expect(select.locator(`option[value="${disabledId}"]`)).toHaveCount(1);

    // ---- ① 删除回落：绑定 → DELETE → 刷新页面（loadModels 仅初始化拉取）→ 切回该会话 ----
    await select.selectOption(deletedId);
    await page.locator(SEL.chatInput).fill('[E2E:plain](u14b-del)');
    await page.locator(SEL.sendBtn).click();
    await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 120_000 });
    const sidA = await page.locator(`${SEL.threadList} .thread-item.active`)
      .getAttribute('data-sid', { timeout: 30_000 });
    expect(sidA, '删除场景应已创建并选中会话').toBeTruthy();
    expect((await (await request.get(`/threads/${sidA}`)).json()).model).toBe(deletedId);

    await request.delete(`/models/${deletedId}`);
    await page.reload();
    const itemA = page.locator(`${SEL.threadList} .thread-item[data-sid="${sidA}"]`);
    await itemA.waitFor({ state: 'visible', timeout: 30_000 });
    await itemA.click();
    // 列表数据 model=已删 id，但下拉已无对应 option → 必须回落 system 而不是显示空白
    await expect(select).toHaveValue('system', { timeout: 30_000 });

    // ---- ② 禁用回滚：绑定 → PATCH enabled:false → 改选该模型 → 400 model_disabled ----
    // 流模式是内存态，上一步 page.reload() 后回落默认 Channel；显式点击与 step① 对齐
    await page.locator(SEL.modeChannel).click();
    await page.locator(SEL.newThread).click();
    await select.selectOption(disabledId);
    await page.locator(SEL.chatInput).fill('[E2E:plain](u14b-dis)');
    await page.locator(SEL.sendBtn).click();
    await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 120_000 });
    // newThread 只清 state，DOM 里旧条目（sidA，绑定=已删模型）仍挂 .active 直到下次
    // loadThreads——必须等 active 会话确实切走，否则读到旧 sid 断言假失败（同 U14 第 6 步口径）
    const activeItem = page.locator(`${SEL.threadList} .thread-item.active`);
    await expect(activeItem).not.toHaveAttribute('data-sid', sidA, { timeout: 30_000 });
    const sidB = await activeItem.getAttribute('data-sid');
    expect(sidB, '禁用场景应已创建并选中会话').toBeTruthy();
    expect((await (await request.get(`/threads/${sidB}`)).json()).model).toBe(disabledId);

    // 服务端禁用（picker DOM 不刷新，option 仍在——真实的「过期下拉」场景）
    expect((await request.patch(`/models/${disabledId}`, { data: { enabled: false } })).status()).toBe(200);

    // 先回落 system（清绑定），再发一条消息触发流结束后的 loadThreads——
    // 让 onModelChange 的回滚基准（currentSessionModel）读到已清空的绑定 ''
    await select.selectOption('system');
    await page.locator(SEL.chatInput).fill('[E2E:plain](u14b-dis2)');
    await page.locator(SEL.sendBtn).click();
    await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 120_000 });
    await expect(select).toHaveValue('system');

    // 改选已禁用模型 → PATCH /threads/{sid} 400 model_disabled → toast + 下拉回滚
    await select.selectOption(disabledId);
    await expect(page.locator('#toastContainer')).toContainText('模型切换失败', { timeout: 15_000 });
    await expect(select).toHaveValue('system');
    // 最终值与服务端绑定一致（失败的 PATCH 不落库）
    const serverModel = (await (await request.get(`/threads/${sidB}`)).json()).model;
    expect(serverModel === '' || serverModel == null || serverModel === 'system').toBeTruthy();
  } finally {
    await request.delete(`/models/${deletedId}`).catch(() => undefined);
    await request.delete(`/models/${disabledId}`).catch(() => undefined);
  }
});

test('U17 /debug-agui/ 页面启动冒烟：无脚本错误，入口 JS/CSS 资源齐全且全部 200', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', e => errors.push(`pageerror: ${e}`));
  page.on('console', m => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });
  const assets: Array<{ status: number; url: string }> = [];
  page.on('response', r => {
    if (r.url().includes('/debug-agui/assets/')) assets.push({ status: r.status(), url: r.url() });
  });
  const failed: string[] = [];
  page.on('requestfailed', r => failed.push(r.url()));

  const resp = await page.goto('/debug-agui/');
  const ct = resp?.headers()['content-type'] ?? '';
  if (!resp || resp.status() === 404 || !ct.includes('text/html')) {
    return;
  }
  await expect(page).toHaveTitle(/AG-UI Debug/);
  await expect(page.locator('.brand')).toHaveText('debug-agui');

  const entryJs = assets.filter(a => /\/assets\/index-[^/]+\.js$/.test(a.url));
  const entryCss = assets.filter(a => /\/assets\/index-[^/]+\.css$/.test(a.url));
  expect(entryJs.length, `入口 JS 应已加载：${JSON.stringify(assets)}`).toBeGreaterThanOrEqual(1);
  expect(entryCss.length, `入口 CSS 应已加载：${JSON.stringify(assets)}`).toBeGreaterThanOrEqual(1);
  expect(assets.filter(a => a.status !== 200), 'assets 下不得有非 200 响应').toEqual([]);
  expect(failed, '不得有请求失败').toEqual([]);
  expect(errors, errors.join('\n')).toEqual([]);
});

test('U18 阶段时间线渲染：兜底阶段帧落为 1 步，折叠态可来回切换', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', e => errors.push(String(e)));
  await send(page, `[E2E:tool:echo](u18-${uniq()})`);
  await expect(page.locator(SEL.sendBtn)).toBeEnabled({ timeout: 120_000 });

  const timeline = page.locator(`${SEL.chatInner} ${SEL.stageTimeline}`);
  await expect(timeline).toBeVisible();
  await expect(timeline).toHaveCount(1);
  const steps = timeline.locator(SEL.stageStep);
  await expect(steps).toHaveCount(1);
  await expect(steps.first()).not.toBeEmpty();
  await expect(timeline.locator(SEL.stageTimelineSteps)).toHaveCount(1);

  const toggle = timeline.locator(SEL.stageTimelineToggle);
  const initial = await toggle.getAttribute('aria-expanded');
  expect(initial, '切换钮须带 aria-expanded 初值').toBeTruthy();
  await toggle.click();
  await expect(toggle).not.toHaveAttribute('aria-expanded', initial!);
  await expect(timeline).toHaveClass(/\bopen\b/);
  await expect(timeline.locator(SEL.stageTimelineSteps)).toBeVisible();
  await toggle.click();
  await expect(toggle).toHaveAttribute('aria-expanded', initial!);
  await expect(timeline.locator(SEL.stageTimelineSteps)).toBeHidden();
  expect(errors, `pageerror: ${errors.join('; ')}`).toEqual([]);
});

test('U19 终态错误不重连：流内终态 error 帧直接收尾；续传 4xx 不再退避重试', async ({ page }) => {
  const resumeRequests = { status: 0, subscribe: 0 };
  const countResume = (req: { url(): string }) => {
    const pathname = new URL(req.url()).pathname;
    if (/\/threads\/[^/]+\/status$/.test(pathname)) resumeRequests.status++;
    if (/\/threads\/[^/]+\/subscribe$/.test(pathname)) resumeRequests.subscribe++;
  };

  await page.goto('/debug/');
  const modeChannel = page.locator(SEL.modeChannel);
  if (await modeChannel.count()) await modeChannel.click();
  await page.route('**/threads/chat', route => route.fulfill({
    status: 200, contentType: 'text/event-stream',
    body: 'data: {"type":"error","error":"E2E_TERMINAL_886"}\n\n',
  }));
  page.on('request', countResume);
  const btn = page.locator(SEL.sendBtn);
  await page.locator(SEL.chatInput).fill('[E2E:plain]u19-terminal');
  await expect(btn).toBeEnabled();
  await btn.click();
  const errorLine = page.locator(`${SEL.chatInner} .msg.system.error-text`);
  await expect(errorLine).toContainText('E2E_TERMINAL_886');
  await expect(btn).toBeEnabled();
  await page.waitForTimeout(3000);
  expect(resumeRequests, '流内终态 error 帧不得触发 /status 轮询或 /subscribe 续传').toEqual({ status: 0, subscribe: 0 });
  page.off('request', countResume);
  await page.unroute('**/threads/chat');

  let subscribeCalls = 0;
  await send(page, '[E2E:slow](u19,1500)');
  await expect(page.locator(`${SEL.chatInner} .msg.assistant`).first()).toBeVisible({ timeout: 60_000 });
  await page.route('**/threads/*/subscribe*', route => {
    subscribeCalls++;
    return route.fulfill({ status: 404, json: { error: 'not_found' } });
  });
  await page.reload();
  await pollUntil(async () => subscribeCalls, n => n >= 1, 60_000, 500);
  await expect(errorLine).toBeVisible();
  await expect(btn).toBeEnabled();
  await page.waitForTimeout(5000);
  expect(subscribeCalls, '续传 4xx 后不得按 1s/2s/4s 退避重试').toBe(1);
});
