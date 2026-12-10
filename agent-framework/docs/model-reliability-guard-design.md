# 模型循环输出与工具调用缺失防护设计

- 日期：2026-12-01
- 状态：**已实施（三守卫中间件装配于 `HarnessAgentFactory` 中间件链）**
- 现状核对：本文为 2026-12-01 方案设计快照；`ModelOutputLoopGuardMiddleware` / `MissingToolCallGuardMiddleware` / `ToolCallLoopGuardMiddleware` 已装配进 `HarnessAgentFactory`，配置经 `GuardConfig` 装配（env `AGENT_*_GUARD_*`）——**loop 守卫默认开启（enabled=true / mode=enforce），missing-tool 守卫默认关闭（enabled=false，`mimo-v2.6-flash` 效果验证未完成前不放开）**，以下「方案设计」段落按编制时点快照阅读
- 适用范围：`agent-framework`（AgentScope Java `2.0.4` / `HarnessAgentFactory` 中间件链）
- 关联组件：`SessionModelMiddleware`、`FallbackModelWrapper`、`ToolCallValidationMiddleware`、`ModelCatalog`、`OtelTracingMiddleware`

---

## 1. 背景与问题定义

在 `agent-manager` 实际调用底层大模型执行多轮 ReAct 任务的过程中，存在两类高频且对用户体验伤害最大的**模型侧异常**：

1. **模型循环输出导致推理失败（Loop / Degeneration）**
   - **A1. 流式 Token 复读退化**：模型在 `TextBlock` 或 `ThinkingBlock` 生成过程中陷入局部循环（反复输出同一短语、句子或思考片段），持续消耗 token 直至触发 `maxTokens` 截断或网关/HTTP 超时，导致整轮推理失败。
   - **A2. 工具调用死循环（Doom Loop）**：模型反复以完全相同的参数调用同一个工具（或陷入 `Tool A → Tool B → Tool A` 乒乓循环），直到耗尽 `maxIters` 强制退出。

2. **模型侧工具调用缺失导致整轮工作提前停止（Missing Tool Call）**
   - **B1. 伪工具调用纯文本输出**：模型未通过协议通道发出 `ToolUseBlock`，而是把 `<tool_call>` 或 JSON 函数调用当作普通文本打印出来。
   - **B2. 隐性“口头承诺”提前停机**：模型在 `TextBlock` 中回复“好的，我马上帮你查一下日志 / 正在执行发布步骤…”，但 `ToolUseBlock` 为空且 `finish_reason=stop`，导致整轮任务直接结束，用户干等或不得不手动追问“继续”。

### 1.1 AgentScope Java 2.0.4 现状与缺口

核对当前仓库锁定的 `agentscope-core:2.0.4` 字节码与既有中间件：

| 场景 | SDK 2.0.4 / 现有代码能力 | 仍存在的缺口 |
| :--- | :--- | :--- |
| 纯思考无可见文本（`ThinkingBlock` only） | `ReActAgent` 已内置 `EMPTY_RESPONSE_REMINDER_TEXT` 自动提醒重推 | 只要存在任意非空 `TextBlock` 且 `toolCalls.isEmpty()`，`isFinished()` 即判定结束，无法识别 B1/B2 |
| 畸形 `ToolUseBlock`（`name=null` / 别名参数） | 已有 `ToolCallValidationMiddleware` 在 `onActing` 拦截修复 | 仅处理“已发出工具调用但格式残缺”，不处理“根本没发工具调用” |
| 模型调用网络错误 / 5xx / 超时 | 已有 `SessionModelMiddleware` + `FallbackModelWrapper`（首信号失败切备用模型） | 流式已经开始吐字后才发生复读退化，不会触发首信号 fallback，也无主动熔断机制 |
| 无限步数 | 仅有 `maxIters` 硬上限（触发 `ExceedMaxItersEvent`） | 缺少早期死循环检测与纠偏，浪费大量 token 与等待时间 |

---

## 2. 总体架构与核心原则

### 2.1 分层设计原则

1. **确定性规则优先，小模型按需兜底**：
   - **循环输出（A1/A2）**完全使用纯确定性算法在内存中进行微秒级检测，不引入 LLM 裁判（小模型无法在流式吐字中途实时熔断）。
   - **工具调用缺失（B1/B2）**先由零延迟规则过滤显性伪调用和无工具场景，仅对命中的疑似“口头承诺停机”样本，通过统一模型网关调用极速低价云端小模型（首期使用 **`mimo-v2.6-flash`**）做语义二分类裁判。
2. **严格 Fail-Open（绝不因守卫自身故障拖垮主链路）**：
   - 裁判模型超时、限流、返回非法 JSON 或网关抖动时，一律静默放行原回复，仅记录日志与指标。
3. **严格预算封顶（防二次死循环）**：
   - 复读熔断重试上限 `maxRepetitionRetries = 1`；工具死循环纠偏上限 `maxToolLoopInterventions = 2`；漏调工具补救重推上限 `maxNudges = 2`；所有重推共享并受控于 `maxIters`。
4. **先影子模式（Shadow）验证，再切强制模式（Enforce）**：
   - 特别是 `mimo-v2.6-flash` 语义裁判，支持 `shadow` 模式仅记录判定结果与耗时而不干预流程，验证精确率与误伤率达标后再切换 `enforce`。

### 2.2 在 `HarnessAgentFactory` 中间件链中的挂载位置

复用 AgentScope 2.0 原生 `MiddlewareBase`（不依赖已标记弃用的 v1 `PostReasoningEvent` Hook）：

```text
SessionModelMiddleware (onModelCall: 主/备模型解析与 FallbackModelWrapper)
  └─► ModelOutputLoopGuardMiddleware (onModelCall: A1 流式 Token 复读实时检测与熔断重试)
        └─► OtelTracingMiddleware / ModelIoTracingMiddleware / LlmLoggingMiddleware
              └─► MissingToolCallGuardMiddleware (onReasoning: B1 规则 + B2 mimo-v2.6-flash 裁判与补救重推)
                    └─► ToolCallValidationMiddleware (onActing: 畸形 ToolCall 修复)
                          └─► ToolCallLoopGuardMiddleware (onActing: A2 工具调用指纹死循环检测与纠偏)
```

---

## 3. 模块一：模型循环输出防护设计

### 3.1 A1 流式 Token 复读熔断（`ModelOutputLoopGuardMiddleware`）

- **拦截点**：`MiddlewareBase.onModelCall(...)`，订阅下游返回的 `Flux<AgentEvent>`。
- **独立双通道滑动窗口**：分别为 `TextBlockDeltaEvent` 和 `ThinkingBlockDeltaEvent` 维护各自的环形字符缓冲区（默认容量 `2048` 字符），避免思考过程与正文互相干扰。

#### 检测算法（均摊 $O(1)$，单 chunk 耗时 < 0.1ms）

每次追加 delta 后按顺序执行两项轻量检查（窗口累计长度达到 `minWindowChars = 128` 后启动）：

1. **尾部连续重复子串检测（主检测）**：
   - 在缓冲区末尾枚举周期长度 $L \in [16, 128]$，检查尾部是否满足 `S[end-3L..end-2L] == S[end-2L..end-L] == S[end-L..end]`（连续重复 $\ge 3$ 次）。
   - **符号/空白豁免**：若重复子串去除空白与 Markdown 分隔符（`-`、`=`、`|`、`*`、`` ` ``）后有效字符占比 < 40%，跳过判定，避免误伤 Markdown 表格分隔线或代码缩进。
2. **高频短句复读检测（辅检测，防带微调序号的复读）**：
   - 按换行符和句末标点（`。\n!?；;`）切分最近 `20` 个非空片段，做空白折叠与数字掩码归一化后统计频次；同一归一化片段（长度 $\ge 12$ 字符）出现 $\ge 5$ 次即判定复读。

#### 熔断与自愈策略

1. 命中复读后，立即向下游取消上游订阅（`cancel`），**立刻止损 token 与等待时间**，并写入结构化 WARN 日志（含 `sessionId`、当前模型名、命中的重复片段前 80 字符、已输出字符数）。
2. **重推策略**（单次 `onModelCall` 内最多触发 `1` 次）：
   - **情况 1（复读发生在思考阶段，且尚未向前端吐出任何正文）**：无感自愈——拷贝 `ModelCallInput`，适度提升 `frequencyPenalty`（如 `+0.3`，封顶 `1.0`）或微调 `temperature`，重新发起 `next.apply(adjustedInput)`；若达到最大重试次数仍复读，则终止该次生成。
   - **情况 2（已向前端吐出部分正文后发生复读）**：不再无感覆盖已发出文本，发出 `CustomEvent("guard.loop.aborted")` 通知前端/日志层，随后向当前推理流追加一段系统提示或错误终止，避免前端出现两段拼接错乱的正文。

### 3.2 A2 工具调用死循环防护（`ToolCallLoopGuardMiddleware`）

- **拦截点**：`MiddlewareBase.onActing(...)`（位于 `ToolCallValidationMiddleware` 之后，确保参数已规范化）。
- **状态存储**：挂载在当前 turn 的 `RuntimeContext` 中（turn 级隔离，不跨 turn 污染，天然支持多副本无状态部署）。

#### 死循环判定规则

对每次实际执行的工具调用计算规范化指纹：`fingerprint = sha256(toolName + ":" + canonicalJson(arguments))`。

| 模式 | 判定条件 | 默认阈值 |
| :--- | :--- | :--- |
| **同参连续重复** | 同一 `fingerprint` 连续出现 | $\ge 3$ 次 |
| **同参累计重复** | 同一 `fingerprint` 在单 turn 内累计出现 | $\ge 4$ 次 |
| **连续失败卡死** | 同一 `toolName` 连续返回 `ToolResultState.ERROR` | $\ge 3$ 次 |
| **ABAB 乒乓循环** | 最近 6 次指纹呈 `[A, B, A, B, A, B]` 交替重复 | 3 轮 |

#### 干预动作

- 首次与第二次触发时：**拦截本次工具执行**（不真正发起外部 IO/MCP/沙箱调用），合成一条 `ToolResultBlock`（`ToolResultState.ERROR`）返回给模型：
  > `[Guard] 检测到你已连续多次以相同参数调用工具 <toolName> 且未取得新进展，本次调用已被拦截。请检查已有结果、更换参数或尝试其他工具；若信息已足够或遇到外部阻塞，请直接向用户说明情况并结束本轮。`
- 超过 `maxToolLoopInterventions = 2` 后：不再允许继续调用该工具，提示模型必须基于现有上下文直接给出最终回复。

---

## 4. 模块二：工具调用缺失防护设计（`MissingToolCallGuardMiddleware`）

### 4.1 拦截点与前置过滤漏斗

- **拦截点**：`MiddlewareBase.onReasoning(...)`。
- 只有同时满足以下 **5 个前置条件**，才会进入缺失检测（可过滤 80% 以上的正常轮次，确保几乎零额外开销）：
  1. 开关已启用（`mode` 为 `shadow` 或 `enforce`）；
  2. `input.tools()` 非空（当前 Agent 确实配置了工具）；
  3. 本轮推理流中**未出现**任何 `ToolCallStartEvent` / `ToolCallEndEvent`；
  4. 本轮未触发 `RequestStopEvent`（排除 HITL 审批挂起）且未命中 `PresetAnswerMiddleware`；
  5. 当前 turn 已执行的补救重推次数 `< maxNudges`（默认 `2`）。

### 4.2 双层判定机制

#### 第一层：确定性规则直判（0ms 延迟，免调小模型）

满足以下任一条件直接判定为 `MISSING_TOOL_CALL`：
1. **伪工具调用特征**：`TextBlock` 包含 `<tool_call>`、`</tool_call>`、`<function_calls>`，或包含形如 `{"name": "<已注册工具名>", "arguments": ...}` 的 JSON 代码块。
2. **任务清单强约束**：`AgentState.getTasksContext()` 中存在 `IN_PROGRESS` 状态任务，且本轮回复文本长度 `< 200` 字符（典型“正在处理下一步”却停机）。

#### 第二层：云端极速小模型语义裁判（首期验证模型：`mimo-v2.6-flash`）

当第一层未命中，且本轮 `TextBlock` 命中**轻量启发式触发条件**（避免对明显已完结的长篇报告或纯寒暄调用裁判）时，调用裁判模型：
- **启发式触发条件（满足任一即触发裁判，支持配置开关 `judgeAllNoToolTurns` 在离线/初期全量采样）**：
  - 正文长度 $\le 400$ 字符（长篇总结大概率已是最终回答，短回复高概率是“我先去查一下…”）；
  - 或正文末尾 150 字符包含动作承诺词（如 `我来帮你`、`正在查询`、`让我先`、`接下来将`、`马上执行`、`稍等`、`let me check`、`I will run` 等）。

#### 裁判模型接入方式

- 复用现有 `ModelCatalog` / `ChatModelFactory`（走统一 OpenAI 兼容网关，不新增独立 HTTP 客户端栈），按 `guard.missing-tool.model-id` 解析模型实例，首期配置为 **`mimo-v2.6-flash`**。
- 严格参数约束：
  - `temperature = 0.0`
  - `maxTokens = 128`
  - `timeout = 5000ms`（可配置），`maxRetries = 0`（裁判绝不重试，超时即 fail-open）
  - 关闭 thinking/reasoning 模式（若网关支持 `enable_thinking=false`），确保首字与总耗时极低。

#### 裁判 Prompt 与输入/输出契约

为控制单次裁判成本在 ~300–500 input tokens、~25 output tokens 内，严格裁剪输入字段：

- **System Prompt（精简版）**：
  ```text
  你是 Agent 工具调用完整性裁判。请判断助手的回复是否“本应调用工具或承诺执行操作，但实际漏掉了工具调用就提前结束”。
  判定准则：
  1. 若助手已直接回答用户问题、给出了完整总结、或合理向用户追问澄清/确认 -> 返回 COMPLETED。
  2. 若助手声称“正在查询/将要执行/让我看看”等未完成动作，或把工具调用写成了纯文本，却未真正发起工具调用 -> 返回 MISSING_TOOL_CALL。
  仅输出严格 JSON，不要输出任何额外解释：
  {"verdict":"COMPLETED|MISSING_TOOL_CALL","confidence":0.0,"suggested_tool":"","reason":""}
  ```
- **User Payload**：
  - `user_goal`：本 turn 用户原始消息（截断至 500 字符）；
  - `available_tools`：当前可用工具列表，每项仅保留 `name: summary`（单条 summary 截断至 60 字符，最多传前 30 个工具）；
  - `executed_tools_this_turn`：本 turn 已执行过的工具名与状态摘要（如 `query_logs(OK), fetch_metrics(OK)`），防止模型查完数据做简短结论时被误判；
  - `assistant_reply`：本轮刚生成的 `TextBlock`（截断至 600 字符）。

### 4.3 补救重推机制（`onReasoning` 闭环）

- **`shadow` 模式**：仅异步/同步记录判定结果（`verdict`、`confidence`、`suggested_tool`、`reason`、`latency_ms`）到结构化日志与 Micrometer Counter，**不拦截、不重推**。
- **`enforce` 模式**：当第一层规则命中，或 `mimo-v2.6-flash` 返回 `verdict == "MISSING_TOOL_CALL"` 且 `confidence >= minConfidence`（默认 `0.75`）时：
  1. 递增当前 turn 的 `nudgeCount`；
  2. 将本轮的临时回复与一条纠偏 `USER` / `SYSTEM` 提示消息组装进新的 `ReasoningInput`（仅作用于本次重推的 `ReasoningInput`，携带 `agentscope_synthetic=true` 元数据，不污染持久化对话历史）：
     > `[System Reminder] 你上一条回复描述了即将执行的操作，但没有发出任何工具调用（tool_calls 为空）。请不要只做口头说明，立即调用所需工具（如 <suggested_tool>）继续完成任务；如果确实无需调用工具，请直接给出完整最终答复。`
  3. 重新调用 `next.apply(nudgedInput)` 进入下一次推理；若新一次推理成功发出 `ToolCall*Event`，ReAct 循环自然接管进入 `acting` 阶段，整轮工作恢复正常。
  4. **流式体验权衡**：
     - 第一阶段（验证期）：允许本轮首段短文本先透传给前端（如“我来帮你查一下…”），随后无缝接续重推产生的 `ToolCallStartEvent`，用户体感类似“先说一句再调工具”，**实现最简单且不增加正常回复的首字延迟（TTFT）**；
     - 第二阶段（可选优化）：如需隐藏误输出的伪 `<tool_call>` 文本，仅对包含 `<tool_call>` 前缀的片段做短缓冲拦截。

---

## 5. 配置设计

在 `AgentManagerProperties` 中新增嵌套配置 record `GuardConfig`（遵循仓库既有约定：若存在双构造器，显式标注 `@ConstructorBinding` 防止 Spring Binder 静默回退默认值）：

```yaml
agent:
  guard:
    loop:
      enabled: true
      # shadow: 仅日志与埋点; enforce: 熔断并重试/纠偏
      mode: enforce
      window-chars: 2048
      min-substring-len: 16
      max-substring-len: 128
      substring-repeat-threshold: 3
      sentence-repeat-threshold: 5
      max-repetition-retries: 1
      tool-same-args-consecutive-limit: 3
      tool-same-args-total-limit: 4
      tool-consecutive-error-limit: 3
      max-tool-loop-interventions: 2

    missing-tool:
      # 默认关闭（避免污染 mock-LLM / E2E 断言）；生产/灰度按 AGENT_GUARD_MISSING_TOOL_ENABLED=true 显式开启
      enabled: false
      # 首期默认 shadow，mimo-v2.6-flash 验证达标后切 enforce
      mode: shadow
      # 通过统一网关调用的裁判模型 ID（对应 model_config / 网关模型名）
      model-id: mimo-v2.6-flash
      timeout-ms: 5000
      max-tokens: 128
      min-confidence: 0.75
      max-nudges: 2
      # true = 所有无工具轮次均抽样/裁判（用于离线与初期评估）；false = 仅命中启发式条件时裁判
      judge-all-no-tool-turns: false
      short-reply-max-chars: 400
```

对应环境变量支持覆盖（如 `AGENT_GUARD_MISSING_TOOL_MODE=shadow`、`AGENT_GUARD_MISSING_TOOL_MODEL_ID=mimo-v2.6-flash`），无需重新打包镜像即可动态切换模式或替换裁判模型。

---

## 6. 可观测性与 `mimo-v2.6-flash` 效果验证方案

### 6.1 OTel 埋点与日志口径

复用 `OtelTracingMiddleware` / `ModelIoTracingMiddleware` 的 trace 上下文，记录以下关键属性与指标：

| Micrometer 指标 | 说明 |
| :--- | :--- |
| `guard.loop.type` | `text_repetition` / `thinking_repetition` / `tool_same_args` / `tool_ping_pong` / `tool_error_loop` |
| `guard.loop.action` | `shadow_logged` / `cancelled_and_retried` / `fallback_switched` / `tool_intercepted` |
| `guard.missing_tool.layer` | `rule_pseudo_call` / `rule_pending_task` / `llm_judge` |
| `guard.missing_tool.judge_model` | 实际裁判模型名（如 `mimo-v2.6-flash`） |
| `guard.missing_tool.verdict` | `MISSING_TOOL_CALL` / `COMPLETED` / `ERROR_FAIL_OPEN` |
| `guard.missing_tool.confidence` | 裁判返回置信度 |
| `guard.missing_tool.latency_ms` | 裁判调用端到端耗时 |
| `guard.missing_tool.nudge_recovered` | 补救重推后是否成功产出 `ToolUseBlock`（核心业务收益指标） |

### 6.2 `mimo-v2.6-flash` 三阶段效果验证计划

#### Phase 1：离线历史 Badcase 评测（1–2 天）
- **数据集构建**：从线上历史日志 / Trace 中抽取 100–200 条真实样本：
  - 正样本（~50–80 条）：真实发生“模型漏调工具提前停止”的会话轮次；
  - 负样本（~80–120 条）：正常结束的短回复、合理反问用户澄清、已完成工具调用后的最终总结。
- **评估目标与验收红线**：
  - **精确率（Precision）$\ge 95\%$**（核心底线：宁可少量漏检，绝不能频繁误伤正常回复导致画蛇添足）；
  - **召回率（Recall）$\ge 85\%$**；
  - **端到端 P95 延迟 $\le 1200\text{ms}$**，JSON 合法率 $\ge 99\%$；
  - 若 `mimo-v2.6-flash` 在某些边界场景（如“合理向用户追问”）存在误报，优先迭代裁判 System Prompt 与 `min-confidence` 阈值。

#### Phase 2：线上 `shadow` 影子模式灰度（3–5 天）
- 在测试/预发及单个高频 Agent（如 `oaf-release-agent`）上开启 `missing-tool.mode=shadow`，`loop.mode=enforce`（循环检测纯规则可优先上线生效）。
- 每日拉取 `guard.missing_tool.verdict == MISSING_TOOL_CALL` 的日志人工复核误报率，并统计 `mimo-v2.6-flash` 实际 QPS、P95 延迟与日均 Token 费用。

#### Phase 3：开启 `enforce` 闭环验证与全量推广
- 将 `missing-tool.mode` 切为 `enforce`，重点观测：
  - `guard.missing_tool.nudge_recovered` 恢复成功率（目标 $\ge 75\%$）；
  - 用户追问“继续 / 怎么停了”的频次下降幅度；
  - 若后续需要进一步压缩成本或切换模型，仅需修改 `AGENT_GUARD_MISSING_TOOL_MODEL_ID` 配置，中间件代码零改动。

---

## 7. 实施拆分与测试要点

| 阶段 | 拟新增 / 修改文件 | 单元测试覆盖点 |
| :--- | :--- | :--- |
| **Step 1：配置与循环防护** | `AgentManagerProperties.java`、`ModelOutputLoopGuardMiddleware.java`、`ToolCallLoopGuardMiddleware.java`、`HarnessAgentFactory.java` | 1. 尾部重复子串/高频短句精准熔断；<br>2. Markdown 表格/代码块不误伤；<br>3. 同参 3 次与 ABAB 乒乓循环拦截并注入纠偏 `ToolResultBlock`。 |
| **Step 2：漏调工具裁判与补救** | `MissingToolCallGuardMiddleware.java`、`MissingToolJudgeClient.java`（复用 `ModelCatalog`） | 1. 伪 `<tool_call>` 规则直判；<br>2. `mimo-v2.6-flash` 返回 `MISSING_TOOL_CALL` / `COMPLETED` 分支；<br>3. 裁判超时/500/脏 JSON 严格 fail-open；<br>4. `maxNudges` 封顶防无限重推；<br>5. `shadow` 模式零副作用。 |
| **Step 3：离线评测脚本与灰度** | `scripts/eval_missing_tool_judge.py`（或 Java 测试夹具） | 针对真实线上抽样集输出 Precision / Recall / P95 延迟报告。 |
