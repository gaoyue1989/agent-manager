# oaf-agent — OAF 业务 Agent 业务面 chart

OAF 服务发布平台**跨集群导出发布**的生产侧交付 chart（设计 [cross-cluster-export-design.md](../../docs/design/cross-cluster-export-design.md) §6，实施契约 [cross-cluster-export-contract.md](../../docs/implementation/cross-cluster-export-contract.md) §6）。与控制面 chart `charts/oaf-platform` **完全独立、自包含**：

- 不引用平台任何对象（共享 PVC、共享路由器、平台 backend、平台默认配置表，见设计 §6 自包含红线）；
- namespace 一律 `.Release.Namespace`（不硬编码，release 名与 `-n` 由部署方指定）；
- MySQL/Redis/OTel/沙箱/S3 地址与凭据、`imagePullSecrets`、路由 host、已存在 PVC、技能存储形态全部来自 values；
- 不创建 PV/PVC/ServiceAccount，不建库；
- 生产 4 件套 = **本 chart + values.yaml + agent-framework 基础镜像 + OAF 配置镜像**（后两者由导出链路构建直推，见设计 §5）。

## 模板清单

| 模板 | 产物 | 说明 |
|------|------|------|
| `deployment.yaml` | `{fullname}` | initContainer `inject-oaf`（image.oaf 注入 `/config`，见「持久化」）+ 主容器 agent（image.base）+ `/health:8100` 探针 + `HOST_NAME` downward API 注入 |
| `service.yaml` | `{fullname}-svc` | ClusterIP:8100；无 sessionAffinity（多副本横向扩展语义与单集群一致） |
| `ingress.yaml` | `{fullname}` | `ingress.enabled=true` 时渲染 host 模式 Ingress（见「路由」）；内置内部路径排除表 |
| `blocked-backend.yaml` | `{fullname}-blocked` | 内部路径排除表的 backend：无 selector = 无 endpoints 占位 Service，命中排除表的请求恒 503（fail-closed）；与 Ingress 同开关 |
| `configmap.yaml` | `{fullname}-env` | values.env（非敏感 env，空值剔除）；首行挂载渲染期校验 `oaf-agent.validate` |
| `secret.yaml` | `{fullname}-env-secret` | values.secretEnv（敏感 env，stringData） |

envFrom 两源与平台发布链路同序：**服务 Secret `{fullname}-env-secret` 在前、CM `{fullname}-env` 在后**（后引用者覆盖同名键）。

## 数据库与 ServiceAccount

- **不初始化数据库**：checkpoint 库与账号须在部署前建好，连接信息经 `env.CHECKPOINT_JDBC_URL`、`secretEnv.CHECKPOINT_USERNAME` / `CHECKPOINT_PASSWORD` 提供，chart 不含任何建库逻辑。
- **不创建 ServiceAccount**：业务 Pod 无 K8s API 依赖，Pod 落 namespace `default` SA，并以 Pod 级 `automountServiceAccountToken: false` 禁止投影 token（issue #232）。

## 路由

### host 模式 Ingress（`ingress.enabled=true`，默认）

`host={fullnameOverride}{ingress.hostSuffix}`、path `/`、pathType Prefix，仅 `ssl-redirect=false` 与 `proxy-read/send-timeout=3600`，无 rewrite 注解（与平台 host 模式不变量一致）。`ingress.className` 可配；`ingress.tls` 取布尔或表形态 `{enabled, secretName}`，`enabled=true` 时 `secretName` 必填。

**内部路径排除（issue #351，语义对齐平台 `objects.go` hostModeBlockPathList）**：`/internal`（skills-syncd 端点，无鉴权）与 `/actuator`（健康 + Micrometer 指标，无鉴权）不经业务 Ingress 对外暴露（仅集群内访问）——改道 `{fullname}-blocked` 无 endpoints 占位 Service，恒 **503 fail-closed**。无尾斜杠 Prefix 同时盖住裸 `/actuator` 发现页。

### 外部 nginx 接管（`ingress.enabled=false`）

子路径等路由形态由生产环境单独配置的 nginx 承接：chart 不渲染 Ingress 与 `{fullname}-blocked`，也不要求 `ingress.hostSuffix`。nginx 须集群内可达（Service 为 ClusterIP），并直连 `{fullname}-svc.<namespace>:8100`。单个 agent 的接线如下，指令语义与平台路由器 `manifests/platform-router.yaml` 的业务 location 一致：

```nginx
# http 块：有 Upgrade 头 → upgrade，否则空串（SSE 长连接语义不变）
map $http_upgrade $connection_upgrade { default upgrade; "" ""; }

# server 块：排除 location 必须先于业务 location 声明（正则按声明顺序首匹配）
location ~ "^/agent/travel-agent(/|$)(internal|actuator)(/|;|$)" { return 404; }
location ~ ^/agent/travel-agent(/|$) {
    rewrite ^/agent/travel-agent/?(.*)$ /$1 break;             # 剥前缀
    proxy_pass http://travel-agent-svc.<namespace>.svc.cluster.local:8100;
    proxy_set_header Host              $http_host;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Prefix /agent/travel-agent;   # agent-framework 前缀感知的输入契约
    proxy_http_version 1.1;
    proxy_set_header Upgrade    $http_upgrade;                  # WebSocket 升级透传
    proxy_set_header Connection $connection_upgrade;
    proxy_buffering off;                                        # SSE 不缓冲
    proxy_request_buffering off;                                # 上传直透
    proxy_read_timeout 3600s;                                   # A2A blocking / SSE 长对话
    proxy_send_timeout 3600s;
}
```

绕过 chart Ingress 后，`/internal`、`/actuator` 的排除由 nginx 承担（分号矩阵参数变体一并封死，口径同 issue #391）；鉴权由环境自理。

## 持久化

chart 不创建任何 PV/PVC。仅启用 S3 技能托管（`skillsStorage.type=s3`）时系统技能可变；未启用 S3 技能模式（含 `persistence.existingClaim` PVC 模式）时主容器 `/config` 均以只读挂载、系统技能严格不可变。两种持久化形态**二选一**，同时开启会被渲染期校验拒绝：

| 形态 | 开关 | `/config` | 技能可改 | 多副本一致 |
|------|------|-----------|----------|------------|
| S3 技能托管 | `skillsStorage.type=s3` | Pod 本地 emptyDir（放开只读以支持 `/config/skills` 子挂载），重建即重拷 | 可变：`/config/skills` 挂可写 emptyDir，S3 为事实源，统一 `merge` 策略 | MySQL `skill_revision` 轮询 + S3；业务 Pod 零 PVC |
| 已存在 PVC | `persistence.existingClaim` | PVC 子路径，initContainer 播种一次，**主容器只读** | 不可变（运行时禁止上传/编辑/删除系统技能） | 共享卷（RWX，或同节点 RWO） |

两者都未开启时：`/config` 为只读 emptyDir（技能只读），`/data/files` 为 Pod 本地 emptyDir。

### S3 技能托管（`skillsStorage.type=s3`）

设计见 [s3-skill-storage-design-261202.md](../../docs/design/s3-skill-storage-design-261202.md)。业务 Pod 不挂 PVC，卷布局：

| 挂载点 | 卷 | 说明 |
|--------|----|------|
| `/config` | Pod 本地 emptyDir | initContainer 从 `image.oaf` 拷入并预建 `/config/skills`（非 S3 模式保持只读） |
| `/config/skills` | 可写 emptyDir `skills-cache` | S3 的本地缓存：启动时从 S3 拉取，之后按 MySQL `skill_revision` 轮询同步 |
| `skillsStorage.stagingDir` | 只读 emptyDir `skills-staging` | initContainer 拷入包内技能；运行时据此按策略 B 把**新增**技能合并上传 S3（不覆盖运行期修改、不复活已删技能） |

- **env 要求**（渲染期校验）：`SKILL_STORAGE_TYPE=s3` 与 `skillsStorage.type` 双向一致；`OAF_PACKAGE_VERSION`（包版本，变化即视为真发版）与 `SKILL_STORAGE_S3_PREFIX`（按服务唯一隔离）必填；设了 `SKILL_STAGING_DIR` 就须与 `skillsStorage.stagingDir` 一致。S3 连接缺省复用 `FILE_STORAGE_S3_ENDPOINT` / `_ACCESS_KEY` / `_SECRET_KEY` / `_BUCKET`（bucket 缺省 `agent-files`），可用同名的 `SKILL_STORAGE_S3_*` 覆盖；若 AK 无 `s3:GetBucketLocation` 权限（如 Ceph RGW），可显式设置 `FILE_STORAGE_S3_REGION` / `SKILL_STORAGE_S3_REGION`（如 `us-east-1`）跳过探测。 线上统一使用默认 `SKILL_UPGRADE_POLICY=merge`（OAF 发包仅新增未存在技能，修改通过接口写 S3）；未启用 S3 技能模式时（含 `persistence.existingClaim` PVC 模式）主容器 `/config` 均以只读挂载，系统技能严格不可变。
- **技能管理**：运行时管理 API（上传 / 删除 / 启停）可用，启停状态落 MySQL `skill_state`；包内技能随发版由运行时合并进 S3，无需运维手动合并。
- **上传文件**：`/data/files` 为 Pod 本地 emptyDir（Pod 重建即丢）；需要保留时给服务配 `FILE_STORAGE_TYPE=s3` 与 `FILE_STORAGE_S3_PREFIX`（按服务唯一隔离，与 `SKILL_STORAGE_S3_PREFIX` 共桶时不得重叠或嵌套）。

### 已存在 PVC（`persistence.existingClaim`）

无 S3 的环境使用的形态（`skillsStorage.type` 保持 `local`）。同一 PVC 以两个 subPath 挂进 Pod：

| 挂载点 | PVC 内子路径 | 说明 |
|--------|--------------|------|
| `/config` | `persistence.config.subPath` | OAF 包目录，initContainer 播种可写、主容器**只读** |
| `/data/files` | `persistence.files.subPath` | 用户上传目录，可写 |

- **两个 subPath 均必填**，且互不相同、互不嵌套（渲染期校验）——留空即挂 PVC 根，必然把另一目录套进来。
- **播种一次**：initContainer 仅在包目录为空时把 `image.oaf` 的内容拷入；之后 PVC 为准，再次部署 / 升级不覆盖，清空目录即恢复包内基线。包内技能、配置的后续变更需运维手动合并。
- **系统技能不可变**：主容器 `/config` 以只读挂载，运行时管理 API（上传 / 编辑 / 删除系统技能）返回 `403 read_only`，Debug 页对应按钮自动禁用；如需运行时修改系统技能，请改用 S3 技能托管模式。
- **属主**：基础镜像以非 root `appuser` 运行（当前为 1000:1000），而播种由 initContainer 写盘（`image.oaf` 为 busybox 基底，默认 root）。把 `podSecurityContext` 设为与基础镜像运行用户一致（`runAsUser` / `runAsGroup` / `fsGroup`），运行时写 `/data/files` 才可用。
- **子路径目录必须由运维预建，并对运行用户可写**：目录缺失时 kubelet 以 root 属主创建（`fsGroup` 不生效），initContainer 播种失败、新 Pod 停在 `Init:Error`，滚动升级不前滚、旧 Pod 继续服务。
- **多副本**：默认 `replicas: 2`，各副本挂同一 PVC——PVC 须为 RWX，或用 `nodeSelector` 把副本约束到同一节点后使用 RWO。

`/workspace`、`/applog` 恒为 Pod 本地 emptyDir（可丢弃 / 可重建，对齐平台业务 Pod 形态）；正确性状态落 MySQL checkpoint / Redis。

## values 必填项

| 键 | 必填 | 说明 |
|----|------|------|
| `fullnameOverride` | ★ | 对象名基底（DNS-1123 小写串、≤55 字符，保证 `{fullname}-blocked` ≤63）；导出渲染恒写入 |
| `image.base` | ★ | agent-framework 基础镜像完整引用 |
| `image.oaf` | ★ | OAF 配置镜像完整引用（busybox 基底 + tar 层挂载点 `/oaf/`） |
| `env` / `secretEnv` | 可空 map | 空时 CM/Secret 仍渲染（空对象），保 envFrom 引用不悬空；须含平台保留键 `AGENT_CONFIG_DIR=/config`、`AGENT_WORKSPACE_DIR=/workspace`、`SERVER_HOST=0.0.0.0`、`SERVER_PORT="8100"` |
| `skillsStorage.type` | 缺省 local | `local`（技能落包目录）或 `s3`（S3 技能托管：`/config/skills` 挂可写 `emptyDir`、包内技能经 `skillsStorage.stagingDir` 合并上传 S3；与 `persistence.existingClaim` 互斥），详见「持久化」 |
| `ingress.enabled` | 缺省 true | true 时 `ingress.hostSuffix` 必填（以 `.` 开头）；false 时路由交外部 nginx |
| `persistence.existingClaim` | 缺省空 | 空 = emptyDir；非空时挂已存在 PVC（S3 技能托管未开启时可用），`config.subPath` 与 `files.subPath` 均必填，见「持久化」 |
| `nodeSelector` / `podSecurityContext` | 缺省空 map | K8s Pod spec 同名字段原样透传 |
| `imagePullSecrets` / `resources` / `replicas`（缺省 2）/ `podAnnotations` | 可选 | — |

渲染期 `oaf-agent.validate` 守卫（缺值 / 非法值 `helm install` 直接失败）：fullname 格式与长度、镜像两必填、configInjection.mode、env.AGENT_CONFIG_DIR 与 configInjection.dir 一致、AGENT_WORKSPACE_DIR 必填且不在包目录下、skillsStorage.type 合法且与 env.SKILL_STORAGE_TYPE 双向一致（s3 时 OAF_PACKAGE_VERSION 与 SKILL_STORAGE_S3_PREFIX 必填、SKILL_STAGING_DIR 与 stagingDir 一致）、env.FILE_STORAGE_TYPE=s3 时 env.FILE_STORAGE_S3_PREFIX 必填且同桶不得与 SKILL_STORAGE_S3_PREFIX 重叠或嵌套、S3 技能托管与 PVC 互斥、replicas ≥1、ingress hostSuffix 与 tls secretName、persistence 两个 subPath 必填 / 不同 / 不嵌套。

## 与导出 values 的关系

backend 导出链路（`backend/internal/service/exportvalues.go`）默认按 `0.2.0` 契约渲染 `values.yaml`，可直接用于本 chart 安装：`fullnameOverride`、`image.*`、`imagePullSecrets`、`env` / `secretEnv`、`configInjection`、`ingress.enabled` / `ingress.hostSuffix` / `ingress.tls`、`skillsStorage.*`（服务 env 含 `SKILL_STORAGE_TYPE=s3` 时写出）、`replicas`、`podAnnotations` 均与本 chart 对齐：

- 导出单默认 `chartVersion` 为 `0.2.0`；仅显式指定 `<0.2.0` 的历史导出单会生成 `ingress.mode`、`ingress.pathPrefix`、`mysql.createDatabase`（本 chart ≥0.2.0 会自动忽略这些旧键）；
- 导出单为 `ROUTING_MODE=router` 时，`values.yaml` 已直接写出 `ingress.enabled: false`，可直接 `helm install` 而无需在覆盖文件里手动关闭 Ingress；
- 开启了 S3 技能托管的服务，导出 values 自带 `skillsStorage.type: s3` 与补齐的 `OAF_PACKAGE_VERSION` / `SKILL_STORAGE_S3_PREFIX`——生产覆盖文件**不要**再给这类服务设 `persistence.existingClaim`（互斥，校验报错会指明）；
- 建库不再由 chart 承担，部署前须已建好 checkpoint 库（导出预览给出的 `{基库}_{short}`）。

## 部署示例

```bash
# 生产覆盖文件 prod-overlay.yaml（PVC 模式——服务未开启 S3 技能托管时可用；另有调度、路由开关等 chart 级配置）
cat > prod-overlay.yaml <<'EOF'
persistence:
  existingClaim: oaf-agents-data
  config:  { subPath: agents/travel-agent/config }
  files:   { subPath: agents/travel-agent/files }
podSecurityContext: { runAsUser: 1000, runAsGroup: 1000, fsGroup: 1000 }
nodeSelector: { kubernetes.io/os: linux }
EOF

# 导出单下载的 values.yaml 叠加覆盖文件安装（手写 values 时须自带平台保留键四件）
helm upgrade --install travel-agent /path/to/charts/oaf-agent \
  -n prod-agents \
  -f values.yaml -f prod-overlay.yaml

# 自检（NOTES.txt 有完整清单）
kubectl -n prod-agents rollout status deploy/travel-agent
curl -s -H 'Host: travel-agent.prod.example.cn' http://<ingress 入口>/.well-known/agent-card.json | head
```

CI 渲染全量对象用占位值见 `ci-values.yaml`（charts-ci 的 helm template 消费）。

## 运维须知

- **imagePullPolicy=IfNotPresent**：同 tag 覆盖推送不会在已缓存节点生效——请使用新 tag。
