# 01 · 控制面：Agent 创建、配置与生命周期管理

本文面向控制台使用方，详细介绍如何在 Agent Manager 控制面（用户侧工作空间 `/console`）中从 0 完成资产准备、Agent 创建、核心参数配置、版本迭代及调用凭证签发。

---

## 1. 登录、工作空间与角色权限

1. 访问平台控制台统一入口（未登录会自动跳转至 `/login`），使用管理员分配的账号密码登录（JWT 会话认证）。
2. 登录后默认进入 **用户侧工作空间（`/console`）**，顶部左侧可切换所属工作空间（平台管理员可查看全部空间，普通用户仅见自己加入的空间）。
3. **角色权限边界**：

| 工作空间角色 | 查看 Agent/资产/调试 | 创建/编辑/发布/上下线 Agent、管理资产与凭证 | 成员管理 |
|--------------|----------------------|----------------------------------------------|----------|
| `owner` | 允许 | 允许 | 允许（受保护不可被移除） |
| `admin` | 允许 | 允许 | 允许 |
| `member` | 允许（只读） | 禁止（写操作按钮隐藏，后端返回 `403`） | 禁止 |

> 如需在控制台创建或配置 Agent，请确认当前账号在目标工作空间内具有 `owner` 或 `admin` 角色。

---

## 2. 前置资产准备

在创建托管 Harness Agent 前，建议先在工作空间左侧「资产管理」中配置好以下可复用资产（所有资产均为工作空间级隔离，创建 Agent 时勾选引用）：

### 2.1 模型连接（`/console/assets/models`）

用于为 Agent 绑定可用的大语言模型（OpenAI 兼容接口）：

1. 点击「新建模型连接」，在右侧抽屉填写：
   - **连接名称**：便于识别的名称（如 `deepseek-v3-prod`）。
   - **Base URL** 与 **Model ID**：上游 LLM 服务地址与模型标识。
   - **API Key**：敏感字段，落库与下发均自动路由至 K8s Secret，页面仅掩码回显（编辑时留空保持不变，填单个空格可清除）。
   - **采样参数（可选）**：`temperature`、`maxTokens`（编辑态须为大于 0 的整数）。（注：`provider` 方言、`timeoutSeconds`、`contextLength`、`enableThinking`、`reasoningEffort`、`frequencyPenalty` 为运行时 `/models` 托管模型或平台默认环境变量的高级参数，不在控制台连接抽屉中直接展示。）
   - **结构化输出（`structuredOutputMode`）**：三态下拉——`仅无工具时支持`（`without_tools`，默认）、`含工具调用也支持`（`always`）、`不支持（合成工具回落）`（`off`）；默认模型连接创建/更新 Agent 时自动注入 `LLM_STRUCTURED_OUTPUT_MODE`，修改后重置下发状态并可在「Agent 使用情况」重新下发，详见 [模型结构化输出模式使用指南](model-structured-output-guide-261211.md)。
2. 保存后可点击连通性测试，确认返回正常延迟与回复。
3. 支持在「Agent 使用情况」视图中一键将空间内新增的模型连接下发至已有 Agent 运行时，供会话级动态切换。

### 2.2 工具管理 / MCP 连接器（`/console/assets/tools`）

用于为 Agent 接入外部业务系统能力（通过 MCP 协议）：

1. 点击「新建 MCP 连接器」，填写连接类型（Streamable HTTP（`streamable_http`，默认）/ SSE；stdio 仅可在自备 OAF 包的 `mcp-configs` 中手工配置，控制台连接器不支持）、服务端 URL、超时时间及静态认证信息（`auth.token` 支持 `${ENV_VAR}` 占位符）。
2. 保存时平台会自动执行 `initialize` + `tools/list` 探测并生成工具快照。
3. **工具权限与直返策略**（可按单个工具精细配置）：
   - **三态权限**：`allow`（自动放行）、`ask`（触发 HITL 人工确认卡片）、`deny`（禁止调用）。
   - **结果直返（`directReturn`）**：开启后，该工具执行成功时结果原样直返前端并立即结束本轮，不再回喂模型二次总结。
   - **多租户透传（`userHeaders`，OAF 包高级项）**：如需将用户标识（`userId`）或对话请求头（`reqHeader:<header>`）透传至下游 MCP 服务的 HTTP Header 或工具入参 `arguments`，可在 OAF 包 `mcp-configs/{server}/config.yaml` 中手工声明（控制台连接器表单暂不直接暴露该字段）。
4. 列表中置顶的 `platform-mcp` 为平台内置连接器，按需勾选即可赋予 Agent 操作平台发布能力。

### 2.3 Skill 中心（`/console/assets/skills`）

用于沉淀和复用领域 SOP、脚本与参考资料（符合 OAF `SKILL.md` 规范）：

1. 支持三种导入方式：
   - **Markdown 在线创建**：填写技能名、中文显示名（`displayName`）、描述、标签与正文。
   - **Zip 技能包上传**：上传包含 `SKILL.md` 及 `scripts/`、`resources/`、`assets/` 的压缩包。
   - **市场导入**：从公共/内置技能市场引入。
2. **版本快照语义（重要）**：
   - Skill 必须「发布（`published`）」后才会在创建 Agent 的候选池中出现（草稿和已停用技能不会出现）。
   - 创建 Agent 时勾选的是**指定版本的快照**；后续 Skill 中心发新版本不会静默影响线上已发布的 Agent，需在 Agent 编辑页手动升级版本并重发布。

### 2.4 集成 Agent（`/console/integrations`）

如果当前 Agent 需要作为主控（Lead）去委派调用其他远程子 Agent（Member），可先在此页通过端点探测注册目标 Agent，建立集成关系后即可在创建表单的「子 Agent」中直接勾选。

---

## 3. 创建 Agent（三种模式）

进入左侧菜单 **Agent 管理 → 创建 Agent**（`/console/agents/create`），首先选择创建方式：

| 创建方式 | 适用场景 | 核心行为 |
|----------|----------|----------|
| **托管 Harness（推荐）** | 从 0 构建新 Agent，不想手写 OAF 目录与 YAML | 在线填写提示词、勾选模型/Skill/MCP/子 Agent，平台自动生成规范的 OAF 包并发布到集群 |
| **导入（Import）** | 已有本地打包好的 OAF `.zip` 包，或从「Agent 模板」页点击「去导入」派生 | 上传 `.zip` 或选择已有模板包（copy-on-write 派生副本），可选叠加模型连接与环境变量后发布 |
| **纳管（Adopt）** | 集群中已有通过运维侧/CLI 发布的存量服务，需要归入当前工作空间统一管理 | 选择未归属的存量服务直接纳管，不重建 Pod、不中断业务流量 |

---

## 4. 表单六大区块配置详解（托管 Harness 模式）

创建页采用单页分区表单，点击右上角或底部「立即创建」即可提交发布（表单内置防重复提交锁）：

### 区块 1：基本信息

- **Agent 名称**（必填）：支持中文或英文，系统会实时预览派生出的 `agentKey`、`slug` 与 K8s 服务名（`oaf-{short}`）并检查重名冲突。创建后名称锁定不可修改。
- **运行镜像**（必填）：默认选中平台推荐的 `agent-framework` 托管 Harness 镜像（内置 Agent Loop、文件/记忆/计划/技能工具）。编辑时切换镜像会随重发布滚动升级。
- **模型连接**（必填）：可多选工作空间内已配置的模型连接。**首个勾选的连接自动标记为默认模型**（对应运行时系统模型 `LLM_*`），其余勾选的连接会同步下发为运行时托管模型，支持会话级自由切换。
- **描述**（必填）：Agent 的职责简介，会写入 `AGENTS.md` 与 A2A `agent-card.json`。

### 区块 2：文件配置

- **系统提示词**（必填，上限 100,000 字符）：定义 Agent 的角色定位、工作规范、输出格式与工具使用边界。提交时自动写入生成包的 `AGENTS.md` 正文。

### 区块 3：Agent 资产配置

- **技能（Skills）**：从 Skill 中心勾选已发布的技能及具体版本（同名技能互斥去重）。发布时会自动打包进 OAF 包的 `skills/` 目录并在 `AGENTS.md` frontmatter 声明。
- **MCP 工具（MCP Servers）**：勾选工作空间内的 MCP 连接器或平台内置 MCP。发布时自动生成 `mcp-configs/{server}/config.yaml`（含连接、权限、直返策略），敏感 Token 自动抽取至环境变量并路由进 K8s Secret。
- **子 Agent（Sub-Agents）**：勾选已在「集成 Agent」中建立关系的远程子 Agent，配置角色（`role`）与委派职责（`delegations`），平台自动注入远程调用配置与认证头（敏感头进 Secret）。

### 区块 4：资源配置

- **规格（Spec）**（必填）：直接映射为 K8s Deployment 的 `resources.requests/limits`：
  - `small`（**默认推荐**）：1 核 2G（0.5 CU），适合常规对话与工具调用。
  - `medium`：2 核 4G（1 CU），适合生产高负载场景。
  - `large`：4 核 8G（2 CU），适合高并发或多工具密集场景。
  - `micro`：250m / 256Mi —— **注意：不满足 Java 托管运行时最低内存要求，容易触发 OOMKilled，仅限极轻量自备镜像调试用**。
- **副本数（Replicas）**（必填，默认 `1`）：业务 Agent 无状态设计，可直接设置 `>= 2` 实现高可用与负载均衡（无需会话粘性）。

### 区块 5：沙箱配置（OpenSandbox）与记忆配置（OpenViking）

- **沙箱配置（OpenSandbox）**：
  - 默认关闭；开启后，Agent 的文件读写与 Shell/代码执行均在独立的 OpenSandbox 隔离容器内运行。
  - 可配置：**沙箱镜像**（留空默认 `opensandbox/code-interpreter:v1.1.0`）、**超时分钟数**（TTL，随对话轮次自动刷新）、**内存上限（MB，默认 1024）**、**CPU 核数（默认 1）**。
  - 若平台启用了服务端沙箱池，可按需调整弹性水位：`0 <= poolMin <= bufferMin <= bufferMax <= poolMax`。
  - *安全约束*：关闭沙箱开关时，平台会自动过滤并清理所有 `SANDBOX_*` / `OPENSANDBOX_*` 环境变量与凭据，绝不下发至无沙箱 Pod。
- **记忆配置（OpenViking）**：
  - 默认使用本地文件记忆（`local`，基于 MySQL `agent_fs` 的 `MEMORY.md` + `memory/`）。
  - 切换为 `openviking` 后，由 OpenViking 语义记忆接管（自动关闭本地文件记忆，避免双记忆源冲突），可按需勾选：
    - `sessionCommit`：异步将会话消息归档至 OpenViking。
    - `mcpSharedContext`：装配合成的 `openviking` MCP 共享上下文检索工具。
    - `knowledgeImport` / `sharedSkills`：按空间配置开启知识与共享技能集成。

### 区块 6：网络配置

- **对外访问（Public Endpoint）**：默认开启。
  - 在集群默认的 **router 子路径模式** 下，生成统一域名入口：`http(s)://{入口域名}/agent/{short}/`。
  - 在 **host 域名模式** 下，生成独立子域名入口：`http(s)://{k8sName}{suffix}/`。
  - 若关闭，则仅在集群内通过 ClusterIP Service 访问，适合仅被其他 Agent 内部调用的纯后端子 Agent。

> **发布后自动数据隔离**：平台在首次发布新服务时，会自动为每个 Agent 派生独立的 MySQL Checkpoint 数据库名与 Redis Key 前缀（`AGENT_REDIS_PREFIX`），确保不同 Agent 之间的会话、记忆与锁天然隔离。

---

## 5. Agent 详情页与生命周期管理

创建提交后自动跳转至 **Agent 详情页**（`/console/agents/{id}`），页面提供 **7 个核心 Tab** 与顶部生命周期操作栏：

### 顶部生命周期操作

- **编辑**：进入编辑页（`/console/agents/{id}/edit`），修改提示词、资产、模型或配置后保存。系统采用 **Copy-on-Write** 机制生成新的 OAF 包版本并自动触发滚动重发布，不破坏历史包。
- **重发布（Republish）**：基于当前或指定包版本重新下发 K8s 资源并滚动更新 Pod，就绪后自动重新拉取 `/.well-known/agent-card.json` 注册。
- **下线（Unpublish） / 上线（Publish）**：下线会缩容/移除运行工作负载但保留服务记录与 Secret/历史数据；随时可一键重新上线。
- **导出发布**：进入跨集群导出流程（`/console/agents/{id}/export`），可冻结当前配置包为不可变发布标记（`{version}-e{N}`），构建纯数据配置镜像并生成 `charts/oaf-agent` 的 `values.yaml` 与 `manifest.json`，用于交付至其他生产/离线集群。
- **删除**：彻底清理该 Agent 关联的全部 K8s 资源（Deployment / Service / Ingress / ConfigMap / Secret）与控制面记录。

### 详情页 7 个 Tab 说明

| Tab | 功能说明 |
|-----|----------|
| **概览（Overview）** | 查看状态徽标、模型、规格/副本、镜像、Endpoint（一键复制）、实时 Pod 列表（5 秒自动轮询）及平台操作事件时间线 |
| **调试（Debug）** | 内嵌直连业务运行时的 `ChatPane`（Durable SSE），自动注入当前登录用户身份 `X-User-Id: u-{uid}`，即开即测 |
| **会话（Threads）** | 直接从业务运行时读取当前用户的历史会话列表与对话详情 |
| **技能（Skills）** | 查看当前 Agent 包内携带的 L2 技能清单及用户个人 L4 技能状态 |
| **版本（Versions）** | 查看 OAF 包完整版本演进链（标注当前运行版本与派生溯源），支持一键「升级/回滚到此版本」 |
| **调用凭证（Credentials）** | 查看和签发绑定到**本 Agent 作用域**的 API Key（`ak-...`），仅签发时明文展示一次，附带可直接运行的 `curl` 调用示例 |
| **记忆（Memory）** | 按用户维度只读查看当前 Agent 沉淀的记忆与会话聚合情况 |

---

## 6. 环境变量与敏感配置规则（进阶）

运维或高级用户如需在运维侧（`/admin/services/{id}`）或通过 API（`PATCH /api/v1/services/{id}/env`）精细调整环境变量，需了解以下平台规则：

1. **全量覆盖语义与上限**：服务级 env 上限 **64 个键 × 32KB**；`PATCH /env` 为全量覆盖（敏感键支持三态：非空=设置、空串=删除、缺失=保持不变）。（OpenViking 启用且服务 env 未显式给出 `AGENT_MEMORY_PROVIDER` 时，平台自动注入的该键也占 1 个键位——用户自定义键实际最多 63 个，满 64 个再 `PATCH /env` 会返回 400 `too many env keys: 65 (max 64)`；`OPENVIKING_URL`/`OPENVIKING_ACCOUNT`/`OVK_ADMIN_KEY`/`OVK_USER_SEED` 为平台注入键、不占位）
2. **平台保留键（禁止用户覆盖，传入返回 `400`）**：`AGENT_CONFIG_DIR`、`AGENT_WORKSPACE_DIR`、`SERVER_HOST`、`SERVER_PORT`（`HOST_NAME` 为日志注入保留键）。
3. **敏感键自动路由 Secret**：命中平台敏感字段模板（如 `LLM_API_KEY`、`CHECKPOINT_PASSWORD`、`OPENSANDBOX_API_KEY`、`AGENT_PROTOCOL_AUTH_TOKEN`、`OVK_ADMIN_KEY` 等）或显式声明在 `secretKeys` 中的键，一律写入 K8s Secret `{name}-env-secret`，绝不进入明文 ConfigMap。
4. **编辑合并保护**：在控制台表单编辑 Agent 保存时，仅表单管辖的键（模型、MCP Token、沙箱、记忆等）会更新，用户在运维侧手工自定义的 `CHECKPOINT_JDBC_URL`、`AGENT_REDIS_URL` 等高级变量会被自动保留不被覆盖。

---

## 下一步

- 想深入了解每个配置项背后的能力边界与高级开关？请继续阅读 [02 · Agent 各个功能详细介绍与配置手册](02-agent-features-and-config.md)。
- Agent 已经 `running`，想马上验证问答与工具调用？请跳转到 [03 · Agent 调试、验证与排错指南](03-agent-debugging.md)。
