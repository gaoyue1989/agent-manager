# Agent Framework — API 文档

**版本:** v2.1.0 (Java) — 无状态单次流架构
**复核日期:** 2026-10-25（master @ `e729a67`）— 增量重核：新增 §AG-UI 协议 API（`/agui/*`，
b2946ca，默认关闭；事件词表权威见 [api-frontend-sse.md](api-frontend-sse.md) §15）
（最新 2026-11-26：增补 chat `presetTurn` 请求体字段（预置一问一答轮次，preset-answer-turn-design-261126）；2026-11-09：增补 chat `tools` 请求体字段与 `/tools` 的 fullName/sessionControllable/sessionTools/?tools=（session-tool-list-design）；2026-11-04：增补 PUT /sandbox/env 与 /debug/monitor 三端点、skills 请求体字段（对应 PR #223 后 HEAD）；
上一轮 2026-10-08：Flyway V9（#87 PER_PEER 会话重键）、llm-calls 记录键 gw-hash 形态订正；
上一轮 2026-10-01 @ `4a4dea8`：数据表迁 Flyway（V1–V8）、模型采样参数、confirm_context 多行化、
`/a2a/jobs`、ASKING 入口预检、远程转发事件标注；
2026-09-26 @ `a263b92` 已按源码重核端点清单、`/tools` 契约、数据表与事件类型）

> **现状核对**：本篇是 REST 契约权威，与 [api-frontend-sse.md](api-frontend-sse.md)（前端视角）、
> [api-thread-spec.md](api-thread-spec.md)（会话协议契约，E2E 断言权威）并行。
> 面向使用者的上手流程见 [agent-creation-guide.md](agent-creation-guide.md)。

---

## REST 端点

### GET /

服务信息 + 协议声明。

```bash
curl http://localhost:8100/
```

**响应:**

```json
{
    "agent": "test-agent",
    "description": "A test agent",
    "version": "1.0.0",
    "protocols": {
        "a2a": "1.0.0",
        "a2ui": "v0.8",
        "oaf": "v0.8.0",
        "agent_protocol": {"enabled": false, "streaming": false, "hitl": false, "task_store": ""}
    },
    "oaf": {
        "tools": ["Read", "Bash", "Edit"],
        "skills": 1,
        "mcp": 1,
        "sub_agents": 0
    },
    "endpoints": {
        "agent_card": "/.well-known/agent-card.json",
        "jsonrpc": "/",
        "threads": "/threads",
        "health": "/health",
        "debug": "/debug",
        "metadata": "/metadata"
    },
    "engine": "AgentScope Java 2.0"
}
```

> `protocols.agent_protocol` 为远程子 agent（Agent Protocol）能力开关，与 `/.well-known/agent-card.json` 同源（`InfoController.agentProtocolStatus`）；`GET /metadata` 另返回 `agent_protocol` 与 `a2a_job`（A2A 幂等 Job 状态）两个顶层字段。

---

### GET /metadata

完整 Agent 元数据（skills 返回对象数组而非数量；`?includeDetails=true` 追加 tools/subAgents/model/endpoints）。

```bash
curl http://localhost:8100/metadata
```

---

### GET /health

健康检查。

```bash
curl http://localhost:8100/health
```

**响应:**

```json
{
    "status": "healthy",
    "agent": "test-agent",
    "slug": "acme-test-agent",
    "llm_configured": true,
    "engine": "AgentScope Java 2.0",
    "version": "1.0.0",
    "tenant_prefix": "acme-test-agent"
}
```

---

### GET /.well-known/agent-card.json

A2A Agent Card 发现端点。

```bash
curl http://localhost:8100/.well-known/agent-card.json
```

---

### GET /skills

技能列表。返回「OAF frontmatter 声明 ∪ `/config/skills` 目录事实」的合并视图。

```bash
curl http://localhost:8100/skills
```

可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212）。

**响应：** `[{name, description, version, source, required, dynamic, declaredButMissing}]`

> `dynamic: true` 表示该技能由 `/config/skills` 目录发现（每轮重扫，**新增后下一轮对话即生效**）；
> `declaredButMissing: true` 表示在 AGENTS.md 里声明了但目录缺失（仅告警不阻断启动）。

---

## 技能管理 API

`/config/skills` 目录是**只读**的 OAF 包内容，因此管理面走 `agent_fs`（可写区），分两档：
包内基线（L2，动态加载）+ 用户个人技能（L4，按 userId 隔离）。设计见
[oaf-skills-dynamic-loading-plan.md](oaf-skills-dynamic-loading-plan.md)。

### 包内技能管理

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/skills/manage` | 全部技能（含禁用项，含 `enabled`、`displayName`、`readOnly`/`writable` 字段；响应头附带 `X-Skills-Read-Only` 与 `X-Skills-Toggle-Writable`） |
| GET | `/skills/available` | `/` 补全候选（返回项含 `displayName`；规范技能名支持中文标点如 `（）`，`/Skill` 解析按最长前缀+右边界匹配）。按 `X-User-Id`（或 `?userId=`）合并该用户的 L4 技能；可选 `?skills=`（逗号分隔）白名单过滤 |
| GET | `/skills/parse-refs?message=` | 预览消息中的 `/Skill` 解析结果：`{skills:[...], count}`；可选 `?skills=`（逗号分隔）：按本轮可用技能白名单过滤返回，缺省/空=不过滤（session-skill-list-design §6，#212） |
| POST | `/skills/batch` | multipart `files` 批量上传（≤20 个 .zip，单包 ≤20MB，整批原子校验），返回 `{names, count, revision}`；S3 模式下单次递增 `revision` 并原子发布 `_bundles/{sha256}.tar.gz` 与 `_manifest.json` |
| POST | `/skills/upload` | multipart `file`（.zip，≤20MB），返回 `{name, message, skill?}` |
| DELETE | `/skills/{name}` | 删除（校验无 `..` / `/` / `\` 开头 `.`） |
| PUT | `/skills/{name}/toggle` | 启停切换：`{name, enabled, message}`；只读挂载且有共享库时写入 `skill_state` 表（无共享库返回 `403 read_only`）；只读挂载下上传/删除/改写内容返回 `403 read_only` |
| GET | `/skills/{name}/content` | 读 `SKILL.md`：`{name, content}` |
| PUT | `/skills/{name}/content` | 写 `SKILL.md`，body `{content}`（≤100KB） |
| GET | `/skills/{name}/download` | **下载技能整目录为 zip**（`{name}.zip`，含 `scripts` 等资源、保留原始字节）；技能仅被 frontmatter 声明而无目录 → 404 |

> `GET /skills/users/{name}` 与 `GET /skills/{name}/content` 在 `name == "content"` 时同时匹配，
> 由更具体的 `/skills/{name}/content` 命中（Spring 路由优先级）；`name == "toggle"` 与
> `PUT /skills/{name}/toggle` 同理。个人技能名恰为 `content`/`toggle` 属既有窄边界。

### 用户个人技能（L4）

命名空间 `agents/{agent}/users/{uid}/skills`。**用户身份取网关注入的 `X-User-Id` 请求头**
（缺失 400 `missing_user_id` / 非法 400 `invalid_user_id`），URL 路径不再携带 userId。
生效范围分档：非沙箱档下一轮会话生效；沙箱档由「会话开始物化 L4」投影进容器，在该用户下一个 turn 生效。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/skills/users` | 当前用户的 L4 技能：`{userId, skills, tombstones}`；每个技能含 `description`/`enabled`/`updatedAt`/`hasPackageBaseline`/`adminOverride` |
| GET | `/skills/users/{name}` | 读单个个人技能。query `file` 默认 `SKILL.md`（只读） |
| GET | `/skills/users/{name}/download` | **下载技能整目录为 zip**（`{name}.zip`；有 L4 覆盖导 L4，否则回落包内基线；两侧都无 → 404） |
| PUT | `/skills/users/{name}` | 写个人技能，body `{content}`（≤1MB）。重新写入自动清除禁用标记（恢复启用） |
| PUT | `/skills/users/{name}/toggle` | **启停个人技能**（仅对有 L4 覆盖的技能可用，无 → 404）：返回 `{userId, name, enabled, message}`；禁用写 `/{name}/.disabled`，禁用后从 `/skills/available`、`/Skill` 合并视图排除且沙箱物化/回写跳过 |
| POST | `/skills/users/upload` | **zip 上传个人技能**（multipart `file`，≤10MB；文本单文件 ≤1MB、单技能总大小 ≤20MB、文件数 ≤200；图片等资源文件不参与单文件上限，仅计入技能总大小）：解压定位 SKILL.md（支持扁平或**多层包裹目录**，用户常对整个文件夹压缩；条目名支持 UTF-8 与 GBK，Windows 压缩的中文文件名自动回退 GBK 解码），技能名取 frontmatter `name`（回落包裹目录名/文件名），同名**覆盖**；文本编码 **UTF-8 优先、GBK 自动转码**（SKILL.md/脚本等 ANSI 保存可直接上传）；真正的二进制（图片等）**跳过并列入 `skipped`**（KV 只存字符串；UTF-8/GBK 都解不出才 400 拒绝）。**与包内公共技能重名的新建上传 → 409 `name_conflicts_with_package`**（要求改名后重传；想基于公共技能定制走 `/skills/users/{name}/sync-from-package` 再编辑）——该用户已有同名 L4 覆盖时按更新放行。响应 `{name, action, files, skipped, version}` |
| POST | `/skills/users/validate` | **Skill 安装包预校验**（multipart `file`，只读，不写 agent_fs）：与 `/skills/users/upload` 共用同一解析/扫描实现（解压、定位 SKILL.md、命名、包内重名、逐文件规则），市场方可在上架前判断能否安装。**校验不通过也返回 HTTP 200**，用 `valid` 区分；`errors[]` 每项含 `{code, path, message, fix}`（错误码如 `invalid_zip`/`missing_skill_md`/`skill_name_unsafe`/`skill_name_invalid`/`skill_key_too_long`/`content_too_large`/`skill_total_too_large`/`skill_files_too_many`/`skill_md_encoding`/`zip_too_large`/`zip_path_traversal`/`zip_entries_too_many`/`zip_entry_encoding`/`name_conflicts_with_package`），`warnings[]` 为可安装提示（`binary_file_skipped`/`wrapped_layout`/`name_fallback`），`files[]` 给出包内文件与安装处置（`ok`/`skipped`/`ignored`/`invalid`）。响应 `{userId, valid, name, action, skillRoot, summary, errors, warnings, files, skipped, message}`；包体重命名冲突仅在该用户尚无同名 L4 时判为错误，`action=updated` 表示将覆盖已有个人技能 |
| DELETE | `/skills/users/{name}` | 删个人技能，**写 tombstone**（`/{name}/.deleted`），防沙箱内副本复活 |
| POST | `/skills/users/{name}/sync-from-package` | 把包内基线下发为个人版：`{files, skipped, message}`（文本 UTF-8/GBK 自动转码；非文本文件**跳过**并列入 `skipped`，与 zip 上传同口径） |
| GET | `/debug/user-skills` | **全量用户索引**（运维/调试）；`{count, users:[...], truncated?}`；索引失败 500 |

**回写仲裁（两个 KV 元数据键，命中即跳过同名技能）：**

| 标记 | 写入方 | 作用 |
|------|--------|------|
| `/{name}/.deleted` | 管理面删除 | 防删除被容器内副本复活 |
| `/{name}/.admin-override` | 管理面写入（PUT / 下发 / 上传） | 防管理面写入被同代容器内旧副本改回 |

代价是标记生效期间，容器内 `skill_manage` 对该技能的修改不落库。状态与清除方式经
`GET /skills/users` 的 `tombstones` 字段与删除 / PUT 响应下发。

---

### GET /mcp

MCP 服务器列表。

```bash
curl http://localhost:8100/mcp
```

**字段说明：**

| 字段 | 说明 |
|------|------|
| `server` | MCP 服务器名 |
| `vendor` | 供应商 |
| `connection_type` | 传输类型（sse / streamableHttp / stdio） |
| `url` | 连接地址 |
| `tool_count` | 实际注册的工具数（受 ActiveMCP.json `enabled: false` 过滤影响） |
| `has_ui` | MCP Apps：该 server 是否存在带 UI 元数据的工具 |

---

### GET /tools

工具列表。默认只返回 MCP 业务工具；`includeInternal=true` 时额外输出两段内置工具视图。

```bash
curl 'http://localhost:8100/tools'
curl 'http://localhost:8100/tools?includeInternal=true'
```

**query 参数：**

| 参数 | 默认 | 说明 |
|------|------|------|
| `includeInternal` | `false` | 是否输出自定义工具段与 SDK 内置段 |
| `tools` | （空） | 会话级白名单预览（逗号分隔，裸名/全名均可）：只裁剪 MCP 段与 internal 段（与 `POST /threads/chat` 的 `tools` 字段同口径，经 SessionToolScopeService 归一），sdkInternal 段不受影响；缺省/空串 = 不过滤（存量语义）。**闭环用法**：`GET /tools` → 取 `sessionTools.tools` → 逐名传入 chat/A2A `tools` 字段，收敛结果 = 该清单 ∪ 全部内置（查询即所得） |

**响应结构（三段并列）：**

```json
{
  "tools": [
    { "name": "get_weather", "fullName": "mcp__weather__get_weather", "server": "weather",
      "category": "mcp", "sessionControllable": true, "description": "Get weather" },
    { "name": "echo", "category": "internal", "source": "builtin", "declared": true, "sessionControllable": true }
  ],
  "totalCount": 2,
  "mcpCount": 1,
  "internalCount": 1,
  "sdkInternal": [ { "name": "read_file", "category": "sdk", "source": "sdk", "sessionControllable": false } ],
  "sdkInternalCount": 1,
  "sessionTools": {
    "tools": ["get_weather", "echo", "..."],
    "count": 7,
    "hint": "Pass these names (bare) in chat/A2A 'tools'; MCP tools also accept full name mcp__{server}__{tool}. Built-in tools are always visible and not session-controllable (disable via package deniedTools)."
  }
}
```

**`tools[]` 字段：**

| 字段 | 说明 |
|------|------|
| `name` | 工具名（MCP 工具为远端裸名，不带 `mcp__{server}__` 前缀） |
| `fullName` | **仅 MCP 段有**：`mcp__{server}__{tool}` 展示名，可传入 chat/A2A `tools` 字段的全名别名（session-tool-list-design §5） |
| `sessionControllable` | 是否受会话级 `tools` 白名单控制：MCP/internal 段恒 `true`，sdkInternal 段恒 `false`（内置恒可见） |
| `category` | `mcp` / `internal` / `sdk`（**没有 `builtin` 这个取值**） |
| `server` | **仅 MCP 段有**：来源 server 名 |
| `source` | **仅内置段有**：`builtin`（`@Tool` 或插件）/ `sdk` |
| `declared` | **仅 internal 段有**：是否出现在 OAF `tools:` 声明列表中 |
| `description` | 工具描述 |
| `uiResourceUri` | MCP Apps（可选）：工具绑定的 `ui://` 资源 URI |
| `appOnly` | MCP Apps（可选，默认 false）：`ui.app_only: true` 的工具仅卡片展示（不注册 Toolkit、不在 `sessionTools` 清单内） |

**计数口径（易踩坑）：**

| 字段 | 统计范围 |
|------|----------|
| `totalCount` / `mcpCount` / `internalCount` | **只统计 MCP + 自定义两段**（旧口径，为不破坏消费方保持不变） |
| `sdkInternalCount` | SDK 内置段规模——Harness 自注册工具通常有 20+ 个 |

- `includeInternal=false` 时，`internalCount=0`、`sdkInternal=[]`、`sdkInternalCount=0`（键恒存在，不会缺）。
- `sdkInternal` 是 **fail-soft**：Agent 未就绪或枚举异常时返回空列表，不让 `/tools` 失败。
- `deniedTools` 按类粒度剔除，会同时反映在 internal 与 sdkInternal 两段。

> **变更记录**：issue #39（2026-09-26）起 SDK 内置工具从 `tools[]` 拆到独立的 `sdkInternal[]`，
> 并把原 `category: builtin` 拆为 `internal` + `source`。消费方如按 `category == "builtin"` 过滤需改。
> 前端侧说明见 [api-frontend-sse.md](api-frontend-sse.md) §7.1。

---

### POST /admin/reload

OAF 配置动态 reload（docs/oaf-dynamic-reload-plan.md）。PVC /config 原位更新后免重启生效。

```bash
curl -X POST "http://localhost:8100/admin/reload?scope=auto"
curl -X POST "http://localhost:8100/admin/reload?scope=mcp&server=weather"
```

**Query 参数：**

| 参数 | 说明 |
|------|------|
| `scope` | `auto`（默认，指纹比对自动分流：仅 MCP 配置变 → 原地 reload；AGENTS.md 变 → 整包重建 agent）/ `mcp`（仅 MCP 原地 reload，重解析 frontmatter，声明增删即时生效；可加 `&server=<name>` 精准单 server）/ `agent`（强制整包重建，含 MCP 全量注册） |

**响应（200）：**

```json
{
  "scope": "mcp",
  "fingerprint_changed": true,
  "agent_rebuilt": false,
  "mcp_servers": [{"server": "weather", "action": "reloaded", "ok": true, "tool_count": 1}]
}
```

- `action`：`reloaded` / `removed`（声明已删除）/ `skipped`（fail-soft 注册失败）/ `registered`（整包重建路径）
- **失败（500）**：`{"scope", "error", "note": "old configuration remains active"}` —— 旧配置继续服务，修正后重新触发即可
- 生效语义：下一轮对话；进行中 turn 不打断；重复触发（指纹未变）返回 `scope=noop`

---

### GET /admin/reload

reload 只读状态（无副作用）。

```bash
curl http://localhost:8100/admin/reload
```

```json
{"scope": "status", "registeredServers": [{"server": "weather", "connected": true, "tool_count": 1}]}
```

---

### GET /mcp/{server}/resources/ui

MCP Apps：读取工具 UI 资源 HTML（经 CSP 元数据注入返回）。

---

### GET /mcp/{server}/resources

MCP Apps：列出该 server 全部 `ui://` 资源。

---

### POST /mcp/{server}/tools/{tool}

MCP Apps：UI 卡片代发工具调用。

---

### POST /mcp/ui-context

MCP Apps (4.7)：静默更新模型上下文。

---

### GET /system-prompt

系统提示词。

---

## 会话 API（O7：统一迁 /threads）

### GET /threads

Thread 列表（agent_state 表 session_id 去重）。

```bash
curl http://localhost:8100/threads
```

**响应:**

```json
[
    {
        "session_id": "acme-test-agent:thread-1",
        "thread_id": "thread-1",
        "user_id": "alice",
        "title": "销售数据分析",
        "model": "",
        "protocol": "native",
        "updated_at": "2026-08-21T10:00:00Z"
    }
]
```

> `title` 来源：手动重命名（PATCH）或**系统模型自动生成**（新会话首条消息后异步生成，已有标题不覆盖）；
> `model` 为会话绑定模型（`model_config.id`，空串 = 默认/系统模型），见 [模型 API](#模型-api会话可切换)。
> `protocol` 为会话协议标识（`native`|`agui`，Flyway V29，空/NULL 回落 `"native"`）；跨协议调用返回 409 `protocol_mismatch`，见上文「会话级协议锁定（V29）」。

---

### GET /threads/{sessionId}/history

Thread 历史消息 + pendingConfirm。

**查询参数**：

| 参数 | 默认 | 说明 |
|------|------|------|
| `includeArchived` | `true` | 归档合并开关；`false` 退回仅 agent_state 的现状行为 |
| `limit` | `200` | 归档合并视图分页条数；`<=0` 不分页 |
| `beforeId` | — | 归档行 id 游标（取该 id 之前更早的一页）；翻页只走归档行 |

**数据源**：归档开启（`AGENT_HISTORY_ARCHIVE_ENABLED`，默认 true）时为**双源合并视图**——
归档消息轨 `session_message`（append-only，AgentState 落库时 write-through，压缩前的原文在此）
按 id 升序为时间线基底，`agent_state` 当前上下文的未归档消息合入基底末尾；压缩摘要消息
（`__compaction_summary__`）渲染为 `role=compaction` 分隔条。**压缩不再吞噬历史**。
归档关闭或查询故障时自动回退仅 `agent_state`。

`agent_state`（官方 SDK 自动持久化的 AgentState）仍是当前上下文的事实来源——
工具调用带 `state`（ToolCallState：pending/asking/allowed/submitted/finished），
工具结果带 `state`（ToolResultState：success/error/denied/interrupted）与 `output`，
覆盖 HITL 批准后的恢复段，不受 Redis 事件流 TTL 限制。

> **合成提醒消息已过滤**：SDK 会把后台子 agent 任务投递提醒以 `role=USER` + `name=system` +
> `metadata.agentscope_synthetic=true` 持久化进 `AgentState.context`（内容形如
> `<system-reminder>…</system-reminder>`）。它不属对话轮次，history 解析（`StateDataParser`）
> 按合成标记 + `name=system` 双判据将其剔除，不再以 `role=user` 冒充用户提问上屏。
> 压缩摘要（`name=__compaction_summary__`）不在此列，照常转 `role=compaction`。

> **已注入的会话上下文**：响应顶层 `context[]` 与 `messages` 平级，按注入顺序列出该会话经
> `POST /threads/{sid}/context` 注入的参考资料（`key` / `title` / `content` / `content_chars` /
> `created_at` / `updated_at`）。它是展示用的派生视图，真相源是 `session_context` 表；读取失败时
> 省略该字段，消息照常返回。

> **turn 执行中即可见用户输入（2026-10-12）**：SDK 只在整轮结束后才落库 agent_state/归档，
> 此前「发送消息后立即刷新、从历史列表进入会话」详情恒空。现由回合起始中间件
> （`TurnInputArchiveMiddleware`）在输入确定、尚未执行时把本回合真实用户输入直接归档进
> `session_message`——turn 执行中 history 至少可见用户提问，助手回复待 turn 结束补齐。
> slot 键与 turn 结束 write-through 完全同构、`msg_id` 同源，upsert 幂等不产生重复。
> 归档关闭（`AGENT_HISTORY_ARCHIVE_ENABLED=false`）时不生效（无消费方）。

> **/Skill 注入区块不上屏（2026-10-12）**：用户消息里的 `/SkillName` 会被
> `SkillInjectionService` 展开成引用标记 + 整篇 SKILL.md（模型必须有完整 Skill 上下文）。
> history 展示层会剥离该注入区块（`SkillInjectionService.stripInjectedSkills`），
> `messages[].content` 只保留**用户自己敲的内容**——如
> `[/Skill:pdf] 帮我处理文件`。落库原文仍含注入内容（模型上下文事实不变），仅展示剥离。

> **turn 失败留痕（2026-10-12）**：turn 以 `error` 终态结束（如模型网关 503 重试耗尽）时，
> 失败原因会以一条 `role=assistant`、`name=__turn_error__` 的消息写入 `session_message`
> （内容 `⚠️ 本次执行失败：<原因>`，`msg_id=__turn_error__:{replyId}` 幂等）。此前错误只以 SSE
> `error` 帧发给当时连着的前端，刷新后 history/status 不体现失败，只剩回合起始归档留下的
> 用户提问（孤儿提问）——用户无从得知上轮失败。现刷新后可直接在历史里看到失败提示
> （敏感值已遮掩、超长截断 500 字）。

`pendingConfirm` 优先取 state 中挂起的 ASKING 工具（`source=agent_state`，与 confirm_context
的 30 分钟 TTL 无关），无则回落 confirm_context（`source=confirm_context`，兼容老会话）。
详见 [history-agentstate-design.md](history-agentstate-design.md) 与
[session-history-archive-design.md](session-history-archive-design.md)。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/history
```

**响应:**

```json
{
    "session_id": "acme-test-agent:thread-1",
    "pendingConfirm": {
        "reply_id": "reply-001",
        "source": "agent_state",
        "tools": [
            {"tool_call_id": "uuid", "name": "submit_application", "input": {"action": "submit"}}
        ]
    },
    "messages": [
        {"role": "user", "content": "提交申请", "msg_id": "m1", "origin": "archive", "reply_id": "reply-001"},
        {"role": "compaction", "type": "compaction_summary", "content": "…压缩摘要…", "msg_id": "m2", "created_at": "…"},
        {"role": "assistant", "content": "请确认是否提交？", "msg_id": "m3", "origin": "archive",
         "tool_calls": [
            {"id": "call_1", "name": "list_images", "input": {},
             "state": "success", "output": "images: [...]"},
            {"id": "call_2", "name": "publish_service", "input": {"packageId": 3},
             "state": "asking"}
         ]}
    ],
    "hasMore": false,
    "nextBeforeId": null,
    "files": [
        {"type": "file_ready", "file_id": "…", "file_name": "report.pdf",
         "mime_type": "application/pdf", "size": 102400,
         "download_url": "/files/…", "reply_id": "reply-001"}
    ]
}
```

**合并视图新增字段**（`messages[]`，存量会话仅 `origin=state` 或缺省）：

| 字段 | 说明 |
|------|------|
| `msg_id` | SDK Msg.id（toRoleContentList 透传；tool_calls 内层的 `id` 是工具调用 id，勿混淆） |
| `origin` | `archive`（来自消息轨归档，压缩前原文）/ `state`（来自 agent_state 当前上下文） |
| `generate_reason` | 仅 SDK 写入了生成原因的 assistant 消息携带（只增不改）：`TOOL_RETURN_DIRECT` = 直返工具结果的收尾消息，`content` 即原样内容；纯图片直返（无 text 块）时 `content` 为空，图片数据经 `blocks[]` 的 `image` 块下发（`{type:"image", media_type, data?/url?}`，见 [mcp-direct-return-design-261123.md](../../docs/design/mcp-direct-return-design-261123.md)）；`INTERRUPTED` = 用户停止后的恢复消息 |
| `role=compaction` 项 | 压缩分隔条合成项：`type=compaction_summary`，`content` 为摘要文本；老前端忽略即可 |
| `reply_id` | 仅 assistant 携带；**按轮分配**——同一轮的多条 assistant 消息共享同一个 turn replyId（ReAct 一轮可产生多条 assistant）。取值优先级：归档行 > 消息 metadata 锚点（`/threads/chat`、AG-UI 写入的 user 消息 turn id；SDK ASKING 消息的 confirm replyId）> Redis reply 索引顺序兜底（按首个事件 seq，逐轮消费一个 id）。与 `files[].reply_id` 同源，可直接对应 |
| `hasMore` / `nextBeforeId` | 归档分页游标；`nextBeforeId` 传回 `beforeId` 取更早一页 |

> **`files[]`（顶层）**：产出文件（`present_file` / `present_url`）在历史回放时经 `file_asset` 表
> 关联本会话，供前端补渲染下载卡片。卡片字段与 SSE `file_ready` 帧**逐字段对齐**：
> `type`（固定 `file_ready`）/ `file_id` / `file_name` / `mime_type` / `size` / `download_url`
> 同名同义；`reply_id` 是历史回放独有的挂载键（= SSE 帧信封的 `replyId`，与 `messages[]` 中该轮
> assistant 消息的 `reply_id` 同源），前端据此把卡片挂回该轮气泡。
> `download_url` 口径与 SSE 一致：直连为服务根相对路径 `/files/{id}`，经代理（`X-Forwarded-Prefix`）
> 访问时为从域名根解析的完整路径（客户端免拼前缀）。
>
> **`messages[].files[]`（用户上传附件）**：字段为 `file_id` / `file_name` / `mime_type` / `size` /
> `download_url` / `origin=upload`（无 `type`、无 `reply_id`），由消息 metadata 的 `file_ids` 关联回填。

**工具结果字段**（`tool_calls[]`）：

| 字段 | 说明 |
|------|------|
| `summary` | 人可读调用摘要（与 SSE `tool_call_summary.summary` 同一文案，如「读取 uploads/a.xlsx」）；前端历史回放优先展示它，缺失时回落 `name` |
| `state` | 结果状态（`success`/`error`/`denied`/`interrupted`）优先；无结果时回落 ToolCallState（如 `asking`） |
| `output` | 工具结果文本；**敏感值已遮掩**（密钥键值对 / `tp-` token / Bearer），且已按上限截断 |
| `output_truncated` | 可选：`true` 表示因超限被截断 |
| `output_full_length` | 可选：截断前的完整字符数 |

**有序块序列**（assistant 消息可选字段 `blocks`）：

`content` 是所有 text 块的拼接、`tool_calls` 是工具块的集合——两者是平行提取，彼此先后已丢。
`blocks` 按 `Msg.content` 原始块序补回该信息，供 Debug Console 按**真实发生顺序**渲染
（开场白留在它那批工具步骤的上方）；元素形如：

| 元素 | 字段 | 说明 |
|------|------|------|
| `{"type":"text","text":"…"}` | `text` | 一个 text 块的原文 |
| `{"type":"tool","id":"…","name":"…"}` | `id`/`name` | 一个 tool_use 块；`state`/`output` 等结果字段仍从 `tool_calls[]` 按 id 认领 |

- thinking 块不上屏、tool_result 块不进 `blocks`（结果仍由 `tool_calls[]` 承载）
- 仅 assistant 消息携带；content 非数组（旧格式字符串）时不写该键，前端退回「工具组在上、文本在下」旧布局
- 既有键（`content`/`tool_calls`/`msg_id`/…）不受影响

截断上限由 `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` 控制（默认 8000，`<=0` 关闭）。

---

### GET /threads/{sessionId}

会话详情：`session_id` / `user_id` / `model` / `updated_at` / `pendingConfirm` / `files` / `messages` / `context`。
结构与 `GET /threads/{sessionId}/history` 基本一致，额外带 `user_id`、`model`、`updated_at`；
messages 固定为归档合并视图首页（翻页走 history 的 `beforeId`）。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1
```

---

### PATCH /threads/{sessionId}

重命名会话 / 切换会话级模型。**两个字段都可选**，只传其一合法。

```bash
curl -X PATCH "http://localhost:8100/threads/acme-test-agent:thread-1" \
  -H 'Content-Type: application/json' \
  -d '{"title":"新的会话标题","model":"my-model-id"}'
```

**请求体：**

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `title` | String | | 会话标题；**自动生成后也可在此手动改** |
| `model` | String | | 会话绑定模型（`model_config.id`）；`""` / `"system"` 清除覆盖回默认 |

**响应：** `{"session_id": "...", "title": "...", "model": "..."}`

---

### DELETE /threads/{sessionId}

删除会话。级联清理 `agent_state` / `agent_fs` / `session_user` / `turn_lease` /
`confirm_context` / `file_asset` 等表，以及 Redis 中 `sess:{sid}:events` 与 `sess:{sid}:replies` 两把 key。

```bash
curl -X DELETE "http://localhost:8100/threads/acme-test-agent:thread-1"
```

**响应：** `{"session_id": "...", "deleted": true, "rows_affected": N}`

---

### GET /threads/{sessionId}/llm-calls

LLM 调用记录（进程内存，非持久化；重启即丢）。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/llm-calls
```

**响应：** `{"session_id": "...", "calls": [{"call_id": "...", "timestamp": "...", "request": {...}, "response": {...}}]}`

**记录键口径**：`sessionId` 取规范会话 id（= `session_user.session_id`，与 `GET /threads` 列表、
history/PATCH/DELETE 同键），由 `SessionKeyResolver` 从 RuntimeContext 反查解析——`sessionId` 与
`userId` 两个候选中，谁在 session_user 登记过谁就是规范 sid。注意 Channel 链路
（`/threads/chat`）下 `RuntimeContext.sessionId` 是网关按 canonicalKey 派生的 `gw-hash`
（issue #87 起 Channel 切 `ChatUiChannel.perPeer()` 后**每会话独立**，此前 MAIN 形态为全进程
共享 `gw-3f20f08c5499`，存量行由 Flyway V9 重键），**不是任何会话的规范 key**，前端 sid 落在
`RuntimeContext.userId`；若直接用 `ctx.getSessionId()` 落记录，会话记录落在 gw-hash 桶、
按 sid 查询恒为空（issue #44）。

---

### POST /threads/{sessionId}/context

向会话注入参考资料（公告、头条等）。**不调用模型**，对下一轮生效。

```bash
curl -X POST "http://localhost:8100/threads/webui-abc/context" \
  -H 'Content-Type: application/json' \
  -d '{"key":"headline","title":"今日头条","content":"1. ……\n2. ……"}'
```

**请求体：**

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `key` | String | ✓ | 资料名，`[A-Za-z0-9._-]{1,64}`，区分大小写；会话内唯一，重复提交即覆盖 |
| `title` | String | | ≤ 255 字符，必须单行；缺省取 `key` |
| `content` | String | ✓ | 非空白纯文本 |

**响应：** 新建 `201`、覆盖 `200`，body 同构

```json
{"sessionId":"webui-abc","key":"headline","title":"今日头条","contentChars":4820,"totalChars":4820,"maxTotalChars":30000,"created":true,"effectiveFrom":"next_turn"}
```

| 状态 | 场景 |
|------|------|
| 400 | `bad_request`：`key` / `title` / `content` 不合法 |
| 404 | `thread_not_found`：会话归属他人；`sessionId` 落在保留命名空间（`u-*`、`debug-user`、`gw-*`，大小写不敏感，与 chat 同规则）；或 `sessionId` 与 `session_user.user_id` 既有值重名且 ≠ 请求者（`existsAsUserId` 碰撞拦截，三个端点均适用；判定先于认领，不建 `session_user` 行；`user_id` 比较为 `utf8mb4_unicode_ci`，大小写不敏感） |
| 413 | `context_budget_exceeded`：会话合计超过 `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS`（默认 30000），body 附 `contentChars` / `totalChars` / `maxTotalChars`；自 #634 起渲染字符合计（每条 key+title+content+8）同样受 `maxTotalChars` 约束，该分支 body 的 `totalChars` 为渲染合计（判定顺序：原始字符预算 → 条目数 → 渲染字符预算） |
| 413 | `context_entry_limit_exceeded`：新增 `key`（覆盖同名不计）后会话条目数超过 50（`SessionContextStore.DEFAULT_MAX_ENTRIES`，常量、无配置项），body 附 `count`（写入后的条目数）/ `maxEntries` |
| 503 | `storage_unavailable`：存储不可用，可重试 |

- **认领**：会话尚无归属时由首次注入的请求者认领（与 chat 的首聊 upsert 同语义），随后出现在 `GET /threads` 列表。
- **会话活跃**：注入会刷新会话的保留时钟（不改归属）——持续被推送资料的会话不会因为用户几天没对话而被清理；会话列表按最近活动排序时，被注入的会话会前移。
- **生效时机**：每轮组装系统提示词时读取；在途 turn 不受影响，HITL 挂起期间同样可以注入。
- **隔离**：上下文不进 `agent_state`，不被上下文压缩，不进记忆 flush 与 OpenViking 会话归档。
- **生命周期**：与会话同寿命——删除会话级联清理，每日清理删除已无会话映射的条目。

设计与选型与否决记录：[../docs/design/session-context-injection-design-261125.md](../docs/design/session-context-injection-design-261125.md)。

---

### GET /threads/{sessionId}/context

列出会话已注入的上下文。默认不带正文，`?includeContent=true` 时附带 `content`。

```bash
curl "http://localhost:8100/threads/webui-abc/context?includeContent=true"
```

**响应：** `{"sessionId":"webui-abc","totalChars":4820,"maxTotalChars":30000,"entries":[{"key":"headline","title":"今日头条","contentChars":4820,"createdAt":"2026-11-25T09:00:12.345","updatedAt":"2026-11-25T11:00:40.12","content":"……"}]}`

他人会话（或 `sessionId` 与既有 `user_id` 重名）返回 404 `thread_not_found`；归属读取失败（存储不可用）返回 503，不放行。

---

### DELETE /threads/{sessionId}/context/{key}

移除指定资料名的上下文，下一轮起不再注入。

```bash
curl -X DELETE "http://localhost:8100/threads/webui-abc/context/headline"
```

**响应：** `{"sessionId":"webui-abc","key":"headline","deleted":true}`；未知 key 返回 404 `{"error":"context_not_found","message":"..."}`；他人会话（或 `sessionId` 与既有 `user_id` 重名）返回 404 `thread_not_found`（归属在事务内持锁裁决）。

---

## 无状态单次流 SSE API

### POST /threads/chat

单次流 SSE 对话端点（**唯一对话入口**）。sessionId 在请求体中、可选：不传则自动生成 UUID（首个 SSE 事件为 `session_created`），传了则续接已有会话。每次请求抢 Turn 租约（排队语义）→ Agent 执行 → 事件经 SessionEventBus 持久化 + 广播 → AGENT_END/error 帧关闭流、释放租约。

```bash
curl -s -N -X POST "http://localhost:8100/threads/chat" \
  -H 'Content-Type: application/json' \
  -d '{"message":"hello","userId":"alice","sessionId":"acme-test-agent:thread-1"}'
```

**请求体:**

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `message` | String | ✓* | 用户消息（*与 `fileIds` 至少一项） |
| `userId` | String | | 用户标识（默认 `debug-user`；`X-User-Id` Header 优先；支持复合伙伴身份 `u-{uid}__{buddyKey}`，校验正则 `^u-\d+(__[a-z0-9][a-z0-9_-]{0,63})?$`，并由 `McpUserContextMiddleware` 原样透传给下游 MCP） |
| `sessionId` | String | | 会话 ID；**省略时自动生成 UUID** |
| `fileIds` | List\<String\> | | 随消息上传的文件 ID 列表（先经 `POST /files/upload` 上传；注入会话工作区，图片内联为 ImageBlock，见 [file-upload-download-plan.md](file-upload-download-plan.md)） |
| `model` | String | | 会话模型（`GET /models` 的 id；**缺省=不改变绑定**，传值即绑定本会话并本 turn 生效，`""`/`system`=回到默认模型；未知/禁用返回 error 帧 `unknown_model: xxx`） |
| `skills` | List\<String\> | | 本轮可用技能白名单（**缺省 = 全部**；`[]` = 无技能；仅本轮生效，不落库、不跨轮沿用；白名单外技能不进模型侧 `<available_skills>`、不可经 `load_skill_through_path` 加载、`/Skill` 不注入；未知技能名忽略、已禁用技能剔除（禁用优先）。见 [session-skill-list-design.md](../../docs/design/session-skill-list-design.md)） |
| `tools` | List\<String\> | | 本轮可用工具白名单，作用域限 **MCP + 自定义**（**缺省 = 全部**；`[]` = 仅内置——内置工具恒可见、不受会话级控制，关闭走包级 `deniedTools`；仅本轮生效，不落库、不跨轮沿用）。名单外的 MCP/自定义工具不进模型侧请求（省 token），模型幻觉调用在 acting 层兜底 DENY。名单可用裸名（主口径，= `GET /tools` 的 `name` / `sessionTools.tools`）或 MCP 全名 `mcp__{server}__{tool}`（别名）；未知名忽略；内置名写入名单 WARN 且不改变可见性。可传清单见 `GET /tools` 的 `sessionTools`。见 [session-tool-list-design.md](../../docs/design/session-tool-list-design.md) |
| `systemPrompt` | String | | 本轮动态系统提示词（可选，最大 `65536` 字符；超限返回 SSE error 帧 `system_prompt_too_long`）；由 `TurnSystemPromptMiddleware` 追加到基础系统提示词后（位于会话上下文注入之前），HITL 挂起时持久化至 `confirm_context.system_prompt`（Flyway V25）并在恢复流自动继承 |
| `presetTurn` | Object | | 预置一问一答轮次 `{question, answer}`：本轮不触达真实模型，`question` 作用户消息、`answer` 作助手消息写入会话，其余与普通轮次相同；**与非空 `message`/`fileIds`/`outputSchema` 互斥**。见 [preset-answer-turn-design-261126.md](../../docs/design/preset-answer-turn-design-261126.md) |
| `outputSchema` | Object | | 本轮结构化输出 JSON Schema（可选；必须为非空 JSON 对象，序列化后 ≤ 32KB；非法返回 error 帧 `invalid_output_schema`、超限返回 `output_schema_too_large`；与 `presetTurn` 互斥，冲突返回 `preset_turn_conflict`）。按当前生效模型的 `structuredOutputMode` 决定原生 `response_format` 或合成工具回落；`model`/`skills`/`tools`/`systemPrompt`/`fileIds` 均照常生效，命中 ASK 需确认工具时正常下发 `permission_ask` 并落确认上下文（经 `/confirm` 或 `/confirm-stream` 恢复后按常规轮次完成，不再重新施加 `outputSchema`）。见 [model-structured-output-guide-261211.md](../../docs/guide/model-structured-output-guide-261211.md) |

> **预置一问一答轮次**：`presetTurn.question` 与 `presetTurn.answer` 均必填且非空白，否则 error 帧
> `preset_turn_invalid`；与非空 `message`、`fileIds` 或 `outputSchema` 同时出现 → `preset_turn_conflict`（空白 `message`、
> 空 `fileIds` 不算冲突）。`skills`/`tools` 对预置轮没有作用（不触达真实模型）；`model` 传值仍照常
> 绑定会话。SSE 帧与普通轮次一致；`AGENT_END.usage` 的 token 全为 0、`model_calls` 为 1（对本地预置
> 模型 `preset-answer` 的一次调用）。历史接口不做任何标记，这组问答就是一条普通用户消息加一条普通
> 助手消息；`GET /threads/{sessionId}/llm-calls` 里 `request.model = "preset-answer"` 的记录是唯一可按
> 会话查询的明细痕迹（链路追踪的模型名标签同值）。`answer` 长度无上限，全文作为单个 `TEXT_BLOCK_DELTA` 下发。
> 会话处于 `permission_ask` 挂起态时与普通消息一样被拒（`turn_pending_confirm`）。

> **请求级透传头（mcp-chat-header-forward-design / mcp-header-arguments-injection-design）**：
> 请求携带的 HTTP header 可按 OAF 包 `mcp-configs/{server}/config.yaml` 的 `userHeaders`
> 声明（取值源 `reqHeader:<小写头名>`）双通道注入该 MCP server 的工具调用：
> `headers` 节 → HTTP header（网关鉴权/审计）；`arguments` 节 → 工具入参
> `params.arguments`（下游业务服务工具参数只从 arguments 取值——schema 门控 + header-win
> 有值时强制覆盖模型参数，值恒为字符串，缺值恒跳过）。**未声明不捕获**；平台 denylist
> （`cookie`/`x-forwarded-*`/`sec-*`/hop-by-hop 等）永不透传；透传值不进 `_meta`、不落盘
> 不进日志，时效由调用方保证（排队 turn 不重取）。confirm 恢复（`/confirm`、
> `/confirm-stream`）与 AG-UI run（含 `resume[]`）同规则。

**响应 (SSE):**

```
data: {"type":"session_created","session_id":"..."}   ← 仅当请求未传 sessionId
data: {"type":"waiting","session_id":"..."}  ← 排队等待时每 15s 一帧（防 Nginx 读超时）
data: {"type":"TEXT_BLOCK_DELTA","session_id":"...","delta":"Hello","replyId":"...","blockId":"..."}
data: {"type":"AGENT_END","session_id":"...","replyId":"...","usage":{"input_tokens":123,"cached_tokens":98,"output_tokens":45,"total_tokens":168,"model_calls":1},"elapsed_ms":4200}
```

**SSE 事件类型:**

| type | 说明 |
|------|------|
| `session_created` | 新会话创建（仅当请求未传 `sessionId`，作为首个事件下发） |
| `waiting` | 排队等待（同 session 有活跃 turn 时，每 15s 一帧） |
| `TEXT_BLOCK_DELTA` | 文本 token（流式累加）。直返收尾文本（`direct_return` 工具结果原样作为本轮最终输出）额外携带 `generateReason: "TOOL_RETURN_DIRECT"`，前端据此与模型正文区分；多块直返（单工具多 text 块或同批多个直返工具）时块间以 `\n` 分隔，与 /history 的 content 拼接逐字符一致（issue #494）；纯图片直返（SDK 只对 TextBlock 发该信号）由框架在 `AGENT_END` 前补一帧 `delta` 为空的合成信号帧（`generateReason` 同值），该帧仍为本轮以直返结束的权威信号 |
| `THINKING_BLOCK_DELTA` | 深度思考内容增量（`LLM_ENABLE_THINKING=true` 时出现） |
| `MODEL_CALL_END` | 模型调用结束，携带 `inputTokens`/`outputTokens`/`totalTokens`（usage 为 null 时三字段缺省） |
| `TOOL_CALL_START` | 工具调用开始（MCP Apps 工具携带 `ui` 元数据；`direct_return` 工具携带 `directReturn: true`） |
| `TOOL_RESULT_END` | 工具返回结果，`state` ∈ `SUCCESS`/`ERROR`/`INTERRUPTED`/`DENIED`/`RUNNING` |
| `tool_call_summary` | **合成帧**：工具调用中文摘要（`summary`/`toolCallId`/`toolName`），HITL 恢复段兜底补发 |
| `tool_result_preview` | **合成帧**：工具结果预览（`preview`/`toolCallId`/`toolName`） |
| `permission_ask` | HITL 暂停点（需人工确认），携带 `tool_calls[]` 与 `reply_id` |
| `file_ready` | `present_file` / `present_url` 工具产物就绪（含 `file_id`/`file_name`/`mime_type`/`size`/`download_url`，前端渲染下载卡片） |
| `AGENT_RESULT` | 最终结果聚合（实测于 HITL 恢复段末尾，`AGENT_END` 之前） |
| `structured_output` | **合成帧**（仅请求携带 `outputSchema` 且本轮产出结构化数据时发出，位于 `AGENT_RESULT` 之后、`AGENT_END` 之前）：`{"type":"structured_output","session_id":"...","data":...}`，经 EventBus 落库可回放 |
| `USER_CONFIRM_RESULT` | HITL 确认结果落地（`confirm-stream` 恢复段首个业务事件） |
| `AGENT_START` | 执行段开始；`created_at` = agent 开始处理的墙钟时刻（epoch 毫秒整数，SDK 事件构造时生成、下发时转换） |
| `AGENT_END` | 执行段结束（**流关闭信号**，终态帧）；additive `usage`（`input_tokens`/`cached_tokens`/`output_tokens`/`total_tokens` 为本 turn 全部模型调用**求和** + `model_calls` 调用次数，2026-11-12 新增）与 `elapsed_ms`（agent 执行段耗时，不含排队等租约）；仅 lead 自身 AGENT_END 携带（远程子 agent 转发的 AGENT_END 不带） |
| （通用，2026-11-11 新增） | 经 EventBus 的每条 data 帧（含 delta 热路径）顶层恒带 `session_id`；`/subscribe` 回放对升级前存量行由读端兜底补齐，客户端对极旧行仍应容忍缺失 |
| `subagent_exposed` | 子 agent 调用收口（`AgentSpawnTool` 结果返回时发出，snake_case 四字段） |
| `error` | 错误（如 `turn_in_progress` 排队超时、`turn_pending_confirm`、`unknown_model`） |
| `done` | **仅由 `/threads/{sid}/subscribe` 补发**——`POST /threads/chat` 不发此帧 |
| `interrupted` | **仅由 `/subscribe` 补发**：`{"type":"interrupted","reason":"turn_interrupted"}` |
| `cancelled` | **用户停止的合成终态帧**（`POST /threads/{sid}/stop` 生效后、`AGENT_END` 之前）：`{"type":"cancelled","reason":"user_stopped"}`；排队 turn 被停止时直接发本连接（不落库） |

> **`data` 里没有 `seq` 字段。** 游标在 SSE `id:` 行上（`EnvelopedEvent.seq()`）；
> `data.id` 是 SDK 事件 ID，两者不是一回事。控制帧与心跳 `:hb` 没有 `id:` 行。
>
> **远程转发标注：** 远程子 agent 事件回流 lead SSE 时 additive 附 `source` / `taskId` /
> `parentSessionId`（lead 自身事件无 `source`）；转发的 `AGENT_END` 不终结主 turn。

> **配额预检 409（沙箱配额满）**：`SANDBOX_LIFECYCLE_ENABLED=true`（默认开启，application.yml:123；前置需沙箱启用 `SANDBOX_ENABLED`、启动 fail-fast 需 `SANDBOX_GUARD_ENABLED=true`——lifecycle bean 组装条件见 AgentScopeConfig.java:195-210）且 `SANDBOX_USER_QUOTA>0`（默认 5；0=不限不判满）时，chat 预检（ChatStreamController 经 SandboxLifecycleManager.precheck，ChatStreamController.java:420-427）判配额满且全部占用有执行中迹象 → 直接返回 HTTP 409（非 SSE 帧）+ `Content-Type: application/json` 的 String body（String 型规避内容协商 500，GlobalExceptionHandler.java:94-109）：
> `{"code":"user_quota_exhausted","message":"...","quota":N,"bindings":[{"session_id":"...","expires_at":"<ISO-8601>","state":"executing|confirm_holding","confirm_hold_expires_at":"..."}]}`——`confirm_hold_expires_at` 仅 confirm_holding 行携带（UserQuotaExhaustedException.payload409，UserQuotaExhaustedException.java:65-81）。
> 预检放行后 exec 撞配额的竞态兜底改发 **SSE error 帧**（ChatStreamController.java:719-726）：`{"type":"error","code":"user_quota_exhausted","quota":N,"message":"...","bindings":[{"session_id":"...","expires_at":"...","turn_running":true|false}]}`（SSE 帧无 state/confirm_hold_expires_at，改带 `turn_running` 布尔，UserQuotaExhaustedException.java:88-108）。
> 前端 ChatPane/QuotaErrorCard 经 `parseQuota409` / `quotaFromSseError` 两入口消费该契约（frontend/src/lib/sandbox-quota.ts:82-91）。

**时序约束：**
- 单次 POST 即发起完整执行段，无需先建立 SSE 订阅
- 同 session 并发请求自动排队（Turn 租约），排队超时 120s 返回 error 帧
- HITL 暂停点：挂起态落 `agent_state`（`confirm_context` 仅兜底），释放 Turn 租约，流关闭；恢复走 `confirm-stream`
- `permission_ask` 挂起期间发新 turn 被 `/chat` 入口 ASKING 预检拒绝（error 帧 `turn_pending_confirm`），需先 confirm

---

### POST /threads/{sessionId}/confirm

HITL 确认同步端点。携带确认决策恢复 agent 执行，同步返回最终回复。

```bash
curl -X POST "http://localhost:8100/threads/acme-test-agent:thread-1/confirm" \
  -H 'Content-Type: application/json' \
  -d '{"results":[{"tool_call_id":"uuid","confirmed":true,"accept_rule":false}]}'
```

**错误码:**

| 状态码 | error | 说明 |
|--------|-------|------|
| 404 | `confirm_context_not_found` | 会话不存在或确认上下文已过期 |
| 409 | `confirm_already_consumed` | 重复确认（CAS 防护） |

---

### POST /threads/{sessionId}/confirm-stream

HITL 确认流式端点。确认后恢复执行，事件通过 SSE 流式下发（新执行段，需重新 acquire Turn 租约）。

```bash
curl -s -N -X POST "http://localhost:8100/threads/acme-test-agent:thread-1/confirm-stream" \
  -H 'Content-Type: application/json' \
  -d '{"results":[{"tool_call_id":"uuid","confirmed":true,"accept_rule":false}]}'
```

**错误帧（预检/租约失败时）:**

```
data: {"type":"error","error":"confirm_context_not_found: ..."}
data: {"type":"error","error":"turn_in_progress: session '...' has an active turn"}
```

> **恢复段的合成帧**：HITL 确认恢复后，SDK 不会重放 `TOOL_CALL_*` 事件，框架按 `toolCallId`
> 在 `RESULT_END` 时补发 `tool_call_summary`（形如「执行 submit_report」）与 `tool_result_preview`，
> 保证前端工具气泡有可展示的摘要。语义见 [hitl-tool-summary-recovery-design.md](hitl-tool-summary-recovery-design.md)。

---

## 观察者 API（断线重连 / 状态判定）

### GET /threads/{sessionId}/subscribe

**只读**观察端点：不执行 Agent，只从 Redis Stream + MySQL 租约读事件并推送。
因此可以在任意副本上订阅——**换 Pod 重连照样能拿到后续事件**。

```bash
curl -sN -G "http://localhost:8100/threads/acme-test-agent:thread-1/subscribe" \
  --data-urlencode "afterSeq=42" \
  --data-urlencode "replyId=reply-001" \
  -H 'Accept: text/event-stream'
```

**query 参数：**

| 参数 | 必填 | 说明 |
|------|------|------|
| `afterSeq` | | 游标，回放**严格大于**该 seq 的事件；缺省 0 = 从头回放整个会话 |
| `replyId` | | 只跟某一个 turn（经 Redis ZSET `sess:{sid}:replies` 过滤） |

> ⚠️ **不读 `Last-Event-ID` 请求头。** 游标只能显式放 query。浏览器原生 `EventSource` 的自动重连
> 对本端点无效，必须用 `fetch` + `ReadableStream`，或自建 EventSource 并把最后的 SSE `id:` 拼进 `afterSeq`。

**SSE 帧：** 每帧 `id:` = seq；空闲时发 `:hb` 心跳 comment（间隔 `AGENT_SSE_HEARTBEAT_SECONDS`，默认 20s）；
追到终态后补 `{"type":"done"}`；执行副本崩溃时补 `{"type":"interrupted","reason":"turn_interrupted"}` 后关闭流。

**终态类型：** `AGENT_END` / `error` / `cancelled`（以及 `permission_ask`——挂起等确认也算本轮结束）。

---

### POST /threads/{sessionId}/stop

停止当前运行中的 turn（**协作式中断**，完整接口契约见 [thread-stop-api.md](thread-stop-api.md)，设计见 [turn-stop-design.md](turn-stop-design.md)）。
请求先落共享存储 `turn_stop`，再立即触发本副本唤醒与 Redis Pub/Sub（频道 `turn-stop:notify:<agentNamespace>`，叠加 `AGENT_REDIS_PREFIX` 实现多 Agent 共用 Redis 零串扰）毫秒级通知属主副本调用 SDK 按会话 interrupt，同时保留 `AGENT_TURN_STOP_POLL_MS` MySQL 轮询兜底；可在任意副本发起（无会话粘性）。停止只终止当前 turn，**不删除会话、不撤销已执行工具的副作用**。

```bash
curl -X POST "http://localhost:8100/threads/acme-test-agent:thread-1/stop" \
  -H 'X-User-Id: alice'
```

| 状态码 | 响应 | 含义 |
|---|---|---|
| `202` | `{"session_id","reply_id","state":"stopping"}` | 已受理（等待 `cancelled` 终态帧） |
| `404` | `{"error":"nothing_to_stop"}` | 没有运行中的 turn |
| `404` | `{"error":"thread_not_found"}` | 归属不符 |
| `409` | `{"error":"turn_waiting_confirm"}` | HITL 挂起中——改用 `confirm` 拒绝 |
| `409` | `{"error":"turn_not_ready","retryable":true}` | 租约在但本轮尚无事件，客户端短重试 |
| `503` | `{"error":"turn_stop_unavailable"}` | 能力关闭或存储不可用（fail-closed） |

**语义边界：**
- SDK 检查点在模型流 chunk 之间与每轮 reasoning/acting 前；**正在阻塞执行的工具不会被强杀**，
  工具返回后才生效（超过 `AGENT_TURN_STOP_GRACE_MS` 仅打 WARN）。
- `agent_spawn` 子任务 / Agent Protocol 远程任务不递归取消。
- 生效后事件流依次出现 `cancelled` → `AGENT_END`；`/status` 归一为终态 `completed`；
  `/subscribe` 回放一致；history 中出现一条 `stopped: true` 的「（本次回复已被用户停止）」。
- 开关：`AGENT_TURN_STOP_ENABLED`（默认 `true`）、`AGENT_TURN_STOP_POLL_MS`（默认 1000）、
  `AGENT_TURN_STOP_GRACE_MS`（默认 15000）。

---

### GET /threads/{sessionId}/status

刷新恢复的判态端点。

```bash
curl http://localhost:8100/threads/acme-test-agent:thread-1/status
```

**响应:**

```json
{
  "session_id": "acme-test-agent:thread-1",
  "state": "completed",
  "latest_event_seq": 42,
  "reply_id": "reply-001",
  "stopping": false,
  "pending_confirm": null
}
```

**`state` 取值（5 态）：**

| state | 含义 | 前端动作 |
|------|------|----------|
| `idle` | 无事件、无租约、无待确认 | 显示空白会话 |
| `working` | 有活跃租约，正在执行 | 走 `/subscribe?afterSeq={latest_event_seq}` |
| `waiting_confirm` | 挂起等待人工确认 | 渲染确认卡（可用 `pending_confirm` 重建） |
| `completed` | 正常终态 | 走历史回放 |
| `interrupted` | 有事件但**无租约、无待确认**——执行副本崩溃或被抢占 | 展示中断态并允许重发 |

> **`interrupted` 是 2026-09 起新增的第 5 态**（此前文档只写 4 态）。
> **用户主动停止**（`POST /threads/{sid}/stop`）不新增 `state` 枚举值，但在停止进行中响应额外返回向后兼容布尔字段 `stopping: true`（便于前端刷新后识别停止态，避免重复触发或闪回生成态）；生效后事件流以 `cancelled` → `AGENT_END` 收尾，`/status` 归为 `state: completed, stopping: false`，history 中对应消息带 `stopped: true`。

**503 语义：** 事件存储不可用时返回 `503 {"error":"event_store_unavailable"}`。
**前端必须保留本地游标、不得重置为 0**——否则会触发整场重放。MySQL / Redis 任一不可用都会显式报错，
而不是假装 idle。

---

## AG-UI 协议 API（默认开启）

> 2026-10-24 新增（b2946ca，设计见 [agui-native-parity-design.md](agui-native-parity-design.md)）。
> 默认开启（`application.yml` `enabled: ${AGENT_AGUI_ENABLED:true}`，7737a6b7；AguiConfig 与
> AguiRunController 的 `@ConditionalOnProperty` 均 `matchIfMissing=true`），显式设
> `AGENT_AGUI_ENABLED=false` 关闭时两端点 404；开启后与 native 面共享同一
> ChatUiChannel 网关路径、turn_lease 仲裁与 confirm_context，事件经 SessionEventBus 按会话协议
> 单编码落 Redis（655cc52a：RedisEventLog 字段仅 t/r/p，不再 p+pa 双写）。
> 身份只认 `X-User-Id` 请求头（网关注入；与 /subscribe 归属校验同口径）。
> 事件词表与帧形权威见 [api-frontend-sse.md](api-frontend-sse.md) §15。

### 会话级协议锁定（V29）

Flyway V29 为 `session_user` 增加 `protocol` 列（VARCHAR(16)，默认 `'native'`），会话创建即绑定
native/agui。跨协议调用 `POST /threads/chat`（ChatStreamController.java:466-467）、
`GET /threads/{sid}/subscribe`（SessionStreamController.java:91-92）、`POST /confirm`
（ConfirmController.java:179-181）、`POST /confirm-stream`（ConfirmController.java:280-281）、
`GET /agui/threads/{id}/events`（AguiRunController.java:860-861）均经
GlobalExceptionHandler.java:167-180 返回 HTTP 409 `protocol_mismatch`；
注意 `POST /agui/runs` 的跨协议拒绝是 SSE 错误帧 `protocol_mismatch`
（AguiRunController.java:237-242，runErrorSSE），不是 HTTP 409。

### POST /agui/runs

标准 AG-UI run（SSE，`text/event-stream`）。请求体为官方 RunAgentInput 平台侧子集：
`threadId` / `runId` / `messages`（只取最后一条 user 消息作增量，服务端自带历史）/ `resume[]`
（非空走 HITL 恢复，镜像 confirm-stream；`interruptId` 形如 `<runId>:<toolCallId>`，
`payload.approved===true` 严格布尔判定，`payload.acceptRule` 为平台扩展透传）/
`fileIds` / `model` / `skills` / `tools` / `systemPrompt` / `forwardedProps`
（AguiRunRequest，AguiRunController.java:184-187）；`forwardedProps` 中的同名键优先于请求体
顶层字段（顶层字段为兜底，AguiRunController.java:251-255 resolveString/resolveStringList/
resolveTools）；`systemPrompt` 受 `AGENT_TURN_SYSTEM_PROMPT_ENABLED`（默认 false）门控，
关闭时忽略并告警（AguiRunController.java:156、264-266）。
挂起会话（ASKING）必须经 `resume[]` 恢复，直接 run 返回 `turn_pending_confirm` 错误帧；
排队超限返回 `turn_in_progress`；SSE 断连不杀 run（事件照常落库，经续传端点补齐）。

### GET /agui/threads/{threadId}/events

平台扩展续传端点（SSE）：`afterSeq` 游标回放/追赶/终态探测 + AG-UI 渲染，可选 `runId`
过滤单 run。归属校验失败与 /subscribe 同口径返回 404。

---

## 文件 API（file-upload-download-plan）

### POST /files/upload

multipart 单文件上传。校验（文件名 sanitize / MIME 白名单 / 大小上限 / pending 数量上限）→ 先写存储后端 → 落 `file_asset` 元数据（落库失败回滚存储对象）。状态机统一（issue #345）：两种模式 upload 一律 `pending` 挂账——实际交付时才置 `injected`（沙箱=acquire 注入后；非沙箱=chat 写盘后）。

会话归属校验（issue #411）：`sessionId` 非空时经 `session_user` 校验归属——已映射到他用户的会话返回 404 `session_not_found`（不泄露会话存在性，与 chat/subscribe 同口径）；无映射行放行（上传先于首聊是真实流，chat 首次引用时 bind-at-use 认领）。空值归 `null`（未绑定）；非空值经 PathSafe sanitize 对齐 chat 会话键命名空间。

```bash
curl -X POST "http://localhost:8100/files/upload" \
  -F "file=@report.pdf" -F "userId=alice" -F "sessionId=acme-test-agent:thread-1"
```

| 表单字段 | 必填 | 说明 |
|----------|------|------|
| `file` | ✓ | 单文件（v1） |
| `userId` | | 默认 `debug-user`（沙箱注入命名空间） |
| `sessionId` | | 上传时绑定会话（空值归 `null`；非空经归属校验，他人会话 404） |

**响应:**

```json
{"file_id": "uuid", "file_name": "report.pdf", "mime_type": "application/pdf", "size": 10240}
```

**错误码:** 403 `upload_disabled`、400 `no_file_uploaded`/`invalid_file_name`、415 `unsupported_file_type`、413 `file_too_large`、404 `session_not_found`、429 `too_many_pending_files`、500 `storage_write_failed`/`metadata_write_failed`。

### GET /files/{fileId}

下载/预览（`?inline=1` 时仅 image/*、text/* 内联展示；平台无认证，UUID 不可枚举即授权）。

---

## 沙箱 API

### PUT /sandbox/env

设置当前会话沙箱的环境变量（设计见 [sandbox-env-update-design.md](sandbox-env-update-design.md)）。按 `userId + sessionId` 定位当前沙箱容器，把 env 合并写入 execd `EXECD_ENVS` 指向的文件（bootstrap 默认 `/opt/opensandbox/.env`）；后续命令由 execd 自动加载，`doExec` 零改动，响应 `applied: "next_exec"`。沙箱不存在直接报错，不做兜底创建。鉴权与 `/admin/*` 同级（集群内网入口后），值不落盘、不落日志、不出现在响应。旧 execd 兼容：env 文件为裸值（无 `KEY=VALUE` 形态）时按裸值渲染写入，不加引号包裹。

```bash
curl -X PUT "http://localhost:8100/sandbox/env" \
  -H 'Content-Type: application/json' \
  -d '{"userId":"alice","sessionId":"acme-test-agent:thread-1","env":{"FOO":"bar"}}'
```

**请求体:** `userId`/`sessionId` 必填（≤256 字符、无控制字符），`env` 至少一个键。

| 状态码 | error | 说明 |
|--------|-------|------|
| 400 | `invalid_user_id` / `invalid_session_id` / `invalid_env` | 身份缺失/超长/含控制字符，或 env 为空 |
| 400 | `unsupported_env_value` / `env_limit_exceeded` | 值含换行等非法字符 / 键数超限 |
| 404 | `sandbox_not_found` | 会话无活跃沙箱 |
| 409 | `sandbox_disabled` / `execd_env_file_unsupported` / `unsupported_isolation_scope` | 未启用沙箱 / EXECD_ENVS 文件形态不支持 / 隔离范围非 USER |
| 500 / 502 | `state_unavailable` / `sandbox_unavailable` | 会话状态或沙箱访问失败 |

**响应:** `{"userId","sessionId","sandboxId","updatedKeys":[],"keys":[],"count","applied":"next_exec"}`

---

## A2A JSON-RPC

所有 A2A 请求发送到 `POST /`。

### message/send

发送同步消息，返回完整 Agent 响应。

### message/stream

发送消息并通过 SSE 流式接收 Agent 响应。

### tasks/get

查询任务状态。

### tasks/cancel

取消任务。

### tasks/resubscribe

重新订阅任务事件流（SDK 透传）。

---

## A2A 幂等 Job REST（member 侧，默认关闭）

`POST /a2a/jobs` + `GET /a2a/jobs/{key}`（`A2aJobController`，`agent.a2a-job.enabled=true` 时才装配；
token 经 `Agent-A2A-Job-Token` 头认证，缺失/错误一律 401）。幂等状态机全外置 Redis 单键原子操作，
发送走 loopback `message/send`；409 = 同键在途/结果未知（持同键重试直至收敛），503 = 并发准入饱和 /
Redis 故障（fail-closed）。详见 [travel-fulfillment-agent-protocol-design.md](../../docs/design/travel-fulfillment-agent-protocol-design.md) §18。

---

## 模型 API（会话可切换）

系统模型（`LLM_*` 环境变量，只读）+ 托管模型（`model_config` 表，CRUD）统一暴露；
会话模型切换的完整设计见 [session-model-switch-design.md](session-model-switch-design.md)。
debug 页「🤖 Models」模块为管理界面，可将任一启用的托管模型设为**默认对话模型**
（未显式绑定模型的会话走它；未设置时回落系统模型）。设置默认不影响标题生成/记忆压缩
（二者固定使用系统模型）。

### GET /models

可选模型列表（前端 picker / 管理页数据源；`?all=true` 含禁用的托管模型）。

```bash
curl "http://localhost:8100/models"
```

**响应:**

```json
{
  "default_model": "system",
  "fallback_model": "",
  "fallback_source": "none",
  "models": [
    {"id": "system", "name": "qwen3-32b（系统）", "provider": "openai", "model_id": "qwen3-32b",
     "is_default": true, "is_fallback": false, "source": "system", "enabled": true},
    {"id": "3f1c...", "name": "DeepSeek-V3", "provider": "openai", "model_id": "deepseek-v3",
     "is_default": false, "is_fallback": false, "source": "managed", "enabled": true}
  ]
}
```

> 上例为节选；完整视图另含 `base_url` / `api_key_masked` / `temperature` / `max_tokens` /
> `timeout_seconds` / `enable_thinking` / `reasoning_effort` / `frequency_penalty` /
> `context_length` / `read_only`（系统模型 true）等字段（V4 起含采样参数两列）。
> `default_model` 为当前默认对话模型 id：`system` = 系统模型，否则为托管模型 id；
> 对应列表项的 `is_default=true`。`fallback_model` 为有效备用模型 id（空 = 未启用），
> `fallback_source` ∈ `db` / `env` / `none`（DB 配置优先于 `LLM_FALLBACK_MODEL_ID`）；
> 对应列表项的 `is_fallback=true`。

### GET /models/{id}

模型详情（托管模型含 `api_key_masked` 掩码与 `structured_output_mode`，不返回明文；系统模型 `read_only=true` 且返回 `structured_output_mode`）。404 `model_not_found`。

### POST /models

新增托管模型。`name`/`modelId`/`baseUrl` 必填；`apiKey` 留空/null = 复用系统 `LLM_API_KEY`；`structuredOutputMode` 缺省 `without_tools`，写入严格校验 `always | without_tools | off`（非法 400 `invalid_config`）。

```bash
curl -X POST http://localhost:8100/models -H 'Content-Type: application/json' -d '{
  "name": "DeepSeek-V3", "modelId": "deepseek-v3", "baseUrl": "https://api.example.com/v1",
  "apiKey": "<占位符>", "temperature": 0.3, "maxTokens": 16384,
  "structuredOutputMode": "without_tools", "enabled": true
}'
```

**响应:** 托管模型详情（含 `id`，掩码 key，`structured_output_mode`）。错误：`400 invalid_config` / `400 duplicate_name`。

### PATCH /models/{id}

局部更新：字段缺省=不变；`apiKey=""`=清空回落系统密钥；`reasoningEffort=""`=清除不下发；
`frequencyPenalty` 范围 [-2, 2]；`structuredOutputMode` 仅接受 `always | without_tools | off`（空串或非法值 400 `invalid_config`）；系统模型 → `400 system_model_readonly`。

### DELETE /models/{id}

删除托管模型。引用它的会话在下次模型调用时**回落默认模型**（上下文/历史不受影响），后续新请求可切换到其他模型。
系统模型 → 400；不存在 → 404。若删除的是当前默认/备用模型，对应配置自动回落
（默认 → 系统模型；备用 → `LLM_FALLBACK_MODEL_ID` 或关闭）。

### PUT /models/{id}/default

设置默认对话模型（未显式绑定模型的会话使用）。`id` 为启用的托管模型 id，或 `system`
（清除托管默认、回落 `LLM_*` 系统模型）。语义与 `POST /threads/chat`/`PATCH /threads/{sid}`
的 `model` 不同：后两者绑定单个会话，本接口修改全局默认。

```bash
curl -X PUT http://localhost:8100/models/3f1c.../default
curl -X PUT http://localhost:8100/models/system/default   # 回落系统模型
```

**响应:** `{"default_model": "3f1c..."}`（或 `"system"`）。错误：`404 model_not_found` /
`400 model_disabled`（禁用模型不可设为默认；禁用当前默认模型会自动清除标记）。
生效：下一次模型调用（多副本实时读库，无 TTL 延迟）。

### PUT /models/{id}/fallback

设置备用模型：主模型重试预算耗尽（429/5xx/超时/网络）后、首个信号失败时自动切换。
`id` 必须为启用的托管模型；`id=system` 表示清除数据库备用覆盖，运行时回退
`LLM_FALLBACK_MODEL_ID`（若部署未配置则关闭备用）。

```bash
curl -X PUT http://localhost:8100/models/3f1c.../fallback
curl -X PUT http://localhost:8100/models/system/fallback   # 清除 DB 覆盖，回落 env
```

**响应:** `{"fallback_model": "3f1c...", "fallback_source": "db"}`
（清除后可能为 `{"fallback_model":"env-model","fallback_source":"env"}` 或 `""`/`none`）。
错误：`404 model_not_found` / `400 model_disabled`。生效：下一次模型调用，无需 reload。

### POST /models/{id}/test

连接测试：真实发起一次最小 completion（max_tokens=16）。

**响应（成功）:** `{"id": "...", "ok": true, "latency_ms": 812, "reply": "pong"}`
**响应（失败）:** `502` + `{"id": "...", "ok": false, "latency_ms": 120, "error": "model_test_failed", "message": "<上游错误摘要>"}`

---

## 调试 API（/debug）

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/debug` | 调试页面（静态资源） |
| GET | `/debug/config/env` | 生效环境变量（脱敏）。`llm.fallback_model_id` = 备用模型配置（`LLM_FALLBACK_MODEL_ID`，空串 = 未启用） |
| GET | `/debug/config/oaf` | OAF 配置 + 技能合并视图（dynamic/declaredButMissing 标记） |
| GET | `/debug/database/status` | 数据库连接健康状态 |
| GET | `/debug/monitor/overview` | 运营监控总览：`total_users`/`total_sessions`/`new_sessions`/`total_turns`/`total_answers`/`total_messages`/`tool_calls` + 问题会话数（`sessions_with_error`/`sessions_pending_confirm`/`sessions_with_problem`）。可选 `userId`/`from`/`to`（未填 = 全部用户 / 全部时间）限定统计范围；`sessions_pending_confirm` 为实时状态，仅受 `userId` 限定。DB 不可用返回 `{"connected":false}` |
| GET | `/debug/monitor/tools` | 工具调用统计：每工具 `calls`/`errors`/`last_call` + 最近明细 `recent`（`limit` 默认 50）；可选 `userId`/`from`/`to` 按会话归属与时间过滤 |
| GET | `/debug/monitor/sessions` | 跨用户会话列表（query `userId`、`keyword`（标题/会话 ID LIKE）、`from`/`to`、`onlyProblem`、`limit`（默认 100）/`offset`；行内附 `turn_count`/`message_count`/`error_count`/`pending_confirm`） |
| GET | `/debug/monitor/messages` | 对话日志检索：仅 USER/ASSISTANT 有正文消息；`keyword` 正文模糊检索（LIKE 粗筛 + 提取正文精确包含，扫描窗口封顶 `scan_capped:true`）、`userId`/`from`/`to`/`limit`/`offset`；每条附 `trace_id`（V14，Monitor 回放「消息 ↔ Jaeger trace」入口） |
| GET | `/debug/monitor/qa-export` | 问答 CSV 导出（供运营分析）：可选 `userId`/`from`/`to`/`keyword`，按 USER 消息切轮、合并该轮全部 ASSISTANT 正文为回答；时间窗只约束提问时间（回答晚于 `to` 仍导出），`keyword` 轮级匹配提问或回答；`from`/`to` 与其余 monitor 端点同口径——按展示时区（`TimeDisplay`，默认 Asia/Shanghai）解释后转 UTC 比较，兼容 `T` 分隔、省略秒与纯日期（`to` 取当日末），无法解析的 `to` 只忽略上界并告警。返回 `text/csv`（UTF-8 BOM + RFC4180），列：用户/会话ID/会话标题/提问时间/用户提问/回答时间/助手回答/trace_id（时间为展示时区）；单次上限 5000 轮且扫描行硬上限 20 万，触顶响应头 `X-Export-Truncated:true`，轮次数见 `X-Export-Turns` |
| GET | `/debug/api/monitor/guard`（兼容 `/debug/monitor/guard`） | 漏调工具守卫判定观测台：直查 `guard_judge_log`（机制与表结构见 [jev-missing-tool-guard-261211.md](../../docs/design/jev-missing-tool-guard-261211.md)）。查询参数 11 个：`from`/`to`（默认近 7 天，最大跨度钳制 30 天并回传 `window_clamped:true`）、`model`/`mode`/`verdict`/`sessionId`/`userId` 过滤、`beforeId`/`limit`（[1,100] 默认 50，keyset 分页）、`includeSummary`（默认 true）、`includeRequest`（默认 false，true 才回 `request_json`）。响应：`summary`（total/missing_count/missing_rate/nudge_count/fail_open_count/fail_open_rate/avg_latency_ms/max_latency_ms + `latency_buckets` 4 档 `lt_500`/`b_500_1000`/`b_1000_2000`/`ge_2000`）+ `by_model`（逐模型聚合）+ 明细 `items`/`has_more`/`next_before_id`；DB 不可用降级返回 `{"connected":false,"error":...}` |
| GET | `/debug/memory` | MEMORY.md / memory/ 内容查看 |
| GET | `/debug/sandbox` | 沙箱状态（沙箱模式） |
| GET | `/debug/sandbox-bindings` | 沙箱配额与绑定（sandbox-pool-opensandbox-design §4.8，PR-D）：lifecycle 配置回显（7 项）+ sandbox_binding 绑定表（跨副本聚合，user_key 脱敏、turn_running 由 turn_lease JOIN + updated_at 新鲜度双事实源派生）+ 本副本续期注册表健康 + 事件环形缓冲；lifecycle 未装配 fail-soft 返回 enabled=false（调试页「配额与绑定」区块数据源） |
| POST | `/debug/sandbox-cleanup?retentionDays=N` | e2e L11 测试钩子（沙箱绑定过期清理手动触发，与 SessionCleanupService.cleanupSandboxBindings 同语义）；**仅 `SANDBOX_LIFECYCLE_E2E_HOOKS=true` 时注册**（默认不注册，POST 得 404，issue #293）；retentionDays 合法区间 1~365（默认 7，超界 400 bad_request）；lifecycle 未装配返回 enabled=false |
| GET | `/debug/workspace` | 工作区文件浏览（基于 `AGENT_WORKSPACE_DIR` 解析，自动过滤 `.skills-cache` 与符号链接，上限 `maxFiles=500`、`maxDepth=6`，触顶返回 `truncated: true`） |
| GET | `/debug/logs` | 运行日志（内存 Appender）。query `level`（默认 all）、`limit`（默认 100，上限 500） |
| GET | `/debug/user-skills` | 用户个人技能（L4）索引：`{count, users[], truncated?}` |

> `/debug/*` 与 `/admin/reload` **均无鉴权**，部署时依赖集群内网入口 / ingress 保护。

### GET /actuator/health

Spring Boot Actuator 健康检查。`pom.xml` 引入了 actuator，但 `application.yml` **没有 `management:` 段**，
因此走默认配置——**只暴露 `health`**，其余（`/actuator/info`、`/actuator/env`、`/actuator/metrics`）均未开放。

```bash
curl http://localhost:8100/actuator/health
```

> `/health`（自定义端点）恒返回 `status: "healthy"`，**`llm_configured: false` 不会降级为 unhealthy**。
> 探活脚本需自行判断该字段。

---

## 数据库表（无状态单次流架构）

自建 17 张表，表结构由 **Flyway 迁移**管理（`db/migration/` V1–V21、V25（默认模式专属）+
`db/migration-common/` V22–V24、V26–V29（`${table_prefix}` 占位），启动自动执行，
存量库自动 baseline；演进一律新增迁移文件，代码内不再手工 DDL）：`confirm_context`（V16 补 `skills_json` 列、V25/V26 补 `system_prompt` 列）/
`turn_lease` / `tool_audit_log`（V17 补 `result_state` 列）/ `ui_context` / `file_asset` /
`model_config`（V28 补 `structured_output_mode` 列）/ `session_user`（V29 补 `protocol` 列）/ `session_message`（V5，消息轨归档；V14 补 `trace_id`）/
`remote_task_registry`（V8，远程子任务在途登记）/ `turn_intent`（V10，排队 turn 意图）/
`turn_stop`（V13，单轮停止请求）/ `sandbox_user`（V15，单用户沙箱配额计数锚，binding_count 与绑定行数不变量）/
`sandbox_binding`（V15，沙箱借出簿记：uk_sandbox/uk_session 唯一键 + PENDING 占额行；见 sandbox-pool-opensandbox-design §4.1）/
`session_context`（V19，会话注入上下文持久化）/ `skill_state`（V20 新增，V21 将 `skill_name` 调整为 `utf8mb4_bin` 区分大小写，供只读挂载下包内技能启停持久化）/
`global_skill_sync`（V22，跨服务全局技能同步）/ `guard_judge_log`（V27，guard 评审日志）；历史 `kv_sync_key` 表已于 V18 删除。
设计与规范见 [db-migration-flyway-design.md](../../docs/design/db-migration-flyway-design.md)。

事件流（`session_event`）已整体迁至 Redis Streams，见本节末。SDK 侧的
`agent_state` / `agent_fs` 表结构见 [checkpoint-design.md](checkpoint-design.md)。

### confirm_context

HITL 确认上下文（人工确认场景跨副本持久化）。**V7 起多行化**：主键 `(session_id, confirm_key)`——
本地 HITL 行 `confirm_key='local'`（同 session 覆盖写，语义不变）；远程确认行 `confirm_key='task:{task_id}'`
（同 session 多行 FIFO 排队，带 `remote_task` 锚点 JSON，独立 TTL 默认 24h）。

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK 部分 | 会话 key |
| `confirm_key` | VARCHAR(191) PK 部分 | `local`（本地行）/ `task:{task_id}`（远程确认行，V7） |
| `tool_calls_json` | MEDIUMTEXT | 待确认工具调用列表（`[{id, name, input}]`） |
| `remote_task` | MEDIUMTEXT NULL | 远程行锚点 JSON（`{service, task_id, tool_calls, child_reply_id}`），本地行 NULL（V7） |
| `skills_json` | MEDIUMTEXT NULL | 挂起轮技能白名单快照（V16）：NULL=未声明、`'[]'`=显式无技能，远程行恒 NULL |
| `system_prompt` | MEDIUMTEXT NULL | 挂起轮 per-turn systemPrompt 快照（V25），恢复流自动继承（TurnSystemPromptMiddleware） |
| `reply_id` | VARCHAR(64) | 触发确认的 reply 标识 |
| `runtime_session_id` | VARCHAR(255) | Channel 流程网关推导的真实 sessionId |
| `runtime_user_id` | VARCHAR(255) | Channel 流程网关推导的真实 userId |
| `created_at` | DATETIME(3) | 创建时间（TTL 懒判断依据） |
| `consumed` | TINYINT(1) | 0=待确认，1=已消费（CAS 0→1 防重复） |

**TTL:** 本地行默认 30 分钟（`confirmTtlMinutes`），远程行默认 24h（按 `confirm_key` 分档判定），
读时懒判断 + 定时清理兜底。

**定位（2026-09 起）：兼容兜底，不再是 HITL 恢复的权威来源。**
挂起态的权威来源是 `agent_state` 里 SDK 持久化的 ASKING 工具（无 TTL，
见 [history-agentstate-design.md](history-agentstate-design.md)）；
本表用于老会话回落与状态查询。state 路径恢复成功时会把残留行顺手消费，
避免二次提交走到陈旧上下文。

### turn_lease

Turn 租约（同一 session 执行段串行化）。Token + 短 TTL + 续租，崩溃由 TTL 过期兜底。

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK | 会话 key |
| `token` | CHAR(36) | 租约 token（UUID，release/renew 时校验防误删） |
| `expires_at` | DATETIME(3) | 过期时间 |
| `created_at` | DATETIME(3) | 创建时间 |

**TTL:** 默认 60 秒（`turnLeaseTtlSeconds`），续租间隔默认 20 秒（`turnLeaseRenewSeconds`）。

**租约语义：** 只覆盖活跃执行段。permission_ask（HITL 暂停点）即让出锁；confirm-stream 恢复 = 新执行段需重新 acquire。

**保护范围：** `/threads/chat`、`/threads/{sid}/confirm-stream`、`/threads/{sid}/confirm`
（同步版于 2026-09-18 补齐，此前无租约——多副本下并发确认会重复执行；抢不到返回
409 `turn_in_progress`）。

### model_config

托管模型配置（会话可切换模型的配置来源，见 [session-model-switch-design.md](session-model-switch-design.md)）。
Flyway V3 建表、V4 补采样参数列、V28 补 `structured_output_mode` 列；`api_key` 为**明文列**（内网库，读接口一律掩码返回）。

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | VARCHAR(64) PK | UUID；会话按此 id 引用（改名不断链） |
| `name` | VARCHAR(128) 唯一 | 展示名 |
| `provider` | VARCHAR(32) | 推理引擎方言（openai / vllm / sglang / glm / deepseek，V4 起枚举校验） |
| `model_id` | VARCHAR(128) | 发给推理端点的模型名 |
| `base_url` | VARCHAR(512) | OpenAI 兼容端点 |
| `api_key` | VARCHAR(512) NULL | NULL = 回落系统 `LLM_API_KEY` |
| `temperature` / `max_tokens` / `timeout_seconds` | DOUBLE / INT / INT | 采样与超时（默认 0.3 / 16384 / 120） |
| `enable_thinking` | TINYINT(1) | false 时按 provider 方言注入关闭参数（`ChatModelFactory.applyDialect` 单点收口：vllm/sglang 走 `chat_template_kwargs`、glm 走 `thinking.type`、openai 兜底走顶层一等字段、deepseek 不下发） |
| `reasoning_effort` | VARCHAR(16) NULL | 推理强度（V4；NULL=不下发，空串清除） |
| `frequency_penalty` | DOUBLE NULL | 频率惩罚 [-2, 2]（V4；NULL=不下发） |
| `context_length` | INT | >0 才传给模型 |
| `structured_output_mode` | VARCHAR(32) | 原生结构化输出模式（V28，默认 `'without_tools'`；值域 `without_tools` / `always` / `off`） |
| `enabled` | TINYINT(1) | 会话可选开关 |
| `created_at` / `updated_at` | DATETIME(3) | — |

### session_user（会话模型列）

`session_user` 除 `remark`（标题）外有 `model VARCHAR(128) DEFAULT ''`（Flyway V3 迁移添加）：
空串 = 默认（系统）模型；非空 = 绑定 `model_config.id`。`SessionModelMiddleware` 每次模型调用实时读该列，
多副本下 PATCH/chat 落库即生效（无进程内缓存）。

另有 `protocol VARCHAR(16) NOT NULL DEFAULT 'native'`（Flyway V29）：会话协议锁定（`native`/`agui`），
会话首次创建即绑定；跨协议调用返回 HTTP 409 `protocol_mismatch`（见上文「会话级协议锁定（V29）」）。

### session_message（消息轨归档）

会话消息轨 append-only 归档（Flyway V5，`SessionMessageStore` write-through）：AgentState 落库时
同步写压缩前原文，history 双源合并视图以此为主时间线基底（见上文 `/history`）。清理随
`AGENT_CLEANUP_SESSION_RETENTION_DAYS`（`SessionCleanupService`）。

### remote_task_registry（远程在途登记）

lead 侧远程子任务在途登记（Flyway V8，travel-fulfillment 设计 §18.2）：spawn 登记行
（`(session_id, task_id)` 唯一），`status` 状态机 `IN_FLIGHT → TERMINAL / GIVEN_UP`；多副本下
重建轮询与唤醒幂等的调度簿（confirm_context 仍是唯一授权事实源）。终态行保留 7 天。

### tool_audit_log

工具调用审计日志（仅元信息：何时/何工具/何状态，不落参数）。异步批量写入，失败静默降级。

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK | 自增 ID |
| `session_id` | VARCHAR(255) | 会话 key |
| `tool_name` | VARCHAR(255) | 工具名 |
| `tool_call_id` | VARCHAR(64) | 工具调用 ID |
| `state` | VARCHAR(32) | 事件类型 |
| `payload_json` | MEDIUMTEXT | 完整事件 JSON payload |
| `created_at` | DATETIME(3) | 创建时间 |

**保留期:** 默认 30 天（`auditRetentionDays`），日级定时清理。

### guard_judge_log

漏调工具守卫判定日志（Flyway V27，`GuardJudgeLogStore`）：模型漏调工具的 shadow/enforce 判定结果
持久化，供观测台 `GET /debug/api/monitor/guard` 查询。机制与设计见
[jev-missing-tool-guard-261211.md](../../docs/design/jev-missing-tool-guard-261211.md)。

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK | 自增 ID（keyset 分页游标） |
| `session_id` | VARCHAR(255) | 会话 key |
| `turn_id` | VARCHAR(64) | 轮次 ID |
| `mode` | VARCHAR(16) | 守卫模式（shadow/enforce） |
| `model` | VARCHAR(64) | 判定用模型 ID |
| `verdict` | VARCHAR(32) | 判定结论 |
| `confidence` | DOUBLE | 判定置信度 |
| `suggested_tool` | VARCHAR(128) | 建议补调的工具名 |
| `nudge_triggered` | TINYINT(1) | 是否触发 nudge |
| `error_fail_open` | TINYINT(1) | 判定失败 fail-open 标记 |
| `latency_ms` | INT | 判定耗时 |
| `probs_json` | TEXT | 概率明细 JSON |
| `request_json` | MEDIUMTEXT | 判定请求快照（观测台 `includeRequest=true` 时回传） |
| `reason` | VARCHAR(255) | 结论说明 |
| `human_label` | VARCHAR(32) | 人工标注（可空） |
| `created_at` | TIMESTAMP(3) | 创建时间 |

---

### ui_context

MCP Apps 静默上下文（卡片与 LLM 共享的中间态，见 [mcp-apps-extension-plan.md](mcp-apps-extension-plan.md)）。

| 列 | 类型 | 说明 |
|----|------|------|
| `session_id` | VARCHAR(255) PK | 会话 key |
| `tool_call_id` | VARCHAR(128) | 关联的工具调用 |
| `content_json` | MEDIUMTEXT | 卡片回传的结构化内容 |
| `updated_at` | DATETIME(3) | 更新时间 |

---

### file_asset

文件资产元数据（`present_file` / `present_url` 产物与上传文件的统一台账，见 [file-upload-download-plan.md](file-upload-download-plan.md)）。

| 列 | 类型 | 说明 |
|----|------|------|
| `file_id` | VARCHAR(64) PK | 资产 ID（UUID） |
| `session_id` / `reply_id` | VARCHAR | 关联会话与 turn（Channel 链路下为 `gw-<hash>`） |
| `file_name` / `mime_type` / `size` | — | 文件元信息 |
| `storage_type` | VARCHAR | `local` / `s3` / `external` |
| `created_at` | DATETIME(3) | 创建时间（`FILE_RETENTION_DAYS` 保留期依据） |

---

### kv_sync_key（已于 V18 删除）

KV 同步去重键（沙箱 `WorkspaceSyncService` 回写时避免重复写，见 [opensandbox-integration-plan.md](opensandbox-integration-plan.md)）。

| 列 | 类型 | 说明 |
|----|------|------|
| `sync_key` | VARCHAR(255) PK | 去重键 |
| `updated_at` | DATETIME(3) | 更新时间 |

---

### session_event（事件流，已迁 Redis）

`session_event` 的读写整体迁至 **Redis Streams**（`service/RedisEventLog.java`），MySQL 侧仅保留迁移期结构。
事件流事实来源为 Redis：`sess:{sid}:events`（Stream）与 `sess:{sid}:replies`（ZSET，按 turn 分组），
TTL 7 天（自最后写入起），`AGENT_REDIS_MAX_LEN_PER_STREAM` 默认 25 万条兜底。

| 环境变量 | 默认 | 说明 |
|----------|------|------|
| `AGENT_REDIS_URL` | `redis://127.0.0.1:6379` | **集群必配**；不配则事件不落库，回放/续传全失效且不报错 |
| `AGENT_REDIS_COMMAND_TIMEOUT_MS` | `2000` | Lettuce 默认关闭命令超时，不设会占住 Tomcat 线程 |
| `AGENT_REDIS_CONNECT_TIMEOUT_MS` | `2000` | |
| `AGENT_REDIS_MAX_LEN_PER_STREAM` | `250000` | `XADD … MAXLEN ~` 内存兜底 |

详见 [api-frontend-sse.md](api-frontend-sse.md) §14 与 [checkpoint-design.md](checkpoint-design.md) §4.1。

---

## 清理配置

清理参数通过 `CleanupConfig`（环境变量前缀 `AGENT_CLEANUP_*`）配置。

> ⚠️ `application.yml` 的 `agent.cleanup` 段只列出部分键（session retention、skill-cache GC/保留期/容量上限、
> sandbox binding）；其余键（confirm TTL、turn 租约 TTL/续租、audit retention）仍靠 Spring 的
> `@ConfigurationProperties` 松弛绑定 + `@DefaultValue` 生效。查默认值请看
> `config/AgentManagerProperties.java` 的 `CleanupConfig`。

| 环境变量 | 默认值 | 说明 |
|---------|--------|------|
| `AGENT_CLEANUP_CONFIRM_TTL_MINUTES` | `30` | confirm_context 有效时长（分钟） |
| `AGENT_CLEANUP_TURN_LEASE_TTL_SECONDS` | `60` | turn_lease 租约 TTL（秒） |
| `AGENT_CLEANUP_TURN_LEASE_RENEW_SECONDS` | `20` | turn 续租间隔（秒） |
| `AGENT_CLEANUP_AUDIT_RETENTION_DAYS` | `30` | tool_audit_log 保留天数 |
| `AGENT_CLEANUP_SESSION_RETENTION_DAYS` | `30` | agent_state/agent_fs 保留天数 |
| `AGENT_CLEANUP_SKILL_CACHE_GC_ENABLED` | `true` | 宿主 `.skills-cache` 过期 scope 目录 GC 开关 |
| `AGENT_CLEANUP_SKILL_CACHE_RETENTION_DAYS` | `2` | 宿主 `.skills-cache` scope 目录保留天数（`<=0` 关闭） |
| `AGENT_CLEANUP_SKILL_CACHE_MAX_TOTAL_MB` | `5120` | 宿主 `.skills-cache` 容量上限 MB（`<=0` 关闭） |
| `AGENT_CLEANUP_SANDBOX_BINDING_RETENTION_DAYS` | `7` | sandbox_binding 过期行与空锚行保留天数（SessionCleanupService 定时清理） |
| `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` | `8000` | history 工具输出截断上限（`<=0` 不截断） |
