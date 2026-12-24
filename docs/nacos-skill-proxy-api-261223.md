# nacos-skill-proxy 接口文档

Nacos 3.2.2 Skill Registry 代理服务的对外 HTTP 接口说明。代理将 Nacos 控制台的 Skill 查询、详情、版本详情、版本下载 4 个接口封装为统一的 GET 接口，并在每次请求时使用调用方传入的 `username` / `password` 登录 Nacos、换取并缓存 `accessToken`。

## 1. 基础信息

| 项目 | 说明 |
| --- | --- |
| 服务地址（示例） | `http://127.0.0.1:18080` |
| 请求方法 | 全部为 `GET` |
| 业务参数位置 | URL query 参数 |
| 鉴权凭据 | 每次请求必须携带 `username`、`password`，通过 `form-data` 请求体提交（也兼容 `application/x-www-form-urlencoded` 请求体，或直接放在 query 中） |
| 字符编码 | UTF-8（中文参数需 URL 编码） |
| 响应格式 | 除下载成功外，统一为 JSON：`{"code":"0","message":"success","data":...}` |
| 上游依赖 | Nacos 3.2.2 Console API（默认 `http://127.0.0.1:8080`） |

启动代理示例：

```bash
cd nacos-skill-proxy
java -jar target/nacos-skill-proxy-1.0.0.jar \
  --server.port=18080 \
  --nacos.proxy.console-base-url=http://127.0.0.1:8080
```

> 本地完整部署与验证流程（Nacos 3.2.2 启动、构建、冒烟脚本、接入 agent-manager）见 [nacos-skill-proxy-local-deploy-verify-261223.md](./nacos-skill-proxy-local-deploy-verify-261223.md)；工程实现说明见 [nacos-skill-proxy-261223.md](./nacos-skill-proxy-261223.md)。

## 2. 接口列表

| 序号 | 接口 | 说明 |
| --- | --- | --- |
| 1 | `GET /api/nacos/ai/skills/list` | 查询 Skill 列表（分页、搜索、排序、过滤） |
| 2 | `GET /api/nacos/ai/skills` | 查询 Skill 详情（元数据 + 版本摘要列表） |
| 3 | `GET /api/nacos/ai/skills/version` | 查询 Skill 版本详情（含 `skillMd`、`resource`） |
| 4 | `GET /api/nacos/ai/skills/version/download` | 下载 Skill 版本 ZIP 包 |

## 3. 公共约定

### 3.1 公共请求参数

以下两个参数所有接口均**必填**，由代理用于登录 Nacos，不会透传给上游：

| 参数 | 必填 | 位置 | 说明 |
| --- | --- | --- | --- |
| `username` | 是 | form-data 请求体（推荐）；兼容 x-www-form-urlencoded 请求体、query | Nacos 账号 |
| `password` | 是 | form-data 请求体（推荐）；兼容 x-www-form-urlencoded 请求体、query | Nacos 密码 |

说明：

- 业务参数从 URL query 读取；代理仅转发每个接口文档中列出的白名单参数，未知参数会被忽略。
- 若 `username` / `password` 同时出现在 query 和请求体中，以 query 为准。
- 使用 `curl` 调 GET 接口时，用 `-X GET 'http://.../path?a=b' -F 'username=...' -F 'password=...'` 即可把凭据以 multipart 请求体发送。

### 3.2 统一响应结构

```json
{
  "code": "0",
  "message": "success",
  "data": {}
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `code` | string | 响应码，`"0"` 表示成功；非 `"0"` 表示失败，沿用 Nacos 错误码或 HTTP 状态码 |
| `message` | string | 响应信息，成功时为 `success` 或 Nacos 返回的 message |
| `data` | any | 业务数据，内容为 Nacos 响应中的 `data`；失败时可能为 `null` 或 Nacos 的错误详情 |

约定：

- `code` 为**字符串**，调用方以 `code == "0"`（字符串比较）判断成功。
- 所有 JSON 响应（包括业务失败、参数错误）HTTP 状态码均为 **200**，错误信息看 `code` / `message`。
- 下载接口成功时返回 ZIP 二进制流，不使用上述 JSON 结构；失败时仍返回统一 JSON。

### 3.3 通用错误码

| code | 含义 | 典型 message |
| --- | --- | --- |
| `"0"` | 成功 | `success` |
| `"400"` | 请求参数错误：缺少 `username` / `password`、缺少必填业务参数、不支持的 Content-Type | `缺少必填参数: skillName`、`缺少必填参数: password` |
| `"403"` | Nacos 登录失败（账号或密码错误） | `User not found! Please check user exist or password is right!` |
| `"404"` | 请求的代理接口路径不存在 | `接口不存在: /api/skill/list` |
| `"405"` | 请求方法不支持（例如用 POST 调用） | `不支持的请求方法: POST` |
| `"502"` | 调用 Nacos 失败：连接失败、超时、下载返回内容不是 ZIP | `调用 Nacos 接口失败: ...` |
| `"500"` | 代理内部错误 | `代理内部错误: ...` |
| 其他（如 `"20004"`） | 透传的 Nacos 业务错误码 | 如 `resource not found` |

---

## 4. 接口详情

### 4.1 查询 Skill 列表

`GET /api/nacos/ai/skills/list`

对应 Nacos 上游接口：`GET /v3/console/ai/skills/list`

#### 请求参数

公共参数：`username`、`password`（见 3.1）。

业务参数（query，均可选）：

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `namespaceId` | string | 否 | `public` | 命名空间 ID |
| `pageNo` | int | 否 | `1` | 页码，>= 1 |
| `pageSize` | int | 否 | `10` | 每页条数，>= 1；**未传时代理默认按 10 传给 Nacos** |
| `skillName` | string | 否 | - | Skill 名称，配合 `search` 精确或模糊匹配 |
| `search` | string | 否 | - | 匹配方式：`blur`（模糊）或 `accurate`（精确） |
| `orderBy` | string | 否 | - | 排序字段，如 `download_count` |
| `owner` | string | 否 | - | 按归属人过滤 |
| `scope` | string | 否 | - | 可见范围：`PUBLIC` 或 `PRIVATE` |
| `bizTag` | string | 否 | - | 业务标签过滤 |

#### 请求示例

```bash
# 分页查询全部
curl -sS -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/list?namespaceId=public&pageNo=1&pageSize=10' \
  -F 'username=nacos' -F 'password=nacos123'

# 按名称模糊搜索
curl -sS -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/list?namespaceId=public&skillName=brand&search=blur' \
  -F 'username=nacos' -F 'password=nacos123'
```

#### 响应示例

```json
{
  "code": "0",
  "message": "success",
  "data": {
    "total": 174,
    "pageNo": 1,
    "pageSize": 10,
    "skills": [
      {
        "namespaceId": "public",
        "name": "brand-guidelines",
        "description": "Applies Anthropic's official brand colors and typography ...",
        "updateTime": 1797808444000,
        "owner": "-",
        "enable": true,
        "bizTags": null,
        "from": "github.com/anthropics/skills",
        "scope": "PUBLIC",
        "labels": {
          "latest": "0.0.1"
        },
        "editingVersion": null,
        "reviewingVersion": null,
        "onlineCnt": 1,
        "downloadCount": 6
      }
    ]
  }
}
```

#### 响应字段说明（`data`）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `total` | long | 符合条件的总记录数（由 Nacos `totalCount` 重命名） |
| `pageNo` | int | 当前页码（由 Nacos `pageNumber` 重命名） |
| `pageSize` | int | 每页条数，取值与入参一致；未传时为 `10` |
| `skills` | array | Skill 列表（由 Nacos `pageItems` 重命名） |
| `skills[].namespaceId` | string | 命名空间 ID |
| `skills[].name` | string | Skill 名称 |
| `skills[].description` | string | Skill 描述 |
| `skills[].updateTime` | long | 最近更新时间（毫秒时间戳） |
| `skills[].owner` | string | 归属人 |
| `skills[].enable` | boolean | 是否启用 |
| `skills[].bizTags` | array / null | 业务标签 |
| `skills[].from` | string | 来源（如 GitHub 仓库地址） |
| `skills[].scope` | string | 可见范围：`PUBLIC` / `PRIVATE` |
| `skills[].labels` | object | 版本标签映射，如 `{"latest": "0.0.1"}` |
| `skills[].editingVersion` | string / null | 编辑中的版本 |
| `skills[].reviewingVersion` | string / null | 审核中的版本 |
| `skills[].onlineCnt` | int | 已上线版本数量 |
| `skills[].downloadCount` | int | 下载次数 |

> 原 Nacos 响应中的 `pagesAvailable` 字段已去掉。

---

### 4.2 查询 Skill 详情

`GET /api/nacos/ai/skills`

对应 Nacos 上游接口：`GET /v3/console/ai/skills`

#### 请求参数

公共参数：`username`、`password`（见 3.1）。

业务参数（query）：

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `skillName` | string | 是 | - | Skill 名称 |
| `namespaceId` | string | 否 | `public` | 命名空间 ID |
| `version` | string | 否 | - | 透传参数；详情接口按 Skill 维度返回，包含该 Skill 的版本摘要列表 |

#### 请求示例

```bash
curl -sS -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills?namespaceId=public&skillName=brand-guidelines' \
  -F 'username=nacos' -F 'password=nacos123'
```

#### 响应示例

```json
{
  "code": "0",
  "message": "success",
  "data": {
    "namespaceId": "public",
    "name": "brand-guidelines",
    "description": "Applies Anthropic's official brand colors and typography ...",
    "updateTime": 1797808444000,
    "owner": "-",
    "enable": true,
    "bizTags": null,
    "from": "github.com/anthropics/skills",
    "scope": "PUBLIC",
    "labels": {
      "latest": "0.0.1"
    },
    "editingVersion": null,
    "reviewingVersion": null,
    "onlineCnt": 1,
    "downloadCount": 6,
    "versions": [
      {
        "version": "0.0.1",
        "status": "online",
        "author": "-",
        "commitMsg": "Applies Anthropic's official brand colors ...",
        "createTime": 1782348401000,
        "updateTime": 1797808444000,
        "publishPipelineInfo": null,
        "downloadCount": 6
      }
    ]
  }
}
```

#### 响应字段说明（`data`）

基础字段（`namespaceId`、`name`、`description`、`updateTime`、`owner`、`enable`、`bizTags`、`from`、`scope`、`labels`、`editingVersion`、`reviewingVersion`、`onlineCnt`、`downloadCount`）同 4.1 列表项，另增加：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `versions` | array | 该 Skill 的版本摘要列表 |
| `versions[].version` | string | 版本号 |
| `versions[].status` | string | 版本状态，如 `online`、`editing`、`reviewing` |
| `versions[].author` | string | 版本作者 |
| `versions[].commitMsg` | string | 提交说明 |
| `versions[].createTime` | long | 创建时间（毫秒时间戳） |
| `versions[].updateTime` | long | 更新时间（毫秒时间戳） |
| `versions[].publishPipelineInfo` | object / null | 发布流水线信息 |
| `versions[].downloadCount` | int | 该版本下载次数 |

---

### 4.3 查询 Skill 版本详情

`GET /api/nacos/ai/skills/version`

对应 Nacos 上游接口：`GET /v3/console/ai/skills/version`

#### 请求参数

公共参数：`username`、`password`（见 3.1）。

业务参数（query）：

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `skillName` | string | 是 | - | Skill 名称 |
| `version` | string | 是 | - | 版本号；Nacos 3.2.2 实现中 version 不能为空，不会默认取 `latest` |
| `namespaceId` | string | 否 | `public` | 命名空间 ID |

#### 请求示例

```bash
curl -sS -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/version?namespaceId=public&skillName=brand-guidelines&version=0.0.1' \
  -F 'username=nacos' -F 'password=nacos123'
```

#### 响应示例（节选）

```json
{
  "code": "0",
  "message": "success",
  "data": {
    "namespaceId": "public",
    "name": "brand-guidelines",
    "description": "Applies Anthropic's official brand colors and typography ...",
    "skillMd": "---\nname: brand-guidelines\ndescription: Applies Anthropic's official brand colors ...\n---\n...",
    "resource": {
      "LICENSE__txt": {
        "name": "LICENSE.txt",
        "type": "",
        "content": "Apache License\nVersion 2.0, January 2004\n..."
      }
    }
  }
}
```

#### 响应字段说明（`data`）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `namespaceId` | string | 命名空间 ID |
| `name` | string | Skill 名称 |
| `description` | string | Skill 描述 |
| `skillMd` | string | `SKILL.md` 文件全文（含 YAML front matter） |
| `resource` | object | 资源文件映射；key 为文件标识（如 `LICENSE__txt` 对应 `LICENSE.txt`），value 为资源对象 |
| `resource.<key>.name` | string | 资源文件名，如 `LICENSE.txt` |
| `resource.<key>.type` | string | 资源类型，可能为空字符串 |
| `resource.<key>.content` | string | 资源文件内容 |

---

### 4.4 下载 Skill 版本 ZIP

`GET /api/nacos/ai/skills/version/download`

对应 Nacos 上游接口：`GET /v3/console/ai/skills/version/download`

#### 请求参数

公共参数：`username`、`password`（见 3.1）。

业务参数（query）：

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `skillName` | string | 是 | - | Skill 名称 |
| `version` | string | 是 | - | 版本号；Nacos 3.2.2 下载实现复用版本详情，version 必填，不会默认取 `latest` |
| `namespaceId` | string | 否 | `public` | 命名空间 ID |

#### 请求示例

```bash
curl -sS -X GET 'http://127.0.0.1:18080/api/nacos/ai/skills/version/download?namespaceId=public&skillName=brand-guidelines&version=0.0.1' \
  -F 'username=nacos' -F 'password=nacos123' \
  -D /tmp/skill.headers -o /tmp/brand-guidelines.zip
```

#### 成功响应

- HTTP 状态码：`200`
- Body：ZIP 文件二进制流（`unzip -l` 可正常解压出 `SKILL.md` 及资源文件）

响应头（透传 Nacos，缺失时由代理补齐部分头）：

| 响应头 | 说明 |
| --- | --- |
| `Content-Type` | 默认 `application/zip;charset=UTF-8` |
| `Content-Length` | ZIP 字节数 |
| `Content-Disposition` | 附件文件名，如 `attachment;filename=brand-guidelines.zip`；上游未返回时由代理生成 `attachment;filename=<skillName>-<version>.zip` |
| `X-Nacos-Skill-Md5` | Skill 版本 MD5 |
| `X-Nacos-Skill-Resolved-Version` | 实际解析到的版本号 |
| `ETag` | 上游返回的 ETag |
| `Cache-Control` | 上游返回的缓存头 |

响应头示例：

```
HTTP/1.1 200
Content-Type: application/zip;charset=UTF-8
Content-Disposition: attachment;filename=brand-guidelines.zip
Content-Length: 5312
```

#### 失败响应

下载失败（参数缺失、登录失败、Skill 或版本不存在、上游异常等）不返回 ZIP，而是返回统一 JSON（HTTP 200，`Content-Type: application/json`）：

```json
{
  "code": "20004",
  "message": "resource not found",
  "data": "Skill not found: not-exists-xyz"
}
```

```json
{
  "code": "400",
  "message": "缺少必填参数: version",
  "data": null
}
```

调用方应先判断 `Content-Type`（或 `code` 字段），只有 `Content-Type` 为 ZIP 类型时才按文件保存。

---

## 5. 调用注意事项

1. **`code` 是字符串**：成功判断请用 `code == "0"`，不要与数字 `0` 比较。
2. **HTTP 200 不代表业务成功**：代理所有 JSON 响应（含错误）HTTP 状态码都是 200，需检查 `code`。
3. **GET 请求携带请求体**：`username/password` 走 form-data 请求体是 GET + body 的非典型用法，部分 HTTP 客户端/网关可能不支持或不转发 GET 请求体；这种情况下可把 `username/password` 直接放到 query 参数中（注意密码会出现在 URL 与访问日志中，仅建议内网临时使用）。
4. **中文参数**：`skillName` 等包含中文时需 URL 编码（curl 可用 `--data-urlencode` 配合 `-G`，或预先编码）。
5. **仅支持 GET**：用 POST 调用会返回 `{"code":"405","message":"不支持的请求方法: POST","data":null}`；访问不存在的路径返回 `{"code":"404","message":"接口不存在: ...","data":null}`。
6. **代理不做本地缓存**：除 Nacos `accessToken` 按账号缓存外，所有列表/详情/下载请求都会实时请求 Nacos；Nacos 返回 401 时代理会自动清缓存、重新登录并重试一次。
7. **下载包大小**：代理将 ZIP 一次性读入内存返回，受 Nacos 默认 10MB 上传限制约束，适合常规大小的 Skill 包。

## 6. 参数白名单汇总

| 接口 | 允许的 query 参数 | 必填业务参数 |
| --- | --- | --- |
| `GET /api/nacos/ai/skills/list` | `pageNo`、`pageSize`、`namespaceId`、`skillName`、`search`、`orderBy`、`owner`、`scope`、`bizTag` | 无 |
| `GET /api/nacos/ai/skills` | `namespaceId`、`skillName`、`version` | `skillName` |
| `GET /api/nacos/ai/skills/version` | `namespaceId`、`skillName`、`version` | `skillName`、`version` |
| `GET /api/nacos/ai/skills/version/download` | `namespaceId`、`skillName`、`version` | `skillName`、`version` |

白名单之外的字段（含公共凭据 `username`、`password`）不会转发给 Nacos。
