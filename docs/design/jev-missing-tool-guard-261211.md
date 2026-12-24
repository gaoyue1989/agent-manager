# Jev 漏调工具守卫与观测台设计（2026-12-11）

## 1. 背景与目标

第二层漏调工具守卫（`MissingToolCallGuardMiddleware`）此前依赖 OpenAI 兼容 LLM 进行自由文本 JSON 裁判，存在延迟波动、结构化输出解析不稳定、缺少长期持久化监控与阈值调优依据等问题。本次改造将其彻底切换为 **Jev（SiliconFlow `/v1/systemone`）原生多问概率裁判**，移除 OpenAI LLM provider，并建设独立的持久化审计表 `guard_judge_log` 与高性能只读查询接口 `GET /debug/api/monitor/guard`（兼容 `/debug/monitor/guard`），支撑 Shadow/Enforce 长期观测、多模型横向对比与中文阈值调优。

## 2. 核心设计

### 2.1 纯 Jev 裁判客户端（`JevMissingToolJudgeClient`）

- 将 `MissingToolJudgeClient` 抽象为接口，保留 `JudgeRequest` / `JudgeResult` 契约并在 `JudgeResult` 中新增 `probs` 原始概率映射（保留 7 参兼容构造器）。
- 唯一实现 `JevMissingToolJudgeClient` 直接调用 SiliconFlow `POST /v1/systemone`（默认端点 `https://api.siliconflow.cn/v1/systemone`，默认模型 `Kev-4b`），基于 JDK `HttpClient.sendAsync` + `Mono.fromFuture` 异步非阻塞执行，并通过 `Semaphore(maxConcurrentJudges)` 在 `doFinally` 中精确控制并发。
- **单请求 4 问并发**：
  - `state`：`user_goal`（≤500 字符）、`executed_tools_this_turn`（≤5 项）、`assistant_reply`（≤600 字符）。
  - 3 个 `noul` 布尔概率问：`missing_tool_call`、`needs_user_clarification`、`promised_without_execution`。
  - 1 个可选 `choice` 问：`suggested_tool`（候选为 `availableTools` + `"NONE"`；当 `availableTools` 为空时省略）。
- **确定性裁决逻辑**：
  1. 若 `needs_user_clarification >= clarifySuppressThreshold`（默认 `0.65`）→ `COMPLETED`（`reason=clarify_suppressed`），抑制误报。
  2. 否则若 `missing_tool_call >= minConfidence`（默认 `0.75`）→ `MISSING_TOOL_CALL`（`promised_without_execution >= 0.50` 时记 `promised_without_execution`，否则 `missing_tool_call`）。
  3. 否则 → `COMPLETED`（`reason=below_threshold`）。
  4. 当 `suggested_tool` 为 `"NONE"` 或 `choice_confidence < choiceMinConfidence`（默认 `0.30`）时清空建议工具。
- **Fail-open 策略**：缺少 `apiKey`/端点、HTTP 非 200、超时或 JSON 异常时一律返回 `COMPLETED` 且标记 `errorFailOpen=true`，不阻断主对话。

### 2.2 独立审计表 `guard_judge_log` 与异步写入

- Flyway 迁移位于 `agent-framework/src/main/resources/db/migration-common/V27__guard_judge_log.sql`，使用 `${table_prefix}guard_judge_log`，同时覆盖无前缀与多 Agent 表前缀隔离模式（在 `DbTableNames` 注册 `LOGICAL_GUARD_JUDGE_LOG = "guard_judge_log"`）。
- **索引设计**（针对大表汇总与明细分页优化）：
  - `idx_created_cover (created_at, model, mode, verdict, nudge_triggered, error_fail_open, latency_ms)`：时间窗全量汇总与 `by_model` 分组纯覆盖索引扫描（`Using index`，零回表）。
  - `idx_model_created_cover (model, created_at, mode, verdict, nudge_triggered, error_fail_open, latency_ms)`：按模型筛选的纯覆盖索引扫描。
  - `idx_verdict_id (verdict, id)`：按裁决结果筛选的 keyset 分页。
  - `idx_session_id (session_id, id)`：按会话查询明细。
- **异步批量写入（`GuardJudgeLogStore`）**：有界 `ArrayDeque`（上限 10,000，超限丢弃并计数）、100ms 定时刷盘、每批 50 行、`@PreDestroy` 优雅刷盘、DB 异常 fail-soft。
- **分批清理**：`deleteBefore` 采用 `DELETE ... WHERE created_at < ? ORDER BY id ASC LIMIT 2000`（单次最多 50 批），接入 `SessionCleanupService` 定时清理（默认保留 14 天，`AGENT_GUARD_MISSING_TOOL_LOG_RETENTION_DAYS`）。

### 2.3 中间件可观测性（`MissingToolCallGuardMiddleware`）

- 无论 `SHADOW` 还是 `ENFORCE` 模式，每次裁判结果同步经两路记录（`LLMLogger`/`GET /threads/{sid}/llm-calls` 已于 2026-12-14 PR #1126 移除）：
  1. `GuardJudgeLogStore`（持久化至 `guard_judge_log`）。
  2. Micrometer `Timer("agent.guard.missing_tool.judge.latency", "model", ..., "outcome", ...)`。

### 2.4 高性能只读监控接口（`DebugApiController`）

- 路由：`GET /debug/api/monitor/guard`（同时兼容 `GET /debug/monitor/guard`）。
- 查询参数：`from`、`to`（缺省近 **1 天**——2026-12-17 起，原近 7 天；最大跨度仍自动钳制 30 天并回传 `window_clamped`）、`model`、`mode`、`verdict`、`sessionId`、`userId`、`beforeId`、`limit`（`[1, 100]`，默认 50）、`includeSummary`（默认 `true`）、`includeRequest`（默认 `false`，明细列表默认不回读大字段 `request_json`）。
- **查询性能策略**：
  - `summary` 与 `by_model` 走覆盖索引单次扫描聚合（含 4 档延迟分桶 `lt_500` / `b_500_1000` / `b_1000_2000` / `ge_2000`，避免 `PERCENTILE` 全量排序）。
  - `items` 采用 keyset 游标分页（`g.id < ? ORDER BY g.id DESC LIMIT limit + 1`），返回 `has_more` 与 `next_before_id`，杜绝深分页 `OFFSET` 性能退化。

## 3. 环境变量

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `AGENT_GUARD_MISSING_TOOL_ENABLED` | `false` | 漏调工具守卫总开关 |
| `AGENT_GUARD_MISSING_TOOL_MODE` | `shadow` | 运行模式：`shadow`（仅记录）\| `enforce`（触发 nudge 重试） |
| `AGENT_GUARD_MISSING_TOOL_ENDPOINT` | `https://api.siliconflow.cn/v1/systemone` | Jev `/v1/systemone` 接口地址 |
| `AGENT_GUARD_MISSING_TOOL_API_KEY` | 空 | SiliconFlow API Key（空时 fail-open） |
| `AGENT_GUARD_MISSING_TOOL_MODEL_ID` | `Kev-4b` | Jev 裁判模型 ID |
| `AGENT_GUARD_MISSING_TOOL_TIMEOUT_MS` | `5000` | 裁判 HTTP 超时（毫秒） |
| `AGENT_GUARD_MISSING_TOOL_MIN_CONFIDENCE` | `0.75` | `missing_tool_call` 触发阈值 |
| `AGENT_GUARD_MISSING_TOOL_CLARIFY_SUPPRESS_THRESHOLD` | `0.65` | `needs_user_clarification` 抑制误报阈值 |
| `AGENT_GUARD_MISSING_TOOL_CHOICE_MIN_CONFIDENCE` | `0.30` | `suggested_tool` 采信最低置信度 |
| `AGENT_GUARD_MISSING_TOOL_MAX_NUDGES` | `2` | 单轮最大 nudge 次数 |
| `AGENT_GUARD_MISSING_TOOL_JUDGE_ALL` | `false` | 是否对所有无工具回复均执行裁判（否则仅短回复/承诺型启发式命中） |
| `AGENT_GUARD_MISSING_TOOL_SHORT_REPLY_MAX_CHARS` | `400` | 启发式短回复字数上限 |
| `AGENT_GUARD_MISSING_TOOL_MAX_CONCURRENT_JUDGES` | `16` | 进程内最大并发裁判数 |
| `AGENT_GUARD_MISSING_TOOL_LOG_RETENTION_DAYS` | `14` | `guard_judge_log` 保留天数 |

## 4. 验证证据

- **单元测试**：`DbTableNamesTest`、`Issues942To975Batch4VerificationTest`、`MissingToolCallGuardMiddlewareTest`、`GuardJudgeLogStoreTest`、`JevMissingToolJudgeClientTest`、`DebugApiControllerGuardMonitorTest` 共 29 用例全部通过。
- **真实 MySQL 8.0 + 完整运行态 E2E 验证**（Kind `oaf-mysql` + `oaf-redis` + `agent-framework-2.1.0.jar`）：
  - 无前缀模式 Flyway V1..V27 迁移成功；真实 `/threads/chat` 触发 `SHADOW` 模式 Jev `Kev-4b` 裁判，`guard_judge_log` 落库 `verdict=MISSING_TOOL_CALL, confidence=0.91, suggested_tool=read_file, reason=promised_without_execution`。
  - MySQL 8.0 `EXPLAIN` 实测汇总查询命中 `idx_created_cover`（`Extra: Using where; Using index`）。
  - `GET /debug/api/monitor/guard`、`GET /debug/monitor/guard?includeRequest=true`、`GET /threads/{sid}/llm-calls`（含 `caller=missing_tool_guard`）全部返回正确数据（`GET /threads/{sid}/llm-calls` 端点已于 2026-12-14 PR #1126 移除，该验证项仅具历史意义）。
  - 表前缀模式（`AGENT_DB_TABLE_PREFIX=jev_pref_`）启动迁移成功并生成 `jev_pref_guard_judge_log`。
