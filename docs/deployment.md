# OAF 服务发布平台 — 部署指南（v2）

> 历史设计归档：[design/](design/)（v2 重构设计见 [design/REDESIGN.md](design/REDESIGN.md)） ｜ 模块指引：各目录 AGENTS.md

## 前置条件

- Kind 单节点集群（集群名 `agent-manager`；集群配置原文内嵌于 [design/01-k8s-deployment.md](design/01-k8s-deployment.md) §3，仓库内无独立 kind-config.yaml），ingress-nginx 已装（NodePort 30080）
- 宿主机已装 Docker、kubectl、Go 1.26+（与 backend/go.mod 一致）、Maven+JDK21
- GOPROXY 走 `https://goproxy.cn,direct`

## 一、构建镜像

> tag 必须与 `manifests/*.yaml` 中 `image:` 字段一致，否则 apply 后 Pod 拉不到镜像（ImagePullBackOff）。
> 当前值：`platform-backend:v11`（platform.yaml:270）、`172.20.0.1:5001/platform-frontend:v22`（frontend.yaml:17）、
> `172.20.0.1:5001/agent-framework:latest`（platform.yaml:280-281 的 AVAILABLE_IMAGES/DEFAULT_IMAGE）。

```bash
# 1) agent-framework（业务运行时，Java）——发布助手/业务 Agent 的业务镜像
cd agent-framework && mvn -q clean package -DskipTests
docker build -t agent-framework:latest .

# 2) platform-backend（Go 管理后端 + MCP 同进程）
cd ../backend && docker build -t platform-backend:v11 .

# 3) platform-frontend（Next.js standalone）
cd ../frontend && docker build -t 172.20.0.1:5001/platform-frontend:v22 .
```

## 二、导入镜像到 Kind 节点

> 注意：必须用 `--platform linux/amd64` 导出（官方镜像含 arm64/attestation 条目会导致 ctr 导入失败）

```bash
# platform-backend 与 agent-framework 是本地 tag（imagePullPolicy: IfNotPresent），走 ctr 导入
for img in agent-framework:latest platform-backend:v11; do
  f=/tmp/opencode/$(echo $img | tr ':/' '__').tar
  docker save --platform linux/amd64 -o $f $img
  docker cp $f agent-manager-control-plane:/var/tmp/img.tar
  docker exec agent-manager-control-plane ctr -n k8s.io images import --all-platforms /var/tmp/img.tar
done

# platform-frontend 现为 IfNotPresent（manifests/frontend.yaml:25）：ctr 导入/kind load 导入
# 节点后 rollout restart 即换代；IfNotPresent 不比 registry digest，仅 push 到 172.20.0.1:5001
# 而未导入节点时换代静默失效（Pod 仍复用旧镜像）——push 只是可选路径之一，导入节点才是必要动作
docker push 172.20.0.1:5001/platform-frontend:v22

# 导出功能基底镜像预置（EXPORT_BASE_IMAGE，issue #218）：导出单异步构建以 busybox 为
# base 直推镜像仓库，backend 缺省 busybox:1.36 会拉 Docker Hub——离线/内网环境必须预置到
# 本地 registry（platform.yaml 的 EXPORT_BASE_IMAGE 已固定指向 172.20.0.1:5001/busybox:1.36，
# 不预置则创建导出单后构建失败入 failed，报 pull base image i/o timeout）
docker pull busybox:1.36
docker tag busybox:1.36 172.20.0.1:5001/busybox:1.36
docker push 172.20.0.1:5001/busybox:1.36
```

## 三、部署平台

```bash
cd manifests
kubectl apply -f platform.yaml          # ns/RBAC/PVC/MySQL8/platform-backend（含 JWT_SECRET/ADMIN_INIT_*，生产先覆盖占位值）
kubectl apply -f platform-ingress.yaml # REST/MCP 入口
kubectl apply -f platform-router.yaml  # 业务子路径路由器（ROUTER_AUTH_MODE 默认 off）
kubectl apply -f frontend.yaml         # 前端 NodePort 30881
kubectl -n agent-platform rollout status deployment --timeout=300s
```

> **控制台拆分（2026-10 起）**：frontend 升级后浏览器访问任意页面先跳 `/login`（首个 admin 由
> `ADMIN_INIT_USER/ADMIN_INIT_PASSWORD` 种子创建）。数据面网关鉴权分三档灰度
> （platform-router `ROUTER_AUTH_MODE`，默认 off；转档 =
> `kubectl -n agent-platform set env deploy/platform-router ROUTER_AUTH_MODE=enforce`
> 后 rollout restart，回滚同路径改回 off）。三态语义（issue #373 修订）：
> `off` = 免鉴权但不免身份——introspect 尽力解析 Authorization/登录 cookie 注入 `X-User-Id`，
> 无凭据/坏凭据/introspect 失败或 backend 不可用（401/403/其余 4xx/5xx）一律放行回落自报
> （浏览器经统一入口的会话回放/删除/HITL 确认因此可用）；
> `report` = 同 off 尽力解析 + 坏凭据放行（灰度观察）、其余失败码与 backend 5xx 拒绝；
> `enforce` = fail-closed（无凭据/坏凭据 401、其余失败码与 5xx 拒绝；前须先在控制台签发 API Key 或以 JWT 调用）。
>
> **Helm 部署路径（charts/oaf-platform）等价配置**：`backend.jwtSecret`（登录签发密钥，**渲染期必填**，
> 经 Secret 注入；复用已有 Secret 时 keys 契约 `mysql-dsn/auth-token/jwt-secret/admin-init-password`）、
> `backend.adminInitUser/adminInitPassword`（首个 admin 种子，生产必须覆盖）、
> `routing.authMode`（off|report|enforce，默认 off）。完整 values 参考见
> [design/helm-offline-deploy-design.md](design/helm-offline-deploy-design.md) §4.1/§4.3；改这些值 = `helm upgrade`。
>
> **存量升级提示（router 模式）**：集群里若残留历史 per-service Ingress（旧的 path/host 模式
> `oaf-<name>` 资源），其 `/agent/<name>` 更具体路径会**绕过 platform-router**（鉴权与路由都不生效）。
> 迁移到 router 模式 / 转 enforce 前应删除这类遗留 Ingress（`kubectl -n agent-platform get ingress`
> 逐一核对：只应保留 `*-backend-api`、`*-backend-mcp`、`*-frontend`、`*-agent-router`）。
>
> **存量升级提示（时区口径，2026-11-30 起，#899/#901）**：平台与业务运行时内部一律 **UTC 存储**——
> backend time.Local=UTC 且 DSN 启动时规范化为 loc=UTC&time_zone='+00:00'（backend/internal/store/db.go
> NormalizeMySQLDSN）；agent-framework 镜像 TZ=UTC / -Duser.timezone=UTC，JDBC URL 启动时强制
> connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true + SET time_zone='+00:00'
> （AgentScopeConfig.ensureUtcJdbcUrl）。展示侧统一 **+08:00**（agent-framework TimeDisplay、控制台
> frontend/src/lib/time.ts）。
> ① DSN/JDBC URL **不必手工改**（运行时强制规范化；chart 缺省 external.mysql.params 已是
> loc=UTC&time_zone='%2B00%3A00'，charts/oaf-platform/values.yaml:72；manifests/platform.yaml:275 同步）。
> 但业务服务要运行含 #899 的 agent-framework 镜像后才生效（env 固化、镜像手动导入 + rollout restart，
> 见运维备忘 1）。
> ② 展示时区：agent-framework 侧可用服务 env AGENT_DISPLAY_TIMEZONE（IANA 时区 id，缺省 Asia/Shanghai）
> 覆盖；控制台前端固定 Asia/Shanghai，不可配。
> ③ **仅当**实例历史上以 +08:00 写入 DATETIME（agent-framework JVM 默认时区或 MySQL 会话时区曾为
> Asia/Shanghai，典型为外部 MySQL）时，升级后历史时间戳才会整体显示晚 8 小时。处理：升级前先判定
> （`SELECT @@global.time_zone, @@system_time_zone, TIMESTAMPDIFF(HOUR, UTC_TIMESTAMP(), NOW());` 并确认旧运行时 `TZ` / `-Duser.timezone` / 旧 JDBC `serverTimezone`），在**停写维护
> 窗口、备份后**执行 `docs/migrations/timezone-plus8-to-utc.sql`（-8h）。原本即 UTC 的实例（kind 内置
> oaf-mysql 即是）**必须跳过**——误跑会把数据改错 8 小时。脚本覆盖全部持久化表的时间列（`session_user` /
> `session_message` / `confirm_context` / `agent_state` / `session_context` / `file_asset` / `model_config` /
> `ui_context` / `remote_task_registry` / `skill_state` / `agui_interrupt` / `sandbox_user`），并清空 `sandbox_binding`、
> `sandbox_user.binding_count` 归零；`tool_audit_log.created_at` 经 Java `setTimestamp` 写入，在默认
> `serverTimezone=UTC` 下原本即 UTC 墙钟，脚本中默认注释、仅当旧 DSN 使用非 UTC `serverTimezone` 时取消注释；
> 短 TTL 瞬态表（`turn_intent` / `turn_lease` / `turn_stop`）与平台库 `oaf_platform` 不在脚本内。
> 不做 Flyway 自动回填的设计决策记录见 `docs/design/db-migration-flyway-design.md`。

### 控制台拆分按功能 e2e（e2e/console-split/）

部署后一键回归（M0–M12 十三模块；M9=技能中心、M10=沙箱配置、M11=空间配置/跨集群导出、M12=沙箱管理面；enforce 三态需独立网关环境，不在本套件）：

```bash
BASE=http://localhost:30080/api/v1 FRONTEND_BASE=http://localhost:8911 bash e2e/console-split/run-all.sh   # 全跑；或传模块号 m0 m3 ... 选择性跑
```

可选在命令前追加合法赋值前缀（不带方括号）`LLM_API_KEY=.. LLM_BASE_URL=.. LLM_MODEL=..` 显式指定模型凭据；缺省自动从 release-agent 部署的 env Secret/ConfigMap 读取（e2e/console-split/lib.sh `resolve_llm_env`），不可得时 M3/M5 跳过。`BASE`/`FRONTEND_BASE` 不传时脚本内缺省值与上文相同。

实装截图画廊：[docs/screenshots/console-split/README.md](screenshots/console-split/README.md)。

## 四、自举发布助手

浏览器打开前端 → 上传 `release-agent/` 打包的 zip（或直接调 API）→ 发布：
镜像选 `172.20.0.1:5001/agent-framework:latest`（platform.yaml 的 DEFAULT_IMAGE/AVAILABLE_IMAGES，
即 §一 产出的业务镜像），env 填 LLM_*、CHECKPOINT_JDBC_URL 与 AGENT_REDIS_URL（见下）。

> `AGENT_REDIS_URL=redis://oaf-redis.agent-platform.svc.cluster.local:6379`（oaf-redis 已随 platform.yaml 部署）。
> 缺省值指向 `127.0.0.1`（Pod 自身），session_event 事件不落 Redis、SSE 断线回放/续传全挂——部署必配。

> **DB schema 迁移（Flyway，2026-09-28 起）**：agent-framework 启动时自动执行
> `db/migration` 版本化迁移——存量库首次启动按 flyway_schema_history 自动基线、仅跑增量、
> 全新库从 V1 完整重建，发版无需人工干预；多副本同时启动由历史表锁互斥。
> 此后表结构/数据演进只新增 V 文件（见 docs/design/db-migration-flyway-design.md），不再手工改库。

## 五、业务日志规范（agent-framework）

业务 Agent（framework 镜像）日志按《容器日志收集方案-v2》规范输出：容器云日志收集器**仅采集** `/applog/${HOST_NAME}/trace.log`，控制台日志与其他文件均不采集。

| 项 | 值 | 说明 |
|----|-----|------|
| 日志路径 | `/applog/${HOST_NAME}/trace.log` | `HOST_NAME` = Pod Name，文件名固定不可改 |
| 日志格式 | `时间 [HOST_NAME] [APP_NAME] [级别] [线程] [traceId] 类简名 - 内容` | 毫秒级时间；traceId 取自 OTel Span（无活跃 span 输出 `-`），与 Jaeger 链路打通；类简名仅类名不含包路径 |
| 滚动策略 | 单文件 200MB，归档 `trace.log1` / `trace.log2`，合计上限 600MB | 滚动由 logback `FixedWindowRollingPolicy(1..2)` 承载 |
| 编码 | UTF-8 | 镜像 ENTRYPOINT 已硬编码 `-Dfile.encoding=UTF-8`（先于可覆盖的 `JAVA_OPTS`） |

日志相关环境变量：

| 变量 | 来源 | 说明 |
|------|------|------|
| `HOST_NAME` | platform-backend 构造 Deployment 时固定注入（保留键，用户 env 撞名即 400） | 决定日志目录 `/applog/${HOST_NAME}/` 与日志内容 `[主机名]` 字段 |
| `APP_NAME` | 业务 env 可选指定（非保留键） | 日志内容 `[应用名]` 字段，用于 Kibana 按应用检索；缺省 `agent-framework` |
| `SPRING_PROFILES_ACTIVE` | 平台不注入，缺省即启用控制台 + 文件双输出 | 本地 `make dev` 固定 `dev` profile，仅控制台、不写 `/applog` |

注意事项：

1. `HOST_NAME` 注入与 `/applog` 卷（emptyDir）由 platform-backend 构造业务 Deployment 时下发，**已上线服务需重新发布（republish）后才生效**。
2. 生产容器云接入日志采集时，由运维将 `/applog` 改挂 hostPath `/var/log/mounts/${namespace}/${app-name}` 并配置 Kibana 索引模板（hostName / app-name 字段映射，按 `app-name` 检索）；平台构造逻辑不变。
3. 内容约束：单条日志 ≤ 4KB（超长会被日志云截断）、避免大量特殊字符、禁止输出密码/密钥等敏感信息；非应用日志（GC 等）不要以 `.log` 结尾（建议 `.txt`），避免与应用日志混淆。

## 五之二、OpenSandbox 部署与池初始化（沙箱池化，可选）

业务 Agent 的 OpenSandbox 沙箱池化（docs/design/sandbox-pool-opensandbox-design.md）依赖集群内 OpenSandbox
release-1.1.0（base CRD/RBAC + controller + ingress-gateway + server；workload ns `opensandbox`）。
幂等部署脚本一步到位（kind；可任意重跑，实测完整重跑 exit=0，不扰动已建池的 warm Pod）：

```bash
./scripts/deploy-opensandbox.sh
# 产出: ns opensandbox-system 四个 release + ns opensandbox（workload）
#       集群内地址 http://opensandbox-server.opensandbox-system.svc:80
#       本机自检 http://127.0.0.1:18600/health（port-forward 保持后台；端口冲突换 PF_PORT 重跑）
```

前置：docker/kind/kubectl 已装（helm 未装时脚本会经 127.0.0.1:7890 代理自动安装）；
`.env.secrets` 含 `OPENSANDBOX_API_KEY`（脚本读入 shell 变量注入 secret，不回显不落盘）。

### 1. 平台接入（运维侧 /settings）

| 键 | 值 |
|----|----|
| `OPENSANDBOX_SERVER_URL` | `opensandbox-server.opensandbox-system.svc:80`（backend 代理的事实源，改默认配置不影响已发布服务） |
| `OPENSANDBOX_API_KEY` | 同 `.env.secrets` 的 `OPENSANDBOX_API_KEY` |
| `SANDBOX_IMAGE` | 池主容器镜像缺省（创建池「镜像」留空时使用），如 `opensandbox/code-interpreter:v1.1.0` |
| `SANDBOX_TASK_EXECUTOR_IMAGE` | 池 task-executor init 镜像缺省（建池留空时使用，默认 `docker.io/opensandbox/task-executor:release-1.1.0`） |
| `SANDBOX_EXECD_IMAGE` | 池 execd 镜像缺省（同上，默认 `docker.io/opensandbox/execd:release-1.1.0`） |
| `SKILLSYNC_MODE` | 沙箱技能同步模式：`http`（默认，容器内 `skills-syncd` 拉取）或 `hostpath`（只读挂载宿主机 `/var/lib/agent-skills/{k8sName}`，配合节点 DaemonSet 使用，详见 `docs/buddy-service-integration.md`） |
| `SKILLSYNC_HOST_ROOT` | `hostpath` 模式下宿主机技能根目录（默认 `/var/lib/agent-skills`） |
| `SANDBOX_TIMEOUT_MINUTES` | 生命周期 TTL（新默认 30，随 turn 续期刷新） |
| `SANDBOX_POOL_REF` / `SANDBOX_USER_QUOTA` / `SANDBOX_RENEW_INTERVAL_SECONDS` | 发布表单预填默认（空 / 5 / 60） |

启用 `SKILLSYNC_MODE=hostpath` 时，需独立部署节点级 `skills-syncd` DaemonSet（与 `oaf-platform` 解耦，详见 `charts/skills-syncd/README.md` 或 `manifests/skills-syncd-daemonset.yaml`）：

```bash
helm upgrade --install skills-syncd charts/skills-syncd -n opensandbox --create-namespace \
  --set s3.endpoint=http://minio.agent-platform.svc.cluster.local:9000 \
  --set s3.existingSecret=skills-syncd-s3 \
  --set hostRoot=/var/lib/agent-skills
```

错误对照（沙箱管理页 / admin API）：**503** = URL/APIKey 未配置（先来 /settings）；
**502** = API Key 校验失败（/settings 修正）**或上游不可达/超时**（提示语带 "opensandbox 不可达"
——核对 `OPENSANDBOX_SERVER_URL` 与 opensandbox server 存活：server 未部署 / port-forward 断开
等联调常见故障同样返回 502）；**503 + "kubernetes runtime"** = 上游 runtime 非
kubernetes（脚本部署形态不会出现）；**429/5xx** = 上游原样透传。

**前置反向代理与非标端口（issue #514）**：agent-framework 以 `useServerProxy` 模式经 server 代理
访问 execd，endpoint 由 server 按请求 Host 反射生成。前置 nginx 必须透传带端口的 Host
（`proxy_set_header Host $http_host;`；`$host` 不含端口），否则 endpoint 变成
`host/v1/sandboxes/{id}/proxy/44772`（无端口），SDK 全部 execd 请求落到 80 端口 → nginx 默认站点
HTML 404。等价修法是在 server 配置显式声明外部地址：`[server] eip = "http://<host>:<port>"`。
客户端侧两道防护：proxy endpoint 缺端口时按 `OPENSANDBOX_SERVER_URL` 的 authority 校正（仅同 host
的 server-proxy 路径；直连 endpoint / 显式端口 / 外部 eip 不改），且 HTML 或非 JSON 的 404 不再判为
「路径缺失」——回落真 exec 并把故障暴露给调用方，不再静默回答「文件不存在」。

### 2. 创建首个池

页面路径：运维侧 → **沙箱管理**（/admin/sandboxes）→ 创建池。Pod 模板由平台预设（官方 sample
形状：initContainers 装 execd/task-executor + 主容器跑 task-executor 常驻，镜像参数只替换主容器），
只需填池名与容量四值（校验链 `0 ≤ poolMin ≤ bufferMin ≤ bufferMax ≤ poolMax`）。

curl 等价（走平台管理代理，admin JWT 或 AUTH_TOKEN）：

```bash
TOKEN=<admin JWT>
curl -X POST http://localhost:30080/api/v1/admin/sandboxes/pools \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"oaf-pool-v1","capacitySpec":{"bufferMin":1,"bufferMax":2,"poolMin":1,"poolMax":3}}'
# 轮询预热就绪（kind V1 实测：创建后首轮询 status.available ≥ 1，warm Pod Running/Ready）：
curl -H "Authorization: Bearer $TOKEN" http://localhost:30080/api/v1/admin/sandboxes/pools/oaf-pool-v1
```

直连上游等价路径（绕过平台代理）：`POST http://127.0.0.1:18600/v1/pools`，header
`OPEN-SANDBOX-API-KEY`，模板逐字段取上游 sample `kubernetes/config/samples/sandbox_v1alpha1_pool.yaml`
（release-1.1.0 源码）。日常治理（水位调整/删除池/销毁沙箱）在沙箱管理页完成，均记入审计日志。

### 3. 业务服务接入（env 示例）

发布向导 / 编辑 env 表单填入（/settings 已配则自动预填）：

```dotenv
SANDBOX_ENABLED=true
SANDBOX_POOL_REF=oaf-pool-v1          # 空 = 不用池（配额与 TTL 行为不受影响，兼容未部署池的集群）
SANDBOX_USER_QUOTA=5                  # 单用户沙箱配额（0 = 不限）
SANDBOX_TIMEOUT_MINUTES=30            # 生命周期 TTL（随 turn 续期刷新）
SANDBOX_RENEW_INTERVAL_SECONDS=60     # 在途续期间隔
```

注意事项：

1. **语义升级公告**：显式固化 `SANDBOX_TIMEOUT_MINUTES=60` 的存量服务，从「创建时一次性 60min 超时」
   变为「60min TTL 随 turn 持续刷新」（活跃沙箱最长存活不再有界）；保持旧行为设 `SANDBOX_LIFECYCLE_ENABLED=false`。
2. **池耗尽**：poolMax 占满后 create 报 429（PoolCapacityExhausted），不做静默降级直建——在沙箱管理页
   「调整容量」扩 buffer/pool 后自动恢复。
3. **kind 联调容量偏紧**（宿主 15G 内存平台栈已占约 10G）：`bufferMin ≤ 1~2`，勿按生产水位配池；
   联调前可 `docker image prune` 清理。
4. 池/沙箱的 TTL 与 GC 真相在 opensandbox 服务端（expiresAt / ttl_expiry），平台侧仅代理转发与簿记；
   backend 重启不影响任何沙箱与池。

### 4. 技能同步（skills-syncd，可选）

池化沙箱的技能同步：守护协议/软链农场/失败语义见设计
docs/design/sandbox-skills-syncd-design-261112.md（排障 runbook 见其 §10.4），此处只记部署前提与回滚：

1. **镜像**：主容器镜像须含 `skills-syncd` 二进制 + launcher/entrypoint-wrap 两脚本（直建路径经
   ENTRYPOINT 生效、池化路径由池模板 commandWrapper 注入启动点）。构建与 kind 导入一步到位
   （宿主静态编译 → overlay 镜像 → ctr import；幂等可重跑，基础镜像 12.7GB 导入需数分钟）：

   ```bash
   ./scripts/build-skillsync-image.sh
   # 产出: gaoyue1989/code-interpreter-oa:skillsync-331
   #       （FROM gaoyue1989/code-interpreter-oa:v20260914 overlay）
   ```

2. **egress 放行**：池 Pod → 本服务 svc 出网须在 OpenSandbox egress 策略放行
   `oaf-{name}-svc.agent-platform.svc`（或集群内网段），否则守护拉取持续退避、store 无库（fail-open）。
3. **建池**（默认开启）：池名 `{name}-pool`（与服务绑定唯一校验），主镜像填上述 tag。创建池表单
   （或同契约 admin API）可逐项覆盖：主镜像 `image`、两个 initContainer 镜像 `taskExecutorImage` /
   `execdImage`（留空 = 平台默认 `SANDBOX_TASK_EXECUTOR_IMAGE`/`SANDBOX_EXECD_IMAGE`，见 /settings 表
   → 再回落 backend env 同名键（主镜像 `image` 同理回落 `SANDBOX_IMAGE`；三者可经 charts/oaf-platform
   `backend.sandbox.image`/`backend.sandbox.taskExecutorImage`/`backend.sandbox.execdImage` 注入）
   → 仍无则内置缺省（init 镜像 `docker.io/opensandbox/task-executor:release-1.1.0` /
   `docker.io/opensandbox/execd:release-1.1.0`，主镜像 `opensandbox/code-interpreter:v1.1.0`））、技能同步三键
   `skillsync.baseUrl/interval/storeDir`（留空 = `{k8s名}-svc.{ns}.svc` 派生 / `1m` / 不注入即守护
   缺省 `/skills-store`）。建池请求缺省即注入两键并开启 commandWrapper，无需手填；`extraEnv` 仍作
   其余 `SKILLSYNC_*` 键的覆盖通道（只收非空 value）；`disableSyncd: true` 显式关闭（与
   extraEnv/skillsync 互斥）。`skillsync.storeDir` 须与平台配置 `SANDBOX_SKILLS_SHARED_STORE` 同值
   （见下文总闸默认值）。镜像/模板任一先行或回退均被偏斜守卫兜底为无守护旧行为，不 crashloop（D-1）。
   **控制台创建/编辑自动建池**（2026-11-24）：创建 agent 表单显式开启沙箱时，发布链路自动确保
   `{k8s名}-pool`（容量取创建页四值，缺省 `{1,1,2,3}`）并注入 `SANDBOX_POOL_REF`；平台未配置
   OpenSandbox 时跳过（框架降级直建），已配置但建池失败则发布失败（fail-fast）。编辑保存同样幂等
   确保（池被手工删除后自动补回）。池镜像取服务/平台 `SANDBOX_IMAGE`；推荐含 `skills-syncd` 的 overlay 镜像（§四·1）以使用共享 `/skills-store` 农场模式；若未含 `skills-syncd` 或 `/skills-store` 缺失，agent-framework 默认开启 `SANDBOX_SKILLS_FALLBACK_MODE=push`（自动将技能包推送至 `/tmp/.skills-store`，可通过 `SANDBOX_SKILLS_FALLBACK_MODE=off` 关闭；相关调优键 `SANDBOX_SKILLS_FALLBACK_STORE_DIR` / `MAX_BYTES` / `MAX_CONCURRENCY` / `ACQUIRE_TIMEOUT_MS` / `ON_VERSION_MISMATCH` 与 `SKILLSYNC_BUNDLE_CACHE_DIR`）。池模板参数（镜像/init 镜像/skillsync/容量）落平台表
   `sandbox_pool_configs` 供运维侧编辑回显；模板变更走「删除重建」（上游 PUT 只支持容量），仅容量
   变更原地 PUT。删除服务自动删除绑定池并清理配置行；上游不可达时拒绝删除（fail-closed 防孤儿池）。
   **OpenSandbox 是外部服务**：平台只经其 API（建池模板的 env/args）传递同步配置，不向其命名空间写
   任何 K8s 对象、不持有其 RBAC（模板参数存平台自有库，`/internal/skills/*` 端点无鉴权，见「内部端点安全模型」）。
4. **存量集群一次性收尾**（2026-11-24 去 token，按序）：先滚动业务 Pod 到新版 agent-framework
   （端点不再校验，对仍带 token 的旧池兼容）→ 升级 backend → 删池重建（上游改模板必须重建）→
   删除遗留授权与 Secret：
   `kubectl delete clusterrole,clusterrolebinding platform-backend-skillsync --ignore-not-found`、
   `kubectl -n opensandbox delete role,rolebinding platform-backend-skillsync platform-backend-skillsync-token --ignore-not-found`（脚本 4.1 与更早清单的两个历史名）、
   `kubectl -n opensandbox delete secret -l app.kubernetes.io/managed-by=oaf-platform`。
   平台配置（`platform_config`）与工作空间运行时默认（`workspace_runtime_defaults`）中残留的 `SKILLSYNC_TOKEN` 行不再被运行时或跨集群导出读取；服务 `env_secret_json` 中的残留值可通过 `PATCH /services/:id/env` 传 `{"SKILLSYNC_TOKEN": ""}` 清除；如需从库中彻底清理残留配置行，可执行 `DELETE FROM platform_config WHERE env_key = 'SKILLSYNC_TOKEN'; DELETE FROM workspace_runtime_defaults WHERE env_key = 'SKILLSYNC_TOKEN';`。

**升级**：重跑 `./scripts/build-skillsync-image.sh`（同 tag 覆盖）→ 直建新沙箱即用新镜像；池化 Pod
须重建才换镜像（沙箱管理页销毁 warm 实例，或删池重建——上游改模板必须删池重建）。

**回滚 runbook**（镜像与模板偏斜双向安全，顺序不敏感；清理收尾）：

1. 镜像 tag 回退：池/服务镜像改回上一 tag（如 `opensandbox/code-interpreter:v1.1.0`）后重建池。
2. 池模板参数摘除（PR-4a）：建池/重建池请求带 `disableSyncd: true`。
3. 清理：回收 egress 放行条目。

**PR-4b 语义 + Push-to-Store 降级**（agent-framework 侧）：tar 物化路径已退役——`SANDBOX_SKILLS_SHARED_STORE`
为总闸（空/`off` = 包技能不投放，不探测不推送，**不是**「回退旧投影」）。farm 判定未命中主库时按
`SANDBOX_SKILLS_FALLBACK_MODE`（框架缺省 `push`，2026-11-27 PR #732 起）分流：① store 缺失 / 有目录无
`CURRENT` / 版本不一致（后者受 `SANDBOX_SKILLS_FALLBACK_ON_VERSION_MISMATCH`，缺省 true）→ 默认转
Push-to-Store 降级库 `/tmp/.skills-store`，包技能正常投放（见上文「控制台创建/编辑自动建池」段与
docs/design/sandbox-skills-sync-fallback-design-261127.md）；`=off` 时才 = 降级会话无包技能投放（PR-4b
原行为）。② 端点不可达（`SkillBundleService` 不可用/`ERR-*` 版本 → `degraded_endpoint_down`）与主库探针
失败（`degraded_probe_failed`）无源可推，任何开关下都 = 无包技能投放。③ 推送被护栏拒绝
（`degraded_fallback_too_large` / `_throttled` / `_failed`，含降级库目录非法或与主库冲突）同样 fail-open
回到无包技能。回滚：`SANDBOX_SKILLS_FALLBACK_MODE=off` 即回 PR-4b 降级行为，无需回滚镜像或池模板；旧 tar
投影路径已删，任何开关都不可回退到它。

**总闸默认值（issue #392，2026-11-22）**：agent-framework 缺省已对齐守护 `SKILLSYNC_STORE_DIR`
缺省（均为 `/skills-store`）——按本节步骤 1-4 配置即**零手工 env** 开农场（`SANDBOX_SKILLS_SHARED_STORE`
已入平台 env 模板 sandbox 组，仅表单预填、不经运行时注入）。**显式关闭 = 服务 env 填 `off`**（框架哨兵，
忽略大小写与首尾空白；启动期一条 WARN，包技能不投放）——平台 env 写路径空串=删除（Publish/UpdateEnv/
Republish 出口 `dropEmptyEnv` 兜底 + UpdateEnv 三态「空串=删除」），**「置空」送不出 CM**：键缺席即回落
框架缺省 `/skills-store` 农场照开，勿以置空当作关闸；空串=关闸语义仅保留给直改服务 CM/Deployment env
的部署形态（两者行为一致，共用 `OpenSandboxClientOptions.skillsSharedStoreOff` 判定）。经池 `extraEnv`
覆盖 `SKILLSYNC_STORE_DIR` 的（白名单 `^SKILLSYNC_[A-Z0-9_]+$`，opensandboxproxy.go）**必须同值改服务 env
该键**，两键不对齐 → 主库判定 `degraded_store_missing`，缺省转 push 降级（推送日志 `origin=` 字段指根因，
包技能经降级库照常投放，不 crashloop）；`SANDBOX_SKILLS_FALLBACK_MODE=off` 时才回落为每会话一条
`degraded_store_missing` WARN、无包技能。
存量影响（2026-11-27 起行为变更）：env 固化不含该键、沙箱镜像又未配 syncd（无 `/skills-store`）的服务，
重启后农场自动开启并缺省走 Push-to-Store 降级——包技能正常可用；每个沙箱/版本的**首个会话**一条
`skills fallback push synced` WARN（含 `origin=degraded_store_missing`、体积、耗时），其后命中降级库仅
INFO `skills fallback push store hit`；`skills.farm.decision` 指标 result 为 `fallback_push_synced` /
`fallback_push_hit`。不接受推送降级时服务 env 填 `SANDBOX_SKILLS_FALLBACK_MODE=off`（回 PR-4b：每会话一条
`degraded_store_missing` WARN、无包技能）；要彻底关闸且会话级零日志则填 `SANDBOX_SKILLS_SHARED_STORE=off`
（仅启动期一条 WARN）。两键均为启动期注入（改后滚动重启生效），经服务 env 下发
（`PATCH /services/:id/env`）；`SANDBOX_SKILLS_FALLBACK_MODE` 不在平台配置模板键空间
（`PUT /api/v1/platform-config` 未知键 400）。

## 关键端点

对外入口：

| 入口 | 地址 |
|------|------|
| 统一入口（宿主机 nginx） | http://100.66.1.5:8911 |
| 前端直连 | http://localhost:30881 |
| REST API | http://localhost:30080/api/v1 |
| MCP | http://localhost:30080/mcp |
| 发布助手 Debug 页 | http://127.0.0.1:30080/agent/release-agent/debug |

集群内组件：

| 组件 | 地址 | 用途 |
|------|------|------|
| platform-backend | svc:8080 / NodePort 30880 | REST + MCP |
| platform-frontend | NodePort 30881 | Web UI |
| ingress-nginx | NodePort 30080 | 业务 Agent 入口（router 模式：共享 Ingress /agent → platform-router；host 模式：per-service 域名） |
| platform-router | svc:80（nginx 1.27.1 ×2） | router 模式子路径路由器（`/agent/{short}` 前缀剥离 + X-Forwarded-Prefix 注入，静态泛化配置、发布链路零写入；manifests/platform-router.yaml） |
| oaf-mysql | svc:3306 | 平台元数据 + checkpoint |
| oaf-redis | svc:6379 | session_event 事件流存储（Redis Streams，支撑 durable SSE 多副本续传） |
| 共享 PVC | platform-data (10Gi) | OAF 包存储：`packages/{id}` subPath 只读挂 /config |
| namespace | agent-platform | 全部平台与业务资源 |

## 凭据与敏感配置

| 项 | 值 |
|----|----|
| MySQL（oaf-mysql） | 用户 `oaf` / 密码 `OafPlatform2026`（root 同） |
| LLM | `.env.secrets`（mimo-v2.5） |
| JWT_SECRET（控制台登录签发密钥，2026-10 起） | platform.yaml 默认占位 `oaf-console-jwt-secret-CHANGE-ME`——**生产必须覆盖**（缺失启动 fail-fast；更换即全员重新登录） |
| ADMIN_INIT_USER / ADMIN_INIT_PASSWORD（首个 admin 种子） | 默认 `admin` / `OafConsole2026`——仅 users 表为空时生效；生产环境首登后立即改密（运维侧 → 用户管理 → 重置密码） |

Checkpoint DSN 模板（新发布服务由平台自动派生 per-service 库名，见「运维备忘 4」）：
```
jdbc:mysql://oaf-mysql.agent-platform.svc.cluster.local:3306/oaf_checkpoint?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true
```

评测飞轮外链（可选，前端构建时注入；未配置则控制台隐藏入口）：
```
# frontend 构建参数：NEXT_PUBLIC_EVAL_STUDIO_URL=http://{部署主机}:18400
```

## 运维备忘

1. **更新任一镜像后**：重新 save/import 后必须 `kubectl -n agent-platform rollout restart deployment/<name>`——同名 tag 不会自动触发滚动，且 Ingress 注解由 platform-backend 下发，改注解逻辑后必须重启它再 republish。
2. **platform.yaml 清单 env 变更**（AVAILABLE_IMAGES / INGRESS_HOST 等）：rollout restart **不更新 env**——必须重新 `kubectl apply -f manifests/platform.yaml` 或 `kubectl -n agent-platform set env deploy/platform-backend <K>=<V>`；只改 manifest 不落地会让清单与线上漂移（AVAILABLE_IMAGES 列入 registry 不存在的标签时，「按列表首个候选发布」直接 deploy_failed）。
3. 业务 Pod 的 OAF 包挂载在 `/config`（只读）+ 工作区 `/workspace`（可写）+ 日志目录 `/applog`（可写，规范日志输出，见「五、业务日志规范」）。
4. MCP server 不可达默认不阻断启动（fail-soft）；必需依赖在包内写 `startup.required: true`。
5. **发布多个业务服务时的数据隔离（issue #142 起新发布自动派生）**：Publish 新建服务时自动派生独立 checkpoint 库（`CHECKPOINT_JDBC_URL` 改写为 `{原库}_{k8s 名}` + `createDatabaseIfNotExist=true` 首连自动建库）与 Redis key 前缀（`AGENT_REDIS_PREFIX={k8s 名}:`，仅平台已配置共享 Redis 时）——用户显式配置的值优先于派生；**存量服务不受影响**（env 已固化），收敛需显式改 env 后 republish。**前置授权**：MySQL 账号须能建 `{原库}_%` 模式库——fresh 集群 init.sql 已含 `GRANT ALL ON \`oaf_checkpoint\_%\`.*`；存量集群手工执行一次：
   ```sql
   GRANT ALL ON `oaf_checkpoint\_%`.* TO 'oaf'@'%'; FLUSH PRIVILEGES;
   ```
   未派生的存量默认值（共享 `oaf_checkpoint` 库 + 空 Redis 前缀）多服务沿用仍会互相串数据。
   2026-12-02 起支持 `CHECKPOINT_DB_ISOLATION_MODE=table_prefix`（backend env，默认 `database`=分库派生）：设为 `table_prefix` 时不下分库、改自动注入 `AGENT_DB_TABLE_PREFIX={k8s 名}` 做同库表前缀隔离，适合 MySQL 账号无 `{原库}_%` 建库授权的集群；详见 docs/design/db-table-prefix-isolation-design-261202.md。
6. backend 重启/升级不影响已在跑的业务服务（数据面不经 backend）；唯一边界：发布等待期（`deploying` 状态）重启 backend 会丢后台注册推进，该服务会停在 `deploying`，用 Republish 解救，业务 Pod 不受影响。
7. **共享 PVC 名可配**：`PLATFORM_PVC_NAME`（默认 `platform-data`）决定业务 Pod 与 backend 共用的平台数据卷名——环境已有 PVC 用别的名字时设它（Helm 部署即 `persistence.existingClaim`）；变更后需 republish 才刷到业务 Deployment。
8. **skills-syncd（沙箱技能同步，可选）**：镜像构建/导入 `./scripts/build-skillsync-image.sh`；部署前提与回滚见「五之二 → 4. 技能同步」，排障 runbook 见设计文档 §10.4（docs/design/sandbox-skills-syncd-design-261112.md）。
9. **OpenViking 记忆供给（openviking-memory-integration-design-261116，可选）**：长期记忆/知识/技能迁至 OpenViking 上下文数据库。三凭证分层——root key 仅 backend（建/删 account、per-user key 签发）、account ADMIN key + user seed 经服务 Secret 下发（`OVK_ADMIN_KEY`/`OVK_USER_SEED`，保留键用户不可设）、per-user user key 业务面本地推导（免存储表，Go/Java 同公式同测试向量）。
   - **OpenViking 由外部提供服务**（与外部 MySQL/Redis 同模式，平台不部署）：接入契约 = 服务可达（业务 Pod 网络）+ `server.auth_mode="api_key"` + root key 交 backend + VLM/embedding 供给由外部运维保障（检索热路径依赖 embedding——免费/限速档不可用，实测 50 次/日即 429）
   - 启用：`kubectl -n agent-platform set env deploy/platform-backend OPENVIKING_ENABLED=true OPENVIKING_BASE_URL=<外部服务地址> OPENVIKING_ROOT_API_KEY=<root-key>` 后 rollout restart；三个变量同时配置才生效——`OPENVIKING_ENABLED=false` 即总开关关闭（issue #414：紧急回退/灰度手段，此时即使 URL/RootKey 在位发布链路也完全不感知 OpenViking）；启用后**新发布默认** `AGENT_MEMORY_PROVIDER=openviking`（服务显式 `local` 退出；平台未启用时显式 `openviking` 400 拒绝）；该键由平台自动注入时计入服务 env 64 键上限（创建发布与 `PATCH /services/{id}/env` 同口径），用户自定义键实际最多 63 个
   - 切换：`AGENT_MEMORY_PROVIDER` 发布期固化于服务 env，切换 = PATCH `/services/{id}/env`（含该键）+ 滚动重启；`OVK_SESSION_COMMIT`（会话归档+自动提取，默认 false=逐 turn remember）/`OVK_KNOWLEDGE_IMPORT`/`OVK_SHARED_SKILLS`/`OVK_MCP_SHARED_CONTEXT`（服务级共享检索 MCP）逐服务开关
   - per-user key 签发（Studio/外部 MCP 凭证访问）：`POST /api/v1/admin/services/{id}/memory-keys {"userId":"..."}`（JWT-admin/AUTH_TOKEN），明文一次性返回，同参数幂等；轮换 seed 即作废该服务全部旧 key
   - 存量记忆不迁移（新起点）；服务删除 best-effort 同步删 account（OpenViking 故障不阻断，残留手工清理）；发布期建户失败即发布失败（不留半配置记录）

10. **工具调用观测栈（tool-call-observability-design-261121，可选）**：Prometheus + Grafana 面板（用户侧 /console/observability、运维侧 /admin/observability）。
   - 部署：预置镜像导入 kind（`docker pull prom/prometheus:v2.53.0 && docker pull grafana/grafana:11.1.0 && docker save <两镜像> | sudo ctr -n k8s.io images import`）→ `kubectl apply -f manifests/prometheus.yaml -f manifests/grafana.yaml`；backend `PROMETHEUS_URL` 已在 platform.yaml（指向集群内 `prometheus:9090`），改过 env 的话重新 apply platform.yaml 或 `set env` 后 rollout restart
   - Grafana 访问：无外部入口，`kubectl -n agent-platform port-forward svc/grafana 3000:3000` 后开 http://localhost:3000（admin 凭据改 Secret `oaf-grafana-secret`）；预置仪表盘在 OAF 目录「OAF 工具调用」
   - **抓取发现 = 注解驱动**：业务 Pod 注解由发布链路下发（prometheus.io/scrape/port=9091/path），**存量服务 republish 后才接入**；未接入/离线/零调用在面板「Agent 维度」表显示「无数据」
   - 指标端点 9091 为 framework 管理端口，Service/Ingress 不暴露、不出数据面；验证：`kubectl -n agent-platform exec <agent-pod> -- wget -qO- localhost:9091/actuator/prometheus | grep oaf_tool_calls`
   - 回滚：`kubectl delete -f manifests/grafana.yaml -f manifests/prometheus.yaml`（platform-data 的 prometheus/ subPath 数据保留；backend PROMETHEUS_URL 置空后面板 503 错误态，其余功能不受影响）
11. **时区口径**：UTC 存储 / +08:00 展示，存量升级与 +08:00 旧库迁移见 §三「存量升级提示（时区口径）」。

## 六、业务 Deployment 环境模板（DEPLOYMENT_TEMPLATE，可选）

业务 Agent 的 Deployment 由 platform-backend 内置逻辑构造；部署形态（PVC 名、调度约束、镜像拉取密钥、sidecar 等）可通过可选的 **YAML overlay** 调整，不改 Go 代码。

```bash
# 1) 从示例裁剪出环境的 overlay（只保留要改的字段）
#    完整合并规则/校验不变量/可改项见 backend/templates/deployment-overlay.example.yaml 注释
kubectl -n agent-platform create configmap deployment-template \
  --from-file=overlay.yaml=backend/templates/deployment-overlay.example.yaml

# 2) 挂载给 platform-backend 并设置环境变量
kubectl -n agent-platform patch deploy platform-backend --type='json' -p='[
  {"op":"add","path":"/spec/template/spec/containers/0/volumeMounts/-","value":{"name":"deploy-tpl","mountPath":"/etc/oaf/deployment-template","readOnly":true}},
  {"op":"add","path":"/spec/template/spec/volumes/-","value":{"name":"deploy-tpl","configMap":{"name":"deployment-template"}}},
  {"op":"add","path":"/spec/template/spec/containers/0/env/-","value":{"name":"DEPLOYMENT_TEMPLATE","value":"/etc/oaf/deployment-template/overlay.yaml"}}]'

# 3) 生效与回滚
kubectl -n agent-platform rollout restart deployment/platform-backend   # 新发布/republish 即带 overlay 形态
kubectl -n agent-platform set env deploy/platform-backend DEPLOYMENT_TEMPLATE-  # 回滚=去掉环境变量
```

行为要点：

- **不设置 `DEPLOYMENT_TEMPLATE` = 纯内置构造**，行为与未上此功能前完全一致。
- overlay 按 K8s Strategic Merge Patch 语义合并：`volumes`/`containers` 按 name 子合并（换 PVC 名只写 `claimName` 一个字段），其余内置字段保留；追加容器即新增 sidecar。
- 非法 overlay **启动即失败**（backend CrashLoop，日志指明违例项）；发布期二次校验兜底，违规发布被拒、服务转 error。
- overlay 变更只影响之后 apply 的服务；**存量服务需 republish 或 rollout restart 才滚动到新形态**。

## 七、业务 Ingress 环境模板（INGRESS_TEMPLATE，可选）

每个业务服务的 Ingress 由 platform-backend 内置逻辑构造；需要自定义**域名（host）、对外前缀（path）、TLS、白名单/CORS 类注解**时，可通过可选的 YAML overlay 调整，不改 Go 代码。模式与 §六 完全一致：

```bash
# 1) 从示例裁剪出环境的 overlay
#    合并规则/占位符/校验不变量/完整 rules 抄改样例见 backend/templates/ingress-overlay.example.yaml 注释
kubectl -n agent-platform create configmap ingress-template \
  --from-file=overlay.yaml=backend/templates/ingress-overlay.example.yaml

# 2) 挂载给 platform-backend 并设置环境变量（volume/mount 与 §六 可复用同名资源则跳过）
kubectl -n agent-platform patch deploy platform-backend --type='json' -p='[
  {"op":"add","path":"/spec/template/spec/containers/0/volumeMounts/-","value":{"name":"ingress-tpl","mountPath":"/etc/oaf/ingress-template","readOnly":true}},
  {"op":"add","path":"/spec/template/spec/volumes/-","value":{"name":"ingress-tpl","configMap":{"name":"ingress-template"}}},
  {"op":"add","path":"/spec/template/spec/containers/0/env/-","value":{"name":"INGRESS_TEMPLATE","value":"/etc/oaf/ingress-template/overlay.yaml"}}]'

# 3) 生效与回滚
kubectl -n agent-platform rollout restart deployment/platform-backend   # 新发布/republish 即带 overlay 形态
kubectl -n agent-platform set env deploy/platform-backend INGRESS_TEMPLATE-  # 回滚=去掉环境变量
```

行为要点：

- **不设置 `INGRESS_TEMPLATE` = 纯内置构造**。**模板仅 host 模式可用**（`INGRESS_HOST_SUFFIX` 非空；router 模式无 per-service Ingress，suffix 空 + 模板非空启动即拒）。
- 占位符发布期按服务替换：`{{K8S_NAME}}`（backend 指向 `{{K8S_NAME}}-svc`）；**不得硬编码服务名/metadata.name**（启动探针即拒绝）。
- `annotations`/`labels` 按 key 合并（只写新增项即保留内置注解）；**`rules`/`tls` 写了即整体替换**——写 rules 必须抄完整块（host/path 均为不变量，见 §七之三）。
- 校验不变量（host 模式）：`/` 的 backend 必须指向本服务；每条 path 必须设置 pathType，且 `/`、`/internal`、`/actuator` 必须保持 `pathType: Prefix`；除根路径外仅允许**内部路径排除表** `/internal`、`/actuator`（backend 恒为 `platform-router-svc:80`，两段不得丢失、不得改指本服务）；rule host 恒为 `{K8sName}{后缀}`；SSE 长超时注解必须保留；rewrite-target / use-regex / x-forwarded-prefix 三项必须为空。
- 服务详情展示的**访问地址（Endpoint）自动跟随合并结果**：host 模式取规则 Host 形如 `http(s)://{K8sName}{后缀}/`（不拼端口）。改 host 后 DNS/端口可达性由环境自行保证；环境未终止 TLS 时不要配 TLS。
- 非法 overlay 启动即失败；发布/republish 期违规直接拒绝（Publish 不落库，Republish 保持原状）。存量服务需 republish 才滚动到新形态。

## 七之二、业务路由双模式（INGRESS_HOST_SUFFIX：router / host）

`INGRESS_HOST_SUFFIX` 是业务路由模式的**唯一开关**（subpath-routing-design v2 起，历史 ingress-nginx 注解 rewrite 的 path 模式已删除）：

| `INGRESS_HOST_SUFFIX` | 模式 | 形态 |
|---|---|---|
| 空（默认） | **router** | 不构造 per-service Ingress；统一域名 `/agent/{short}` 子路径由集群内 **platform-router** nginx 承接（§七之三部署），其中 `/agent/{short}/internal`、`/agent/{short}/actuator`（段边界）恒 404；Endpoint = `http://{INGRESS_HOST}:{INGRESS_PORT}/agent/{short}/` |
| 非空 | **host** | per-service Ingress：`host={K8sName}{后缀}`、`path=/`、pathType Prefix，只保留 ssl-redirect 与 proxy 超时注解；**内部路径排除表** `/internal`、`/actuator` 改道 `platform-router-svc` 恒 404（纵深防御，外部表现与 router 模式一致，见下方安全模型）——skills-syncd 内部端点与 actuator 健康/指标的合法消费仅集群内 `oaf-{name}-svc:8100` 直连，不经业务域名暴露 |

> ⚠️ **router 模式启动自检**：suffix 空时 backend 启动即检查 `platform-router-svc` 存在，缺失则 CrashLoop（报错指向 §七之三的 manifest）——先 apply platform-router 再升级 backend。**suffix 空 + `INGRESS_TEMPLATE` 非空同样启动即拒**（router 无 per-service Ingress，模板无处生效）。

**内部端点安全模型**（skills-syncd 内部端点 `/internal/skills/**` 与 actuator `/actuator/**`）：两者均**无鉴权、仅限集群内消费**（合法消费分别为守护经 `SKILLSYNC_BASE_URL` 集群内直连 `oaf-{name}-svc:8100`、D-5 判定打点直连 svc；2026-11-24 去 token 起 `/internal/skills` 与 actuator 同级，只读、内容为已发布技能）。不经业务域名暴露由业务入口排除保证：`/agent/{short}/internal`、`/agent/{short}/actuator`（段边界）恒 404——router nginx 内置排除（§七之三 manifest）与 host 模式 Ingress 排除表同语义（两种模式外部表现一致），应用层 `SemicolonPathRejectFilter` 封死分号矩阵参数绕过。**入口排除是这两个内部路径唯一的对外防线**，改动排除规则须按此对待。

host 模式切换（后缀必须以 `.` 开头、各段 ≤63、叠加最长 K8sName 后总长 ≤253）：

```bash
# ⚠️ 若已配 INGRESS_TEMPLATE，须先把 overlay 内容改成 H1/H2/H3 形态（host 模式样例）
kubectl -n agent-platform set env deploy/platform-backend \
  INGRESS_HOST_SUFFIX=.region-c86-test.test-kzx1.cncb
kubectl -n agent-platform rollout restart deployment/platform-backend
# 回滚：清空后缀并重启；router 模式恢复需 platform-router 已部署（§七之三）
kubectl -n agent-platform set env deploy/platform-backend INGRESS_HOST_SUFFIX-
```

行为要点：

- host 模式的 `INGRESS_CLASS` 留空 = 业务 Ingress 不写 `ingressClassName`，落到集群默认 IngressClass（default-class 标注）；显式给值（默认 `nginx`）则固定。域名后缀须在集群 DNS/证书侧可解析——平台只生成 Ingress 对象，不代管 DNS 与证书。
- **存量服务不做后台批量迁移**：模式切换后经 republish / 重新上线（StartAgain）收敛——host 模式刷 Ingress 形态；router 模式对同名 Ingress「存在即删除」（清理 path 时代残留）——Endpoint 均同步重算落库。残留兜底：`kubectl -n agent-platform delete ingress -l app.kubernetes.io/managed-by=oaf-platform`（排除 `platform-agent-router` 自身）。
- 展示地址（Endpoint）随模式切换：router = `http://{INGRESS_HOST}:{INGRESS_PORT}/agent/{short}/`（与历史 path 模式同形状，前端零改动）；host = `http(s)://{K8sName}{后缀}/`。

## 七之三、platform-router 部署（router 模式必部署；host 模式承接被排除路径）

router 模式的集群内子路径路由器（静态泛化 nginx：正则提服务名 + kube-dns 动态解析 + 原生 rewrite 剥前缀 + `X-Forwarded-Prefix` 注入；配置静态，发布链路零写入、无需 reload）。manifest 内置**内部路径排除**：`/agent/{short}/internal`、`/agent/{short}/actuator`（段边界）恒 404（§七之二安全模型；升级已有集群 = 重新 apply 本 manifest + rollout restart router）。**host 模式同样依赖本 manifest**：per-service Ingress 的内部路径排除表（§七之二）把 `/internal`、`/actuator` 改道 `platform-router-svc`（其 `location /` 恒 404，与 router 模式外部表现一致）——router 缺失时这些路径 503，恒 fail-closed 不暴露内容；切 host 模式前同样先 apply 本 manifest（router 与业务 Service 需同 namespace）。

```bash
# kind 环境先导入镜像
docker pull nginx:1.27.1-alpine && kind load docker-image nginx:1.27.1-alpine --name <集群名>

# 部署 router（ConfigMap + Deployment×2 + Service + 共享 Ingress /agent）
kubectl apply -f manifests/platform-router.yaml
kubectl -n agent-platform rollout status deployment/platform-router --timeout=120s

# 升级窗口（存量 path 模式集群，subpath-routing §4.6）：
# 1) apply 本 manifest（router 就绪；共享 Ingress 与存量业务 Ingress 的 /agent/* 路径
#    重叠期内两条路由终点等价——都到 svc:8100 根路径，无流量错误，仅尽快收敛）
# 2) 更新 platform-backend 镜像 + rollout restart（router 模式激活，启动自检通过）
# 3) 逐服务 republish / startagain：存量 Ingress 被清理、Endpoint 收敛
# 4) 残留兜底：按平台归属 label 批量删业务 Ingress（排除 platform-agent-router）
```

运维注意：

- **已知限制（非 nginx controller 集群）**：共享 Ingress 上的 timeout/ssl-redirect 注解会失效（回落 controller 默认值）——SSE 由 agent-framework 20s 心跳保活（小于常见 60s 读超时）；**长时间无数据的 A2A blocking 请求可能被 controller 默认超时截断**，此类集群需在 controller 侧调大默认超时。
- **命名不变量**：nginx.conf 固化 `oaf-` 前缀、`-svc` 后缀、端口 8100、namespace `agent-platform`——backend 命名规则变更须同步 manifest。
- **路径段为短名**：`/agent/{short}` 的 short 是去 `oaf-` 前缀的短名（与服务详情 Endpoint 落库值一致，如 `oaf-order-agent` → `/agent/order-agent/`）；误用 K8sName（`/agent/oaf-order-agent/`）会解析到不存在的 `oaf-oaf-order-agent-svc` → 502（未知服务语义，非缺陷）。
- router 滚动升级会断其上的 SSE 长连接（`maxUnavailable: 0` 只保新建连接），按运维窗口操作。
- 未知/已删服务返回 502（DNS 解析失败 + 10s 缓存窗口），与历史 ingress 404 语义不同。
