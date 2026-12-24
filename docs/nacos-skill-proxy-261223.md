# nacos-skill-proxy

Nacos **3.2.2** Skill Registry 的 HTTP 代理演示工程（Spring Boot 3.5.8 / Java 17，可直接 `mvn package` 运行）。

> 对外接口的完整说明（参数、响应字段、错误码、调用示例）见独立接口文档：[nacos-skill-proxy-api-261223.md](./nacos-skill-proxy-api-261223.md)。
> 本地一站式部署与验证（含 Nacos 启动、构建运行、实现说明、接口文档与 agent-manager 接入）见：[nacos-skill-proxy-local-deploy-verify-261223.md](./nacos-skill-proxy-local-deploy-verify-261223.md)。

它把 Nacos 控制台的 Skill 查询、详情、版本详情、版本下载接口封装成 4 个统一的 GET 接口：

- 业务参数（`skillName`、`version`、`namespaceId`、`pageNo` 等）全部通过 **query 参数**提交；
- **每次请求必须带上 `username`、`password`**，默认通过 `form-data` 请求体提交（也兼容 `x-www-form-urlencoded` 请求体，或直接放在 query 中）；
- 代理用 `username/password` 登录 Nacos 换取 `accessToken` 并缓存，再调用 Nacos Console API；
- 除下载接口外，统一输出 `{"code":"0","message":"success","data":<Nacos 的 data 内容>}`；
- 下载接口成功时直接返回 ZIP 二进制流（透传 Nacos 的 `Content-Type`、`Content-Disposition` 等响应头），失败时也返回统一 JSON。

---

## 1. 接口清单

| 代理接口（GET） | Nacos 3.2.2 上游接口 | 说明 |
| --- | --- | --- |
| `/api/nacos/ai/skills/list` | `GET /v3/console/ai/skills/list` | 查询 Skill 列表（分页、搜索、排序、过滤） |
| `/api/nacos/ai/skills` | `GET /v3/console/ai/skills` | 查询 Skill 详情（元数据 + 版本摘要列表） |
| `/api/nacos/ai/skills/version` | `GET /v3/console/ai/skills/version` | 查询 Skill 版本详情（含 `skillMd`、`resource`） |
| `/api/nacos/ai/skills/version/download` | `GET /v3/console/ai/skills/version/download` | 下载 Skill 版本 ZIP |

> 为什么选 Console API：这 4 个接口正对应 Nacos 3.2.2 控制台 Skill 管理的读取接口，全部要求登录鉴权，正好匹配“每个请求带 username/password”的要求。
> Nacos 3.2.2 的 Client API 只有 `GET /v3/client/ai/skills`（按 name/version/label/md5 下载 ZIP，匿名可访问），列表/详情只在 Console API 提供（`/v3/client/ai/skills/search` 是 3.3.0 才新增的）。

---

## 2. 统一响应格式

### 2.1 JSON 接口（列表 / 详情 / 版本详情）

成功：

```json
{
  "code": "0",
  "message": "success",
  "data": {
    "total": 1,
    "pageNo": 1,
    "pageSize": 10,
    "skills": [
      {
        "namespaceId": "public",
        "name": "demo-skill",
        "description": "Demo skill used to verify the Nacos 3.2.2 skill proxy",
        "labels": {"latest": "1.0.0"},
        "onlineCnt": 1
      }
    ]
  }
}
```

失败（HTTP 状态码仍为 200，错误码放在 `code` 字段）：

```json
{"code":"20004","message":"resource not found","data":"Skill not found: not-exists-xyz"}
{"code":"400","message":"缺少必填参数: username","data":null}
{"code":"403","message":"User not found! Please check user exist or password is right!","data":null}
```

规则：

| 场景 | code | message | data |
| --- | --- | --- | --- |
| Nacos 返回 2xx 且 business `code=0` | `"0"`（字符串） | Nacos 的 `message` | Nacos 响应中的 `data` 字段 |
| Nacos 返回业务错误或非 2xx | 沿用 Nacos 的 `code`，没有则用 HTTP 状态码 | Nacos 的 `message` | Nacos 响应中的 `data` |
| 代理本地校验失败（缺 username/password、缺必填参数） | `"400"` | 具体原因 | `null` |
| 登录失败 | 沿用 Nacos 登录错误码 / HTTP 状态码 | Nacos 返回信息 | `null` |
| 连不上 Nacos / 超时 / 返回非 ZIP | `"502"` | 具体原因 | `null` |
| 未知异常 | `"500"` | 具体原因 | `null` |

> 说明：`code` 按需求约定为**字符串**（成功为 `"0"`）。所有 JSON 响应（含业务失败）HTTP 状态码统一为 200，调用方以 `code == "0"` 判断成功。

### 2.2 下载接口

- 成功：返回 HTTP 200 + ZIP 二进制，响应头透传 Nacos 的 `Content-Type`（`application/zip;charset=UTF-8`）、`Content-Disposition`、`X-Nacos-Skill-Md5`、`X-Nacos-Skill-Resolved-Version`、`ETag` 等；若上游无 `Content-Disposition` 则补 `attachment;filename=<skillName>-<version>.zip`。
- 失败：返回 JSON 统一响应（`Content-Type: application/json`，HTTP 200，`code != "0"`）。

---

## 3. Nacos 3.2.2 配置（来自官方文档与 3.2.2 源码）

### 3.1 端口与路径规则

| 项目 | 默认值 | 说明 |
| --- | --- | --- |
| 控制台端口 `nacos.console.port` | `8080` | Console UI 与 **Console API**（`/v3/console/**`）、控制台登录（`/v3/auth/user/login`） |
| 控制台 contextPath `nacos.console.contextPath` | 空 | 默认无前缀；若自定义，代理的 `console-context-path` 要填同样值 |
| 服务端 HTTP 端口 | `8848` | Client/Open/Admin API，Server contextPath 默认 `/nacos` |
| gRPC 端口 | `9848` / `9849` | 客户端 / 服务端间通信 |
| 鉴权登录接口 | `POST /v3/auth/user/login` | 表单参数 `username`、`password`，返回 `accessToken`、`tokenTtl`、`globalAdmin`、`username` |
| 携带 token | `Authorization: Bearer <accessToken>` | 官方推荐；也兼容 `accessToken` 参数/请求头 |

本代理对接的是**控制台端口**（默认 8080），这一点最容易踩坑：`/v3/console/ai/skills/**` 和登录接口都走 Console 端口，而不是 8848。

### 3.2 服务端 `application.properties` 关键配置

```properties
# 开启服务端与控制台鉴权（3.2.2 默认鉴权插件为 nacos）
nacos.core.auth.enabled=true
nacos.core.auth.console.enabled=true
nacos.core.auth.system.type=nacos

# token 秘钥：Base64 编码，原文建议 >= 32 字节；集群各节点、Console 必须一致
nacos.core.auth.plugin.nacos.token.secret.key=你的Base64秘钥
# token 有效期（秒），默认 18000
nacos.core.auth.plugin.nacos.token.expire.seconds=18000

# 集群节点间身份标识；单机 standalone 也建议配置，便于从单机切集群
nacos.core.auth.server.identity.key=serverIdentity
nacos.core.auth.server.identity.value=security

# 控制台端口与上下文路径（默认 8080 / 空）
nacos.console.port=8080
nacos.console.contextPath=
```

首次启用鉴权时需要初始化管理员 `nacos` 的密码（控制台首屏也会引导）：

```bash
curl -X POST 'http://127.0.0.1:8080/v3/auth/user/admin?password=nacos123'
```

验证登录：

```bash
curl -X POST 'http://127.0.0.1:8080/v3/auth/user/login' \
  -d 'username=nacos' -d 'password=nacos123'
# => {"accessToken":"eyJ...","tokenTtl":18000,"globalAdmin":true,"username":"nacos"}
```

### 3.3 本地起一个 Nacos 3.2.2（Docker，已实测）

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

# 等待健康检查通过
curl http://127.0.0.1:8080/v3/console/health/readiness
# 初始化管理员密码
curl -X POST 'http://127.0.0.1:8080/v3/auth/user/admin?password=nacos123'
```

---

## 4. 代理工程配置

`src/main/resources/application.yml`：

```yaml
server:
  port: ${SERVER_PORT:18080}

nacos:
  proxy:
    console-base-url: ${NACOS_CONSOLE_BASE_URL:http://127.0.0.1:8080}   # Nacos 控制台地址
    console-context-path: ${NACOS_CONSOLE_CONTEXT_PATH:}               # 控制台 contextPath，默认空
    connect-timeout: 3s
    read-timeout: 20s
    token-expire-skew: 60s                                             # token 提前失效余量
spring:
  servlet:
    multipart:
      enabled: false                # GET 请求的 form-data 凭据由 Controller 手动读取
```

常用启动方式：

```bash
mvn -DskipTests package
java -jar target/nacos-skill-proxy-1.0.0.jar \
  --server.port=18080 \
  --nacos.proxy.console-base-url=http://127.0.0.1:8080
```

---

## 5. 接口参数与调用示例

所有接口：`GET`。
业务参数全部走 URL query 参数；公共字段 `username`（必填）、`password`（必填）默认通过 `form-data` 请求体提交（也兼容 `x-www-form-urlencoded` 请求体，或直接放在 query 中）。
代理只转发下面列出的白名单参数，`username/password` 和未知字段不会传给 Nacos。

### 5.1 查询 Skill 列表 `GET /api/nacos/ai/skills/list`

对应 Nacos `SkillListForm + AiResourceFilterableForm + PageForm`：

| 参数 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `namespaceId` | 否 | `public` | 命名空间 |
| `pageNo` | 否 | `1` | 页码，>= 1 |
| `pageSize` | 否 | `10` | 每页条数，>= 1（未传时代理默认取 10 并传给 Nacos） |
| `skillName` | 否 | - | Skill 名称（配合 `search` 模糊/精确） |
| `search` | 否 | - | `blur` 或 `accurate` |
| `orderBy` | 否 | - | 排序字段，如 `download_count` |
| `owner` | 否 | - | 按归属人过滤 |
| `scope` | 否 | - | `PUBLIC` 或 `PRIVATE` |
| `bizTag` | 否 | - | 业务标签过滤 |

列表成功响应 `data` 字段固定为：`total`（总数，原 `totalCount`）、`pageNo`（页码，原 `pageNumber`）、`pageSize`（入参值，默认 `10`）、`skills`（列表数据，原 `pageItems`）；原 `pagesAvailable` 字段已去掉。

```bash
curl -s -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/list?namespaceId=public&pageNo=1&pageSize=10&skillName=demo&search=blur' \
  -F 'username=nacos' -F 'password=nacos123'
```

### 5.2 查询 Skill 详情 `GET /api/nacos/ai/skills`

对应 Nacos `SkillForm`：

| 参数 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `skillName` | 是 | - | Skill 名称 |
| `namespaceId` | 否 | `public` | 命名空间 |
| `version` | 否 | - | 透传参数，Nacos 详情接口实际按 Skill 维度返回元数据 + 全部版本摘要 |

```bash
curl -s -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills?skillName=demo-skill' \
  -F 'username=nacos' -F 'password=nacos123'
```

返回示例（节选）：

```json
{
  "code": "0",
  "message": "success",
  "data": {
    "namespaceId": "public",
    "name": "demo-skill",
    "description": "Demo skill used to verify the Nacos 3.2.2 skill proxy",
    "enable": true,
    "scope": "PRIVATE",
    "labels": {"latest": "1.0.0"},
    "onlineCnt": 1,
    "versions": [
      {"version": "1.0.0", "status": "online", "author": "nacos", "downloadCount": 0}
    ]
  }
}
```

### 5.3 查询 Skill 版本详情 `GET /api/nacos/ai/skills/version`

| 参数 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `skillName` | 是 | - | Skill 名称 |
| `version` | 是 | - | 版本号（Nacos 3.2.2 源码明确 version 为空报 `PARAMETER_MISSING`） |
| `namespaceId` | 否 | `public` | 命名空间 |

```bash
curl -s -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/version?skillName=demo-skill&version=1.0.0' \
  -F 'username=nacos' -F 'password=nacos123'
```

`data` 中包含 `skillMd`（SKILL.md 全文）与 `resource`（资源文件映射）等。

### 5.4 下载 Skill 版本 ZIP `GET /api/nacos/ai/skills/version/download`

| 参数 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `skillName` | 是 | - | Skill 名称 |
| `version` | 是 | - | 版本号（Nacos 3.2.2 的下载实现复用版本详情，version 必填，不会默认 latest） |
| `namespaceId` | 否 | `public` | 命名空间 |

```bash
curl -s -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/version/download?skillName=demo-skill&version=1.0.0' \
  -F 'username=nacos' -F 'password=nacos123' \
  -D /tmp/skill.headers -o demo-skill.zip
```

成功响应头示例（真实 Nacos 3.2.2 实测）：

```
HTTP/1.1 200
Content-Disposition: attachment;filename=demo-skill.zip
Content-Type: application/zip;charset=UTF-8
Content-Length: 495
```

失败示例（`skillName` 不存在）：

```
HTTP/1.1 200
Content-Type: application/json

{"code":"20004","message":"resource not found","data":"Skill not found: not-exists-xyz"}
```

---

## 6. 关键实现说明

| 位置 | 说明 |
| --- | --- |
| `controller/SkillProxyController` | 4 个 GET 接口；业务参数从 query 读取，`username/password` 手动解析 GET 请求体中的 form-data / x-www-form-urlencoded 字段（query 中也兼容） |
| `service/SkillProxyService` | 凭据校验、必填校验、白名单参数构造、调用 Nacos、401 重试、ZIP 响应组装 |
| `service/NacosAuthService` | 调 `/v3/auth/user/login` 登录；按 `username + SHA-256(password)` 在内存缓存 `accessToken` 到 `tokenTtl - tokenExpireSkew` |
| `client/NacosConsoleClient` | `RestClient` 调用 Nacos，登录走 `application/x-www-form-urlencoded`，业务接口带 `Authorization: Bearer <token>` |
| `service/NacosResponseMapper` | 把 Nacos `{code,message,data}` 映射为 `{code:"0",message,data}`，错误码透传 |
| `exception/GlobalExceptionHandler` | `ProxyException` 与框架异常统一输出 JSON |

几个已处理的细节：

1. **token 缓存**：多个请求只要 `username/password` 相同且 token 未过期就复用，不重复登录；密码不以明文做缓存 key。
2. **401 自动重试**：Nacos 返回 401（token 过期/失效）时清掉该账号缓存，重新登录后重试**一次**。
3. **下载错误降级**：下载接口遇到 Nacos 返回 JSON（错误）时，不会把 JSON 当 ZIP 输出，而是按统一 JSON 响应返回。
4. **响应字段干净**：`ProxyResponse` 只有 `code`、`message`、`data` 三个字段（`isSuccess()` 已加 `@JsonIgnore`）。
5. **参数不走转发透传**：只转发每个接口的白名单参数，避免 `username/password` 泄漏给上游或带入非法参数。

---

## 7. 自动化测试与真实验证

### 7.1 自动化集成测试（不依赖真实 Nacos）

```bash
mvn test
```

> 如果本机访问 Maven Central 受限，可在 `~/.m2/settings.xml` 配置阿里云镜像（`https://maven.aliyun.com/repository/public`），或 `mvn -s <settings.xml> test`。

`SkillProxyIntegrationTest` 用 JDK 内置 `HttpServer` 模拟 Nacos 3.2.2 Console，覆盖 17 个用例：

- 列表/详情/版本详情：业务参数 query 转发白名单、中文 URL 编码、统一响应结构；
- `form-data`、`x-www-form-urlencoded` 两种凭据提交方式，以及全部参数走 query 的方式；
- 缺少 `username`、空白 `password`、必填参数缺失；
- Nacos 业务错误（404/403）映射；
- token 缓存复用、401 后重新登录并只重试一次；
- 下载成功返回 ZIP 及透传响应头、下载失败返回 JSON。

### 7.2 真实 Nacos 3.2.2 实测记录

已用 Docker 启动 `nacos/nacos-server:v3.2.2`（standalone + 鉴权开启），通过 `POST /v3/auth/user/admin` 初始化管理员，上传 `demo-skill.zip` 并发布 `1.0.0` 版本后，用 `curl -X GET ... -F` 逐个验证代理接口：

- `/api/nacos/ai/skills/list`：返回 `{"code":"0", ..., "data":{"total":1,"pageNo":1,"pageSize":10,"skills":[...]}}`，`skillName` 过滤生效；
- `/api/nacos/ai/skills`、`/api/nacos/ai/skills/version`：返回完整元数据 / `skillMd` / `resource`；
- `/api/nacos/ai/skills/version/download`：返回 HTTP 200、`Content-Type: application/zip;charset=UTF-8`、495 字节 ZIP，可正常 `unzip -l` 解出 `SKILL.md` 与 `scripts/hello.sh`；
- 错误密码返回 `{"code":"403","message":"User not found! ...","data":null}`；
- 不存在的 Skill 返回 `{"code":"20004","message":"resource not found","data":"Skill not found: ..."}`，下载接口同样返回 JSON。

`scripts/smoke-test.sh` 封装了上述验证命令，可按环境变量调整后直接执行：

```bash
BASE_URL=http://127.0.0.1:18080 NACOS_USER=nacos NACOS_PASS=nacos123 \
SKILL_NAME=demo-skill VERSION=1.0.0 ./scripts/smoke-test.sh
```

---

## 8. 目录结构

```
nacos-skill-proxy/
├── pom.xml
├── scripts/
│   └── smoke-test.sh
└── src/
    ├── main/
    │   ├── java/com/example/nacosproxy/
    │   │   ├── NacosSkillProxyApplication.java
    │   │   ├── client/
    │   │   │   ├── NacosConsoleClient.java
    │   │   │   └── UpstreamResponse.java
    │   │   ├── config/
    │   │   │   ├── NacosClientConfig.java
    │   │   │   └── NacosProxyProperties.java
    │   │   ├── controller/SkillProxyController.java
    │   │   ├── exception/
    │   │   │   ├── GlobalExceptionHandler.java
    │   │   │   └── ProxyException.java
    │   │   ├── model/
    │   │   │   ├── ProxyResponse.java
    │   │   │   └── SkillApi.java
    │   │   └── service/
    │   │       ├── Credentials.java
    │   │       ├── NacosAuthService.java
    │   │       ├── NacosResponseMapper.java
    │   │       └── SkillProxyService.java
    │   └── resources/application.yml
    └── test/java/com/example/nacosproxy/SkillProxyIntegrationTest.java
```

---

## 9. 常见坑与生产落地建议

1. **端口别填错**：代理需要的是控制台地址（默认 8080），不是 8848。只有需要走 Client API（`/nacos/v3/client/ai/skills`）时才用 8848。
2. **控制台 contextPath**：若 Nacos 配置了 `nacos.console.contextPath`，代理的 `nacos.proxy.console-context-path` 必须同步配置，否则登录接口和 Skill 接口都会 404。
3. **token secret 不一致**：集群节点/Console 的 `nacos.core.auth.plugin.nacos.token.secret.key` 不一致会出现“刚登录就 401”，代理会重试一次后仍失败，需要先核对服务端配置。
4. **官方定位提醒**：Nacos 文档明确说明 Console API 主要服务于控制台页面交互，接口和字段可能随版本升级调整。如果要做长期稳定的自动化集成，建议评估升级到 3.3.x 使用 Client API（如 `/v3/client/ai/skills/search`），或跟进 Admin API。
5. **多实例部署**：当前 token 缓存在单机内存中。多副本部署时每个实例各自登录即可用（Nacos 允许多个 token），但想减少登录次数可换成 Redis 共享缓存。
6. **安全**：`username/password` 每次请求都会经过代理，生产环境务必让代理与调用方之间走 HTTPS / 内网，且不要把密码写进日志；代理本身没有鉴权，建议放在网关后面或加内部鉴权。
7. **超时**：`read-timeout` 默认 20s；Skill 包较大或 Nacos 较慢时按需调大。
8. **按 label / latest 下载**：当前下载走 Console 的版本下载接口，要求明确 `version`。如果业务需要支持 `label`（如 `latest`、`stable`）下载，可在 `SkillProxyService.download` 增加一个分支调用 Client API：`GET {serverBaseUrl}/nacos/v3/client/ai/skills?name=...&label=...`（8848 端口，需额外配置 `server-base-url`）。
9. **大文件**：当前实现会把 ZIP 一次性读入内存（`byte[]`），Skill 包受 Nacos 默认 10MB 上传限制，一般可接受；如果要支持更大包，可改为流式转发（`InputStreamResource`）。

---

## 10. 参考文档

- Nacos Skill 管理（3.2）：https://nacos.io/docs/v3.2/manual/user/ai/skill-registry/
- Nacos 客户端 API（下载 Skill）：https://nacos.io/docs/v3.2/manual/user/open-api/
- Nacos 控制台 API（Skills 管理）：https://nacos.io/docs/v3.2/manual/admin/console-api/
- Nacos 配置访问凭据（登录、accessToken、Bearer）：https://nacos.io/docs/v3.2/manual/user/auth/
- Nacos 控制台手册（端口 8080、contextPath、鉴权）：https://nacos.io/docs/v3.2/manual/admin/console
- Nacos 3.2.2 源码（Skill 接口/表单定义）：
  - `console/src/main/java/com/alibaba/nacos/console/controller/v3/ai/ConsoleSkillController.java`
  - `ai/src/main/java/com/alibaba/nacos/ai/form/skills/admin/SkillForm.java`、`SkillListForm.java`
  - `ai/src/main/java/com/alibaba/nacos/ai/form/skills/client/SkillQueryForm.java`
  - `plugin-default-impl/nacos-default-auth-plugin/.../UserControllerV3.java`、`AbstractAuthenticationManager.java`
