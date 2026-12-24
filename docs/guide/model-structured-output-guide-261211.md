# 模型结构化输出模式使用指南

本文说明如何在 Agent Manager 控制面（控制台 / 平台配置）与业务运行时（`agent-framework` / Debug Console / REST API）中配置和使用模型的**结构化输出模式（`structuredOutputMode` / `structured_output_mode`）**。

---

## 1. 背景与三态语义

不同推理引擎与模型对 OpenAI 兼容接口中原生结构化输出（`response_format: { type: "json_schema" }`）以及「同时携带 `tools` 与 `response_format`」的支持程度不同。为避免上游引擎返回 400 或生成格式漂移，平台通过单一三态枚举按模型声明其能力，由运行时自动映射至 AgentScope SDK `OpenAIChatModel.Builder`：

| 枚举值 | 界面文案 | SDK 能力映射（`OpenAIChatModel.Builder`） | 默认 | 适用场景 |
|---|---|---|---|---|
| `always` | 含工具调用也支持 | `nativeStructuredOutput(true)` + `nativeStructuredOutputWithTools(true)` | | GPT-4o / 新版 vLLM / SGLang 等同时支持 `response_format` 与 `tools` 的端点 |
| `without_tools` | 仅无工具时支持 | `nativeStructuredOutput(true)` + `nativeStructuredOutputWithTools(false)` | **默认** | 支持纯文本原生 JSON Schema，但与 `tools` 同传会报错的端点；含工具轮次自动走合成工具回落 |
| `off` | 不支持（合成工具回落） | `nativeStructuredOutput(false)` + `nativeStructuredOutputWithTools(false)` | | 不支持 `response_format: json_schema` 的老旧或兼容层受限端点，统一由 SDK 合成工具提取结构化结果 |

> **能力范围说明**：当前已打通「控制台模型连接 → 控制面下发与环境变量注入 → 业务运行时持久化与 `ChatModelFactory` 装配 → Debug 页」全链路配置，并在 `POST /threads/chat` 与 Debug Console Chat 面板提供请求级 `outputSchema` 参数（详见 §2.5），按对应模型的 `structuredOutputMode` 自动决策原生 `response_format` 或合成工具回落。

---

## 2. 配置方式

根据模型来源（系统模型 vs 托管模型）与操作入口，提供以下四种配置方式：

### 2.1 控制台「模型连接」（推荐，工作空间级）

入口：**工作空间左侧菜单 → 资产管理 → 模型连接**（`/console/assets/models`）

1. **新建连接**：点击「+ 新建模型连接」，在抽屉中填写名称、模型 ID、Base URL、API Key、采样参数，并在**「结构化输出」**下拉框选择模式（新建默认 `仅无工具时支持` / `without_tools`），点击保存。
2. **查看状态**：模型连接列表的**「结构化输出」**列直接展示各连接当前配置的模式文案。
3. **编辑与同步**：
   - 点击连接行「编辑」，抽屉会自动回填当前 `structuredOutputMode` 及采样参数，修改并保存后提交 `PATCH /api/v1/console/workspaces/:ws/model-connections/:id`。
   - 修改配置后，该连接关联的全部 Agent 下发行会自动重置为 `pending`（待同步）。
   - **托管模型生效**：在页面下方「Agent 使用情况」卡片中点击**「重新下发」**，控制面将调用目标 Agent 的 `PATCH /models/{id}` 透传最新 `structuredOutputMode`。
   - **默认模型生效**：若该连接作为某 Agent 的默认模型，创建或编辑保存 Agent 时会自动将其 `structuredOutputMode` 写入服务环境变量 `LLM_STRUCTURED_OUTPUT_MODE`（已发布 Agent 需在 Agent 编辑页重新保存发布以刷新默认模型环境变量）。

### 2.2 运行时 Debug Console

入口：访问业务 Agent 的独立调试台 `{Endpoint}/debug/`

1. **托管模型配置**：进入 **Models** 模块：
   - 点击「新增模型」或托管模型行的「编辑」，在**「结构化输出」**下拉框选择三态值（新增默认 `仅无工具时支持` / `without_tools`）。
   - 保存后实时写入 `model_config` 表并失效本副本缓存（多副本 `ModelCatalog` 在 ≤30s TTL 内收敛）。
   - 列表「采样参数」列会展示 `structured=always` / `structured=without_tools` / `structured=off`。
2. **查看系统模型生效值**：进入 **系统配置（Config）** 模块，在环境变量 `LLM` 分组查看 `LLM_STRUCTURED_OUTPUT_MODE` 当前值。

### 2.3 运行时 REST API（`/models`）

直连业务 Agent 的模型管理接口：

```bash
# 1. 新增托管模型（structuredOutputMode 缺省时默认 "without_tools"）
curl -X POST http://localhost:8100/models \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen3-structured",
    "provider": "vllm",
    "modelId": "qwen3-32b",
    "baseUrl": "http://vllm:8000/v1",
    "structuredOutputMode": "without_tools"
  }'

# 2. 局部更新（缺省保持不变；传入非法值返回 400 invalid_config）
curl -X PATCH http://localhost:8100/models/<id> \
  -H 'Content-Type: application/json' \
  -d '{"structuredOutputMode": "off"}'

# 3. 查询详情（返回 snake_case 字段 structured_output_mode；system 只读视图同样返回）
curl http://localhost:8100/models/<id>
curl http://localhost:8100/models/system
```

**校验规则**：
- 写入严格校验枚举值 `always`、`without_tools`、`off`（区分大小写），非法值或 PATCH 空串一律返回 `400 invalid_config`。
- `POST /models` 省略该字段默认 `without_tools`；`PATCH /models/{id}` 省略该字段保持原值不变。

### 2.4 环境变量与平台 / 工作空间默认配置

系统模型（`LLM_*`）通过环境变量 `LLM_STRUCTURED_OUTPUT_MODE` 控制（绑定 `agent.llm.structured-output-mode`，默认 `without_tools`）：

- **运维侧平台默认配置**：`/admin/settings`（`PUT /api/v1/platform-config`）的 `LLM 系统模型` 分组已收录 `LLM_STRUCTURED_OUTPUT_MODE`，作为发布向导预填值（不影响已发布存量服务）。
- **工作空间运行时默认配置**：`/console/workspace-config`（`PUT /api/v1/console/workspaces/:ws/config/runtime-defaults` 或 `templates/llm`）的「模型参数」页签已收录该键，用于跨集群导出 L1 默认值。
- **值域校验**：经控制面 API 写入非空值时严格校验为 `always | without_tools | off`（非法 400）；若绕过控制面直接向 Pod 注入非法非空值，运行时 `StructuredOutputMode.resolve()` 会打印 `WARN` 日志并回落 `without_tools`。

### 2.5 请求级触发（`POST /threads/chat` 与 Debug Chat）

调用 `POST /threads/chat` 时传入可选字段 `outputSchema`（非空 JSON Schema 对象，序列化后上限 `32KB`，与 `presetTurn` 互斥）即可触发本轮结构化输出：

```bash
curl -s -N -X POST http://localhost:8100/threads/chat \
  -H 'Content-Type: application/json' \
  -d '{
    "message": "提取主体与结论",
    "outputSchema": {
      "type": "object",
      "properties": {
        "subject": {"type": "string"},
        "conclusion": {"type": "string"}
      },
      "required": ["subject", "conclusion"]
    }
  }'
```

- **校验与错误码**：非对象或空对象返回 SSE error 帧 `invalid_output_schema`；超过 32KB 返回 `output_schema_too_large`；与 `presetTurn` 同传返回 `preset_turn_conflict`。
- **SSE 结构化输出帧**：模型产出结构化结果后，服务端在 `AGENT_RESULT` 之后、`AGENT_END` 之前追加合成帧 `{"type":"structured_output","session_id":"...","data":{...}}`，该帧经 EventBus 落库并支持 `/subscribe` 回放；`TEXT_BLOCK_DELTA` 等常规流式事件照常下发。
- **参数兼容与 HITL 行为**：`model`、`skills`、`tools`、`systemPrompt`、`fileIds` 在 `outputSchema` 轮次均照常生效；若本轮命中需人工确认（ASK）的工具，服务端会正常写入确认上下文并下发 `permission_ask` 帧，用户通过 `/confirm` 或 `/confirm-stream` 批准/拒绝后继续会话（确认恢复轮会沿用快照的 `outputSchema`——确认上下文已随 `confirm_context.output_schema`（Flyway `V30__confirm_context_output_schema.sql`）持久化，`/confirm` 与 `/confirm-stream` 恢复轮均重新按该 Schema 施加结构化输出约束）。
- **Debug Console 快捷调试**：在 `{Endpoint}/debug/` 的 **Chat** 面板可在「Output Schema (JSON, 可选)」输入框填入 JSON Schema，流式结果中会单独高亮展示 `Structured Output` 卡片。

---

## 3. 生效优先级与存量升级

| 模型类型 | 配置来源 | 生效时机 |
|---|---|---|
| 托管模型（`model_config`） | `structured_output_mode` 列（经控制台下发 / Debug 页 / `/models` API 写入） | 保存后本副本立即生效，其他副本 ≤30s 收敛，无需重启 |
| 系统模型（`system`） | `LLM_STRUCTURED_OUTPUT_MODE` 环境变量（创建/编辑 Agent 时由默认模型连接自动注入） | Pod 启动时绑定，变更环境变量需重新发布生效 |

**存量兼容**：
- **业务面数据库**：启动时由 Flyway `V28__model_config_structured_output.sql` 自动执行幂等补列（`structured_output_mode VARCHAR(32) NOT NULL DEFAULT 'without_tools'`），同时兼容前缀与非前缀表名模式。
- **控制面数据库**：GORM `AutoMigrate` 自动为 `model_connections` 补列；存量空值在读取、下发与环境变量注入时自动归一为 `without_tools`。

---

## 4. 常见问题排查

| 现象 | 可能原因 | 处理建议 |
|---|---|---|
| 上游推理引擎报错不支持同时使用 `response_format` 与 `tools` | 端点仅支持无工具原生结构化输出，但模型模式被配置为 `always` | 将对应模型切换为 `without_tools`（仅无工具时支持）；若仍报不支持 `json_schema`，切换为 `off` |
| 在控制台改了模型连接的「结构化输出」，线上 Agent 行为没变 | 控制台改模型连接不会后台主动推送已发布 Agent（控制面/业务面解耦原则） | 托管模型在「模型连接 → Agent 使用情况」点**重新下发**；若为 Agent 默认模型，需在 Agent 编辑页重新保存发布以刷新 `LLM_STRUCTURED_OUTPUT_MODE` |
| 手工设置环境变量 `LLM_STRUCTURED_OUTPUT_MODE` 未生效 | 值拼写错误（如写成 `without-tools` 或 `false`） | 检查业务 Pod 启动日志中的 `WARN Invalid structured_output_mode '...'`，改为合法值 `always` / `without_tools` / `off` |

---

## 5. 相关文档索引

- 控制台模型连接与 Agent 创建：[01-控制面创建与配置 §2.1](01-agent-creation-and-config.md#21-模型连接consoleassetsmodels)
- 运行时多模型能力总览：[02-Agent 功能与配置手册 §2](02-agent-features-and-config.md#2-多模型管理会话切换与故障备用)
- 运行时 `/models` REST API 与 `model_config` 表定义：[agent-framework/docs/api.md](../../agent-framework/docs/api.md)
- 运行时全量环境变量说明：[agent-framework/docs/agent-framework-deploy.md](../../agent-framework/docs/agent-framework-deploy.md)
