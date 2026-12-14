# 工作伙伴（Buddy Service）上层服务对接指南

> 本文档面向独立的上层工作伙伴服务（`buddy-service`），定义其与底层运行时 `agent-framework`、对象存储（S3/MinIO）、节点级 `skills-syncd` DaemonSet 以及 OpenSandbox 沙箱池之间的完整集成契约。

---

## 1. 两层架构职责边界

| 层级 | 组件 | 核心职责 |
|---|---|---|
| **上层业务服务** | `buddy-service`（独立服务） | 伙伴 CRUD（人设 Prompt、名称、图标、技能绑定）、技能编排与打包、文件/交付物业务归档、定时任务（Cron）调度、用户鉴权与 `X-User-Id` 复合身份拼装 |
| **底层执行运行时** | `agent-framework` | 承接单轮对话（动态 `systemPrompt` / `skills` / `tools`）、HITL 挂起与恢复、L2/L4 技能管理与 S3 清单发布、会话与记忆持久化、沙箱生命周期管理 |
| **技能分发层** | S3/MinIO + `skills-syncd` DaemonSet | 按服务维度托管确定性技能包 `_bundles/{sha256}.tar.gz` 与原子清单 `_manifest.json`；节点 DaemonSet 以 ETag 304 增量拉取并原子切换 `/var/lib/agent-skills/{serviceName}/CURRENT` |
| **执行隔离层** | OpenSandbox 池（`hostPath` RO 模式） | 以 `readOnly: true` 挂载宿主机 `/var/lib/agent-skills/{serviceName}` 至沙箱 `/skills-store`，零容器内守护进程、零 `agent-framework` 反向依赖 |

---

## 2. 复合身份契约（`X-User-Id`）

### 2.1 格式规范

上层服务调用 `agent-framework` 所有业务接口时，统一通过请求头 `X-User-Id` 传递复合用户身份：

```text
X-User-Id: u-{uid}__{buddyKey}
```

- 校验正则（`SessionKeyNamespace.USER_IDENTITY`）：`^u-\d+(__[a-z0-9][a-z0-9_-]{0,63})?$`
- 合法示例：`u-1001`（普通用户）、`u-1001__ui-designer`（用户 1001 的 UI 设计师伙伴）、`u-1001__ops_bot-01`
- 非法示例（将被拒绝）：`u-1001__-bad`（连字符开头）、`u-1001__`（空 suffix）、`u-1001__a/b`（含非法字符）；`SessionKeyNamespace.isUserIdentity` 校验前会转为小写，但规范约定上层统一使用全小写 `buddyKey`

### 2.2 自动隔离范围

底层 `agent-framework` 直接以完整 `X-User-Id` 作为隔离键，上层无需额外分库分表：

| 维度 | 隔离键 | 效果 |
|---|---|---|
| 会话归属与列表 | `u-{uid}__{buddyKey}` | 不同伙伴的会话列表天然隔离，且防止跨伙伴会话越权访问 |
| L4 个人技能 | `u-{uid}__{buddyKey}` | 同一用户的不同伙伴各自拥有独立的 L4 个人技能覆写空间 |
| 记忆（OpenViking / SDK Memory） | `u-{uid}__{buddyKey}` | 每个工作伙伴独立沉淀与检索长期记忆 |
| 沙箱工作目录 | `u-{uid}__{buddyKey}` | 文件系统工作空间按用户+伙伴维度隔离 |
| 下游 MCP 请求头 | **原样透传 `u-{uid}__{buddyKey}`** | `McpUserContextMiddleware` 不剥离 `__buddyKey`，下游 MCP Server 可直接感知伙伴身份 |

> 若下游工具或审计侧需要提取纯用户 ID，可按首个 `__` 切分取前缀（对应框架工具方法 `SessionKeyNamespace.baseUserId(userId)`）。

---

## 3. 对话与动态人设契约

### 3.1 发起流式对话：`POST /threads/chat`

**请求头**：
- `Content-Type: application/json`
- `X-User-Id: u-{uid}__{buddyKey}`

**请求体**：

```json
{
  "message": "帮我审查本周发布单并生成风险汇总表",
  "sessionId": "buddy-ops-20261209-001",
  "systemPrompt": "你是资深发布评审专家，输出必须包含风险等级、影响面与回滚方案。",
  "skills": ["ops-bot__release-audit", "ops-bot__risk-matrix"],
  "tools": ["bash", "read_file", "write_file"],
  "fileIds": ["file_abc123"],
  "model": "gpt-4.1"
}
```

**字段说明**：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `message` | string | 与 `fileIds` 二选一 | 用户输入文本 |
| `sessionId` | string | 否 | 会话 ID；不传由框架自动生成，建议上层按 `{buddyKey}-{uuid}` 生成以便追踪 |
| `systemPrompt` | string | 否 | **本轮动态人设提示词**。最大长度 `65536` 字符；超限直接返回 SSE error 帧 `system_prompt_too_long: ...`。运行时由 `TurnSystemPromptMiddleware` 追加到基础系统提示词之后（位于 `SessionContextInjectionMiddleware` 之前），不修改框架内置系统提示词。前置：运行时 env `AGENT_TURN_SYSTEM_PROMPT_ENABLED=true`（默认 `false`，未开启时本字段被忽略并打 WARN；HITL 快照继承同依赖此开关） |
| `skills` | string[] | 否 | 本轮允许激活的技能白名单；未传表示不限，传空数组 `[]` 表示禁用所有技能 |
| `tools` | string[] | 否 | 本轮允许调用的工具白名单；未传表示全部内置工具与 MCP 工具可用 |
| `fileIds` | string[] | 否 | 先通过 `POST /files/upload` 上传得到的附件 ID 列表 |
| `model` | string | 否 | 指定托管模型 ID，覆盖会话默认模型 |

> 说明：新轮动态传入 `systemPrompt` 经 `POST /threads/chat`（body 字段）或 AG-UI `POST /agui/runs`（`forwardedProps.systemPrompt` / 顶层 `systemPrompt`）均可提供，同样受 `AGENT_TURN_SYSTEM_PROMPT_ENABLED=true` 与 65536 上限约束；AG-UI 的 HITL 恢复（resumeRun）会自动继承已落库的 `confirm_context.system_prompt`。注意会话按首入口锁定协议（`agui`/`native`），锁定 `agui` 的会话不可再调 `/threads/chat`。

### 3.2 SSE 关键事件

| 事件类型 | 含义 | 上层处理建议 |
|---|---|---|
| `text_delta` / `thinking_delta` | 增量文本与推理流 | 实时透传给前端 |
| `tool_use` / `tool_result` | 工具调用开始与结果 | 渲染工具执行卡片 |
| `permission_ask` | HITL 人工确认挂起 | 展示确认卡，用户操作后调用 `POST /threads/{sessionId}/confirm-stream` |
| `file_ready` | 沙箱/工具产出交付物文件 | 记录 `fileId`、`fileName`、`mimeType`、`size` 到业务归档表 |
| `done` / `AGENT_END` | 本轮执行结束 | 触发历史消息兜底补采（见第 7 节） |
| `error` | 终态错误 | 展示错误信息并停止重试 |

---

## 4. HITL 挂起与恢复契约

当对话过程中触发需要人工审批的工具调用时，`agent-framework` 会：
1. 自动将本轮的 `tool_calls`、`skills` 白名单以及 `systemPrompt`（数据库列 `confirm_context.system_prompt`，Flyway V25）完整快照入库；
2. 推送 `permission_ask` SSE 事件并结束当前流。

**恢复执行：`POST /threads/{sessionId}/confirm-stream`**

- **请求头**：`X-User-Id: u-{uid}__{buddyKey}`（须与发起会话时一致）
- **请求体**：

```json
{
  "results": [
    {
      "tool_call_id": "call_01",
      "confirmed": true
    }
  ]
}
```

- **决策项字段**：`tool_call_id`（必填）+ `confirmed`（布尔）；可选 `accept_rule`（缺省 `false`，表示按普通工具确认处理而非接受规则）。注意请求体顶层键是 `results`（不是 `decisions`）。

- **自动继承语义**：恢复流无需上层重复传入 `systemPrompt` 或 `skills`，框架会自动从 `confirm_context` 还原；若恢复过程中触发**嵌套第二次 HITL 挂起**，`systemPrompt` 与 `skills` 同样自动延续快照。

---

## 5. 伙伴技能管理与 S3 增量分发链路

### 5.1 命名约定（强烈推荐）

同一底层 `agent-framework` 实例可服务多个工作伙伴，建议上层在上传技能 zip 前统一采用伙伴前缀命名：

```text
{buddyKey}__{skillName}
```

例如：`ui-designer__figma-spec`、`ops-bot__release-audit`。在对话时通过 `skills` 字段传入当前伙伴绑定的技能名列表，即可实现精准隔离。

### 5.2 批量上传技能：`POST /skills/batch`

- **Content-Type**：`multipart/form-data`
- **表单字段**：`files`（可重复上传多个 `.zip` 文件）
- **限制**：单次最多 **20** 个 zip 包（超限 `400 too_many_files`），单个 zip 最大 **20 MB**（超限 `413 file_too_large`）；zip 结构非法 `400`，任意一个失败整体回滚（all-or-nothing）。
- **事务与发布行为**：
  1. 校验全部 zip 内包含合法 `SKILL.md` 及元数据；
  2. 写入每个技能目录至 S3 `oaf-skills/{serviceName}/{skillName}/`；
  3. 仅加一次 MySQL 行锁、递增一次全局 `revision`；
  4. 为每个启用的技能生成确定性归档 `oaf-skills/{serviceName}/_bundles/{sha256}.tar.gz`（已存在则跳过上传）；
  5. 原子写入 `oaf-skills/{serviceName}/_manifest.json`。

**成功响应（`200 OK`）**：

```json
{
  "names": ["ops-bot__release-audit", "ops-bot__risk-matrix"],
  "count": 2,
  "revision": 1
}
```

### 5.3 单技能启停与删除

| 操作 | 接口 | 对 S3 `_manifest.json` 的影响 |
|---|---|---|
| 单技能上传 | `POST /skills/upload` | 递增 `revision`，更新对应 `_bundles/{sha256}.tar.gz` 与 `_manifest.json` |
| 启用 / 禁用 | `PUT /skills/{name}/toggle` | 切换启停状态并递增 `revision` 重发 `_manifest.json`（fail-soft）；**被禁用的技能从 `_manifest.json` 中剔除**，DaemonSet 下次轮询即从沙箱 `CURRENT` 移除 |
| 删除技能 | `DELETE /skills/{name}` | 删除 S3 技能目录、递增 `revision` 并重发 `_manifest.json` |

### 5.4 S3 目录结构与 `_manifest.json` 格式

```text
s3://{bucket}/oaf-skills/{serviceName}/
├── {skillName}/
│   ├── SKILL.md
│   └── scripts/...
├── _bundles/
│   └── {sha256}.tar.gz          # 确定性 tar.gz（排序路径 + mtime=0 + uid/gid=0）
└── _manifest.json               # 原子发布清单
```

`_manifest.json` 示例：

```json
{
  "schemaVersion": 1,
  "serviceName": "oaf-buddy-runtime",
  "version": 12,
  "fingerprint": "da0b7e5b1b56d8e1",
  "updatedAt": "2026-12-09T03:00:00Z",
  "skills": [
    {
      "name": "ops-bot__release-audit",
      "dir": "ops-bot__release-audit",
      "sha256": "a1b2c3...",
      "size": 4096
    }
  ]
}
```

### 5.5 节点级 `skills-syncd` DaemonSet 同步机制

- 独立部署：Helm Chart `charts/skills-syncd`（推荐，支持 `nodeSelector` / `tolerations` 仅调度至沙箱节点）或静态清单 `manifests/skills-syncd-daemonset.yaml`
- 环境变量：`SKILLSYNC_MODE=s3-daemonset`、`SKILLSYNC_S3_ENDPOINT`、`SKILLSYNC_S3_BUCKET`、`SKILLSYNC_S3_ACCESS_KEY`、`SKILLSYNC_S3_SECRET_KEY`、`SKILLSYNC_HOST_ROOT=/var/lib/agent-skills`、`SKILLSYNC_INTERVAL=15s`
- 工作流程：
  1. 自动列举 `oaf-skills/*/_manifest.json`，无需预配置服务白名单；
  2. 对每个服务的 `_manifest.json` 携带 `If-None-Match: {etag}` 轮询，无变更直接 `304 Not Modified`；
  3. 仅下载本地 `.objects/{sha256}/` 尚未缓存的 bundle，校验 SHA-256 与 ZipSlip 后解压；
  4. 在 `v-{fingerprint}/`（兼容旧版无 `fingerprint` 清单时回退 `v-{version}/`）下创建**相对软链接** `{skillName} -> ../.objects/{sha256}`，确保挂载进沙箱容器 `/skills-store` 后与 `SkillsFarm` 校验口径完全一致；
  5. 原子切换 `CURRENT -> v-{fingerprint}`，并自动 GC 历史版本（默认保留最近 2 个版本）与无引用对象。

---

## 6. L4 个人技能覆写

上层支持用户对某个工作伙伴的技能做个人定制时，直接调用 `agent-framework` 既有 L4 用户技能接口，并携带复合 `X-User-Id: u-{uid}__{buddyKey}`：

| 操作 | 接口 | 说明 |
|---|---|---|
| 列表 | `GET /skills/users` | 返回当前用户在该伙伴下的全部个人技能 |
| 读取 | `GET /skills/users/{name}` | 读取个人技能内容 |
| 上传 | `POST /skills/users/upload` | 上传 zip 创建/覆盖个人技能（优先级高于 L2 公共技能） |
| 写入/更新 | `PUT /skills/users/{name}` | 创建或覆写同名技能 |
| 启停 | `PUT /skills/users/{name}/toggle` | 启用/禁用个人技能 |
| 删除 | `DELETE /skills/users/{name}` | 删除个人覆写，回落到 L2 公共技能 |

---

## 7. 交付物归档链路

1. **实时捕获（主路径）**：监听 `POST /threads/chat` 或 `confirm-stream` SSE 中的 `file_ready` 事件，提取 `fileId`、`fileName`、`mimeType`、`size`，写入 `buddy-service` 的交付物归档表。
2. **历史补采（兜底路径）**：当 SSE 断连或定时任务无头执行完成后，调用 `GET /threads/{sessionId}/history`（携带相同 `X-User-Id`），扫描最后一条助手消息关联的附件块，按 `fileId` 幂等补录。
3. **文件下载**：通过 `GET /files/{fileId}`（携带相同 `X-User-Id`）流式代理下载，底层校验 `fileId` 归属权，禁止跨用户或跨伙伴窃取文件。

---

## 8. 定时任务（Cron）自动化规范

当 `buddy-service` 触发工作伙伴定时任务时：
1. 生成独立 `sessionId`（如 `cron-{buddyKey}-{jobId}-{yyyyMMddHHmm}`），避免污染用户交互会话上下文；
2. 请求头使用任务归属用户的复合身份 `X-User-Id: u-{uid}__{buddyKey}`；
3. 调用 `POST /threads/chat` 传入该伙伴的 `systemPrompt`、`skills` 与定时任务指令；
4. 消费 SSE 至终态后，结合 `file_ready` 与 `/threads/{sessionId}/history` 完成结果与交付物归档；
5. 若定时任务触发 `permission_ask`（HITL），上层可根据策略推送审批通知或记录为“待人工确认”状态。

---

## 9. OpenSandbox 沙箱池只读挂载配置

在平台侧（`backend`）启用 `hostPath` 只读挂载模式后，新建或重建的沙箱池将不再注入 `SKILLSYNC_*` 环境变量与 `skillsync-launcher.sh` 包装命令，改为直接挂载宿主机同步目录：

- **平台级默认开启**（推荐）：在平台配置中设置：
  - `SKILLSYNC_MODE=hostpath`
  - `SKILLSYNC_HOST_ROOT=/var/lib/agent-skills`
- **单池显式配置**（`POST /api/v1/admin/sandboxes/pools`）：

```json
{
  "name": "oaf-buddy-runtime-pool",
  "capacitySpec": { "poolMin": 1, "bufferMin": 1, "bufferMax": 2, "poolMax": 4 },
  "skillsync": {
    "mode": "hostpath",
    "hostRoot": "/var/lib/agent-skills",
    "storeDir": "/skills-store"
  }
}
```

生成的 Pod 模板效果：
- `spec.volumes` 增加 `hostPath: { path: "/var/lib/agent-skills/{k8sName}", type: "DirectoryOrCreate" }`
- 主容器 `volumeMounts` 增加 `{ name: "skills-store", mountPath: "/skills-store", readOnly: true }`
- 沙箱内读取 `/skills-store/CURRENT/{skillName}/SKILL.md` 即可零延迟访问最新技能，且任何写入操作都会被内核以 `Read-only file system` 拒绝。

---

## 10. 错误码速查与联调 Checklist

### 10.1 常见错误码

| 场景 | HTTP / SSE 状态 | 错误特征 | 处理建议 |
|---|---|---|---|
| `X-User-Id` 格式非法 | HTTP 400 | 不匹配 `^u-\d+(__[a-z0-9][a-z0-9_-]{0,63})?$` | 检查 `buddyKey` 是否为小写字母/数字/`_`/`-` 且长度 `<= 64` |
| `systemPrompt` 超长 | SSE `error` / HTTP 400 | `system_prompt_too_long` | 截断或精简至 `<= 65536` 字符 |
| 批量上传文件数超限或包损坏 | HTTP 400 | 文件数 > 20 `too_many_files` / zip 结构非法缺少 `SKILL.md` | 校验 zip 结构后整批重试 |
| 批量上传单包超限 | HTTP 413 | 单包 > 20MB `file_too_large` | 压缩或拆分超限 zip 后重试 |
| 跨会话/跨伙伴访问 | HTTP 403 | 会话归属不匹配 | 确认 `sessionId` 与 `X-User-Id` 严格绑定 |
| HITL 恢复上下文不存在 | HTTP 404 | `ConfirmContextNotFound` | 检查是否已消费或超时过期 |

### 10.2 上层联调 Checklist

- [ ] 所有请求统一携带 `X-User-Id: u-{uid}__{buddyKey}`，确认同用户不同伙伴会话列表完全隔离
- [ ] 确认运行时已设 `AGENT_TURN_SYSTEM_PROMPT_ENABLED=true`，否则 `systemPrompt` 静默不生效
- [ ] 对话请求携带 `systemPrompt` 与 `skills`，验证回复遵循伙伴人设且仅加载白名单技能
- [ ] 触发 HITL 审批后调用 `/threads/{sid}/confirm-stream`，验证恢复流保持原人设与技能白名单
- [ ] 调用 `POST /skills/batch` 上传 2+ 个含脚本/二进制资源的技能 zip，验证 S3 生成 `_bundles/{sha256}.tar.gz` 与 `_manifest.json`
- [ ] 调用 `PUT /skills/{name}/toggle` 禁用技能，验证 `_manifest.json` 与宿主机 `CURRENT` 同步剔除
- [ ] 沙箱内验证 `/skills-store/CURRENT/{skillName}` 可正常读取且写操作报 `Read-only file system`
- [ ] 验证下游 MCP Server 收到的 `X-User-Id` 为原样透传的 `u-{uid}__{buddyKey}`
