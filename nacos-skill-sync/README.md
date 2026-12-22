# nacos-skill-sync

把同步源配置所选 Nacos namespace 下的**全部技能**经 `nacos-skill-proxy` 的只读接口发现并拉取，再经目标服务既有的 `POST /skills/batch` 写入口注入 S3 托管链路。每轮先 `GET /api/nacos/ai/skills/list` 分页列出该 namespace 的全部技能，再按 `labels.latest`（缺失时回退最高 online 版本）解析版本并追新。目标服务来自同步源配置的 `targetServices`，游标由控制面 `nacos_skill_cursor` 持有。

- 单一用途、零第三方依赖（纯 stdlib）、独立镜像、单副本 Deployment。
- 写入闸门只由环境变量控制：`NACOS_SYNC_APPLY` + `NACOS_SYNC_ALLOWLIST`（支持 `服务/*`）+ `NACOS_SYNC_EVICT`；页面不可开关。
- 上游只有代理：任何情况下不直连 Nacos（只经代理的 3 个只读接口：`skills` 详情、`skills/list` 列表、`version/download` 下载）。
- 发现失败/列表不完整一律中止本轮且零副作用（fail-closed）。

## 配置

| env | 默认 | 说明 |
|---|---|---|
| `NACOS_SYNC_PROXY_BASE_URL` | — | 代理基址，必须 `http(s)://`；**可选兜底**：为空时不报错，等控制面页面配置；两者都没有则进 idle 轮 |
| `NACOS_SYNC_PROXY_USERNAME` | — | 代理侧 Nacos 只读账号；与 baseUrl/口令三者缺任一 → 无兜底（idle） |
| `NACOS_SYNC_PROXY_PASSWORD` | — | 代理侧账号口令；**永不入日志、永不入 query** |
| `NACOS_SYNC_NAMESPACE` | `public` | 同步命名空间**单值**（不再有 per-binding 覆盖）；空串取 `public`，不退出 |
| `NACOS_SYNC_PROXY_TIMEOUT` | `30s` | 对代理的单请求超时；**必须 > 20s**，否则配置非法退出 1（仅 env 兜底生效时用到） |
| `NACOS_SYNC_CONTROL_URL` | — | backend 基址，必填 |
| `NACOS_SYNC_CONTROL_TOKEN` | — | `Authorization: Bearer` 令牌（与 backend `AUTH_TOKEN` 同值），必填 |
| `NACOS_SYNC_INTERVAL` | `60s` | 轮次间隔，≥ 10s |
| `NACOS_SYNC_JITTER` | `10s` | 轮前随机抖动 `0..jitter` |
| `NACOS_SYNC_ROUND_TIMEOUT` | `120s` | 单轮上限（含全部 HTTP），超时按本轮中止处理 |
| `NACOS_SYNC_TIMEOUT` | `30s` | 对 backend 与目标服务的单请求超时 |
| `NACOS_SYNC_APPLY` | `false` | 全局写开关 |
| `NACOS_SYNC_ALLOWLIST` | `""` | 逗号分隔的 `service/skill`、`service/*`（该服务全部技能）或整体 `*`；死条目 `*/skill`、`*/*` 在启动期直接报非法。`apply=true` 但白名单为空 → 仍 dry-run |
| `NACOS_SYNC_EVICT` | `false` | 仅当技能从**完整**列表中消失、且 `APPLY&&ALLOWLIST` 命中并有平台侧 `appliedName` 时才 `DELETE /skills/{name}` |
| `NACOS_SYNC_MAX_BATCH` | `20` | 单批 zip 数上限，1..20 |
| `NACOS_SYNC_MAX_BATCH_BYTES` | `33554432` | 单批合计字节上限 |
| `NACOS_SYNC_MAX_ZIP_BYTES` | `20971520` | 单包上限（zipcheck 闸） |
| `NACOS_SYNC_HTTP_ADDR` | `:9090` | `/healthz` + `/metrics` 监听地址（`ONCE=true` 不监听） |
| `NACOS_SYNC_ONCE` | `false` | 跑一轮即退出（CronJob / e2e）；本轮失败退出码 1 |
| `NACOS_SYNC_LOG` | `stderr` | `stderr` 或可写文件路径 |

校验顺序：逐个变量合法性（`invalid configuration: ...`，退出 1）；`NACOS_SYNC_CONTROL_URL` / `NACOS_SYNC_CONTROL_TOKEN` 必填（拿不到控制面就永远拿不到配置），`NACOS_SYNC_PROXY_*` 三项可选。启动日志只打 `hasProxyCreds=<bool> proxyUserLen=N`，不打印用户名与口令。`NACOS_SYNC_ALLOWLIST` 非法条目（如 `*/skill`、`*/*`）启动即退出 1。

## 运行时配置

同步源的连接四元组（baseUrl / namespace / username / password）+ 超时以**页面配置为准**：`/admin/skill-sync` 页面保存 → backend 落 `nacos_skill_sync_config`（口令加密）→ 同步器每轮开头拉一次 `GET /api/v1/admin/skill-sync/runtime`（`config` + `targets` 一次取回，`schemaVersion=2`，`targets[]` 只含 `service/shortName/workspaceId/baseUrl/storageType/syncEnabled`，**不再有 `skills`**）。

目标服务列表来自同步源配置的 `targetServices`（页面多选，1..20 个，去重且必须存在）。同步器对每个可用 target 应用同一份"发现结果"（全量技能），Detail 在同一轮内按 `namespace|name` 缓存，多 target 复用。

target 可用性：`/runtime` 只下发 `syncEnabled=true` 的目标（`storageType=s3` 且服务 `running` 且有 `baseUrl`），未就绪/非 s3 的目标在 backend 侧已过滤、不会出现在 runtime（`GET /targets?includeDisabled=1` 仍可见，仅页面展示用）。`skipped_not_s3` 只在 target 确实出现在 runtime 但不可用时命中（防御分支，不调 Detail/Download），以及目标服务返回 `403` 只读档（`read_only`）的批次。

| 项 | 语义 |
|---|---|
| 优先级 | 页面配置（存在则整组生效）> env（整组兜底）> idle；不做逐字段混用 |
| 生效延迟 | ≤ `NACOS_SYNC_INTERVAL` + `NACOS_SYNC_JITTER`（默认约 70s）；不改 env、不重启 Pod |
| 热更新 | 配置指纹（baseUrl/username/password/namespace/timeout 的哈希）变化才重建代理客户端；日志 `action=config_applied gateReason=<control\|env> revision=<configVersion> namespace=<生效 ns>`。env 兜底在启动期已建好客户端，故首轮 env 路径不重复打 `config_applied`（生效配置见启动日志 `proxyBase= hasProxyCreds=`） |
| 页面配置非法 | **本轮 fail-closed**：不调代理、不写游标、不回落 env；日志 `action=config_invalid`、`upstream_total{result="config"}`、`cycle_total{result="error"}` |
| runtime 拉取失败（网络 / 5xx / 解码） | **本轮中止** + 退避，且**不沿用上一轮的有效配置** |
| runtime 404 / 405 | 视为「控制面不提供页面配置」→ 走 env 兜底（无 env 则 idle）；同时回落 `GET /targets` 取目标，升级窗口与旧 backend 下继续可用 |
| 无页面配置 + 无 env | **idle 轮**：零代理调用、零游标写入、进程不退出；日志 `action=config_missing`、`cycle_total{result="idle"}` |
| 写闸 | `NACOS_SYNC_APPLY` / `ALLOWLIST` / `EVICT` 与调度参数**仍只由 env 决定**，页面不可写 |

页面配置的密钥材料在 backend 侧：`SKILL_SYNC_SECRET_KEY`（未配置时回退 `AUTH_TOKEN` → `JWT_SECRET`）。**轮换**任一者后已存密文不可解 → `/runtime` 返回 500 → 同步器 fail-closed（日志 `action=config_invalid` 或 runtime 错误），页面仍能读到脱敏视图，重存一次口令即可恢复。

只读端点约定：`GET /config` 永不返回口令（只 `passwordConfigured`）；`GET /runtime` 是唯一返回明文的端点，仅同步器消费。

## 全量发现与追新

每轮在拉完游标之后、任何写动作之前，调用 `GET /api/nacos/ai/skills/list`（`namespaceId/pageNo/pageSize`，凭据同样只在 multipart body）分页枚举整个 namespace：

- 契约：`{"code":"0","message":"ok","data":{"total":N,"pageNo":p,"pageSize":s,"skills":[...]}}`；列表项不含 `versions`，是否启用看 `enable`，追新看 `labels`。
- 常量：`listPageSize=100`、`listMaxPages=200`、`listMaxSkills=20000`（当前 174 个技能 → 2 页）。
- 完整性校验（任一不满足 → `ErrListIncomplete` → 本轮中止）：`total` 非负且各页一致、`pageNo` 回显等于请求页、`pageSize>0` 且 `len(skills)<=pageSize`、技能名非空去重、未收满 `total` 时出现空页 → 违例、累计条数超过 `total`（含 `total=0` 却返回条目）→ 违例、超过页数/技能数上限。
- 结果按技能名排序后交给每个 target。

版本解析（`ResolveLatest`）：

1. `enable=false` → 直接 `blocked`（`gateReason=disabled`，**不调 Detail**）。
2. `labels.latest` 存在 → 必须命中某个 `versions[]`（否则 `version_missing`），且该版本 `status=online`（否则 `status_<status>`）。
3. `labels.latest` 缺失 → 取所有 online 版本中的最高者：两者都是 `x.y.z` 按数值比较；只有一方可解析时该方更大；都不可解析按字符串比较。没有 online 版本 → `no_online_version`。
4. 全部 `status_*` / `no_online_version` 统一记 `upstream_total{result="version_not_online"}`。

快速路径（D8）：列表项 `enable=true` + `labels.latest` 非空 + 游标 `state=applied` 且 `resolvedVersion == latest` → 直接 `hit`，**不调 Detail**（稳态轮 Detail=0）。取舍：`latest` 未变但版本被下线时本轮不会察觉；`latest` 一变立刻回 Detail 校验。已在 S11b 锁定行为。

列表失败语义（D6/D7）：列表调用失败（401/403 立即失败，400/404/405 立即失败，5xx/网络重试 3 次后放弃）或列表不完整 → **整轮中止**：零 Detail、零推送、零删除、零游标写，`upstream_total` 记 `auth`（代理鉴权）/`config`（请求契约）/`error`（其余一切，含列表返回 20004 与不完整），`cycle_total{result="error"}`，日志 `action=list_failed`。

淘汰（D10/D12）：仅对"本轮完整列表中消失、有游标、`appliedName` 非空、`state!=evicted`、且 `key.namespace` 等于当前配置 namespace"的技能：

- `EVICT&&APPLY&&allowlisted(service, name)` → `DELETE /skills/{appliedName}`，成功游标 `evicted`，失败游标 `upstream_missing` 并记 `lastError`。
- 否则游标只记 `upstream_missing`（不删目标服务技能）。
- `state=evicted` 的游标行幂等跳过，不重复删。
- burst 保险丝：同一 target 单轮消失候选 > 50 → 本轮**全部拒绝删除**（含非白名单的 `upstream_missing` 标记也不写），日志 `action=evict_refused gateReason=evict_burst_limit count=<n>`。
- 列表里存在但 Detail 返回 `20004` → 视为上游竞态，记单技能失败（`report.Failed++`、`skill_total{action="push_failed"}`、`upstream_total{result="error"}`、不写游标），**绝不淘汰**。

## 命名空间语义

| 层 | 位置 | 语义 | 缺省 |
|---|---|---|---|
| L0 | `NACOS_SYNC_NAMESPACE` / 页面配置 `namespace` | 唯一的同步命名空间：列表 `namespaceId` 与所有游标 `namespace` 恒等于它 | `public` |
| L1 | `nacos_skill_cursor.namespace` | 恒存配置的该值（永不为空） | — |

不再有 per-技能绑定条目，也没有"继承/覆盖"两层解析：改 `NACOS_SYNC_NAMESPACE`（或页面配置里的 namespace）会产生一批新游标行 → 全部技能判为需下载并重推一次；旧 namespace 的游标行不被淘汰（见淘汰的 namespace 隔离）。

## 写闸

| 闸 | 来源 | 行为 |
|---|---|---|
| `APPLY` | env `NACOS_SYNC_APPLY` | false → 需推送的技能记 `would_push`、游标写 `pending`，不下载不推送 |
| `ALLOWLIST` | env `NACOS_SYNC_ALLOWLIST` | 条目 `service/skill`、`service/*` 或 `*`；未命中 → `would_push`（`gateReason=not_allowlisted`） |
| `EVICT` | env `NACOS_SYNC_EVICT` | 见上文淘汰前置条件 |
| 版本闸 | 上游 `labels.latest` / `enable` | 未过闸 → `blocked`，游标不变、不下载 |

页面、配置表、targets 都**不包含**任何写开关或 `mode` 字段：页面上只有说明文案，写闸只在部署 env。

## Secret

Secret 不在 `manifests/` 里（与 `skills-syncd-s3` 同姿态），部署前手工创建：

```
kubectl -n agent-platform create secret generic nacos-skill-sync \
  --from-literal=proxy-username=<ro-user> \
  --from-literal=proxy-password=<ro-pass> \
  --from-literal=control-auth-token=<AUTH_TOKEN 同值>
```

凭据只以 env（`secretKeyRef`）方式进入进程，不落 ConfigMap、不进日志、不进请求 query；代理请求的用户名与口令只放在 `multipart/form-data` 请求体中（列表调用同样如此）。

## 构建与部署

```
make docker-build-nacos-skill-sync
kubectl apply -f manifests/nacos-skill-sync-deployment.yaml
helm template ns charts/nacos-skill-sync \
  --set proxy.baseUrl=http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080 \
  --set control.url=http://platform-backend.agent-platform.svc.cluster.local:8080 \
  --set proxy.username=u --set proxy.password=p --set control.token=t
```

chart 支持 `proxy.existingSecret` / `control.existingSecret`（键名可改），生产建议用 `existingSecret` 指向已有 Secret，不把口令写进 values。

镜像坐标对齐：`make docker-build-nacos-skill-sync` 产出的是本地/kind 用的 `nacos-skill-sync:latest`；chart 默认 `image.repository:tag` 为 `gaoyue1989/nacos-skill-sync:0.1.0`（镜像发布到仓库后使用）。按环境选一种：本地/kind 用 `--set image.repository=nacos-skill-sync --set image.tag=latest`（并 `kind load docker-image`），或把镜像推到 `gaoyue1989/nacos-skill-sync` 后沿用默认值。数值类 env（`maxBatch` / `maxBatchBytes` / `maxZipBytes`）在模板侧按 64 位整数渲染为十进制串，写成 `1e7` 这类指数或小数字面量会在渲染期直接 `fail`。

e2e（不依赖集群，本机自举两个 mock；30 个场景 S1–S19 + S11b + S20–S29）：

```
bash e2e/nacos-skill-sync-e2e.sh
```

## 运维：上线与灰度

1. 建 Secret（上节），起 Deployment 时 `NACOS_SYNC_APPLY=false`（默认）——纯 dry-run，只报告。
2. **首次全量**：`manifests/nacos-skill-sync-deployment.yaml` 与 chart 已预置 `NACOS_SYNC_ROUND_TIMEOUT=600s`、`NACOS_SYNC_INTERVAL=300s`（全量 174 个技能是 174 次 Detail + 174 次 Download + 9 个 batch；默认 120s 可能被 `round_ctx` 掐断导致每轮都超时）。dry-run 观察一轮：
   - 日志 `action=skills_discovered namespace=public count=174 pages=2`；
   - `/metrics`：`nacos_skill_sync_discovered 174`、`skill_total{action="would_push"} 174`、`cycle_total{result="ok"} 1`、`cycle_duration_seconds < roundTimeout`；
   - 目标服务零写入（`nacos_skill_sync_batch_total` 无新增）。
3. 开写：`NACOS_SYNC_APPLY=true` + `NACOS_SYNC_ALLOWLIST=<target-service>/*`（从精确条目改成服务通配，否则只有一个技能被放行）。等一轮：
   - `skill_total{action="pushed"} 174`、`batch_total{service="...",result="ok"} 9`（174 = 8×20 + 14）、`pending` 回 0；
   - 游标 174 行 `state=applied`、`resolved_version=applied_version=latest`；
   - 下一轮稳态：`hit 174`、Detail 0（快速路径）、`list 2`，耗时秒级。
   - 注意：首次全量若 allowlist 只放行部分技能，其余技能游标会停在 `pending`（`would_push`，`gateReason=not_allowlisted`、`upstream_total{result="ok"}`），不会丢；把白名单切到 `服务/*` 后下一轮转 `applied`。
4. 核对目标服务侧技能清单与版本（抽查与 `latest` 一致）。
5. `NACOS_SYNC_EVICT` 最后再开：它是唯一会调 `DELETE /skills/{name}` 的开关；建议保持 false 观察至少 24h，确认没有误判 `upstream_missing` 后再开；出现 `action=evict_refused` 先人工确认上游是否真的批量下线。
6. 收尾：全量稳定后把 `NACOS_SYNC_INTERVAL` 调回 60s（`ROUND_TIMEOUT` 建议保留 300–600s：稳态轮只有 2 次列表调用，但上游发布新版本的那一轮仍会有 N 次 Detail）。

首轮耗时约 60–180s（174 Detail + 174 Download + 9 batch，串行）；`skill_total` 一个 target 一轮最多 174 条日志（稳态轮 `hit` 仍逐技能打点；把日志级别调到 WARN 会丢失 `hit` 信息）。

## 日志字段

每行 `ts= level= cycle= action= ...`。常用字段：`service` / `skill` / `namespace` / `count`（发现或淘汰候选数量）/ `pages`（列表页数）/ `resolvedVersion` / `observedVersion` / `gateReason` / `appliedVersion` / `md5` / `md5Source` / `batchSize` / `revision` / `durationMs` / `err`。**已删除** `pin` / `pinKind`。`action=round_summary` 增加 `discovered=<本轮发现数>`。

常用 `action`：`config_applied` / `config_missing` / `config_invalid` / `targets_empty` / `skills_discovered` / `list_failed` / `evict_refused` / `hit` / `would_push` / `pushed` / `push_failed` / `blocked` / `upstream_missing` / `evicted` / `skipped_not_s3` / `round_summary` / `round_aborted`。

## 观测与告警

指标共 11 个（`/metrics`，Prometheus 文本格式）：

| 指标 | 说明 |
|---|---|
| `nacos_skill_sync_cycle_total{result="ok\|idle\|error"}` | 轮次结果计数 |
| `nacos_skill_sync_cycle_duration_seconds` | 上一轮耗时（gauge） |
| `nacos_skill_sync_last_success_timestamp_seconds` | 最近一次成功轮时间戳 |
| `nacos_skill_sync_targets` | 本轮生效 target 数 |
| `nacos_skill_sync_pending` | 当前未推平的游标/待推数（gauge） |
| `nacos_skill_sync_config_version` | 当前生效的页面配置版本；`0` = 未使用页面配置（env 兜底或 idle） |
| `nacos_skill_sync_discovered` | 本轮发现的技能数（gauge；每轮开始置零，失败/空轮为 0） |
| `nacos_skill_sync_skill_total{action=...}` | `hit/would_push/pushed/push_failed/blocked/upstream_missing/evicted/skipped_not_s3` |
| `nacos_skill_sync_upstream_total{result=...}` | `ok/not_found/auth/config/retry/error/missing/disabled/version_not_online` |
| `nacos_skill_sync_target_unavailable_total{reason=...}` | `not_s3/unreachable/read_only` |
| `nacos_skill_sync_batch_total{service,result}` | 批量写结果 |

告警建议：

- `nacos_skill_sync_last_success_timestamp_seconds` 超过 15 分钟不更新 → Stalled（代理不可达 / 鉴权失败 / 控制面不可用 / 列表连续失败）。
- `nacos_skill_sync_cycle_total{result="idle"}` 持续增长 → 没有可用配置（页面未保存且 env 兜底不完整），查日志 `action=config_missing`。
- `nacos_skill_sync_cycle_total{result="error"}` 持续增长 → 查日志 `action=list_failed` / `round_aborted` / `targets` / `cursors` / `config_invalid`。
- `nacos_skill_sync_target_unavailable_total{reason="read_only"}` > 0 → 目标服务处于只读档，本批已记 `skipped_not_s3`，开写后下一轮自动重推。
- `nacos_skill_sync_pending` 长期不降 → dry-run 未开写或白名单漏配（`gateReason=apply_disabled` / `not_allowlisted`）。
- `nacos_skill_sync_upstream_total{result="disabled"|"version_not_online"}` → 上游被停用、`latest` 指向非 online 版本或无 online 版本，同步器按闸拦截、一个游标字段都不写。
- `nacos_skill_sync_discovered` 突降 → 先确认上游是否真的批量下线；不要急着开 `EVICT`。

## 回滚

- **关写**：`NACOS_SYNC_APPLY=false`（或清空白名单）→ 下一轮起只报告；已推送的技能不受影响。
- **停组件**：删 Deployment（或把页面配置与 `NACOS_SYNC_PROXY_*` 同时清空 → 进程留在 idle 轮，零代理调用、零游标写入）。
- **回滚同步器镜像**：旧镜像仍能工作——新后端 `/runtime` 的 `targets[]` 没有 `skills` → 旧同步器反序列化为空列表并空转，等于"停同步"而非乱写。**窗口期**：升级/回滚滚动更新期间不要开 `EVICT`。
- **回滚后端镜像**：旧后端依赖 `service_skill_bindings`（该表与数据在本次升级中保留、未删除），回滚即恢复旧绑定行为；但注意新后端期间对 `target_services` 的改动不会回写到绑定表，回滚后需人工确认绑定表内容。
- **摘单个技能**：写闸只认 env 白名单，页面无绑定表可删；需要时把 allowlist 收窄到具体 `服务/技能`，并在目标服务侧 `DELETE /skills/{name}` 后清理对应游标行（否则 `EVICT=true` 时可能按 `appliedName` 再删一次）。

## 故障处置

| 现象 | 处置 |
|---|---|
| 列表调用 `401/403` | 本轮立即中止（不重试）：不写游标、不淘汰，`upstream_total{result="auth"}`。核对 Secret 的代理账号与代理侧 Nacos 权限 |
| 列表调用 `400/404/405` | 同上立即中止（`upstream_total{result="config"}`）。部署配置错误；日志 `gateReason=suspected_get_body_not_forwarded` 表示代理未收到 multipart body 里的必填参数 |
| 列表调用 5xx/网络 | 重试 3 次退避后中止本轮（`action=list_failed`），零副作用 |
| 列表不完整（total 不一致 / 空页提前 / 重复 / pageNo 回显错） | 中止本轮（`action=list_failed`），**绝不淘汰**；检查代理与 Nacos 列表契约实现 |
| 代理 `20004`（Detail） | 列表里有、Detail 却 20004 → 上游竞态，单技能 `push_failed`，不淘汰、不写游标，下一轮重试 |
| 代理 `20004`（Download） | 版本刚被删：`EVICT=false` 只记 `upstream_missing`；`EVICT=true` 且白名单命中才 `DELETE` |
| 技能在完整列表中消失 | 见"淘汰"；`EVICT=false` 只把游标打 `upstream_missing` |
| 目标服务 `403` | 目标只读档：本批全部 `skipped_not_s3` + `target_unavailable{reason="read_only"}`；打开目标写开关后自动重推 |
| 目标批 `400/413` | 本批 `failed` + `lastError` 写入游标；修正后下一轮幂等重推（内容寻址，重复推送只多一个 `revision`） |
| 游标 `PUT` 失败 | 本轮 `cycle_total{result="error"}`，游标保持旧值，下轮幂等重推 |
| 代理超时 | `NACOS_SYNC_PROXY_TIMEOUT` 必须 > 20s（启动期硬校验），单轮上限由 `NACOS_SYNC_ROUND_TIMEOUT` 兜底 |

## 已知风险登记

- **改同步 namespace 会全量重推一次**：游标主键含 `namespace`，旧行变陈旧但无害（且因 namespace 隔离不会被淘汰），新行全部判为需下载（`revision` 跳增）。改前先 dry-run 观察。
- **首轮全量成本高**：174 技能串行 Detail+Download+9 batch，需放大 `ROUND_TIMEOUT` 并按先 dry-run 后开写执行。
- **快速路径不校验版本下线**：`latest` 未变时不做 Detail；版本被下线期间仍显示 `hit`（写路径安全，只是观测差异）。
- **单写者**：游标无 CAS，副本数必须为 1（chart 对 `replicas>1` 直接 fail）。
- **代理无调用方鉴权**：网络层是唯一防线；如集群 CNI 支持 NetworkPolicy 可另行加固（flannel 集群跳过）。
- **淘汰只认"完整列表里消失"**：列表失败/不完整一律不淘汰；`state=evicted` 幂等；burst>50 整轮拒绝删除。

设计文档：`docs/design/` 索引见 `docs/design/README.md`。
