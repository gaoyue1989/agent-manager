# oaf-agent — OAF 业务 Agent 业务面 chart

OAF 服务发布平台**跨集群导出发布**的生产侧交付 chart（设计 [cross-cluster-export-design.md](../../docs/design/cross-cluster-export-design.md) §6，实施契约 [cross-cluster-export-contract.md](../../docs/implementation/cross-cluster-export-contract.md) §6）。与控制面 chart `charts/oaf-platform` **完全独立、自包含**：

- 不引用平台任何对象（共享 PVC、共享路由器、平台 backend、平台默认配置表，见设计 §6 自包含红线）；
- namespace 一律 `.Release.Namespace`（不硬编码，release 名与 `-n` 由部署方指定）；
- MySQL/Redis/OTel/沙箱地址、`imagePullSecrets`、路由 host、已存在 PVC 全部来自 values；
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

## 持久化（只挂已存在 PVC）

chart 不创建任何 PV/PVC。未配置 `persistence.existingClaim` 时，`/config` 与 `/data/files` 为 Pod 本地 emptyDir（`/config` 只读，Pod 重建即重拷）。配置后同一 PVC 以两个 subPath 挂进 Pod：

| 挂载点 | PVC 内子路径 | 说明 |
|--------|--------------|------|
| `/config` | `persistence.config.subPath` | OAF 包目录，可写 |
| `/data/files` | `persistence.files.subPath` | 用户上传目录，可写 |

- **播种一次**：initContainer 仅在包目录为空时把 `image.oaf` 的内容拷入；之后 PVC 为准，再次部署 / 升级不覆盖，清空目录即恢复包内基线。包内技能、配置的后续变更需运维手动合并。
- **原位修改生效方式**：`skills/` 运行时每轮推理重扫，下一轮对话生效；`AGENTS.md`、`mcp-configs/` 改后需在集群内执行 `POST /admin/reload?scope=auto`；`plugins/` 需重启 Pod。
- **属主**：基础镜像以非 root `appuser` 运行（当前为 1000:1000），而播种由 initContainer 写盘（`image.oaf` 为 busybox 基底，默认 root）。把 `podSecurityContext` 设为与基础镜像运行用户一致（`runAsUser` / `runAsGroup` / `fsGroup`），运行时管理 API（上传 / 删除 / 启停技能）与写 `/data/files` 才可用。
- **子路径目录必须由运维预建，并对运行用户可写**：目录缺失时 kubelet 以 root 属主创建（`fsGroup` 不生效），initContainer 播种失败、新 Pod 停在 `Init:Error`，滚动升级不前滚、旧 Pod 继续服务。
- **多副本**：默认 `replicas: 2`，各副本挂同一 PVC——PVC 须为 RWX，或用 `nodeSelector` 把副本约束到同一节点后使用 RWO。
- 两个 subPath 不能都为空、相同或互相嵌套（渲染期校验）。

`/workspace`、`/applog` 恒为 Pod 本地 emptyDir（可丢弃 / 可重建，对齐平台业务 Pod 形态）；正确性状态落 MySQL checkpoint / Redis。

## values 必填项

| 键 | 必填 | 说明 |
|----|------|------|
| `fullnameOverride` | ★ | 对象名基底（DNS-1123 小写串、≤55 字符，保证 `{fullname}-blocked` ≤63）；导出渲染恒写入 |
| `image.base` | ★ | agent-framework 基础镜像完整引用 |
| `image.oaf` | ★ | OAF 配置镜像完整引用（busybox 基底 + tar 层挂载点 `/oaf/`） |
| `env` / `secretEnv` | 可空 map | 空时 CM/Secret 仍渲染（空对象），保 envFrom 引用不悬空；须含平台保留键 `AGENT_CONFIG_DIR=/config`、`AGENT_WORKSPACE_DIR=/workspace`、`SERVER_HOST=0.0.0.0`、`SERVER_PORT="8100"` |
| `skillsStorage.type` | 缺省 local | `local`（默认，`/config` 只读）或 `s3`（`/config/skills` 挂载可写 `emptyDir`，`initContainer` 同步包内技能到 `skillsStorage.stagingDir` 供策略 B 合并上传 S3；为 `s3` 时 `oaf-agent.validate` 要求 `env.SKILL_STORAGE_TYPE=s3`、`env.OAF_PACKAGE_VERSION` 与 `env.SKILL_STORAGE_S3_PREFIX` 均非空） |
| `ingress.enabled` | 缺省 true | true 时 `ingress.hostSuffix` 必填（以 `.` 开头）；false 时路由交外部 nginx |
| `persistence.existingClaim` | 缺省空 | 空 = emptyDir；非空时挂已存在 PVC，`config.subPath` 与 `files.subPath` 见「持久化」 |
| `nodeSelector` / `podSecurityContext` | 缺省空 map | K8s Pod spec 同名字段原样透传 |
| `imagePullSecrets` / `resources` / `replicas`（缺省 2）/ `podAnnotations` | 可选 | — |

渲染期 `oaf-agent.validate` 守卫（缺值 / 非法值 `helm install` 直接失败）：fullname 格式与长度、镜像两必填、configInjection.mode、env.AGENT_CONFIG_DIR 与 configInjection.dir 一致、AGENT_WORKSPACE_DIR 必填且不在包目录下、replicas ≥1、ingress hostSuffix 与 tls secretName、persistence 两个 subPath 的空 / 相同 / 嵌套。

## 与导出 values 的关系

backend 导出链路（`backend/internal/service/exportvalues.go`）渲染的 values.yaml 直接可用：`fullnameOverride`、`image.*`、`imagePullSecrets`、`env` / `secretEnv`、`configInjection`、`ingress.hostSuffix` / `ingress.tls`、`replicas`、`podAnnotations` 均被本 chart 消费。其中仍会写出的 `ingress.mode`、`ingress.pathPrefix`、`mysql.createDatabase` 是 chart 0.1.0 时代的键，本 chart（≥0.2.0）忽略：

- 导出单为 `ROUTING_MODE=router` 时 values 不含 `ingress.hostSuffix`，直接安装会被渲染期校验拒绝——在生产覆盖文件里设 `ingress.enabled=false`；
- 导出单的 chart 版本标签默认仍是 `0.1.0`，与本 chart 配套时下单手填 `0.2.0`；
- 建库不再由 chart 承担，部署前须已建好 checkpoint 库（导出预览给出的 `{基库}_{short}`）。

## 部署示例

```bash
# 生产覆盖文件 prod-overlay.yaml（PVC、调度、路由开关等 chart 级配置）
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
