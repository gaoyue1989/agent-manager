# Open Agent Format (OAF) Specification v0.8.0

**Version:** 0.8.0  
**Date:** 2026-01-21  
**Status:** Draft  
**Source:** https://openagentformat.com/spec.html

## Overview

The Open Agent Format (OAF) is an open, interoperable format for defining AI agents with their instructions, compositions, and configurations. OAF is designed to work across multiple agent harnesses while maintaining a single canonical representation.

### Design Principles

1. **Filesystem as Source of Truth** - The directory structure and files define the agent
2. **Interoperable** - Works across Claude Code, Goose, Deep Agents, Letta, and other harnesses
3. **Composable** - Agents reference skills, packs, weblets, MCPs, and other agents
4. **Version-aware** - Supports semantic versioning and version history
5. **Human-readable** - Markdown for instructions, YAML for metadata
6. **Harness-agnostic** - Core format independent of any specific harness

---

## Directory Structure

An agent in OAF is a **directory** containing multiple files and subdirectories.

### Complete Structure (with all optional directories)

```
agent-name/
├── AGENTS.md                    # Main manifest (required)
├── README.md                    # Human documentation (generated if absent)
├── LICENSE                      # License file (generated if absent)
│
├── versions/                    # Version history (optional)
│   ├── v1.0.0/
│   │   └── AGENTS.md
│   ├── v1.1.0/
│   │   └── AGENTS.md
│   └── v2.0.0/
│       └── AGENTS.md
│
├── skills/                      # Local/custom skills (optional)
│   ├── custom-skill-1/
│   │   ├── SKILL.md            # Skill manifest (required)
│   │   ├── resources/          # Data files, configs (optional)
│   │   ├── scripts/            # Executable scripts (optional)
│   │   └── assets/             # Images, diagrams (optional)
│   └── custom-skill-2/
│       └── SKILL.md
│
├── mcp-configs/                 # MCP server configurations (optional)
│   ├── filesystem/
│   │   ├── ActiveMCP.json      # Tool subset selection
│   │   └── config.yaml         # Connection config
│   ├── database/
│   │   ├── ActiveMCP.json
│   │   └── config.yaml
│   └── stripe-api/
│       ├── ActiveMCP.json
│       └── config.yaml
│
├── examples/                    # Usage examples (optional)
├── tests/                       # Test scenarios (optional)
├── docs/                        # Additional documentation (optional)
└── assets/                      # Agent-level media files (optional)
```

### Minimal Structure

At minimum, an OAF agent requires only:

```
agent-name/
└── AGENTS.md
```

---

## AGENTS.md Format

The `AGENTS.md` file is the primary manifest for an OAF agent.

### Structure

```yaml
---
# === IDENTITY (Required) ===

name: "Display Name"
vendorKey: "vendor-namespace"
agentKey: "agent-identifier"
version: "1.0.0"
slug: "vendor-namespace/agent-identifier"

# === METADATA (Required) ===

description: "Brief description of agent purpose and capabilities"
author: "@vendor-handle"
license: "MIT"
tags: ["tag1", "tag2", "tag3"]

# === COMPOSITION (Optional) ===

skills:
  - name: "web-search"
    source: "https://anthropic.com/.well-known/skills/web-search"
    version: "1.2.0"
    required: true
  - name: "custom-tool"
    source: "local"
    version: "1.0.0"
    required: false

packs:
  - vendor: "langchain"
    pack: "python-dev-tools"
    version: "1.0.0"
    required: false

weblets:
  - vendor: "stripe"
    weblet: "payment-api"
    version: "2.0.0"
    launch: "onDemand"

mcpServers:
  - vendor: "block"
    server: "filesystem"
    version: "1.0.0"
    configDir: "mcp-configs/filesystem"
    required: true

agents:
  - vendor: "openai"
    agent: "code-reviewer"
    version: "1.5.0"
    role: "reviewer"
    delegations: ["code-quality", "security-check"]
    required: false

# === ORCHESTRATION (Optional) ===

orchestration:
  entrypoint: "main"
  fallback: "error-handler"
  triggers:
    - event: "code-change"
      action: "review"

# === TOOLS (Optional) ===
# 语义（issue #28）：声明/展示意图，非存在性开关——内置 @Tool 工具运行时恒注册，
# /tools?includeInternal=true 返回运行时注册集（declared 字段标注是否在列表内）；
# SDK/Harness 框架自注册的内置工具在响应的 sdkInternal 独立段落透出（issue #39）；
# 要移除内置工具用 deniedTools（类粒度，整个工具类的所有方法一并剔除）

tools: ["Read", "Edit", "Bash", "Glob", "Grep"]

# === CONFIGURATION (Optional) ===

config:
  temperature: 0.7
  # 包级沙箱开关（issue #27b，可选）：SANDBOX_ENABLED 环境变量显式设置时优先；
  # env 未设置时本声明生效；均未声明默认关闭沙箱（RemoteFilesystemSpec 模式）
  sandbox:
    enabled: true
  max_tokens: 4096
  require_confirmation: false

# === MEMORY (Optional) ===

memory:
  type: "editable"
  blocks:
    personality: "default"

# === MODEL (Optional) ===

model:
  provider: "anthropic"
  name: "claude-sonnet-4-5"
  embedding: "voyage-2"

# OR simplified alias format
# model: "sonnet"

# === HARNESS-SPECIFIC (Optional) ===

harnessConfig:
  deep-agents:
    skills-middleware: true
    auto-load: true
---

# Agent Purpose

Describe the agent's primary role, expertise, and what problems it solves.

## Core Responsibilities

- Primary responsibility 1
- Primary responsibility 2

## Capabilities

### Domain Knowledge
What the agent knows about.

## Communication Style

How the agent interacts with users.
```

---

## Field Definitions

### Identity Fields (Required)

| Field | Type | Description |
|-------|------|-------------|
| `name` | string | Display name (1-100 chars) |
| `vendorKey` | string | Publisher namespace (kebab-case) |
| `agentKey` | string | Agent identifier (kebab-case) |
| `version` | string | Semantic version (e.g., "1.0.0") |
| `slug` | string | Unique identifier: `vendorKey/agentKey` |

### Metadata Fields (Required)

| Field | Type | Description |
|-------|------|-------------|
| `description` | string | Brief description (50-500 chars) |
| `author` | string | Author handle or name (e.g., "@vendor") |
| `license` | string | SPDX license identifier (e.g., "MIT") |
| `tags` | array[string] | Categorization tags |

### Composition Fields (Optional)

#### Skills

| Field | Type | Description |
|-------|------|-------------|
| `name` | string | Skill identifier |
| `source` | string | `"local"` or well-known URL |
| `version` | string | Semantic version |
| `required` | boolean | Whether skill is mandatory |

#### MCP Servers

| Field | Type | Description |
|-------|------|-------------|
| `vendor` | string | MCP vendor namespace |
| `server` | string | Server identifier |
| `version` | string | Semantic version |
| `configDir` | string | Path to config directory |
| `required` | boolean | Whether MCP server is mandatory |

#### Sub-Agents

| Field | Type | Description |
|-------|------|-------------|
| `vendor` | string | Agent vendor namespace |
| `agent` | string | Agent identifier |
| `version` | string | Semantic version |
| `role` | string | Role in composition (e.g., "reviewer") |
| `delegations` | array[string] | Tasks delegated to this agent |
| `required` | boolean | Whether sub-agent is mandatory |
| `endpoint` | string | 远程子 agent 端点（Agent Protocol，如 `http://{name}.{namespace}.svc:8100`）。**非空** = 注册为远程子 agent（SDK SubagentDeclaration：经子服务 `POST /tasks` 调度，子事件回流父流；子服务须开启 `AGENT_PROTOCOL_ENABLED=true`，认证头经 lead 的 `AGENT_REMOTE_HEADERS_JSON` 注入，值走 env 不进包）；**空/缺省** = 本地子 agent（workspace `subagents/*.md`）。二者同一包内可混用 |

### Tools Field (Optional)

| Field | Type | Description |
|-------|------|-------------|
| `tools` | array[string] | Explicit tool access list. Example: `["Read", "Edit", "Bash", "Glob", "Grep"]` |

### Model Fields (Optional)

#### Full Format (Object):

| Field | Type | Description |
|-------|------|-------------|
| `provider` | string | Model provider (e.g., "anthropic") |
| `name` | string | Model name (e.g., "claude-sonnet-4-5") |
| `embedding` | string | Embedding model name |

#### Simplified Format (String Alias):

| Value | Description |
|-------|-------------|
| `"sonnet"` | Claude Sonnet (latest) |
| `"opus"` | Claude Opus (latest) |
| `"haiku"` | Claude Haiku (latest) |

### Configuration Fields (Optional)

| Field | Type | Description |
|-------|------|-------------|
| `temperature` | number | Model temperature (0.0-1.0) |
| `max_tokens` | number | Maximum output tokens |
| `require_confirmation` | boolean | Require user confirmation for actions |

---

## Skills Directory Format (AgentSkills.io)

When an agent includes local/custom skills, they are placed in the `skills/` directory.

### Skill Directory Structure

```
skills/skill-name/
├── SKILL.md                    # Skill manifest (required)
├── resources/                  # Data files, configs (optional)
├── scripts/                    # Executable scripts (optional)
└── assets/                     # Images, diagrams (optional)
```

### SKILL.md Format

```yaml
---
name: "skill-name"
displayName: "技能中文名"
description: "Brief description of what this skill does"
license: "MIT"
metadata:
  author: "vendor-name"
  version: "1.0.0"
allowed-tools: ["bash", "python", "edit"]
---

# Skill Purpose

Instructions for using this skill.
```

`displayName` 可选：技能展示用的中文名，由运行时 `GET /skills/available` 透出（缺省空串），供前端选择技能时展示；技能标识与 `/Skill` 引用始终用 `name`。

---

## MCP Configs Directory

MCP server configurations are stored in `mcp-configs/` with each MCP server having its own subdirectory:

1. **ActiveMCP.json** - Tool subset selection (avoids context overflow)
2. **config.yaml** - Connection and permission configuration

### ActiveMCP.json Format

```json
{
  "vendor": "block",
  "server": "filesystem",
  "version": "1.0.0",
  "selectedTools": [
    {
      "name": "read_file",
      "enabled": true,
      "description": "Read contents of a file",
      "required": true
    },
    {
      "name": "write_file",
      "enabled": true,
      "description": "Write content to a file",
      "required": true
    }
  ],
  "excludedTools": ["delete_file", "move_file"],
  "contextStrategy": "subset"
}
```

### config.yaml Format

```yaml
vendor: "block"
server: "filesystem"
version: "1.0.0"

connection:
  type: "sse"
  url: "http://localhost:8811/sse"
  timeout: 60

auth:
  type: "bearer"
  token: "${FILESYSTEM_TOKEN}"

permissions:
  allow_paths: ["/workspace", "/tmp"]
  deny_paths: ["/system", "/etc"]
  read_only: false

direct_return:
  tools:
    - render_confirm_card

userHeaders:
  headers:
    X-User-Id: userId
    Authorization: reqHeader:authorization
  arguments:
    taskId: reqHeader:taskid
  on-missing: deny
  redact-trace-arguments: false
```

**direct_return（结果直返，与 `permissions` 正交）**：`tools` 列出远端工具裸名。命中的工具执行
**成功**后，返回内容原样作为本轮最终输出下发给前端（不经 LLM 改写），并立即结束本轮、不再发起
下一次推理。`permissions.tools` 管执行前鉴权，`direct_return.tools` 管执行后路由，可自由组合
（如 `ask` + 直返：先 HITL 挂起，批准后执行并直返）。以下情况不触发直返，结果照常回喂模型：
工具失败（`isError` / `DENIED` / 被中断）、成功但内容为空（归一化为 ERROR）、或模型把直返工具
与普通工具放在**同一步**调用。SSE 标记与 history 字段见
[docs/design/mcp-direct-return-design-261123.md](design/mcp-direct-return-design-261123.md)。

**userHeaders（per-call 用户级注入，双通道）**：两个映射节共用取值源抽象
（`header/参数名 ← McpMeta key`），可只声明其一：

- `headers`：注入下游 **HTTP header**（替换同名静态 header）——到达网关/server 传输层，
  供按调用方凭据鉴权/审计/路由；
- `arguments`：callTool 时合并进 JSON-RPC `params.arguments`——**下游 MCP 业务服务的
  工具参数只从 arguments 取值**（HTTP header 到不了工具业务逻辑），业务参数（taskId/
  订单号等）走此通道。注入规则：schema 门控（工具 `inputSchema.properties` 已声明该参数、
  或允许追加（`additionalProperties` 非 `false`）才注入；schema 不可得 best-effort 注入）
  + header-win（Header/McpMeta 有值时强制覆盖模型显式参数，防篡改；缺值时跳过）；值恒为字符串（schema 期望 number/boolean
  的参数勿声明此通道）；缺值恒跳过（无 fail-closed，工具必需参数由下游按 schema 校验报错）；
  仅 HTTP 传输（sse/streamableHttp）生效，stdio 整节告警忽略。

取值源两种（两节通用）：

- `userId`（内建）：本次调用生效用户（middleware 解析，随 `_meta` 双通道下发）；
- `reqHeader:<小写头名>`：调用方对话请求（`/threads/chat` / confirm / AG-UI run）携带的
  同名 header 原值透传——**headers/arguments 单通道，不进 `_meta`**；平台 denylist
  （`cookie`/hop-by-hop/`x-forwarded-*`/`sec-*` 等）声明即剔除；未声明不捕获。
  `on-missing: deny`（缺省，缺值拒绝调用，fail-closed，仅作用于 headers 通道）|
  `passthrough`（缺值跳过该头）；`redact-trace-arguments: false`（缺省 `false`，
  设为 `true` 时在 `mcp.call_tool` trace span 的 `mcp.call.arguments` 中将注入参数值脱敏为 `[REDACTED]`）。凭据类值（如 `Authorization`）只可走 headers 通道——
  arguments 注入值可能经下游结果/错误回显进模型上下文与 checkpoint。
  详见 agent-framework/docs/mcp-user-scoped-headers-plan.md、mcp-chat-header-forward-design.md
  与 mcp-header-arguments-injection-design.md。

---

## Examples

### Minimal Agent

```yaml
---
name: "Simple Assistant"
vendorKey: "acme"
agentKey: "simple"
version: "1.0.0"
slug: "acme/simple"
description: "A simple helpful assistant"
author: "@acme"
license: "MIT"
tags: ["assistant"]
---

I am a simple helpful assistant.
```

### Full-Featured Agent

```yaml
---
name: "Research Assistant"
vendorKey: "acme"
agentKey: "research"
version: "1.0.0"
slug: "acme/research"
description: "A research assistant with web search and file access"
author: "@acme"
license: "MIT"
tags: ["research", "web-search"]

skills:
  - name: "web-search"
    source: "local"
    version: "1.0.0"
    required: true

mcpServers:
  - vendor: "block"
    server: "filesystem"
    version: "1.0.0"
    configDir: "mcp-configs/filesystem"
    required: true

tools: ["Read", "Edit", "Bash", "Glob", "Grep"]

model:
  provider: "ctyun"
  name: "your_model_id_here"

config:
  temperature: 0.7
  max_tokens: 4096
---

# Agent Purpose

You are a research assistant specialized in finding and analyzing information.

## Core Responsibilities

- Search the web for information
- Read and analyze documents
- Provide accurate, well-sourced answers
```

---

## Compliance & Standards

The Open Agent Format complies with and builds upon:

- **[AGENTS.md](https://agents.md/)** - OpenAI's universal agent standard
- **[AgentSkills.io](https://agentskills.io/)** - Anthropic/OpenAI skills specification
- **Semantic Versioning** - Version constraints follow [semver.org](https://semver.org/)
- **SPDX Licenses** - License identifiers follow [spdx.org](https://spdx.org/)

---

## License

This specification is released under CC0 1.0 Universal (Public Domain).
