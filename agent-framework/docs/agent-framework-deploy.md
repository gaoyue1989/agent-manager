# Agent Framework — 部署文档

**版本:** v2.1.0 (Java)
**日期:** 2026-08-06
**复核日期:** 2026-09-26（master @ `a263b92`）；2026-10-01 复核补录窗口内新增变量
（`LLM_REASONING_EFFORT` / `LLM_FREQUENCY_PENALTY`、`AGENT_REDIS_MODE/_CLUSTER_NODES/_PREFIX`、
`AGENT_HISTORY_ARCHIVE_ENABLED`、Agent Protocol 与 A2A 幂等 Job 两段）并订正 Flyway 问答；
2026-10-25 补录 `AGENT_AGUI_ENABLED`（§4.1.14）、`SANDBOX_SESSION_AGENT_ISOLATION`（默认 true）、
`FILE_UPLOAD_ALLOWED_MIME` 默认值放行 html/mhtml（2026-10-22，6c7df12）；
2026-11-04 补录单轮停止 `AGENT_TURN_STOP_ENABLED/_POLL_MS/_GRACE_MS`（§4.1.15，turn-stop-design V13）

> **现状核对（2026-09-26）**：本版按 `application.yml` + 各 `@ConfigurationProperties` 重核并**补齐缺失变量**
> （原 §4.1 缺约 30 个，含全部 `AGENT_REACT_*` / `AGENT_HTTP_*` / `AGENT_MEMORY_*` / `AGENT_COMPACTION_*` /
> `AGENT_DB_POOL_*` / `AGENT_SSE_*` / `AGENT_HISTORY_*`），并订正三处默认值
> （`LLM_TEMPERATURE` 0.7→**0.3**、`LLM_MAX_TOKENS` 4096→**16384**、`LLM_ENABLE_THINKING` 补录）。
> 面向使用者的端到端流程见 [agent-creation-guide.md](agent-creation-guide.md)。

---

## 1. 前置条件

| 条件 | 说明 |
|------|------|
| JDK | ≥ 21 |
| Maven | ≥ 3.9 |
| MySQL | ≥ 8.0 (GreatSQL 3307) |
| Redis | ≥ 5.0（Stream；集群内置 oaf-redis = `redis:7.2-alpine`，见 `manifests/platform.yaml`） |
| Docker | ≥ 24.0 (Docker 部署时需要) |
| LLM API | OpenAI 兼容接口 |

> **Redis 是 `session_event`（SSE 事件流）的 store of record**（2026-09-16 起，原 MySQL 表已停写）：
> 没有它对话仍可发起，但事件不落库 → 断线回放、跨副本订阅、history 的 reply 关联全部失效。
> 部署时**必须**配置 `AGENT_REDIS_URL`（见 §4.1.8）。

---

## 2. 快速启动 (本地开发)

### 2.1 构建

```bash
cd agent-framework
mvn clean package -DskipTests
```

### 2.2 准备配置目录

创建 `config/AGENTS.md`:

```yaml
---
name: "My Agent"
vendorKey: "myorg"
agentKey: "my-agent"
version: "1.0.0"
slug: "myorg/my-agent"
description: "A custom agent"
tools:
  - Read
  - Bash
---

# Agent Purpose
You are a helpful AI assistant.
```

### 2.3 启动

```bash
LLM_API_KEY=your_api_key \
LLM_MODEL_ID=your_model_id \
LLM_BASE_URL=https://your-api-endpoint/v1 \
AGENT_CONFIG_DIR=./config \
SERVER_PORT=8100 \
java -jar target/agent-framework-2.1.0.jar
```

> 事件存储默认连 `redis://127.0.0.1:6379`——本地先起 `redis-server`，或用 `AGENT_REDIS_URL`
> 指向其他实例；该默认值**只适合本地**，见 §4.1.8 的部署必做项。

### 2.4 验证

```bash
curl http://localhost:8100/health
curl http://localhost:8100/debug
```

---

## 3. Docker 部署

### 3.1 构建镜像

多阶段构建（Stage 1: Maven 构建 → Stage 2: JRE 21 运行，非 root 用户）：

```bash
docker build -t agent-framework:latest .
# 或通过 Makefile
make docker-build
```

### 3.2 启动容器

```bash
docker run -d --name agent-framework \
  -p 8100:8100 \
  -e LLM_API_KEY=your_api_key \
  -e LLM_MODEL_ID=your_model_id \
  -e LLM_BASE_URL=https://your-api-endpoint/v1 \
  -e AGENT_CONFIG_DIR=/config \
  -e AGENT_REDIS_URL=redis://<redis-host>:6379 \
  -e JAVA_OPTS="-Xmx2g" \
  -v ./config:/config \
  agent-framework:latest
```

> 说明:
> - 运行用户为非 root 的 `appuser`，`/config` 为挂载卷（内含 AGENTS.md/skills/mcp-configs）
> - `AGENT_REDIS_URL` 指向事件流存储 Redis（`session_event`），容器内默认值指向 localhost 必然失联，**务必显式传入**（见 §4.1.8）
> - `JAVA_OPTS` 可覆盖 JVM 参数（默认 `-XX:MaxRAMPercentage=75`）
> - 内置健康检查（`curl /health`，30s 间隔）
> - 链路追踪（OTel Java Agent，详见 `tracing-design.md`）：镜像内置 agent jar，设 `OTEL_EXPORTER_OTLP_ENDPOINT` 即自动启用；**切勿**设 `OTEL_TRACES_EXPORTER=none`（会连 Agent 导出一起禁掉）

### 3.3 查看日志

```bash
docker logs -f agent-framework
```

预期输出：
```
Loaded OAF: My Agent v1.0.0
DistributedStore initialized (agent_manager_test.agent_state + agent_fs)
Workspace initialized at: /config/.agentscope/workspace
HarnessAgent created: My Agent (model: your_model_id, filesystem: MySQL)
Tomcat started on port 8100
```

---

## 4. 配置参考

### 4.1 环境变量完整列表

> 完整带逐项中文注释的环境变量模板见 [`agent-framework/.env.example`](../.env.example)；完整 OAF 配置包示例（含 `AGENTS.md`、MCP `config.yaml`、`ActiveMCP.json`、`SKILL.md`）见 [`agent-framework/example/full-config-example/`](../example/full-config-example/)。

> 来源：`src/main/resources/application.yml` + `config/AgentManagerProperties.java` + `config/SandboxConfig.java` + `config/AgentRedisProperties.java` + `config/HistoryConfig.java` + `config/AgentProtocolConfig.java` + `config/AgentA2aJobProperties.java`。
> Spring 绑定键前缀：`agent.*`（见 `application.yml`）；`OTEL_*` 与 `server.port` 直接由 Spring Boot / OTel 读取。

#### 4.1.1 LLM

| 变量 | 类型 | 默认值 | 必填 | 说明 |
|------|------|--------|------|------|
| `LLM_API_KEY` | string | — | ✓ | LLM API 密钥（绑 `agent.llm.api-key`） |
| `LLM_MODEL_ID` | string | — | ✓ | 模型 ID（绑 `agent.llm.model-id`） |
| `LLM_BASE_URL` | string | — | ✓ | LLM API 端点，OpenAI 兼容（绑 `agent.llm.base-url`） |
| `LLM_PROVIDER` | string | `openai` | | 提供商标识（绑 `agent.llm.provider`） |
| `LLM_TEMPERATURE` | float | `0.3` | | 生成温度（绑 `agent.llm.temperature`） |
| `LLM_MAX_TOKENS` | int | `16384` | | 最大输出 token（绑 `agent.llm.max-tokens`） |
| `LLM_TIMEOUT` | int | `120` | | API 调用超时（秒，绑 `agent.llm.timeout`） |
| `LLM_ENABLE_THINKING` | bool | `false` | | 深度思考开关。`false` → 注入 `chat_template_kwargs.enable_thinking=false`（Qwen3 / vLLM），避免响应混入 `<think>` 内容（绑 `agent.llm.enable-thinking`） |
| `LLM_CONTEXT_LENGTH` | int | `0` | | 模型上下文窗口大小（tokens，≤0 不传给模型，绑 `agent.llm.context-length`） |
| `LLM_REASONING_EFFORT` | string | 空 | | 推理强度（如 `minimal`/`medium`/`high`；空 = 不传，2026-09-27 新增，绑 `agent.llm.reasoning-effort`） |
| `LLM_FREQUENCY_PENALTY` | float | 空 | | 频率惩罚（空 = 不传，2026-09-27 新增，绑 `agent.llm.frequency-penalty`） |
| `LLM_STRUCTURED_OUTPUT_MODE` | string | `without_tools` | | 原生结构化输出模式：`without_tools`（仅无工具时支持，默认）/ `always`（含工具调用也支持）/ `off`（不支持，合成工具回落），绑 `agent.llm.structured-output-mode`；非法非空值打 `WARN` 日志回落 `without_tools` |
| `LLM_FALLBACK_MODEL_ID` | string | — | | 部署级备用模型：引用 `model_config` 托管模型 id，主模型重试耗尽（429/5xx/超时/网络，由 `ExecutionConfig` 先耗尽）后自动切换；空 = 不启用 env 备用（DB 侧 `model_config.is_fallback` 仍可生效且优先于本变量）（绑 `agent.llm.fallback-model-id`）。主/备用/默认模型均由 `SessionModelMiddleware` 每次模型调用动态解析包裹（agent 构建期不再调用 SDK 原生 fallbackModel，避免双重包裹；默认模型即 DB `model_config.is_default`，未配置回落系统模型）——DB 侧改动下一次模型调用即生效，本环境变量为启动期注入、改动需重启进程（详见 [model-fallback-design.md](model-fallback-design.md)） |

#### 4.1.2 服务 / Spring

| 变量 | 类型 | 默认值 | 必填 | 说明 |
|------|------|--------|------|------|
| `SERVER_HOST` | string | `0.0.0.0` | | 监听地址（绑 `agent.server.host`） |
| `SERVER_PORT` | int | `8100` | | 服务端口（绑 `agent.server.port` 与 Spring `server.port`） |
| `AGENT_CONFIG_DIR` | path | `/config` | | OAF 配置目录，**只读**（绑 `agent.config-dir`） |
| `AGENT_WORKSPACE_DIR` | path | 回落 `AGENT_CONFIG_DIR` | | 可写工作区。**平台部署必须显式设 `/workspace`**，否则框架会尝试往只读的 `/config` 写生成文件（绑 `agent.workspace-dir`） |
| `LOG_PATH` | path | `${user.home}/logs/agent-framework` | | logback 文件日志目录（绑 `logging.config` 相关） |
| `APP_LOG_LEVEL` | string | `INFO` | | `io.agentmanager.framework` 包级日志级别 |
| `AGENT_PLUGINS_DIR` | path | `{AGENT_CONFIG_DIR}/plugins` | | 工具插件目录：启动期 `ToolPluginBootstrapper` 扫描 jar（SPI 注册 `ToolPlugin`），工具并入 `List<CustomTool>` 注入源（BFPP 直读环境变量，不经属性绑定；见 [tool-plugin-extension-plan.md](tool-plugin-extension-plan.md)） |
| `FILE_UPLOAD_MAX_MB` | int | `20` | | Spring multipart 单文件/请求上限（绑 `spring.servlet.multipart.max-file-size` / `max-request-size`） |

#### 4.1.3 数据库 / Checkpoint（MysqlDistributedStore）

| 变量 | 类型 | 默认值 | 必填 | 说明 |
|------|------|--------|------|------|
| `CHECKPOINT_JDBC_URL` | string | `jdbc:mysql://127.0.0.1:3307/agent_manager_test` | | MySQL JDBC URL（绑 `agent.checkpoint.jdbc-url`） |
| `CHECKPOINT_DB_NAME` | string | — | | agent_state 所在库名；**未设时自动从 JDBC URL 解析**，保证与 agent_fs 同库（绑 `agent.checkpoint.db-name`） |
| `CHECKPOINT_USERNAME` | string | `agent_manager` | | MySQL 用户名（绑 `agent.checkpoint.username`） |
| `CHECKPOINT_PASSWORD` | string | `Agent@Manager2026` | | MySQL 密码（绑 `agent.checkpoint.password`） |

K8s Pod 内连接容器外 MySQL 需使用 Docker 网关 IP `172.20.0.1` 代替 `127.0.0.1`。

#### 4.1.4 沙箱 / OpenSandbox（`SANDBOX_ENABLED=true` 启用）

| 变量 | 类型 | 默认值 | 必填 | 说明 |
|------|------|--------|------|------|
| `SANDBOX_ENABLED` | bool | `false` | | 沙箱模式开关（绑 `agent.sandbox.enabled`） |
| `SANDBOX_IMAGE` | string | `opensandbox/code-interpreter:v1.1.0` | | 沙箱镜像（绑 `agent.sandbox.image`） |
| `SANDBOX_TIMEOUT_MINUTES` | int | `30` | | 沙箱生命周期 TTL（分钟，随 turn 刷新：T1 创建起点 / T2 turn 收尾终刷 / T3 在途续期；resume 404 自动重建；绑 `agent.sandbox.timeout-minutes`） |
| `SANDBOX_REQUEST_TIMEOUT_SECONDS` | int | `30` | | OpenSandbox API 单次请求超时（秒，绑 `agent.sandbox.request-timeout-seconds`） |
| `SANDBOX_MEMORY_MB` | int | `1024` | | 沙箱内存限制 MiB（绑 `agent.sandbox.memory-mb`） |
| `SANDBOX_CPU_COUNT` | int | `1` | | 沙箱 CPU 限制（绑 `agent.sandbox.cpu-count`） |
| `SANDBOX_ENTRYPOINT` | string (csv) | `/opt/code-interpreter/code-interpreter.sh` | | 沙箱启动命令（逗号分隔，如 `python,main.py`；绑 `agent.sandbox.entrypoint`） |
| `SANDBOX_PROJECTION_ENABLED` | bool | `true` | | 关闭后每次 sandbox start 不再 hydrate 投影目录。**skills 依赖强的包不要关**（绑 `agent.sandbox.projection-enabled`） |
| `SANDBOX_GUARD_ENABLED` | bool | `true` | | Redis SET NX 串行化同 slot 沙箱获取，避免并发重复创建；Redis 不可用时 fail-open（绑 `agent.sandbox.guard-enabled`） |
| `SANDBOX_GUARD_LEASE_SECONDS` | int | `900` | | 沙箱获取串行化租约时长（秒）（绑 `agent.sandbox.guard-lease-seconds`） |
| `SANDBOX_SKILL_REVISION_GATE` | bool | `true` | | L4 物化 revision 门控（`agent.sandbox.skill-revision-gate-enabled`）；关闭=每 acquire 全量物化 |
| `SANDBOX_SYNC_SNAPSHOT_DIFF` | bool | `true` | | 沙箱回写快照差分（`agent.sandbox.sync-snapshot-diff-enabled`）；关闭=每次 call 全量读容器 skills/ |
| `SANDBOX_SYNC_SKIP_PACKAGE_BASELINE` | bool | `true` | | 沙箱同步跳过包基线文件回写（绑 `agent.sandbox.sync-skip-package-baseline-enabled`） |
| `SANDBOX_EXECD_GRACE_SHUTDOWN` | duration | `100ms` | | execd 命令 SSE 尾窗保持时间，注入容器 `EXECD_API_GRACE_SHUTDOWN`（默认 1s 拖慢每条命令 ~1s，配 100ms 提速 ~10x；绑 `agent.sandbox.execd-grace-shutdown`） |
| `SANDBOX_SESSION_AGENT_ISOLATION` | bool | `true` | | per-session agent 隔离（每会话独立 Agent 实例，消解同用户两会话的沙箱单槽互踩；绑 `agent.sandbox.session-agent-isolation`） |
| `SANDBOX_SESSION_AGENT_CACHE_MAX` | int | `500` | | 会话级 Agent 实例缓存上限（绑 `agent.sandbox.session-agent-cache-max`） |
| `SANDBOX_SESSION_AGENT_CACHE_TTL_MINUTES` | int | `30` | | 会话级 Agent 实例缓存空闲 TTL（分钟，绑 `agent.sandbox.session-agent-cache-ttl-minutes`） |
| `SKILLSYNC_BUNDLE_CACHE_DIR` | path | 空 | | 本地技能打包缓存目录（空 = 使用默认临时目录；绑 `agent.sandbox.skills-bundle-cache-dir`） |
| `SANDBOX_SKILLS_SHARED_STORE` | path | `/skills-store` | | 沙箱共享只读技能目录；设为 `off` 关闸强制走降级通道（绑 `agent.sandbox.skills-shared-store`） |
| `SANDBOX_SKILLS_FALLBACK_MODE` | enum | `push` | | 共享存储不可用时的技能同步降级模式：`push`（OpenSandbox 二进制流式推送）\| `off`（绑 `agent.sandbox.skills-fallback-mode`） |
| `SANDBOX_SKILLS_FALLBACK_STORE_DIR` | path | `/tmp/.skills-store` | | `push` 降级在沙箱内的目标根目录（绑 `agent.sandbox.skills-fallback-store-dir`） |
| `SANDBOX_SKILLS_FALLBACK_MAX_BYTES` | long | `67108864` | | `push` 降级单次技能包体积上限（字节，默认 64MiB；绑 `agent.sandbox.skills-fallback-max-bytes`） |
| `SANDBOX_SKILLS_FALLBACK_MAX_CONCURRENCY` | int | `4` | | `push` 降级单副本并发推送上限（绑 `agent.sandbox.skills-fallback-max-concurrency`） |
| `SANDBOX_SKILLS_FALLBACK_ACQUIRE_TIMEOUT_MS` | long | `5000` | | `push` 降级并发信号量等待超时（毫秒；绑 `agent.sandbox.skills-fallback-acquire-timeout-ms`） |
| `SANDBOX_SKILLS_FALLBACK_ON_VERSION_MISMATCH` | bool | `true` | | 共享存储存在但版本不匹配时是否触发 `push` 降级（绑 `agent.sandbox.skills-fallback-on-version-mismatch`） |
| `SANDBOX_LIFECYCLE_ENABLED` | bool | `true` | | 沙箱生命周期总开关（配额/绑定/续期三件套，依赖 `SANDBOX_GUARD_ENABLED=true`；绑 `agent.sandbox.lifecycle.enabled`） |
| `SANDBOX_POOL_REF` | string | 空 | | OpenSandbox 服务端暖池名；空 = 不用池，非空时 create 由池模板定义资源上限（绑 `agent.sandbox.lifecycle.pool-ref`） |
| `SANDBOX_USER_QUOTA` | int | `5` | | 单用户沙箱配额（0 = 不限；满且全忙返回 409 / `user_quota_exhausted`；绑 `agent.sandbox.lifecycle.user-quota`） |
| `SANDBOX_RENEW_INTERVAL_SECONDS` | int | `60` | | T3 在途续期扫描间隔（秒，须 `< TTL*60/2`；绑 `agent.sandbox.lifecycle.renew-interval-seconds`） |
| `SANDBOX_CONFIRM_HOLD_MINUTES` | int | `20` | | T4 HITL 挂起保留窗（分钟，期间持续续期不被 LRU 驱逐；绑 `agent.sandbox.lifecycle.confirm-hold-minutes`） |
| `SANDBOX_CREATE_MAX_ATTEMPTS` | int | `2` | | 沙箱创建瞬时失败最大重试次数（绑 `agent.sandbox.lifecycle.create-max-attempts`） |
| `SANDBOX_CREATE_RETRY_BACKOFF_MS` | long | `1000` | | 沙箱创建重试退避毫秒（绑 `agent.sandbox.lifecycle.create-retry-backoff-ms`） |
| `SANDBOX_LIFECYCLE_E2E_HOOKS` | bool | `false` | | `/debug/sandbox-cleanup` E2E 写钩子开关（生产务必保持 `false`；绑 `agent.sandbox.lifecycle.e2e-hooks`） |
| `AGENT_SERVICE_K8S_NAME` | string | 空 | | （直读 env）服务 K8s 名（注入沙箱 `metadata.service`；空则回退读取 `HOST_NAME`） |
| `OPENSANDBOX_SERVER_URL` | string | `192.168.31.155:8090` | | OpenSandbox Server 地址（绑 `agent.sandbox.opensandbox.server-url`） |
| `OPENSANDBOX_API_KEY` | string | — | ✓(沙箱模式) | OpenSandbox API 密钥（绑 `agent.sandbox.opensandbox.api-key`） |
| `SANDBOX_EXEC_TRANSLATE` | bool | `true` | | （直读 env）命令执行翻译层开关，优化路径与探测命令 |
| `SANDBOX_EXEC_TRACE` | bool | `true` | | （直读 env）输出沙箱命令执行详细追踪日志（设为 `false` 关闭） |
| `SANDBOX_EXEC_DATAPLANE_FAIL_LIMIT` | int | `3` | | （直读 env）数据面连续失败熔断/重建阈值 |
| `SANDBOX_PROBE_EXECD_PING` | bool | `true` | | （直读 env）复用沙箱前通过 execd ping 探活 |
| `SANDBOX_RUNTIME_READ_THROUGH` | bool | `false` | | （直读 env）记忆混合读穿开关（灰度须全副本同步切换） |
| `SANDBOX_SKILL_CACHE_STOP_BACKFILL` | bool | `true` | | （直读 env）turn 收尾 `.skills-cache` 补投开关 |

#### 4.1.5 文件上传下载 / 存储后端

> 详见 [file-upload-download-plan.md](file-upload-download-plan.md)；键名在 `application.yml` 中**平铺**于 `agent.file.*`（不可嵌套到 `storage:` 子层，否则 binder 回退默认值导致 S3 启动失败）。

| 变量 | 类型 | 默认值 | 必填 | 说明 |
|------|------|--------|------|------|
| `FILE_UPLOAD_ENABLED` | bool | `true` | | 上传开关（绑 `agent.file.upload-enabled`） |
| `FILE_UPLOAD_MAX_MB` | int | `20` | | 单文件大小上限（绑 `agent.file.upload-max-mb`） |
| `FILE_UPLOAD_MAX_PENDING` | int | `20` | | 用户维度待注入文件数软上限（绑 `agent.file.upload-max-pending`） |
| `FILE_UPLOAD_ALLOWED_MIME` | string (csv) | `image/*,text/plain,text/markdown,text/csv,text/html,multipart/related,application/x-mimearchive,application/pdf,application/vnd.openxmlformats-officedocument.*,application/vnd.ms-*,application/msword,application/zip,application/x-zip-compressed` | | MIME 白名单（逗号分隔；支持 `*` 通配，如 `image/*`、`application/vnd.openxmlformats-officedocument.*`；`application/msword` 放行旧版 `.doc`；`text/html`/`multipart/related`/`application/x-mimearchive` 放行网页归档 .html/.mht/.mhtml（2026-10-22，下载默认 attachment；`?inline=1` 对 `text/*` 会强制 inline，浏览器打开即以本域 origin 执行——对不受信 HTML 谨慎使用）；zip 供 📎 上传 OAF 配置包；绑 `agent.file.upload-allowed-mime`） |
| `FILE_IMAGE_MAX_MB` | int | `5` | | 图片大小上限（绑 `agent.file.image-max-mb`） |
| `FILE_IMAGE_INLINE_TOTAL_MB` | int | `15` | | 单次请求图片内联总大小上限（绑 `agent.file.image-inline-total-mb`） |
| `FILE_PRESENT_MAX_MB` | int | `50` | | `present_file` 工具产物大小上限（绑 `agent.file.present-max-mb`） |
| `FILE_DOWNLOAD_ENABLED` | bool | `true` | | 下载/预览开关（绑 `agent.file.download-enabled`） |
| `FILE_RETENTION_DAYS` | int | `7` | | 文件保留天数（过期由 `SessionCleanupService` 清理；绑 `agent.file.retention-days`） |
| `FILE_STORAGE_TYPE` | enum | `local` | | 存储后端：`local` / `s3`（绑 `agent.file.storage-type`） |
| `FILE_STORAGE_LOCAL_DIR` | path | `/data/files` | | local 后端存储目录（绑 `agent.file.storage-local-dir`） |
| `FILE_STORAGE_S3_ENDPOINT` | string | — | ✓(s3) | S3 兼容 endpoint（如七牛云；绑 `agent.file.storage-s3-endpoint`） |
| `FILE_STORAGE_S3_ACCESS_KEY` | string | — | ✓(s3) | S3 AccessKey（绑 `agent.file.storage-s3-access-key`） |
| `FILE_STORAGE_S3_SECRET_KEY` | string | — | ✓(s3) | S3 SecretKey（绑 `agent.file.storage-s3-secret-key`） |
| `FILE_STORAGE_S3_BUCKET` | string | `agent-files` | | S3 Bucket（绑 `agent.file.storage-s3-bucket`） |
| `FILE_STORAGE_S3_PREFIX` | string | 空 | | S3 文件对象路径前缀（绑 `agent.file.storage-s3-prefix`，平台默认注入 `oaf-files/{k8sName}`；与 `SKILL_STORAGE_S3_PREFIX` 同桶时启动期校验不得重叠或嵌套） |
| `FILE_STORAGE_S3_REGION` | string | 空 | | S3 Region（绑 `agent.file.storage-s3-region`；AK 无 `s3:GetBucketLocation` 权限时显式配置如 `us-east-1` 跳过探测，技能侧 `SKILL_STORAGE_S3_REGION` 缺省复用本项） |
| `FILE_SPOOL_DIR` | path | 空 | | 文件传输临时中转目录（空则回落 `{workspaceBase}/tmp/file-transfer`；绑 `agent.file.spool-dir`） |
| `FILE_EXTERNAL_URL_PREFIXES` | string (csv) | 空（**禁用**） | | `present_url` 外部交付的 URL 前缀白名单，**防 SSRF**。留空即禁用外部交付；发布助手在集群内需设 `http://oaf-platform-backend.agent-platform.svc.cluster.local:8080`（Helm 部署的后端 Service 名）。非白名单 URL 返回 403 |

#### 4.1.6 会话清理（`AGENT_CLEANUP_*`，见 [api.md](api.md) §清理配置）

> 由 `SessionCleanupService` 定时清理过期数据；键为 `agent.cleanup.*`（默认值见 `application.yml` / `AgentManagerProperties`）。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_CLEANUP_CONFIRM_TTL_MINUTES` | int | `30` | `confirm_context` 有效时长（分钟，读时懒判断 + 定时清理） |
| `AGENT_CLEANUP_TURN_LEASE_TTL_SECONDS` | int | `60` | `turn_lease` 租约 TTL（秒） |
| `AGENT_CLEANUP_TURN_LEASE_RENEW_SECONDS` | int | `20` | turn 续租间隔（秒） |
| `AGENT_CLEANUP_AUDIT_RETENTION_DAYS` | int | `30` | `tool_audit_log` 保留天数 |
| `AGENT_CLEANUP_SESSION_RETENTION_DAYS` | int | `30` | `agent_state` / `agent_fs` 保留天数（2026-12-07 起默认 30，原 7） |
| `AGENT_CLEANUP_SKILL_CACHE_GC_ENABLED` | bool | `true` | 本地技能同步缓存定时 GC 开关 |
| `AGENT_CLEANUP_SKILL_CACHE_RETENTION_DAYS` | int | `2` | 技能缓存文件保留天数 |
| `AGENT_CLEANUP_SKILL_CACHE_MAX_TOTAL_MB` | int | `5120` | 技能缓存目录总容量上限（MiB） |
| `AGENT_CLEANUP_SANDBOX_BINDING_RETENTION_DAYS` | int | `7` | 过期 `sandbox_binding` 绑定行保留天数 |

#### 4.1.7 链路追踪（OTel，详见 [tracing-design.md](tracing-design.md)）

> 镜像内置 `opentelemetry-javaagent.jar`（`make otel-agent` 预下载到 `docker/otel/`）。Dockerfile ENTRYPOINT 检测到 `OTEL_EXPORTER_OTLP_ENDPOINT` 即自动注入 `-javaagent`，否则零开销。**切勿**设置 `OTEL_TRACES_EXPORTER`（会连 Agent 导出一起禁掉）。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `OTEL_EXPORTER_OTLP_ENDPOINT` | string | `http://localhost:4318` | **设置即启用** OTel Java Agent；Agent + 自研 OtelConfig 双链路 |
| `OTEL_EXPORTER_OTLP_HEADERS` | string | — | OTLP Header（如 `Authorization=...`） |
| `OTEL_TRACES_SAMPLER` | string | `always_on` | OTel 采样器（设即启用） |
| `OTEL_METRICS_EXPORTER` | string | `none` | 镜像默认 `none`（统一关闭避免对 collector 的 404 噪音） |
| `OTEL_LOGS_EXPORTER` | string | `none` | 镜像默认 `none` |
| `OTEL_SERVICE_NAME` | string | `agent-framework` | 链路服务名 |
| `OTEL_TRACES_EXPORTER` | string | `none` | **保持 unset**；设为 `none` 会关闭 Agent 的 trace 导出 |

#### 4.1.8 事件流存储 / Redis（`agent.redis.*`，绑 `AgentRedisProperties`）

> `session_event` 自 2026-09-16 起存 **Redis Streams**（数据模型见
> [api-frontend-sse.md](api-frontend-sse.md) §14；实现为 `service/RedisEventLog.java`）。
> 配置段 `agent.redis` 已随 `application.yml` 入库，键与 `AgentRedisProperties` 字段一一对应。

| 变量 | 类型 | 默认值 | 必填 | 说明 |
|------|------|--------|------|------|
| `AGENT_REDIS_URL` | string | `redis://127.0.0.1:6379` | ✓(集群) | Redis 连接地址（绑 `agent.redis.url`）。**集群部署必做**：覆盖为 `redis://oaf-redis.agent-platform.svc.cluster.local:6379`（`manifests/platform.yaml` 已注入）——不覆盖时 Pod 静默连自己的 localhost，事件不落地、回放全挂 |
| `AGENT_REDIS_COMMAND_TIMEOUT_MS` | int | `2000` | | 单条命令超时毫秒（绑 `agent.redis.command-timeout-ms`）。Lettuce 默认**关闭**命令超时，不设则一条命令可无限期占住 Tomcat 线程 |
| `AGENT_REDIS_CONNECT_TIMEOUT_MS` | int | `2000` | | 建连超时毫秒（绑 `agent.redis.connect-timeout-ms`） |
| `AGENT_REDIS_MAX_LEN_PER_STREAM` | int | `250000` | | 单 session 事件条数上限（绑 `agent.redis.max-len-per-stream`；`XADD … MAXLEN ~`，内存兜底而非可选优化） |
| `AGENT_REDIS_MODE` | enum | `standalone` | | 连接模式：`standalone` \| `cluster`（不含 sentinel；绑 `agent.redis.mode`，见 [redis-cluster-prefix-design.md](redis-cluster-prefix-design.md)） |
| `AGENT_REDIS_CLUSTER_NODES` | string (csv) | 空 | | cluster 模式种子节点（逗号分隔）；空 = 回落 `AGENT_REDIS_URL` 作单种子，拓扑自动发现（绑 `agent.redis.cluster-nodes`） |
| `AGENT_REDIS_PREFIX` | string | 空 | | key 统一前缀（多 Agent 共用 oaf-redis 的隔离切分）；空 = 不加前缀。改前缀后旧 key 不可见（靠 TTL 消亡），不能含 `{ }`（hash tag 语法）（绑 `agent.redis.prefix`） |

部署注意事项：

- **服务端要求**：开启 AOF（`appendonly yes`）；`maxmemory-policy` 不得为 `allkeys-*`
  （如用 `noeviction`）。首次使用时自检这两项，不合规只打 ERROR 日志**不阻断启动**——
  别被「服务起来了」骗过去，日志里没有「持久性自检通过」就要查配置。
- 连接为**惰性建立**（首次使用时才建连并自检），启动日志不会出现 Redis 相关行。
- 事件留存 = TTL（每次写入续期 7 天，即「最后一次写入后 7 天」）与条数上限二者取小；
  每日定时清理（`SessionCleanupService`）**不再涉及** session_event，删除会话走
  `DELETE /threads/{sid}` 对两把 key（`sess:{sid}:events` / `sess:{sid}:replies`）的一次 `DEL`。


#### 4.1.9 Harness 运行时（`agent.harness.*`）

> **2026-09-26 补录**：本节此前整体缺失。ReAct 轮数、HTTP 超时、记忆与压缩、连接池均在此段。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_REACT_MAX_ITERS` | int | `20` | ReAct 最大迭代轮数（SDK 默认 10）。长流程 Agent 需放宽 |
| `AGENT_HTTP_CONNECT_TIMEOUT_SECONDS` | int | `30` | LLM HTTP 建连超时（秒） |
| `AGENT_HTTP_READ_TIMEOUT_SECONDS` | int | `180` | LLM HTTP 读超时（秒） |
| `AGENT_HTTP_WRITE_TIMEOUT_SECONDS` | int | `30` | LLM HTTP 写超时（秒） |
| `AGENT_MEMORY_ENABLED` | bool | `true` | **记忆总开关**。`false` = 完全关闭：不注册 `memory_*` 工具、不执行 flush / 整合、沙箱不注入 / 回写记忆文件，且压缩前刷写（`flushBeforeCompact`）一并失效 |
| `AGENT_MEMORY_FLUSH_THROTTLE_MINUTES` | int | `10` | 记忆 flush 节流（分钟） |
| `AGENT_MEMORY_CONSOLIDATION_MAX_TOKENS` | int | `8000` | 记忆整合单次处理上限（tokens） |
| `AGENT_MEMORY_CONSOLIDATION_MIN_GAP_MINUTES` | int | `60` | 两次整合最小间隔（分钟） |
| `AGENT_COMPACTION_TRIGGER_MESSAGES` | int | `30` | ⚠️ 2026-12-04 自适应压缩改造后不再被消费（两条压缩路径均硬编码 `triggerMessages=0`，消息数触发永久关闭），保留仅为兼容存量 env |
| `AGENT_COMPACTION_TRIGGER_TOKENS` | int | `80000` | ⚠️ 不再被消费。实际压缩触发由 AdaptiveCompactionMiddleware 按轮动态推导：`T3 = min(⌊0.72·U⌋, softCap)`，`U = max(W − 输出/思考预留 − System+Tools 开销, 6000)`，W=会话模型窗口（未配兜底 128,000）；可调上限经 `AGENT_COMPACTION_SOFT_CAP_TOKENS`（默认 240000） |
| `AGENT_COMPACTION_RESERVED_TOKENS` | int | `20000` | ⚠️ 不再被消费（仅传入永不触发的 SDK 内置 emergencyCompact 兜底配置）；自适应路径的输出预留由 computePlan 按 maxTokens/窗口比例推导 |
| `AGENT_COMPACTION_KEEP_MESSAGES` | int | `10` | ⚠️ 不再被消费；自适应压缩保留条数硬编码 10，且保留尾实际按 keepTokens（≈15%×T3 经 CJK 换算缩放）截断（机制详见 [adaptive-compaction-optimization.md](../../docs/implementation/adaptive-compaction-optimization.md) §3） |
| `AGENT_COMPACTION_FLUSH_BEFORE_COMPACT` | bool | `true` | 压缩前先刷写记忆（记忆关闭时失效） |
| `AGENT_COMPACTION_OFFLOAD_BEFORE_COMPACT` | bool | `true` | 压缩前先落盘会话 |
| `AGENT_COMPACTION_SOFT_CAP_TOKENS` | int | `240000` | 自适应压缩可调上限 T3 硬顶（见上 `AGENT_COMPACTION_TRIGGER_TOKENS` 说明） |
| `AGENT_COMPACTION_MODEL_ID` | string | 空 | 压缩专用模型（空 = 复用会话模型） |
| `AGENT_COMPACTION_SUMMARY_PROMPT` | string | 空 | 压缩总结提示词覆盖（空 = 内置默认） |
| `AGENT_TOOL_EVICTION_ENABLED` | bool | `true` | 工具列表字符预算裁剪总开关 |
| `AGENT_TOOL_EVICTION_MAX_CHARS` | int | `80000` | 工具列表注入字符预算上限 |
| `AGENT_TOOL_EVICTION_PREVIEW_CHARS` | int | `2000` | 被裁剪工具的说明预览字符数 |
| `AGENT_PLAN_MODE_ENABLED` | bool | `true` | Plan 模式工具启用 |
| `AGENT_SKILL_MANAGE_ENABLED` | bool | `true` | 技能管理工具启用（绑 `agent.harness.skill-manage-enabled`） |
| `AGENT_WEB_SEARCH_ENABLED` | bool | `false` | Web 搜索工具启用（绑 `agent.harness.web-search-enabled`） |
| `AGENT_DB_POOL_MAX_SIZE` | int | `10` | HikariCP 最大连接数 |
| `AGENT_DB_POOL_MIN_IDLE` | int | `2` | HikariCP 最小空闲连接 |
| `AGENT_DB_POOL_CONNECTION_TIMEOUT_MS` | int | `30000` | 取连接超时（毫秒） |
| `AGENT_DB_POOL_IDLE_TIMEOUT_MS` | int | `600000` | 连接空闲回收（毫秒） |
| `AGENT_DB_POOL_MAX_LIFETIME_MS` | int | `1800000` | 连接最大存活（毫秒） |

#### 4.1.10 SSE 可靠传输（`agent.sse.*`）

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_SSE_HEARTBEAT_SECONDS` | int | `20` | 心跳间隔（秒）。防 Nginx / CDN 的 60s 读超时断连 |
| `AGENT_SSE_SINKS_EVICTION_MINUTES` | int | `5` | 无订阅者的 sink 清理阈值（分钟） |
| `AGENT_SSE_SINKS_BUFFER_SIZE` | int | `256` | 每 sink 缓冲条数 |
| `AGENT_SSE_TAIL_POLL_MS` | int | `300` | 观察者路径轮询间隔（毫秒）。⚠️ `application.yml` **无该占位符**，靠 `@ConfigurationProperties` 松弛绑定 |

#### 4.1.11 History 与诊断（`agent.history.*`）

> 2026-09-27 起 `application.yml` 已有 `agent.history` 段（`archive-enabled` 落 yml）；
> `toolOutputMaxChars` 仍靠 `@DefaultValue` 兜底（绑 `HistoryConfig`）。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_HISTORY_TOOL_OUTPUT_MAX_CHARS` | int | `8000` | history 工具输出截断上限；`<=0` 关闭截断。敏感值另行遮掩 |
| `AGENT_HISTORY_ARCHIVE_ENABLED` | bool | `true` | 会话消息轨归档开关（session_message write-through，压缩后历史可查）。`false` = 不写归档表，history 回退仅读 agent_state |

#### 4.1.12 Agent Protocol 远程子 agent（`agent.agent-protocol.*`，默认关闭）

> 2026-09-29 新增（travel-fulfillment agent-protocol 设计，887cc00）。`AGENT_PROTOCOL_ENABLED=false`
> 时不注册 `/tasks*` 端点、不装配认证 filter，存量服务零影响；`true` 时 `AGENT_PROTOCOL_AUTH_TOKEN`
> 必填（缺失启动即失败）。`AGENTS.md` 的 `agents[].endpoint` 声明远程成员。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_PROTOCOL_ENABLED` | bool | `false` | 总开关（绑 `agent.agent-protocol.enabled` 与 SDK 键 `agentscope.agent-protocol.enabled`，两键必须一致） |
| `AGENT_PROTOCOL_AUTH_TOKEN` | string | — | `/tasks*` 服务间认证 token（enabled=true 时必填，fail-fast） |
| `AGENT_PROTOCOL_TASK_STORE` | path | 空 | 本地 FS TaskStore 路径（ProtocolTaskRepository 落 agent_fs 时不使用，仅退化路径兜底；禁止指向只读的 `/config`） |
| `AGENT_PROTOCOL_TASK_RETENTION_DAYS` | int | `7` | 协议任务记录保留天数 |
| `AGENT_PROTOCOL_EVENT_BUS` | enum | `redis` | 协议事件总线：`redis`（Redis Streams，跨副本可见可重放）\| `memory`（SDK 内置）；redis 缺失或运行期异常自动 fail-soft 降级 memory |
| `AGENT_PROTOCOL_HITL_ENABLED` | bool | `true` | SDK 侧 HITL/resume 开关（绑 `agentscope.agent-protocol.hitl-enabled`）——关闭即协议端确认链路断裂 |
| `AGENT_PROTOCOL_STREAMING_ENABLED` | bool | `true` | SDK 侧 `/events` SSE 开关（绑 `agentscope.agent-protocol.streaming-enabled`） |
| `AGENT_REMOTE_CONFIRM_TTL_HOURS` | int | `24` | lead 侧 RemoteConfirmBridge 远程确认行 TTL |
| `AGENT_REMOTE_POLL_SECONDS` | int | `5` | RemoteConfirmBridge 快照轮询间隔（秒） |
| `AGENT_REMOTE_HEADERS_JSON` | string (JSON) | 空 | lead→member 请求注入 header（JSON 对象、值须为字符串；解析失败 warn 跳过） |
| `AGENT_REMOTE_SPAWN_SYNC_WAIT` | bool | `true` | 远程 spawn 强制同步等待（SDK force_sync，结果确定性回流；仅影响纯 spawn 轮次） |
| `AGENT_REMOTE_SPAWN_SYNC_WAIT_SECONDS` | int | `120` | 远程 spawn 同步等待上限（秒） |

#### 4.1.13 A2A 幂等 Job（`agent.a2a-job.*`，默认关闭）

> 2026-09-30 新增（Issue #69 路线 A，member 侧 `/a2a/jobs` 外部互操作面）。enabled=false
> 不注册端点与认证 filter；true 时 token 必填 + Redis 启动自检（硬依赖）。
> 与 `/tasks` 协议 token 分属两个信任域，不复用 `AGENT_PROTOCOL_AUTH_TOKEN`。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_A2A_JOB_ENABLED` | bool | `false` | 总开关（绑 `agent.a2a-job.enabled`） |
| `AGENT_A2A_JOB_TOKEN` | string | — | 入口认证 token（请求头 `Agent-A2A-Job-Token`；enabled=true 时必填，fail-fast） |
| `AGENT_A2A_JOB_SEND_TIMEOUT_SECONDS` | int | `300` | loopback `message/send`（blocking）发送超时（秒） |
| `AGENT_A2A_JOB_RETENTION_HOURS` | int | `24` | 完成态映射保留小时（幂等窗口） |
| `AGENT_A2A_JOB_MAX_CONCURRENT` | int | `32` | 并发准入上限（每 Job 占 2 个 Tomcat 线程，防自环死锁） |

#### 4.1.14 AG-UI 协议输出面（`agent.agui.*`，默认开启）

> 2026-10-24 新增（[agui-native-parity-design.md](agui-native-parity-design.md)）。默认开启
> （显式 `AGENT_AGUI_ENABLED=false` 关闭，端点不注册返回 404）；暴露 `POST /agui/runs` +
> `GET /agui/threads/{id}/events`，事件按会话协议单编码落 Redis，断联续传/HITL/turn 仲裁全复用；
> Flyway V29 `session_user.protocol` 会话级锁定（`native`/`agui`），跨协议调用返回 409
> `protocol_mismatch`。事件词表权威见 [api-frontend-sse.md](api-frontend-sse.md) §15。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_AGUI_ENABLED` | bool | `true` | 总开关（绑 `agent.agui.enabled`；`@ConditionalOnProperty` matchIfMissing=true） |
| `AGENT_AGUI_EMIT_TOKEN_USAGE` | bool | `true` | RUN_FINISHED 携带 token 用量（绑 `agent.agui.emit-token-usage`） |
| `AGENT_AGUI_EMIT_TOOL_CALL_ARGS` | bool | `true` | TOOL_CALL 帧携带参数增量（绑 `agent.agui.emit-tool-call-args`） |
| `AGENT_AGUI_ENABLE_REASONING` | bool | `true` | THINKING 增量下发（绑 `agent.agui.enable-reasoning`） |
| `AGENT_AGUI_EMIT_SUBAGENT_EVENTS_AS_NATIVE` | bool | `false` | 子 agent 事件按 native 词表透出（绑 `agent.agui.emit-subagent-events-as-native`） |
| `AGENT_DEBUG_AGUI_ENABLED` | bool | `false` | `/debug-agui` 调试页独立装配开关（绑 `agent.debug.agui-enabled`，DebugAguiController 独立条件注解；与 `agent.agui.enabled` 解耦，false 时 `/debug-agui/*` 路由不装配） |

#### 4.1.15 单轮停止（`agent.turn-stop.*`）

> 2026-10-27 新增（[turn-stop-design.md](turn-stop-design.md)）：`POST /threads/{sid}/stop` 的跨副本协作式中断。停止请求写共享存储 `turn_stop` 表（V13），属主副本全局轮询消费后调 SDK 按会话 interrupt，以 `cancelled` 终态帧收口。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_TURN_STOP_ENABLED` | bool | `true` | 总开关；`false` 时端点返回 503、属主不轮询，行为回退「只能断流」（绑 `agent.turn-stop.enabled`） |
| `AGENT_TURN_STOP_POLL_MS` | int | `1000` | 属主副本对 `turn_stop` 表的全局轮询周期（毫秒；所有活跃 turn 共用一次查询，成本与并发 turn 数无关，下限 100；绑 `agent.turn-stop.poll-interval-ms`） |
| `AGENT_TURN_STOP_GRACE_MS` | int | `15000` | 协作式停止告警阈值：超时仍无终态打 WARN（通常是阻塞中的工具调用，SDK 检查点在工具返回后）（绑 `agent.turn-stop.grace-ms`） |

#### 4.1.16 外部记忆 / OpenViking（`agent.memory.*` / `agent.viking.*`）

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_MEMORY_PROVIDER` | enum | `local` | 记忆提供方：`local`（默认 MySQL/文件）\| `openviking`（OpenViking 语义记忆） |
| `OPENVIKING_URL` | string | 空 | OpenViking 服务地址 |
| `OPENVIKING_ACCOUNT` | string | 空 | OpenViking 租户/账号标识 |
| `OVK_ADMIN_KEY` | string | 空 | OpenViking 管理员 API 密钥（敏感键，建议走 Secret） |
| `OVK_USER_SEED` | string | 空 | 派生 OpenViking 用户标识的盐值种子 |
| `OVK_SESSION_COMMIT` | bool | `false` | 异步将对话会话归档提交至 OpenViking（与 `AGENT_MEMORY_ENABLED` 双开关门控） |
| `OVK_MCP_SHARED_CONTEXT` | bool | `false` | 装配合成 `openviking` MCP 工具以访问共享知识上下文 |
| `OVK_SEARCH_TIMEOUT_MS` | int | `2000` | OpenViking 检索请求超时（毫秒） |
| `OVK_INJECT_CACHE_TTL_SECONDS` | int | `300` | OpenViking 检索上下文注入缓存 TTL（秒） |

#### 4.1.17 浏览器人工接管（`agent.browser.*`，默认关闭）

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_BROWSER_ENABLED` | bool | `false` | 浏览器人工接管总开关；`false` 时零装配、接管端点 404 |
| `AGENT_BROWSER_TAKEOVER_TTL_MINUTES` | int | `60` | 人工接管控制权锁 TTL（分钟，Redis key `brw:ctrl:{sid}`） |
| `AGENT_BROWSER_VIEW_PORT` | int | `6080` | 沙箱内实时画面端口（websockify） |
| `AGENT_BROWSER_VIEW_PATH` | string | `/websockify` | 沙箱内 VNC WebSocket 上游路径 |
| `AGENT_BROWSER_VNC_TICKET_TTL_SECONDS` | int | `60` | 一次性 VNC WS ticket 有效期（秒，消费即销毁） |
| `AGENT_BROWSER_ALLOWED_ORIGIN_PATTERNS` | string (csv) | 空 | VNC WS 握手 Origin 白名单（逗号分隔）；空 = 同源放行，禁止无主机约束通配符（如 `*`） |
| `AGENT_BROWSER_TRUSTED_PROXY_CIDRS` | string (csv) | 空 | 可信代理网段；仅 TCP 对端命中时 `X-Forwarded-Proto/Host/Port` 才参与 VNC WS 同源判定（#879），为空按原始请求比对；不替代白名单 |

#### 4.1.18 会话上下文、MCP 探活与 Actuator 管理端口

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_SESSION_CONTEXT_MAX_TOTAL_CHARS` | int | `30000` | 单会话 `POST /threads/{sid}/context` 注入参考资料合计字符上限（超限 413） |
| `AGENT_MCP_HEALTH_INTERVAL_SECONDS` | int | `30` | MCP 连接看门狗探活周期（秒，≤0 关闭） |
| `AGENT_MCP_HEALTH_TIMEOUT_SECONDS` | int | `5` | 单次 MCP `listTools` 探活超时（秒） |
| `MANAGEMENT_SERVER_PORT` | int | `9091` | Spring Boot Actuator 独立管理端口（暴露 `health,metrics,prometheus`） |

#### 4.1.19 模型可靠性守卫（`agent.guard.*`，见 [model-reliability-guard-design.md](model-reliability-guard-design.md) / [jev-missing-tool-guard-261211.md](../../docs/design/jev-missing-tool-guard-261211.md)）

循环守卫（loop，15 键，`GuardConfig.LoopGuardConfig`）：检测模型输出/工具循环并按模式干预。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_GUARD_LOOP_ENABLED` | bool | `true` | 循环守卫总开关 |
| `AGENT_GUARD_LOOP_MODE` | enum | `enforce` | `enforce`（拦截干预）/ `shadow`（仅观测） |
| `AGENT_GUARD_LOOP_WINDOW_CHARS` | int | `2048` | 重复检测滑动窗口字符数 |
| `AGENT_GUARD_LOOP_CHECK_INTERVAL_CHARS` | int | `24` | 检测间隔字符数 |
| `AGENT_GUARD_LOOP_MIN_WINDOW_CHARS` | int | `128` | 窗口最小值（下限钳制） |
| `AGENT_GUARD_LOOP_MIN_SUBSTRING_LEN` | int | `16` | 子串重复检测最小长度 |
| `AGENT_GUARD_LOOP_MAX_SUBSTRING_LEN` | int | `128` | 子串重复检测最大长度 |
| `AGENT_GUARD_LOOP_SUBSTRING_REPEAT_THRESHOLD` | int | `3` | 子串重复触发阈值 |
| `AGENT_GUARD_LOOP_SENTENCE_REPEAT_THRESHOLD` | int | `5` | 句子重复触发阈值 |
| `AGENT_GUARD_LOOP_MAX_REPETITION_RETRIES` | int | `1` | 重复干预后允许的重试次数 |
| `AGENT_GUARD_LOOP_TOOL_SAME_ARGS_CONSECUTIVE_LIMIT` | int | `3` | 同参数工具连续调用上限 |
| `AGENT_GUARD_LOOP_TOOL_SAME_ARGS_TOTAL_LIMIT` | int | `4` | 同参数工具累计调用上限 |
| `AGENT_GUARD_LOOP_TOOL_CONSECUTIVE_ERROR_LIMIT` | int | `3` | 工具连续报错上限 |
| `AGENT_GUARD_LOOP_MAX_TOOL_LOOP_INTERVENTIONS` | int | `2` | 单 turn 工具循环干预次数上限 |
| `AGENT_GUARD_LOOP_EXEMPT_TOOLS` | string (csv) | `browser_snapshot,*_status,get_*_status` | 豁免工具通配名单 |

漏调工具守卫（missing-tool，14 键，`GuardConfig.MissingToolGuardConfig`）：模型应调未调工具时经外部判定模型评审。

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_GUARD_MISSING_TOOL_ENABLED` | bool | `false` | 漏调工具守卫总开关 |
| `AGENT_GUARD_MISSING_TOOL_MODE` | enum | `shadow` | `shadow`（仅记录）/ `enforce`（nudge 干预） |
| `AGENT_GUARD_MISSING_TOOL_ENDPOINT` | url | `https://api.siliconflow.cn/v1/systemone` | 判定模型 API 端点 |
| `AGENT_GUARD_MISSING_TOOL_API_KEY` | string | 空 | 判定模型 API Key |
| `AGENT_GUARD_MISSING_TOOL_MODEL_ID` | string | `Kev-4b` | 判定模型 ID |
| `AGENT_GUARD_MISSING_TOOL_TIMEOUT_MS` | int | `5000` | 判定请求超时（毫秒） |
| `AGENT_GUARD_MISSING_TOOL_MIN_CONFIDENCE` | double | `0.75` | 判定成立的最小置信度 |
| `AGENT_GUARD_MISSING_TOOL_CLARIFY_SUPPRESS_THRESHOLD` | double | `0.65` | 低置信度抑制澄清的阈值 |
| `AGENT_GUARD_MISSING_TOOL_CHOICE_MIN_CONFIDENCE` | double | `0.30` | 建议选项最低置信度 |
| `AGENT_GUARD_MISSING_TOOL_MAX_NUDGES` | int | `2` | 单 turn 最大 nudge 次数 |
| `AGENT_GUARD_MISSING_TOOL_JUDGE_ALL` | bool | `false` | 全量评审（false = 仅评审疑似漏调轮） |
| `AGENT_GUARD_MISSING_TOOL_SHORT_REPLY_MAX_CHARS` | int | `400` | 短回复判定上限字符 |
| `AGENT_GUARD_MISSING_TOOL_MAX_CONCURRENT_JUDGES` | int | `16` | 判定并发上限 |
| `AGENT_GUARD_MISSING_TOOL_LOG_RETENTION_DAYS` | int | `14` | `guard_judge_log` 表保留天数（真实保留期键；注意不存在 `AGENT_CLEANUP_GUARD_JUDGE_LOG_RETENTION_DAYS`） |

每 turn 动态系统提示词开关（`@Value` 直读 env，非 `agent.harness.*`；V25 per-turn systemPrompt，4e4b7a58）：

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `AGENT_TURN_SYSTEM_PROMPT_ENABLED` | bool | `false` | 开启后 `/threads/chat` body `systemPrompt` 与 AG-UI `POST /agui/runs`（`forwardedProps.systemPrompt`/顶层）按轮追加人设提示词（65536 上限，超限 `system_prompt_too_long`）；关闭时忽略并打 WARN。HITL 挂起快照进 `confirm_context.system_prompt`（Flyway V25/V26），resume 自动继承 |

#### 4.1.20 技能存储后端（`agent.skills.storage`，`SkillStorageProperties.java`，issue #931，9bb973b1/8ecd7326）

技能包存储后端与 staging 同步；与 §4.1.5 的 `FILE_STORAGE_S3_*` 同源回落，且 `SKILL_STORAGE_S3_PREFIX`
与 `FILE_STORAGE_S3_PREFIX` 同桶时启动期校验不得重叠或嵌套（见 §4.1.5）：

| 变量 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `SKILL_STORAGE_TYPE` | enum | `local` | 技能存储后端：`local` / `s3` |
| `SKILL_STAGING_DIR` | path | `/oaf-skills-staging` | 技能 staging 目录（local 后端落盘根） |
| `OAF_PACKAGE_VERSION` | string | 空 | OAF 包版本标记（空 = 不限定） |
| `SKILL_STORAGE_S3_ENDPOINT` | string | 空 | S3 endpoint（缺省回落 `FILE_STORAGE_S3_ENDPOINT`） |
| `SKILL_STORAGE_S3_ACCESS_KEY` | string | 空 | S3 AccessKey（缺省回落 `FILE_STORAGE_S3_ACCESS_KEY`） |
| `SKILL_STORAGE_S3_SECRET_KEY` | string | 空 | S3 SecretKey（缺省回落 `FILE_STORAGE_S3_SECRET_KEY`） |
| `SKILL_STORAGE_S3_BUCKET` | string | `agent-files` | S3 Bucket（缺省回落 `FILE_STORAGE_S3_BUCKET`） |
| `SKILL_STORAGE_S3_PREFIX` | string | 空 | S3 对象路径前缀（与 `FILE_STORAGE_S3_PREFIX` 同桶时启动期校验不重叠） |
| `SKILL_STORAGE_S3_REGION` | string | 空 | S3 Region（缺省回落 `FILE_STORAGE_S3_REGION`） |
| `SKILL_SYNC_INTERVAL_MS` | int | `5000` | 技能同步轮询间隔（毫秒） |
| `SKILL_UPGRADE_POLICY` | enum | `merge` | 技能升级策略：`merge` / 其他值按覆盖处理 |

### 4.2 AGENTS.md 配置字段

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `name` | string | ✓ | Agent 显示名称 |
| `vendorKey` | string | ✓ | 发布者命名空间 |
| `agentKey` | string | ✓ | Agent 标识符 |
| `version` | string | ✓ | 语义版本号 |
| `slug` | string | ✓ | 唯一标识: `vendorKey/agentKey` |
| `description` | string | | 简要描述 |
| `skills` | list | | 技能列表 |
| `mcpServers` | list | | MCP 服务器列表 |
| `tools` | list | | 启用内置工具 |
| `deniedTools` | list | | 排除的工具 |
| `model` | object/string | | 模型配置 |
| `agents` | list | | 子 Agent 声明 |
| `config.require_confirmation` | bool | | MCP 未声明工具的默认兜底确认开关（`true` 一律 `ask`） |
| `config.permission.mode` | enum | | 全局权限模式：`default` \| `accept_edits` \| `explore` \| `bypass` \| `dont_ask` |
| `config.permission.tools` | map | | 自定义/内置工具精确名三态映射（`allow` \| `ask` \| `deny`） |
| `config.sandbox.enabled` | bool | | 包级沙箱开关（优先级低于部署侧 `SANDBOX_ENABLED`） |
| `harnessConfig` | object | | Harness 扩展配置（如 `deep-agents.a2ui.catalog_id`） |

> 完整带逐项中文注释的 `AGENTS.md` 示例见 [`agent-framework/example/full-config-example/AGENTS.md`](../example/full-config-example/AGENTS.md)。

---

## 5. MCP 配置

### 5.1 config.yaml 格式

```yaml
server: weather-service
vendor: weather
version: "1.0.0"
connection:
  type: streamableHttp          # sse（默认）| streamableHttp | http | stdio
  url: http://127.0.0.1:8811/mcp
auth:
  token: ${MCP_TOKEN}           # 支持 ${ENV_VAR}，注入 Authorization: Bearer <token>
userHeaders:                    # 可选：多租户用户身份与入站头透传
  headers:
    X-User-Id: userId           # userId 或 reqHeader:<小写头名>
    X-Trace-Id: "reqHeader:x-request-id"
  arguments:                    # 可选：自动补缺注入工具 params.arguments
    operator_id: userId
  on-missing: deny              # deny（默认）| passthrough
permissions:
  read_only: false              # 设为 true 会短路 HITL，切勿与 ask 混用
  tools:                        # 按远端工具裸名声明三态：allow | ask | deny
    get_weather: allow
direct_return:                  # 可选：命中工具执行成功后结果原样直返前端、短路 ReAct
  tools:
    - export_report
ui:                             # 可选：MCP Apps 前端卡片声明
  tools:
    show_chart: "ui://weather/chart.html"
  app_only:
    refresh_chart: "ui://weather/chart.html"
  csp:
    connect_domains: ["https://api.example.com"]
    resource_domains: ["https://cdn.example.com"]
startup:
  required: false               # false=fail-soft（默认），true=启动强依赖
```

> 完整带逐项中文注释的 `config.yaml` 与 `ActiveMCP.json` 示例见 [`agent-framework/example/full-config-example/mcp-configs/example-server/`](../example/full-config-example/mcp-configs/example-server/)。

### 5.2 permissions.read_only 说明

AgentScope 的 `McpTool.checkPermissions()` 对非只读 MCP 工具返回 `PermissionDecision.ask()`（需 HITL 授权），导致工具调用挂起。两种方式让 MCP 工具自动放行：

| 方式 | 来源 | 说明 |
|------|------|------|
| server annotations | `ToolAnnotations(readOnlyHint=True)` | MCP 协议标准，server 端标注 |
| **config.yaml 配置** | `permissions.read_only: true` | 本框架支持，无需改 server |

**优先级**: config.yaml `permissions.read_only` > server `annotations.readOnlyHint` > 默认 HITL ask

### 5.3 MCP 工具执行流程

```
LLM 推理 → 选择工具 (如 get_weather)
  → McpTool.callAsync → McpSyncClientWrapper.callTool
  → streamable-http POST → MCP Server
  → 返回 JSON → ToolResultBlock → LLM 组织最终回答
```

---

## 6. 服务端点

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/` | 服务信息 + 协议声明 |
| GET | `/metadata` | 完整 Agent 元数据（`?includeDetails=true` 含 tools/subAgents/model） |
| GET | `/health` | 健康检查 |
| GET | `/.well-known/agent-card.json` | Agent Card 发现 |
| GET | `/skills` | 技能列表（声明 ∪ /config/skills 目录事实合并） |
| GET | `/skills/manage`、`/skills/available`、`/skills/parse-refs` | 技能管理列表 / `/` 补全候选 / `/Skill` 解析预览 |
| POST | `/skills/upload` | 上传 zip 格式 Skill 包 |
| DELETE | `/skills/{name}` | 删除 Skill |
| PUT | `/skills/{name}/toggle` | 启停切换 |
| GET/PUT | `/skills/{name}/content` | 读 / 写 SKILL.md |
| GET | `/skills/{name}/download` | 下载 Skill 整目录为 zip |
| GET | `/skills/users` | 当前用户（X-User-Id 头）个人技能（L4）索引（含 skills 与 tombstones） |
| GET/PUT/DELETE | `/skills/users/{name}` | 读 / 写 / 删个人技能（用户身份取 X-User-Id 请求头，缺失/非法→400；删除写 tombstone） |
| POST | `/skills/users/{name}/sync-from-package` | 包内基线下发为个人版 |
| GET | `/mcp` | MCP 服务器列表 |
| GET | `/tools?includeInternal=true` | 工具列表（MCP + 自定义 + SDK 内置三段） |
| GET | `/mcp/{server}/resources`、`/mcp/{server}/resources/ui` | MCP 资源 / ui:// 资源 |
| POST | `/mcp/{server}/tools/{tool}` | 直调 MCP 工具（需确认时返回 403 `needsConfirm`） |
| POST | `/mcp/ui-context` | 卡片静默上下文回传 |
| GET | `/debug` | 调试页面（302 → `/debug/`） |
| GET | `/debug/config/env`、`/debug/config/oaf`、`/debug/database/status`、`/debug/memory`、`/debug/user-skills`、`/debug/sandbox`、`/debug/workspace`、`/debug/logs` | Debug 观测面（**均无鉴权**） |
| GET | `/system-prompt` | 系统提示词 |
| GET | `/threads` | Thread 列表 |
| GET | `/threads/{sid}` | 会话详情 |
| GET | `/threads/{sid}/history` | 历史消息 + pendingConfirm + files |
| PATCH | `/threads/{sid}` | 重命名 / 换会话模型 |
| DELETE | `/threads/{sid}` | 删除会话（级联） |
| GET | `/threads/{sid}/llm-calls` | LLM 调用记录（内存，重启即丢） |
| GET | `/threads/{sid}/subscribe` | **断线重连 / 跨副本续传**（`?afterSeq=` `&replyId=`） |
| GET | `/threads/{sid}/status` | **刷新恢复判态**（5 态；存储不可用返回 503） |
| POST | `/threads/chat` | 单次流 SSE 对话（唯一对话入口，sessionId 在 body，支持 fileIds / model） |
| POST | `/threads/{sid}/confirm` / `/confirm-stream` | HITL 人工确认（同步 / 流式） |
| POST | `/threads/{sid}/stop` | 跨副本协作式单轮停止（写 `turn_stop` 表由属主副本消费 interrupt，以 `cancelled` 终态帧收口；202/404/409/503，`AGENT_TURN_STOP_ENABLED=false` 时 503） |
| POST | `/agui/runs` | AG-UI 协议 run（SSE，`text/event-stream`；**默认开启**，`AGENT_AGUI_ENABLED=false` 时 404；跨协议调用返回 SSE RUN_ERROR 帧 `PROTOCOL_MISMATCH`） |
| GET | `/agui/threads/{id}/events` | AG-UI 续传端点（SSE，`?afterSeq=&runId=` 回放/追赶/终态探测；跨协议调用返回 HTTP 409 `protocol_mismatch`） |
| POST | `/files/upload` | 文件上传 |
| GET | `/files/{fileId}` | 文件下载/预览（`?inline=1` 内联） |
| GET/POST | `/models` | 托管模型列表 / 新建（会话模型选择器的数据源） |
| GET/PATCH/DELETE | `/models/{id}` | 托管模型详情 / 更新 / 删除 |
| POST | `/models/{id}/test` | 模型连通性测试（失败 502） |
| POST/GET | `/admin/reload` | OAF 包热加载（`?scope=auto`、`mcp`、`agent`）/ 只读状态 |
| GET | `:9091/actuator/{health,metrics,prometheus}` | Actuator 独立管理端口（`MANAGEMENT_SERVER_PORT`，默认 `9091`，暴露 `health,metrics,prometheus`；主端口 `8100` 不暴露） |
| POST | `/` | A2A JSON-RPC (message/send, message/stream, tasks/get, tasks/cancel, tasks/resubscribe) |
| POST/GET | `/a2a/jobs`、`/a2a/jobs/{key}` | A2A 幂等 Job 提交 / 状态查询（**默认关闭**，`AGENT_A2A_JOB_ENABLED=true` 开启；header `Idempotency-Key` + `Agent-A2A-Job-Token`） |
| POST/GET | `/tasks`、`/tasks/{id}`、`/tasks/{id}/wait`、`/tasks/{id}/cancel`、`/tasks/{id}/events`、`/tasks/{id}/resume` | Agent Protocol 远程子 agent 服务端（**默认关闭**，`AGENT_PROTOCOL_ENABLED=true` 开启；`/tasks/{id}/events` 为 SSE；端点均在 `/tasks*` 认证 filter 覆盖面内，`AgentProtocolConfig.java:187`） |

完整参数与 SSE 帧格式见 [api.md](api.md)；面向使用者的端到端流程见
[agent-creation-guide.md](agent-creation-guide.md)。

---

## 7. A2A JSON-RPC 方法

| 方法 | 说明 |
|------|------|
| `message/send` | 同步消息 (JSON 响应) |
| `message/stream` | 流式消息 (SSE 响应) |
| `tasks/get` | 查询任务状态（从 agent_state 构造 Task） |
| `tasks/cancel` | 取消任务 |
| `tasks/resubscribe` | 重新订阅任务事件流 |

### 请求格式

```json
{
  "jsonrpc": "2.0",
  "method": "message/send",
  "params": {
    "message": {
      "role": "user",
      "parts": [{"kind": "text", "text": "hello"}]
    },
    "metadata": {
      "thread_id": "optional-thread-id",
      "userId": "optional-user-id"
    }
  },
  "id": "1"
}
```

---

## 8. 对话 API

单次流（主对话入口）与确认流：

```
POST /threads/chat                    # 单次流 SSE：{message?, userId?, sessionId?, fileIds?}
POST /threads/{sessionId}/confirm     # HITL 同步确认：{results:[{tool_call_id, confirmed, accept_rule}]}
POST /threads/{sessionId}/confirm-stream  # HITL 流式确认（同请求体）
```

---

## 9. 验证

### 9.1 健康检查

```bash
curl -s http://localhost:8100/health
```

### 9.2 同步消息

```bash
curl -s -X POST http://localhost:8100/ \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","method":"message/send","params":{"message":{"role":"user","parts":[{"kind":"text","text":"请只回复 welcome"}]}},"id":"1"}'
```

### 9.3 单次流 SSE（主对话入口）

```bash
curl -s -N -X POST "http://localhost:8100/threads/chat" \
  -H "Content-Type: application/json" \
  -d '{"message":"请只回复welcome","userId":"test-user","sessionId":"debug:thread-1"}'
```

### 9.4 LLM 连通性

```bash
curl -s "https://api.longcat.chat/openai/v1/chat/completions" \
  -H "Authorization: Bearer ${LLM_API_KEY}" \
  -H "Content-Type: application/json" \
  -d '{"model":"LongCat-2.0","messages":[{"role":"user","content":"请只回复 welcome"}],"max_tokens":50,"temperature":0.2}'
```

---

## 10. 内网离线开发镜像

预装 JDK 21 + Maven 3.9.9 + 全量依赖缓存，适用于无法访问外网的内网环境：

```bash
# 导出/导入
docker save gaoyue1989/agent-framework:java-dev | gzip > agent-framework-java-dev.tar.gz
docker load < agent-framework-java-dev.tar.gz

# 进入离线容器（挂载当前目录，mvn -o 强制离线构建）
docker run --rm -it -v $(pwd):/workspace -w /workspace \
  gaoyue1989/agent-framework:java-dev bash

# 接入内网 Nexus（挂载自定义 settings.xml 覆盖默认源）
docker run --rm -it -v $(pwd):/workspace -w /workspace \
  -v /path/to/settings.xml:/root/.m2/settings.xml:ro \
  gaoyue1989/agent-framework:java-dev bash
```

完整说明（Nexus 配置、导出传输、常见问题）见 [offline-dev-image.md](offline-dev-image.md)。

---

## 11. 常见问题

### Q: 服务启动后 LLM 返回错误

检查 LLM 环境变量：
```bash
echo $LLM_API_KEY
echo $LLM_MODEL_ID
echo $LLM_BASE_URL
```

### Q: A2A message/send 返回 "Invalid parameters"

确认 Part 格式正确：
```json
// ✅ 正确
{"parts": [{"kind": "text", "text": "hello"}]}
// ✅ 也兼容
{"parts": [{"text": "hello"}]}
```

### Q: 端口被占用

修改 `SERVER_PORT` 环境变量。

### Q: MySQL 连接失败

K8s Pod 内需使用 Docker 网关 `172.20.0.1` 代替 `127.0.0.1`。

### Q: agent_fs 表不存在

表结构由 **Flyway 迁移**负责（`db/migration/V*.sql`，全新库从 V1 基线重建、存量库自动
baseline 到 V5 后执行增量；见根 docs/design/db-migration-flyway-design.md）。SDK store
构造期仍有 `CREATE TABLE IF NOT EXISTS` 兜底，但被 `@DependsOn("flywayInitializer")` 排在
迁移之后执行。检查 MySQL 用户是否有 CREATE/ALTER 权限。

### Q: MCP 工具调用卡住（无响应）

AgentScope 对非只读 MCP 工具返回 `PermissionDecision.ask()`（需 HITL 授权）。在 config.yaml 添加：
```yaml
permissions:
  read_only: true
```

### Q: 工具过滤后内置工具丢失

当前实现已移除 `allow` 白名单，改用 `deny` 排除模式。如仍有旧 `tools.json` 含 `allow`，删除 `.agentscope/workspace/tools.json` 重启。

### Q: 多用户数据串扰

确认 HarnessAgent 配置了 `IsolationScope.USER`，且 RuntimeContext 传入了正确的 `userId`。
