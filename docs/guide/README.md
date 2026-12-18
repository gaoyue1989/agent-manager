# Agent Manager 对接方与使用方从 0 上手指南

本目录面向 **Agent 业务使用方（控制台配置人员）** 与 **业务对接方（前端 / 后端集成开发）**，提供从 0 到 1 创建 Agent、配置各项能力、在线调试验证、以及前端/系统对接上线的完整文档体系。

---

## 文档导航

| 序号 | 文档 | 核心内容 | 适用角色 |
|------|------|----------|----------|
| 01 | [控制面：Agent 创建、配置与生命周期管理](01-agent-creation-and-config.md) | 工作空间与权限、前置资产准备（模型/MCP/Skill/集成）、三种创建方式、六大表单配置、详情页 7 个 Tab、版本迭代与凭证签发 | 业务使用方、Agent 配置负责人 |
| 02 | [Agent 各个功能详细介绍与配置手册](02-agent-features-and-config.md) | OAF 包与热加载、多模型与备用切换、工具/MCP/三态权限(HITL)/结果直返、Skill 体系、记忆与压缩、会话上下文与预置问答、OpenSandbox 沙箱、浏览器人工接管、文件交付、多 Agent 协同与协议面、阶段进度与追踪 | 业务使用方、架构师、对接开发 |
| 03 | [Agent 调试、验证与排错指南](03-agent-debugging.md) | 控制台调试 Tab 与运行时独立 Debug Console（11 大模块）、独立运营监控页 `/monitor/`、AG-UI 调试页 `/debug-agui/`、全链路调试实战、cURL 冒烟脚本、高频故障排错清单 | 业务使用方、测试、开发与运维 |
| 04 | [前端从 0 对接指南（Durable SSE & AG-UI）](04-frontend-integration.md) | Endpoint 与网关鉴权（API Key / JWT）、Durable SSE 核心对话/渲染/HITL/断连续传/单轮停止/文件上传下载、进阶扩展（会话上下文/预置问答/MCP Apps/浏览器接管）、AG-UI 协议对接、上线检查清单 | 前端开发、客户端/集成开发 |
| 05 | [数据面接口速查与 TypeScript 客户端模板（SSE / AG-UI）](05-data-plane-api-quickref-261218.md) | 04 的互补篇：端点/字段速查表、SSE 事件词表、状态机与错误码、可直接复制的 `agent-client.ts`（SSE 读取器/断连续传/HITL/上传下载/AG-UI） | 前端开发、客户端/集成开发 |
| 专题 | [模型结构化输出模式使用指南](model-structured-output-guide-261211.md) | `always` / `without_tools` / `off` 三态语义、控制台/Debug 页/REST API/环境变量四种配置方式、下发与生效优先级、升级兼容与排障清单 | 业务使用方、研发与运维 |

---

## 平台架构速览（对接前必读）

Agent Manager 采用**控制面与业务数据面严格分层**的架构：

```text
                    统一入口（Nginx / Ingress）
                     /                      \
          控制面（管理与发布）              业务数据面（对话与执行）
    ┌──────────────────────────┐    ┌────────────────────────────────┐
    │ platform-frontend        │    │ 业务 Agent Pod（agent-framework）│
    │   /console  用户侧工作空间 │    │   /agent/{short}/... (router)  │
    │   /admin    运维侧治理面   │    │   或 {k8sName}{suffix}/ (host) │
    │ platform-backend         │    │                                │
    │   /api/v1/* REST 控制面   │    │   POST /threads/chat (SSE)     │
    │   /mcp      MCP 控制面   │    │   GET  /debug/  独立调试台      │
    └──────────────────────────┘    │   GET  /monitor/ 运营监控页     │
                                    │   GET  /debug-agui/ AG-UI 调试页│
                                    │   POST / (A2A) · /agui/runs    │
                                    └────────────────────────────────┘
```

**对接方最需要记住的 3 个关键特性：**

1. **业务流量直连业务面，不经过控制面**：对话、文件上传下载、会话历史、调试面板全部直连业务 Agent 的 Endpoint；控制面重启或升级不影响已上线 Agent 的正常服务。
2. **多副本无状态 + Durable SSE**：业务 Agent 的状态（会话历史、HITL 确认上下文、事件流、文件元数据）全部持久化在 MySQL 与 Redis Streams 中。前端 SSE 断连后，可通过 `afterSeq` 游标无缝续传，无需依赖会话粘性。
3. **多租户按用户隔离**：所有会话、记忆、用户个人技能、沙箱实例均按 `X-User-Id` 维度严格隔离。开启网关鉴权后，网关（`platform-router`）会校验 `Authorization: Bearer <API Key 或 JWT>` 并自动覆盖注入可信的 `X-User-Id`。

---

## 从 0 到 1 推荐接入路径

按以下 5 步即可在 30 分钟内完成一个生产级 Agent 的配置与前端联调：

1. **准备资产** → 登录控制台，进入目标工作空间，依次配置好 **模型连接**、**MCP 工具连接器**（可选）与 **Skill 技能资产**（可选）。详见 [01-控制面创建与配置 §2](01-agent-creation-and-config.md#2-前置资产准备)。
2. **创建并发布 Agent** → 在「Agent 管理 → 创建 Agent」中选择创建方式（推荐托管 Harness 或导入 OAF 包），填写提示词、资产、资源规格、沙箱/记忆配置并发布，等待状态变为 `running`。详见 [01-控制面创建与配置 §3-§4](01-agent-creation-and-config.md#3-创建-agent三种模式)。
3. **在线调试验证** → 在 Agent 详情页的「调试」Tab 或直接打开 `{Endpoint}/debug/`，验证多轮问答、工具调用、HITL 确认卡、文件上传下载及 LLM 调用日志。详见 [03-Agent 调试与排错](03-agent-debugging.md)。
4. **签发调用凭证** → 在 Agent 详情页「调用凭证」Tab（或工作空间「凭证管理」）签发 `ak-...` API Key，复制 Agent Endpoint。详见 [01-控制面创建与配置 §5](01-agent-creation-and-config.md#5-agent-详情页与生命周期管理)。
5. **前端/业务系统对接** → 使用 Endpoint + `Authorization: Bearer ak-...` 接入 `POST /threads/chat`（Durable SSE）或 `/agui/runs`（AG-UI），完成流式渲染、HITL 交互与断连续传。详见 [04-前端从 0 对接指南](04-frontend-integration.md)。

---

## 延伸技术文档

本系列文档聚焦「从 0 上手与对接实操」；如需查阅底层规范、部署运维或完整接口字段，请参考仓库内既有权威文档：

- **OAF 配置包完整规范**：[docs/oaf-specification.md](../oaf-specification.md)
- **平台部署与运维手册**：[docs/deployment.md](../deployment.md)
- **前端 SSE 完整接口字段字典**：[agent-framework/docs/api-frontend-sse.md](../../agent-framework/docs/api-frontend-sse.md)
- **本地开发与自建 OAF 包教程**：[agent-framework/docs/agent-creation-guide.md](../../agent-framework/docs/agent-creation-guide.md)
- **控制台页面实拍截图画廊**：[docs/screenshots/console-split/README.md](../screenshots/console-split/README.md)
