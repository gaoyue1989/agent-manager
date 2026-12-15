# agent-framework 文档索引（docs/）

本目录 56 篇文档分四档维护。**凡与本索引同级的 `*-plan.md` / `*-design.md` 均为编制时点快照**，
结论是否仍然成立以其头部「现状核对」声明与本表状态列为准；系统当前状态以
[../AGENTS.md](../AGENTS.md)、[api.md](api.md)、[api-frontend-sse.md](api-frontend-sse.md) 为权威。

> 惯例（自 2026-09-07 起）：代码大改后，先给受影响的历史文档补写/更新头部「现状核对」，
> 再同步本索引的状态列。

## ① 现状权威文档（描述系统当前状态，随代码同步维护）

| 文档 | 说明 |
|------|------|
| **[agent-creation-guide.md](agent-creation-guide.md)** | **🆕 面向框架使用者的上手指南（2026-09-26 新增）**：5 分钟快速开始 → OAF 包结构与构建 → 配置说明 → 测试环境部署（三法）→ API 调用完整流程（对话/续传/HITL/文件/技能/A2A）→ 能力地图 → 常见坑。**不知道从哪篇读起就先读这篇** |
| [agent-framework-design.md](agent-framework-design.md) | v2.1 框架总体设计：架构、模块分层、类/表/端点清单（目录树为 v2.1 快照，最新以 ../AGENTS.md 为准；§6 依赖与 §5.3 默认值已按 pom/application.yml 订正） |
| [agent-framework-deploy.md](agent-framework-deploy.md) | 部署手册：前置条件、Docker、**全量环境变量表**（含 AGENT_REDIS_URL 必配项；2026-09-26 补齐 Harness/SSE/History 三段；2026-10-01 增补 §4.1.12 Agent Protocol 与 §4.1.13 A2A 幂等 Job 两段） |
| [agent-framework-test.md](agent-framework-test.md) | 测试手册：LLM 测试配置、用例清单、运行方式（§8 统计为 2026-10-08 实跑 1353 例 / 132 类） |
| [api.md](api.md) | REST API 全量参考（无状态单次流架构；2026-09-26 补齐会话三态/观察者端点/技能管理端点/8 张表，`/tools` 三段契约已同步 issue #39；2026-10-01 增量重核：数据表迁 Flyway（V1–V8）共自建 10 张表、模型采样参数、confirm_context 多行化、`/a2a/jobs` 等） |
| [thread-stop-api.md](thread-stop-api.md) | **单轮停止接口文档**（2026-10-27 新增）：`POST /threads/{sid}/stop` 请求/响应契约、202/404/409/503 错误码与重试建议、`cancelled` 终态帧、`/status`/`/subscribe`/history 对齐、协作式语义边界与配置开关 |
| [api-thread-spec.md](api-thread-spec.md) | 会话 API 对接规范（前端↔后端协议契约，E2E 断言权威；v1.1 补 interrupted 态、合成帧、ASKING 挂起限制；2026-10-01 升 v1.2——ASKING 改 `/chat` 入口预检 `turn_pending_confirm`、`/subscribe` 不读 `Last-Event-ID`、补 `subagent_exposed` 远程转发事件标注等） |
| [api-frontend-sse.md](api-frontend-sse.md) | 前端对接全量文档 v3.0.0（2026-12-15 按源码逐端点重核）：Durable SSE + HITL + 文件/归档 + 会话上下文 + 单轮停止 + Skill 管理（L2/L4/validate）+ 模型（结构化输出）+ 运维/调试接口 + 事件词表 + 6 态 `/status` + 18 张表摘要 + AG-UI（默认开启/V29 协议绑定）（被多处源码 javadoc 引用） |
| [checkpoint-design.md](checkpoint-design.md) | Checkpoint 持久化设计：MysqlDistributedStore、agent_state/agent_fs 表结构（schema 权威；已按 agentscope 2.0.3 订正） |
| [schema-full.sql](schema-full.sql) | **全量建表语句**（快照已同步至 V29：16 张本工程表 + 2 张 SDK 表，不含已废弃未删的 `agui_interrupt`，仅作参考；迁移脚本已演进至 V29——`db/migration/` V1–V21 冻结后新增 V25 `confirm_context.system_prompt`，`db/migration-common/` V22 新增 `global_skill_sync`、V23 监控时间索引、V24 清理链路索引、V26 system_prompt 前缀变体、V27 新增 `guard_judge_log` 表、V28 `model_config.structured_output_mode`、V29 `session_user.protocol`，另有 V20 `skill_state`、V21 `skill_name` 改 utf8mb4_bin；框架自建 17 张表 + SDK 自建 `agent_state`/`agent_fs`，以迁移脚本为权威） |
| [history-agentstate-design.md](history-agentstate-design.md) | History 权威化设计：agent_state 为消息级事实来源（已实施，被源码注释引用） |
| [tracing-design.md](tracing-design.md) | OTel 链路追踪设计（已实施，被 Makefile/Dockerfile 引用；含 2026-09-26 的模型/工具 IO 内容补录） |
| [offline-dev-image.md](offline-dev-image.md) | 离线开发镜像 java-dev 手册（被 Dockerfile.dev 引用） |
| [e2e-ci-plan.md](e2e-ci-plan.md) | GitHub Actions E2E 体系：已实施的 v3 录制回放架构 + **e2e job 共 9 个（核心/多副本/沙箱/协议多副本为必需门禁，沙箱生命周期/协议/工具插件/AG-UI/路由为非必需）与 eval-selftest** + 实施记录与框架缺陷清单 D1–D9 |
| [harness-config-analysis.md](harness-config-analysis.md) | Harness 配置化分析：三层配置盘点 + 环境变量绑定证据链（Phase 1 已实施；LLM 装配已收敛到 ChatModelFactory） |
| [concurrency-benchmark-plan.md](concurrency-benchmark-plan.md) | 并发压测方案与执行结论（被 bench/ 脚本引用，不移动） |

## ② 已实施的设计记录（历史快照，方案已落地，保留作决策与机制依据）

| 文档 | 状态 |
|------|------|
| [stateless-single-stream-plan.md](stateless-single-stream-plan.md) | 无状态单次流改造（O1–O7），已实施定稿 |
| [durable-sse-plan.md](durable-sse-plan.md) | Durable SSE 第一阶段（单实例），被 multinode 方案接续 |
| [durable-sse-multinode-plan.md](durable-sse-multinode-plan.md) | 多副本事件总线正确性改造（F1–F8），已实施 |
| [durable-sse-multinode-impl-plan.md](durable-sse-multinode-impl-plan.md) | 上述设计的实施任务书（被 pom.xml 注释引用） |
| [hitl-permission-plan.md](hitl-permission-plan.md) | HITL 权限系统接入（confirm_context/turn_lease），已实施（被 8 处源码引用） |
| [mcp-apps-extension-plan.md](mcp-apps-extension-plan.md) | MCP Apps 扩展（ui:// 卡片 + 4.7 静默上下文），已实施 |
| [file-upload-download-plan.md](file-upload-download-plan.md) | 文件上传下载 local/S3 双后端，已落地 |
| [opensandbox-integration-plan.md](opensandbox-integration-plan.md) | OpenSandbox 沙箱集成（USER 级复用），已落地 |
| [oaf-improvement-plan.md](oaf-improvement-plan.md) | OAF 字段解析 + OAF→Workspace 转换，已落地（skills 复制方案后被动态加载取代） |
| [oaf-skills-dynamic-loading-plan.md](oaf-skills-dynamic-loading-plan.md) | skills 目录运行时动态加载（M1/M2 完成，M3 未开始；被 README/测试/E2E 脚本引用） |
| [mysql-session-persistence-plan.md](mysql-session-persistence-plan.md) | MySQL 会话持久化 v2.0→v2.1，已完成 |
| [mysql-filesystem-plan.md](mysql-filesystem-plan.md) | MySQL 文件系统（agent_fs），已完成 |
| [multi-tenancy-improvement-plan.md](multi-tenancy-improvement-plan.md) | 多租户隔离（IsolationScope.USER），已落地 |
| [tool-system-improvement-plan.md](tool-system-improvement-plan.md) | 工具体系改进（McpToolRegistrar 原生化），已改进 |
| [mcp-user-scoped-headers-plan.md](mcp-user-scoped-headers-plan.md) | MCP 多租户按用户调用（userHeaders 声明式配置 + `_meta` 双通道、middleware 单点注入、X-User-Token 延后），**已实施**（PR #9，2026-09-21；含 Q1–Q6 评审决议与 Q4 实施期结论：Channel 链路经 session_user 反查真实 userId） |
| [mcp-chat-header-forward-design.md](mcp-chat-header-forward-design.md) | Chat 请求 Header 按声明透传至 MCP（`userHeaders.headers` 新增 `reqHeader:<头名>` 取值源；SDK 2.0.3 `InboundMessage.withRuntimeContext` in-band 随行 + middleware 单点合并 + wrapper 常驻化 `_meta` 剥离；捕获名单由包配置驱动），**已实施**（2026-11-02；含 SDK 源码核实 R1–R5、被否方案记录与 §12 实施记录；kind 部署冒烟全链路验证通过） |
| [mcp-header-arguments-injection-design.md](mcp-header-arguments-injection-design.md) | 上述前置篇的增量修订：userHeaders 新增 arguments 注入通道（`reqHeader:*` → `params.arguments`，schema 门控 + header-win 强制覆盖 + 缺值跳过；存量 HTTP header 通道语义不变），**已实施**（2026-11-10，实施记录见 §11） |
| [agentscope-features-enable-plan.md](agentscope-features-enable-plan.md) | AgentScope 2.0 五大 Harness 功能启用，已完成 |
| [debug-page-refactor-plan.md](debug-page-refactor-plan.md) | Debug 页拆分架构重构，已完成 |
| [event-system-upgrade-plan.md](event-system-upgrade-plan.md) | 事件体系升级（含逐条作废声明），历史快照 |
| [a2a-tasks-get-plan.md](a2a-tasks-get-plan.md) | A2A tasks/get + SDK 全量透传，已完成 |
| [sse-optimization-a1-a5-design.md](sse-optimization-a1-a5-design.md) | SSE 链路优化五项（A1 toSSE 收口 / A2 Tailer 空闲退避 / A3 emit 失败不广播 / A4 控制器桶清理 / A5 TurnFinalizer 抽取），已实施 |
| [hitl-tool-summary-recovery-design.md](hitl-tool-summary-recovery-design.md) | HITL 恢复流工具调用摘要兜底（RESULT_END 按 toolCallId 补发「执行 工具名」），**已实施**（2026-09-25；含方案比较与幂等/回放语义） |
| [session-model-switch-design.md](session-model-switch-design.md) | 会话模型切换（model_config 托管模型 CRUD + 会话级 model 绑定 + 系统模型管标题/记忆压缩），**已实施**（2026-09-24；含实施记录与两处偏差：`GET /models?all=true`、未引入 env 备选列表） |
| [model-fallback-design.md](model-fallback-design.md) | LLM 备用切换（`LLM_FALLBACK_MODEL_ID` 引用托管模型；默认模型走 SDK 原生 `.fallbackModel()`，会话自选模型由 `SessionModelMiddleware`+`FallbackModelWrapper` 补齐），**已实施**（2026-09-28；含触发语义、生效范围、Debug 页展示与限制） |
| [model-reliability-guard-design.md](model-reliability-guard-design.md) | 模型循环输出与工具调用缺失防护（loop / missing-tool 双守卫设计 + `GuardConfig` 配置），**已实施**（三守卫中间件装配 `HarnessAgentFactory`；loop 守卫默认 enforce、missing-tool 守卫默认关——`mimo-v2.6-flash` 效果验证未完成前不放开，见文档头部现状核对） |
| [tool-plugin-extension-plan.md](tool-plugin-extension-plan.md) | 自定义工具插件化加载（Java SPI + plugins/ 目录），**已实施**（2026-09-25；BFPP 并入 `List<CustomTool>` 注入源，工厂/reload 重建//tools/HITL 零改动共享；2026-09-26 起 `/tools` 新增 `sdkInternal` 段透出 SDK 内置工具注册集，冒烟扩到 30 断言） |
| [oaf-dynamic-reload-plan.md](oaf-dynamic-reload-plan.md) | OAF 包动态加载 + MCP 动态 reload，**M1/M2 已实施，部署环境 E2E 验证通过**（2026-09-25；含实施差异记录：CustomTool 标记接口消环、ObjectProvider 惰性注入、scope=mcp 重解析 frontmatter；SIGHUP/定时扫描 M4 未实施）。**2026-09-26 由 ③ 档移入本档**——此前索引归类与文档自身状态矛盾 |
| [change-execution-order.md](change-execution-order.md) | v2.0→v2.1 整体升级执行顺序与结果记录（MysqlDistributedStore/HarnessAgent/Workspace/五功能/多租户，2026-08-06，头部含 2026-09-07 现状核对） |
| [session-history-archive-design.md](session-history-archive-design.md) | 压缩后会话历史可查（session_message 消息轨 + AgentStateStore 归档装饰器 write-through + history 双源合并渲染压缩分隔条），**已实施**（2026-09-27；含 agentscope-java/deer-flow/QwenPaw 三机制调研结论、§13 评审核对记录 R1–R9 与 §15 实施记录；API 契约见 api.md history 节） |
| [turn-stop-design.md](turn-stop-design.md) | 单轮停止（`POST /threads/{sid}/stop`）：turn_stop 共享投递 + reply_id 栅栏 + 属主副本全局轮询 + SDK 按会话 interrupt + `cancelled` 终态帧；**已实施**（2026-10-27；含协作式语义边界、不硬停的理由 R12 收口、测试与手工验证清单） |
| [model-params-design.md](model-params-design.md) | 模型采样参数扩展（推理强度/思考开关/温度/最大输出/频率惩罚 + provider 列作推理引擎方言选择器），**已实施**（2026-09-27；session-model-switch 的增量设计，model_config 新列随 V4 迁移） |
| [redis-cluster-prefix-design.md](redis-cluster-prefix-design.md) | Redis Cluster 与 key 前缀隔离（`agent.redis.mode` / `cluster-nodes` / `prefix` 三个配置叶子 + `RedisConnectionFacade` 连接门面；默认配置下行为与存量部署逐字节一致），**已实施**（2026-09-28） |
| [e2e-coverage-gap-analysis-20260927.md](e2e-coverage-gap-analysis-20260927.md) | E2E 覆盖缺口分析第一轮（近 7 天变更 → 25 条补充用例设计稿；其中 19 条已由 bc235c4 落地） |
| [e2e-coverage-gap-analysis-20260929.md](e2e-coverage-gap-analysis-20260929.md) | E2E 覆盖缺口分析第二轮（近 3 天变更 → FW1-FW3 / RD1-RD3 六条已落地进 api-core.spec.ts；含与上轮文档及 bc235c4 的用例数对账） |
| [agui-native-parity-design.md](agui-native-parity-design.md) | AG-UI 官方协议原生暴露·生产对等设计与实施记录（2026-10-24 **已实施**，§17 有实施记录与偏差；自建 `AguiRunController` 组合 SDK registry 编码（不引 starter——其 resume 协调器为进程内存态）、Redis 单流双编码 p/pa、turn_lease 仲裁、confirm_context 双面 HITL（resume[] acceptRule 扩展）、Tailer 渲染器参数化的 afterSeq 续传端点；单测 1603 全绿 + e2e AG1–AG6 独立非必需 job；api-frontend-sse.md §15 为词表权威） |
| [sandbox-env-update-design.md](sandbox-env-update-design.md) | 沙箱环境变量热更新（`PUT /sandbox/env`：按 `userId+sessionId` 定位当前沙箱容器，env 合并写入 execd `EXECD_ENVS` 指向文件、后续命令由 execd 自动加载；未开沙箱 409、容器不存在直接报错不兜底；鉴权与 `/admin/*` 同级，值不落盘不落日志不出现在响应），**已实施**（2026-11-02 实施、2026-11-03 修复旧 execd 兼容；2026-11-05 issue #230 写序修订：先 publish 后 writeManaged，发布失败重试可收敛；并发 PUT 为 last-writer-wins，接口定位为低频人工敏感输入） |

## ③ 未实施提案（仅作参考，勿按已实现理解）

| 文档 | 说明 |
|------|------|
| [pvc-to-s3-migration-plan.md](pvc-to-s3-migration-plan.md) | PVC 使用盘点 + 双集群（共用 MySQL）下文件/OAF 包迁 S3 影响评估（2026-09-20 评估稿，**未实施**；含 §6.4b 沙箱模式影响：OpenSandbox 自身 HA，部署形态决定会话能否跨集群续） |

## ④ 已被取代（结论失效，仅供考古）

| 文档 | 说明 |
|------|------|
| [a2a-improvement-plan.md](a2a-improvement-plan.md) | 2026-08-06 早期 A2A 合规方案；「tasks/* 未实现」等断言已被 a2a-tasks-get-plan 的 SDK 全量透传方案取代 |
| [debug-page-agentscope-refactor-plan.md](debug-page-agentscope-refactor-plan.md) | Debug 页对齐官方前端计划；长连接 SSE 章节已被无状态单次流取代（头部已声明） |

## 关联文档

- **评测飞轮**（2026-09-26 补入索引，此前完全缺失）：
  - 使用指南：[../bench/eval/FLYWHEEL.md](../bench/eval/FLYWHEEL.md)（六步闭环：使用方法/使用时机/场景命令表/排障）
  - 离线链路指南：[../bench/eval/OFFLINE.md](../bench/eval/OFFLINE.md)（采集 → 打包 → 回放/评测 → 对比端到端操作手册，2026-10-04 新增）
  - 骨架说明：[../bench/eval/README.md](../bench/eval/README.md)
  - 设计稿：[../../docs/design/agent-framework-eval-dual-track-design.md](../../docs/design/agent-framework-eval-dual-track-design.md)、
    [../../docs/design/agent-framework-eval-env-provisioning-design.md](../../docs/design/agent-framework-eval-env-provisioning-design.md)、
    [../../docs/design/agent-framework-eval-offline-record-replay-design.md](../../docs/design/agent-framework-eval-offline-record-replay-design.md)
  - CI 门禁：`eval-selftest` job，详见 [e2e-ci-plan.md](e2e-ci-plan.md) §2.3
- 平台级历史设计归档：根目录 [../../docs/design/](../../docs/design/)（REDESIGN.md、HITL 验收、用户技能管理等）
- OAF 包规范（平台侧权威）：[../../docs/oaf-specification.md](../../docs/oaf-specification.md)
- 平台部署指南：[../../docs/deployment.md](../../docs/deployment.md)
- E2E 用例矩阵：[../../e2e/AGENTS.md](../../e2e/AGENTS.md)；压测工具：[../bench/README.md](../bench/README.md)
- 可直接照抄的 OAF 样例：`../../release-agent/`、`../e2e/fixtures/agent-config/`、`../example/approval-forms/agent-config/`
