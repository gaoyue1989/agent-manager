# 自适应上下文压缩与提示词瘦身变更说明

> 适用模块：`agent-framework`
> 变更分支：`exp/compact-opt`
> 验证日期：2026-12-04（真实模型 `mimo-v2.6-flash`，Kind 集群独立对照 Agent `oaf-ppt-bench` vs `oaf-ppt-bench-opt`）

## 1. 背景与问题

线上运行分析与实测暴露出原静态压缩配置的四类核心痛点：

1. **消息数阈值抢跑（`triggerMessages=30`）**：ReAct 工具调用每步新增 2 条消息，多步任务在仅 13k～24k tokens 时即反复触发 L3 全量摘要，频繁击穿 Prompt Cache，单次摘要卡顿 23s～45s，且因尾部工具配对保护常出现压缩收益极低甚至反向膨胀。
2. **窗口盲视（200k vs 1M 同口径）**：`CompactionMiddleware` 在启动期静态绑定 `triggerTokens=80000`，无法感知会话动态切换后的模型 `contextLength` 与 `enableThinking` 输出预留；对小窗模型（30k/64k）触发过晚，对大窗模型（200k/1M）则在仅用 2%～10% 窗口时误触发。
3. **历史思考块滚雪球 & 中文 Token 低估**：思考模型跨轮滞留的 `ThinkingBlock` 持续膨胀输入上下文；SDK `TokenCounterUtil` 采用 `ceil(chars/2.5)` 对纯中文低估 1.8×～3×。
4. **无子 Agent 场景底噪冗余**：未声明 `agents:` 的 Agent 仍被注入 5,972 字符 `## Subagents` 提示词及 7 个无用子 Agent/Task 工具，首轮固定输入偏高。

## 2. 具体变更清单

| 文件 | 变更类型 | 说明 |
| :--- | :--- | :--- |
| `agent-framework/src/main/java/io/agentmanager/framework/service/AdaptiveCompactionMiddleware.java` | 新增 | 实现跨轮历史 `ThinkingBlock` 剥离（保留当前 ReAct 回合与 DB 归档）、按模型 `(contextLength, maxTokens, enableThinking)` + `SoftCap` 动态推导 L2/L3 阈值、CJK 感知 Token 换算、启用 `TruncateArgsConfig` + 收紧 `PruneConfig`、框架级通用中文结构化 `summaryPrompt`（支持 `AGENT_COMPACTION_SUMMARY_PROMPT` 覆盖）。 |
| `agent-framework/src/main/java/io/agentmanager/framework/service/ModelCatalog.java` | 修改 | 新增 `ModelBudget(contextLength, maxTokens, enableThinking)` 与 `resolveBudget(modelId)`，按「会话绑定托管模型 → 全局默认模型 → 系统模型」解析生效窗口与思考参数。 |
| `agent-framework/src/main/java/io/agentmanager/framework/service/HarnessAgentFactory.java` | 修改 | 无子 Agent 时调用 `.disableSubagents().disableDynamicSubagents()`；挂载 `AdaptiveCompactionMiddleware`；收紧 `ToolResultEvictionConfig`（`maxResultChars=20000`, `previewChars=1500`）；为摘要模型构造独立配置（`temperature=0.15`, `maxTokens<=2048`, `enableThinking=false`，支持 `AGENT_COMPACTION_MODEL_ID`）；SDK 内置 `CompactionMiddleware` 保留为 `emergencyCompact` 兜底（`triggerMessages=0`, `triggerTokens=Integer.MAX_VALUE`）。 |
| `agent-framework/src/test/java/io/agentmanager/framework/service/AdaptiveCompactionMiddlewareTest.java` | 新增 | 覆盖 30k / 200k / 1M（SoftCap）动态计划推导、非思考模型预留、跨轮 `ThinkingBlock` 剥离边界、CJK Token 估算单测。 |
| `agent-framework/.env.example` | 修改 | 补充 `AGENT_COMPACTION_SOFT_CAP_TOKENS`、`AGENT_COMPACTION_MODEL_ID` 环境变量说明。 |

## 3. 动态阈值公式

设当前会话模型窗口为 $W$（未配兜底 `128,000`），输出与思考预留为 $O$，当前轮 System Prompt + Tools 开销为 $S$，可用历史预算 $U = \max(W - O - S, 6000)$：

- **L3 摘要触发线**：$T_3 = \min(\lfloor 0.72 \cdot U \rfloor,\; \text{softCap})$（`softCap` 默认 `240,000`，由 `AGENT_COMPACTION_SOFT_CAP_TOKENS` 控制）；
- **L2 入参截断（`truncateArgs`）**：$0.45 \cdot T_3$（保留最近 8 条，超 `1,500` 字符截断）；
- **L2 工具输出裁剪（`prune`）**：`protectTokens` = $\text{clamp}(0.20 \cdot T_3, 4\text{k}, 40\text{k})$，`minimumTokens` = $\text{clamp}(0.10 \cdot T_3, 2\text{k}, 20\text{k})$，`maxOutputChars=1500`；
- **L1 大工具结果即时卸载（`eviction`）**：`maxResultChars=20,000`，`previewChars=1,500`。

## 4. 实测验证结果（真实 `mimo-v2.6-flash`）

### 4.1 12 轮连续多步 PPT 制作、迭代与 5 项跨轮召回

| 指标 | 基线 `BASE-200K` | 优化 `OPT-30K` | 优化 `OPT-200K` |
| :--- | ---: | ---: | ---: |
| 完成轮次 / 报错数 | 12 / 0 | 12 / 0 | 12 / 0 |
| 端到端总耗时 | 362.2s | **272.8s (-24.7%)** | **277.5s (-23.4%)** |
| 累计总 `input_tokens` | 460,855 | **313,109 (-32.1%)** | 408,109 (-11.4%) |
| 缓存命中率（`cached / input`） | 78.3% | **91.5%** | **93.1%** |
| 未命中缓存输入（全价计费部分） | 100,087 | **26,645 (-73.4%)** | **28,205 (-71.8%)** |
| 压缩次数 | 3 次（30 msgs 反复误杀） | 1 次（55→11 msgs，净降 **-63.3%**） | 0 次（远未达 ~115k 阈值） |
| T12 跨轮 5 项精确事实召回（禁调工具） | 5 / 5 | **5 / 5** | **5 / 5** |

### 4.2 30K / 200K / 1M 窗口对比结论

- **基线**：三组（`30K / 200K / 1M`）全部在 30～31 条消息（~20k tokens）强行触发压缩，耗时 22.9s～44.9s，对模型窗口完全无感知；
- **优化版**：首轮固定输入从 `7,085` 降至 `4,648`（**-34.4%**）；`30K` 精准在 `triggerReal=12,962～13,084` 触发且先经 L2 `Prune` 释放 `7,708` tokens；`200K / 1M` 零误压缩并持续剥离历史思考块（实测单轮最高剥离 `23,471` 字符）。

## 5. 存量服务升级与配置指南

- **零破坏性变更**：无 DB 迁移、无前端改动、无 `AGENTS.md` 改写，直接滚动升级 `agent-framework` 镜像即可生效。
- **建议补齐配置**：
  1. 在平台设置页或服务环境变量补齐 `LLM_CONTEXT_LENGTH`（如 `200000` / `1000000`），并确保 `model_config` 中各托管模型的 `context_length`、`max_tokens`、`enable_thinking` 准确；
  2. 可选配 `AGENT_COMPACTION_MODEL_ID` 指定轻量非思考摘要模型，进一步降低摘要耗时；
  3. 长文档特化 1M 服务可按需调高 `AGENT_COMPACTION_SOFT_CAP_TOKENS`（默认 `240000`）。
