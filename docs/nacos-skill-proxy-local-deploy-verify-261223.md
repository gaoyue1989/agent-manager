# nacos-skill-proxy 本地部署与验证指南

> 本文合并了 `nacos-skill-proxy` 的实现说明、接口文档、本地 Nacos 3.2.2 部署方式，以及接入 `agent-manager`（`nacos-skill-sync` 技能同步）的验证步骤。接口字段的完整版见 [nacos-skill-proxy-api-261223.md](./nacos-skill-proxy-api-261223.md)，工程背景见 [nacos-skill-proxy-261223.md](./nacos-skill-proxy-261223.md)。
>
> 适用对象：第一次在本机搭起「Nacos 3.2.2 → nacos-skill-proxy → agent-manager / nacos-skill-sync」链路的开发者。

---

## 0. 链路总览

```
Nacos 3.2.2 (:8080 Console API，鉴权)
        ▲  POST /v3/auth/user/login  →  Authorization: Bearer <token>
        │  GET /v3/console/ai/skills/list | skills | version | version/download
┌───────┴────────────────────┐
│ nacos-skill-proxy (:18080) │  只读 GET 代理；每次请求由调用方带 username/password
└───────┬────────────────────┘
        │  同步器每轮拉取（只读）
┌───────┴────────────────────┐
│ nacos-skill-sync (集群内)   │  经控制面 /api/v1/admin/skill-sync/runtime 拿源和目标
└───────┬────────────────────┘
        │  POST <target>/skills/batch（写入目标 Agent 服务，进入 S3 技能链路）
        ▼
  目标 Agent 服务（要求 SKILL_STORAGE_TYPE=s3 且 status=running）
```

要点：

- 平台和同步器**不直连 Nacos**，唯一通道是 `nacos-skill-proxy` 的只读接口。
- 代理本身**没有调用方鉴权**，靠网络隔离；不要直接暴露到公网。
- 代理需要的是 Nacos **控制台端口（默认 8080）**，不是 8848 服务端口。
- 同步源统一在平台页面「技能同步 → 同步源」里配置，`nacos-skill-sync` 不再需要 `NACOS_SYNC_PROXY_*` 环境变量。

---

## 1. 本地起一个 Nacos 3.2.2

### 1.1 Docker 启动（standalone + 开启鉴权）

```bash
TOKEN_B64=$(printf '%s' 'my-super-secret-key-for-nacos-322-proxy-demo' | base64)

docker run -d --name nacos-322 \
  -e MODE=standalone \
  -e NACOS_AUTH_ENABLE=true \
  -e NACOS_AUTH_TOKEN="$TOKEN_B64" \
  -e NACOS_AUTH_IDENTITY_KEY=serverIdentity \
  -e NACOS_AUTH_IDENTITY_VALUE=security \
  -e NACOS_AUTH_SYSTEM_TYPE=nacos \
  -p 8080:8080 -p 8848:8848 -p 9848:9848 \
  nacos/nacos-server:v3.2.2
```

> 网络不稳定时可换镜像站，例如本机当前使用的
> `nacos-registry.cn-hangzhou.cr.aliyuncs.com/nacos/nacos-server:v3.2.2`。

### 1.2 端口与鉴权接口

| 项目 | 值 | 说明 |
| --- | --- | --- |
| Console 端口 | `8080` | Console API（`/v3/console/**`）与控制台登录（`/v3/auth/user/login`） |
| Server 端口 | `8848` | Client / Open / Admin API，默认 contextPath `/nacos` |
| gRPC 端口 | `9848` / `9849` | 客户端 / 服务端通信 |
| 登录接口 | `POST /v3/auth/user/login` | 表单 `username`、`password` |
| 登录返回 | `{"accessToken":"...","tokenTtl":18000,"globalAdmin":true,"username":"nacos"}` | `tokenTtl` 默认 18000s |
| 健康检查 | `GET :8080/v3/console/health/readiness` | 返回 `{"code":0,"message":"success","data":"ok"}` |
| 初始化管理员 | `POST :8080/v3/auth/user/admin?password=<PASSWORD>` | 首次启用鉴权时调用 |
| 携带 token | `Authorization: Bearer <accessToken>` | 上游接口鉴权 |

### 1.3 初始化管理员并验证登录

```bash
# 等待健康检查通过
curl http://127.0.0.1:8080/v3/console/health/readiness

# 初始化 nacos 管理员密码（仅首次 / 未设置时）
curl -X POST 'http://127.0.0.1:8080/v3/auth/user/admin?password=<NACOS_PASSWORD>'

# 验证登录
curl -X POST 'http://127.0.0.1:8080/v3/auth/user/login' \
  -d 'username=nacos' --data-urlencode 'password=<NACOS_PASSWORD>'
```

关键服务端配置（`application.properties`，Docker 镜像里对应环境变量）：

```properties
nacos.core.auth.enabled=true
nacos.core.auth.console.enabled=true
nacos.core.auth.system.type=nacos
# Base64，原文建议 >= 32 字节；多节点与 Console 必须一致
nacos.core.auth.plugin.nacos.token.secret.key=<BASE64_TOKEN_SECRET>
nacos.core.auth.plugin.nacos.token.expire.seconds=18000
nacos.core.auth.server.identity.key=serverIdentity
nacos.core.auth.server.identity.value=security
nacos.console.port=8080
nacos.console.contextPath=
```

### 1.4 在 Nacos 里准备技能

- 浏览器打开 `http://127.0.0.1:8080`（控制台）登录后，在 AI → Skills 中创建/上传技能 ZIP 并发布版本；
- 或直接使用已有 Nacos 中已发布（`status=online`）且 `labels.latest` 指向某版本的技能；
- 列表与下载都要求技能存在 **online** 版本；下载时必须显式传 `version`，代理与 Nacos 3.2.2 都不会默认取 `latest`。

> 当前本机（2026-12-23）已运行实例：容器 `nacos-standalone`，镜像
> `nacos-registry.cn-hangzhou.cr.aliyuncs.com/nacos/nacos-server:v3.2.2`，
> `MODE=standalone`、开启鉴权、`NACOS_AUTH_ALLOW_ANONYMOUS_AI_ENABLED=true`，后端 MySQL 存储（库 `nacos`）。
> 控制器/接口地址 `http://127.0.0.1:8080`，server 地址 `http://127.0.0.1:8848/nacos`，
> 账号密码保存在 `agent-manager/.env.secrets` 的 `NACOS_USERNAME` / `NACOS_PASSWORD`。
> `public` 命名空间当前有 175 个技能，可用的验证样例：`webapp-testing`（version `0.0.1`）。

---

## 2. 构建并启动 nacos-skill-proxy

### 2.1 环境要求

- JDK 17+（工程 `java.version=17`）
- Maven 3.9+（或直接用 IDE 构建）

### 2.2 构建与启动

```bash
cd nacos-skill-proxy
mvn -DskipTests package

java -jar target/nacos-skill-proxy-1.0.0.jar \
  --server.port=18080 \
  --nacos.proxy.console-base-url=http://127.0.0.1:8080
```

> 本机当前已在后台运行同一份 jar（进程 PID 2232，监听 `:18080`），无需重复启动。
> 代理跑在宿主机，**没有部署进 kind 集群**；集群内 Pod 通过 `http://host.docker.internal:18080` 访问它
> （本地平台同步源的 `proxyBaseUrl` 就是该地址）。若 Pod 解析不到该域名，需要在 kind 节点容器/集群内补
> `host.docker.internal` → 宿主机网关的映射。

### 2.3 代理配置项（`src/main/resources/application.yml`）

| 配置项 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `server.port` | `SERVER_PORT` | `18080` | 代理监听端口 |
| `nacos.proxy.console-base-url` | `NACOS_CONSOLE_BASE_URL` | `http://127.0.0.1:8080` | Nacos 控制台地址（**8080，不是 8848**） |
| `nacos.proxy.console-context-path` | `NACOS_CONSOLE_CONTEXT_PATH` | 空 | 仅在 Nacos 自定义了 `nacos.console.contextPath` 时配置 |
| `nacos.proxy.connect-timeout` | — | `3s` | 连接 Nacos 超时 |
| `nacos.proxy.read-timeout` | — | `20s` | 读取 Nacos 响应超时，大包慢时调大 |
| `nacos.proxy.token-expire-skew` | — | `60s` | token 提前过期余量 |
| `spring.servlet.multipart.enabled` | — | `false` | 关闭容器自动 multipart 解析，由 Controller 手动读取 GET 请求体凭据 |

启动参数可直接覆盖 yml，例如 `--nacos.proxy.console-base-url=http://127.0.0.1:8080`。

---

## 3. 实现说明

### 3.1 代码结构

```
src/main/java/com/example/nacosproxy/
├── NacosSkillProxyApplication.java
├── client/
│   ├── NacosConsoleClient.java     # RestClient 调 Nacos；登录走 x-www-form-urlencoded，业务接口带 Bearer
│   └── UpstreamResponse.java
├── config/
│   ├── NacosClientConfig.java
│   └── NacosProxyProperties.java
├── controller/SkillProxyController.java   # 4 个 GET 接口；手动解析 GET body 中的凭据
├── exception/
│   ├── GlobalExceptionHandler.java
│   └── ProxyException.java
├── model/
│   ├── ProxyResponse.java
│   └── SkillApi.java
└── service/
    ├── Credentials.java
    ├── NacosAuthService.java        # 登录换 accessToken，按 username+SHA256(password) 内存缓存
    ├── NacosResponseMapper.java     # Nacos {code,message,data} → {code:"0",message,data}
    └── SkillProxyService.java       # 参数校验、白名单转发、401 重试、ZIP 响应组装
```

### 3.2 一次请求的处理链路

1. `SkillProxyController` 接收 GET 请求；业务参数取自 query，`username` / `password` 从 form-data / `x-www-form-urlencoded` 请求体（或 query）读取。
2. `SkillProxyService` 校验凭据与必填参数，只保留该接口白名单内的 query 参数（不会把账号密码或未知字段传给 Nacos）。
3. `NacosAuthService` 按 `username + SHA256(password)` 查内存 token 缓存；未命中或过期则调用 `POST /v3/auth/user/login`。
4. `NacosConsoleClient` 带 `Authorization: Bearer <token>` 调用对应的 Nacos Console API。
5. 若上游返回 401：清掉该账号缓存、重新登录并**重试一次**。
6. `NacosResponseMapper` 把响应映射为 `{code, message, data}`：成功 `code="0"`，错误码透传 Nacos。
7. 列表接口把 `data` 的 `totalCount/pageNumber/pageItems` 重命名为 `total/pageNo/pageSize/skills` 并去掉 `pagesAvailable`；下载接口成功直接返回 ZIP 流，失败返回统一 JSON。

### 3.3 已处理的细节

- token 缓存：同账号复用，密码不以明文作 key。
- 401 自动重试一次，避免 token 临界失效导致调用失败。
- 下载接口上游返回 JSON 错误时不会当 ZIP 输出，而是按统一 JSON 返回。
- `ProxyResponse` 仅含 `code`、`message`、`data` 三个字段。
- 已知限制：ZIP 一次性读入内存（受 Nacos 默认 10MB 上传限制约束，一般够用）；无调用方鉴权；仅支持 GET。

---

## 4. 接口文档

基础信息：地址 `http://127.0.0.1:18080`，全部 `GET`，UTF-8，业务参数走 query。

### 4.1 公共约定

| 公共参数 | 必填 | 位置 | 说明 |
| --- | --- | --- | --- |
| `username` | 是 | form-data（推荐）；兼容 `x-www-form-urlencoded`、query | Nacos 账号 |
| `password` | 是 | 同上 | Nacos 密码 |

- 若 `username/password` 同时在 query 与请求体中，以 query 为准。
- `curl` 调 GET 时用 `-X GET 'http://.../path?...' -F 'username=...' -F 'password=...'`。

统一响应（除下载成功外，**HTTP 状态码一律 200**）：

```json
{"code": "0", "message": "success", "data": {}}
```

`code` 是**字符串**，调用方以 `code == "0"` 判成功。

| 场景 | code | 说明 |
| --- | --- | --- |
| 成功 | `"0"` | `data` 为 Nacos 业务数据 |
| 参数/凭据缺失 | `"400"` | 如 `缺少必填参数: skillName` |
| Nacos 登录失败 | `"403"` | `User not found! Please check user exist or password is right!` |
| 代理路径不存在 | `"404"` | `接口不存在: ...` |
| 方法不支持 | `"405"` | `不支持的请求方法: POST` |
| 调用 Nacos 失败/超时/下载非 ZIP | `"502"` | `调用 Nacos 接口失败: ...` |
| 代理内部错误 | `"500"` | — |
| 其他（如 `"20004"`） | 透传 Nacos 业务码 | 如 `resource not found` |

### 4.2 接口清单与参数

| 接口 | 上游 Nacos 接口 | 允许的 query 参数 | 必填业务参数 |
| --- | --- | --- | --- |
| `GET /api/nacos/ai/skills/list` | `/v3/console/ai/skills/list` | `namespaceId`、`pageNo`、`pageSize`、`skillName`、`search`、`orderBy`、`owner`、`scope`、`bizTag` | 无 |
| `GET /api/nacos/ai/skills` | `/v3/console/ai/skills` | `namespaceId`、`skillName`、`version` | `skillName` |
| `GET /api/nacos/ai/skills/version` | `/v3/console/ai/skills/version` | `namespaceId`、`skillName`、`version` | `skillName`、`version` |
| `GET /api/nacos/ai/skills/version/download` | `/v3/console/ai/skills/version/download` | `namespaceId`、`skillName`、`version` | `skillName`、`version` |

默认值：`namespaceId=public`、`pageNo=1`、`pageSize=10`（未传时按 10 转发）；`search` 支持 `blur` / `accurate`。

### 4.3 各接口说明

**列表** `GET /api/nacos/ai/skills/list`  
`data` 字段：`total`、`pageNo`、`pageSize`、`skills[]`（含 `namespaceId`、`name`、`description`、`labels`、`onlineCnt`、`downloadCount`、`scope`、`enable` 等）。

**详情** `GET /api/nacos/ai/skills`  
`data` 为技能元数据 + `versions[]` 版本摘要（`version`、`status`、`author`、`commitMsg`、`createTime`、`updateTime`、`downloadCount` 等）。

**版本详情** `GET /api/nacos/ai/skills/version`  
`data` 额外包含 `skillMd`（`SKILL.md` 全文）与 `resource`（资源文件名 → 内容映射）。

**下载** `GET /api/nacos/ai/skills/version/download`  
成功：HTTP 200 + ZIP 二进制，透传 `Content-Type: application/zip;charset=UTF-8`、`Content-Disposition`、`X-Nacos-Skill-Md5`、`X-Nacos-Skill-Resolved-Version`、`ETag` 等头；缺少 `Content-Disposition` 时补 `attachment;filename=<skillName>-<version>.zip`。失败：统一 JSON（`Content-Type: application/json`），调用方先判断 Content-Type 或解析 `code`。

### 4.4 curl 示例

```bash
BASE=http://127.0.0.1:18080
AUTH=(-F username=nacos -F "password=$NACOS_PASSWORD")

# 列表
curl -sS -X GET "$BASE/api/nacos/ai/skills/list?namespaceId=public&pageNo=1&pageSize=5&skillName=webapp-testing" "${AUTH[@]}"

# 详情
curl -sS -X GET "$BASE/api/nacos/ai/skills?namespaceId=public&skillName=webapp-testing" "${AUTH[@]}"

# 版本详情
curl -sS -X GET "$BASE/api/nacos/ai/skills/version?namespaceId=public&skillName=webapp-testing&version=0.0.1" "${AUTH[@]}"

# 下载
curl -sS -o /tmp/webapp-testing.zip -D /tmp/webapp-testing.headers -w 'http=%{http_code} type=%{content_type} size=%{size_download}\n' \
  -X GET "$BASE/api/nacos/ai/skills/version/download?namespaceId=public&skillName=webapp-testing&version=0.0.1" "${AUTH[@]}"
unzip -l /tmp/webapp-testing.zip
```

---

## 5. 本地验证步骤

### 5.1 运行冒烟脚本（推荐）

`scripts/smoke-test.sh` 会依次验证：列表 → 详情 → 版本详情 → 下载 ZIP → 错误密码（403）→ 缺必填参数（400）。

```bash
cd nacos-skill-proxy
BASE_URL=http://127.0.0.1:18080 \
NACOS_USER=nacos NACOS_PASS='<NACOS_PASSWORD>' \
SKILL_NAME=webapp-testing VERSION=0.0.1 \
./scripts/smoke-test.sh
```

预期：4 个接口均 `code="0"`，下载得到可解压的 ZIP（约 9.7KB，含 `webapp-testing/SKILL.md` 等）；错误密码返回 `code="403"`，缺 `version` 返回 `code="400"`。

### 5.2 自动化集成测试（不依赖真实 Nacos）

```bash
cd nacos-skill-proxy
mvn test
```

`SkillProxyIntegrationTest` 用 JDK 内置 `HttpServer` 模拟 Nacos 3.2.2 Console，覆盖 17 个用例（参数转发白名单、两种凭据提交方式、缺参/错误码映射、token 缓存与 401 重试、下载成功/失败等）。Maven 访问中央仓库受限时，在 `~/.m2/settings.xml` 配置阿里云镜像。

### 5.3 接入 agent-manager（可选，端到端验证）

1. **代理可被集群访问**：前提是 `nacos-skill-proxy` 在宿主机 `:18080` 运行，且集群 Pod 能访问 `host.docker.internal:18080`（本机当前已通）。
2. **准备目标 Agent 服务**：该服务的 `env` 需要 `SKILL_STORAGE_TYPE=s3` 且服务 `status=running`（只有 `storageType=s3 && running && baseUrl 非空` 的服务才会进入同步器的 `/runtime` 目标列表）。
3. **在平台配置同步源**：登录控制台 →「技能同步」→ 同步源，新增/编辑：
   - `proxyBaseUrl`：本机 kind 环境填 `http://host.docker.internal:18080`
   - `namespace`：如 `public`
   - `username` / `password`：Nacos 账号
   - `proxyTimeout`：如 `30s`
   - 目标服务：勾选第 2 步准备好且已配置 S3 的服务
   - 每个同步源单独保存。
4. **同步器配置**（`manifests/nacos-skill-sync-deployment.yaml`，当前已默认）：
   - `NACOS_SYNC_CONTROL_URL=http://platform-backend.agent-platform.svc.cluster.local:8080`
   - `NACOS_SYNC_CONTROL_TOKEN`（Secret `nacos-skill-sync` 的 `control-auth-token`）
   - `NACOS_SYNC_APPLY=true`、`NACOS_SYNC_ALLOWLIST=*`、`NACOS_SYNC_EVICT=false`
   - `NACOS_SYNC_INTERVAL`、`NACOS_SYNC_ROUND_TIMEOUT` 按技能总量调大（当前 `300s` / `600s`）
   - 不再配置 `NACOS_SYNC_PROXY_*`（页面配置优先；这些环境变量仅作兜底）
5. **观察结果**：

```bash
# 同步器日志
kubectl -n agent-platform logs -l app.kubernetes.io/name=nacos-skill-sync --tail=50

# 关键日志示例
# action=config_applied source=1 gateReason=control revision=...
# action=round_summary targets=1 skills=175 hits=169 pushed=0 blocked=0 failed=6 skipped=0 ...
```

成功标准：日志出现 `action=pushed`，目标服务接口能列出同步后的技能：

```bash
curl -sS http://127.0.0.1:30080/agent/<k8s-name>/skills
```

> 已知现象：上游部分技能（如 `xlsx`、`docx`、`pptx` 等）在 Nacos 侧打包异常，代理返回 `code=30000`，
> 同步日志记为 `action=push_failed`，不影响其他技能；`smoke-test.sh` 请选用能正常下载的技能（如 `webapp-testing`）。

---

## 6. 常见问题

| 现象 | 原因 / 处理 |
| --- | --- |
| 登录或 Skill 接口 404 | 填了 8848 而不是 Console 8080；或 Nacos 配了 `console.contextPath` 而代理未同步 `console-context-path` |
| 刚登录就 401、重试后仍失败 | Nacos 各节点/Console 的 `token.secret.key` 不一致，核对服务端配置 |
| `{"code":"403","message":"User not found!..."}` | 账号不存在或密码错误 |
| `{"code":"400","message":"缺少必填参数: ..."}` | 缺少 `username`/`password` 或接口必填业务参数（如下载缺 `version`） |
| `{"code":"502",...}` | Nacos 不可达/超时，或下载返回的不是 ZIP；检查 Nacos 健康检查与 `read-timeout` |
| 下载得到 JSON 却被当 ZIP 保存 | 先判断 `Content-Type` 或解析 `code`，HTTP 200 不代表业务成功 |
| 某些 GET 客户端/网关不支持带 body | 把 `username/password` 放 query（注意内网/日志暴露风险） |
| 技能名含中文或空格 | 参数需 URL 编码 |
| 同步器无写入 | 检查目标服务是否 `SKILL_STORAGE_TYPE=s3`、是否 `running`、页面是否勾选为目标服务；看同步器日志 `gateReason` / `no_targets` / `not_allowlisted` |
| 写入返回 403 `read_only` | 目标容器内 `/config/skills` 只读，需包目录存在 `skills/` 子目录（新建包平台已预建） |

---

## 7. 参考

- 接口文档：[nacos-skill-proxy-api-261223.md](./nacos-skill-proxy-api-261223.md)
- 工程说明与设计背景：[nacos-skill-proxy-261223.md](./nacos-skill-proxy-261223.md)
- 平台侧同步器：`agent-manager/nacos-skill-sync/`（`nacos-skill-sync/README.md`）
- 平台侧设计文档：`agent-manager/docs/design/nacos-skill-sync-design-261222.md`、`nacos-skill-sync-changes-261222.md`
- Nacos 文档：Skill Registry（3.2）、Console API、鉴权（accessToken / Bearer）
- 当前本机联调环境信息：`agent-manager/.env.secrets`（`NACOS_CONSOLE_URL`、`NACOS_SERVER_URL`、`NACOS_USERNAME`、`NACOS_PASSWORD`）
