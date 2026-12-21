# nacos-skill-sync

把 Nacos 中已 pin 版本的技能，经 `nacos-skill-proxy` 的只读接口拉取，再经目标服务既有的 `POST /skills/batch` 写入口注入 S3 托管链路。游标与映射由控制面（backend）的 `nacos_skill_cursor` / `service_skill_bindings` 两张表持有。

- 单一用途、零第三方依赖（纯 stdlib）、独立镜像、单副本 Deployment。
- 首版默认 dry-run：写入需要「全局开关 `NACOS_SYNC_APPLY` + 白名单 + 条目 `mode=apply`」三重闸。
- 上游只有代理：任何情况下不直连 Nacos（只经代理的 4 个只读接口）。

## 配置

| env | 默认 | 说明 |
|---|---|---|
| `NACOS_SYNC_PROXY_BASE_URL` | — | 代理基址，必须 `http(s)://`；**为空 = 组件禁用，打一行日志退出 0**（唯一禁用判据） |
| `NACOS_SYNC_PROXY_USERNAME` | — | 代理侧 Nacos 只读账号；为空同样按禁用退 0 |
| `NACOS_SYNC_PROXY_PASSWORD` | — | 代理侧账号口令；为空同样按禁用退 0；**永不入日志、永不入 query** |
| `NACOS_SYNC_NAMESPACE` | `public` | 全局同步命名空间（绑定条目 `skill_namespace` 为空时的默认值）；空串取 `public`，不退出 |
| `NACOS_SYNC_PROXY_TIMEOUT` | `30s` | 对代理的单请求超时；**必须 > 20s**，否则配置非法退出 1 |
| `NACOS_SYNC_CONTROL_URL` | — | backend 基址，必填 |
| `NACOS_SYNC_CONTROL_TOKEN` | — | `Authorization: Bearer` 令牌（与 backend `AUTH_TOKEN` 同值），必填 |
| `NACOS_SYNC_INTERVAL` | `60s` | 轮次间隔，≥ 10s |
| `NACOS_SYNC_JITTER` | `10s` | 轮前随机抖动 `0..jitter` |
| `NACOS_SYNC_ROUND_TIMEOUT` | `120s` | 单轮上限（含全部 HTTP），超时按本轮中止处理 |
| `NACOS_SYNC_TIMEOUT` | `30s` | 对 backend 与目标服务的单请求超时 |
| `NACOS_SYNC_APPLY` | `false` | 全局写开关 |
| `NACOS_SYNC_ALLOWLIST` | `""` | 逗号分隔的 `service/skill` 或整体 `*`；`apply=true` 但白名单为空 → 仍 dry-run |
| `NACOS_SYNC_EVICT` | `false` | 仅当代理返回 `code=="20004"` 时才可能 `DELETE /skills/{name}` |
| `NACOS_SYNC_MAX_BATCH` | `20` | 单批 zip 数上限，1..20 |
| `NACOS_SYNC_MAX_BATCH_BYTES` | `33554432` | 单批合计字节上限 |
| `NACOS_SYNC_MAX_ZIP_BYTES` | `20971520` | 单包上限（zipcheck 闸） |
| `NACOS_SYNC_HTTP_ADDR` | `:9090` | `/healthz` + `/metrics` 监听地址（`ONCE=true` 不监听） |
| `NACOS_SYNC_ONCE` | `false` | 跑一轮即退出（CronJob / e2e）；本轮失败退出码 1 |
| `NACOS_SYNC_LOG` | `stderr` | `stderr` 或可写文件路径 |

校验顺序：先禁用判据（退出 0），再逐个变量合法性（`invalid configuration: ...`，退出 1）。启动日志只打 `hasProxyCreds=true proxyUserLen=N`，不打印用户名与口令。

## 命名空间语义

| 层 | 位置 | 语义 | 缺省 |
|---|---|---|---|
| L0 | `NACOS_SYNC_NAMESPACE` | 默认值（不是过滤器） | `public` |
| L1 | `service_skill_bindings.skill_namespace` | 非空 = 覆盖 L0；空串 = 继承 L0 | `''` |
| L2 | `nacos_skill_cursor.namespace` | 恒存解析后的 effective 值（永不为空） | — |

解析在同步器侧完成：`effective = ref.namespace 非空 ? ref.namespace : cfg.Namespace`。backend 只透出绑定行里的字面量（含 `""`），不持有全局默认值。改 `NACOS_SYNC_NAMESPACE` 会产生一批新游标行 → 全部技能判为需下载并重推一次。

## Secret

Secret 不在 `manifests/` 里（与 `skills-syncd-s3` 同姿态），部署前手工创建：

```
kubectl -n agent-platform create secret generic nacos-skill-sync \
  --from-literal=proxy-username=<ro-user> \
  --from-literal=proxy-password=<ro-pass> \
  --from-literal=control-auth-token=<AUTH_TOKEN 同值>
```

凭据只以 env（`secretKeyRef`）方式进入进程，不落 ConfigMap、不进日志、不进请求 query；代理请求的用户名与口令只放在 `multipart/form-data` 请求体中。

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

e2e（不依赖集群，本机自举两个 mock）：

```
bash e2e/nacos-skill-sync-e2e.sh
```


## 运维：上线与灰度

1. 建 Secret（上节），起 Deployment 时 `NACOS_SYNC_APPLY=false`（默认）——纯 dry-run，只报告。
2. 观察日志 `action=would_push`、`action=blocked`（带 `gateReason`）与 `/metrics` 的 `targets` / `pending`，确认绑定与上游版本都符合预期。
3. 打开写开关 + 单服务白名单：`NACOS_SYNC_APPLY=true`，`NACOS_SYNC_ALLOWLIST=oaf-demo/alpha`；条目 `mode` 必须为 `apply`（`dry-run` 条目仍只报告）。
4. 逐服务扩白名单；`NACOS_SYNC_EVICT` 最后再开——它是唯一会调 `DELETE /skills/{name}` 的开关，且只由代理 `code=="20004"` 触发。
5. 每步之间至少等一轮（`INTERVAL` + `JITTER`），看 `nacos_skill_sync_cycle_total{result="ok"}` 与 `skill_total{action="pushed"}`。

## 观测与告警

- `nacos_skill_sync_last_success_timestamp_seconds` 超过 15 分钟不更新 → Stalled（代理不可达 / 鉴权失败 / 控制面不可用）。
- `nacos_skill_sync_cycle_total{result="error"}` 持续增长 → 查日志 `action=round_aborted` / `targets` / `cursors`。
- `nacos_skill_sync_target_unavailable_total{reason="read_only"}` > 0 → 目标服务处于只读档，本批已记 `skipped_not_s3`，开写后下一轮自动重推。
- `nacos_skill_sync_pending` 长期不降 → dry-run 未开写、白名单漏配或条目 `mode` 不是 `apply`。
- `nacos_skill_sync_upstream_total{result="disabled"|"version_not_online"}` → 上游被停用或 pinned 版本不在线，同步器按闸拦截、一个游标字段都不写。

## 回滚

- **关写**：`NACOS_SYNC_APPLY=false`（或清空白名单）→ 下一轮起只报告；已推送的技能不受影响。
- **停组件**：`NACOS_SYNC_PROXY_BASE_URL` 置空 → 打一行日志退出 0（唯一禁用判据）；或删 Deployment。
- **摘单个技能**：控制面 `PUT /api/v1/admin/skill-sync/bindings` 去掉该绑定。注意同步器**不会**因为绑定被删而删除目标服务上的技能——需要时由运维在目标服务侧 `DELETE /skills/{name}` 并清理游标行。

## 故障处置

| 现象 | 处置 |
|---|---|
| 代理 `401/403` | 本轮整轮中止（fail-closed）：不写游标、不淘汰，`cycle_total{result="error"}`。核对 Secret 的代理账号与代理侧 Nacos 权限 |
| 代理 `400/404/405` | 同上中止。部署配置错误；日志 `gateReason=suspected_get_body_not_forwarded` 表示代理未收到 multipart body 里的必填参数 |
| 代理 `20004` | 上游不存在：`EVICT=false` 只记 `upstream_missing`；`EVICT=true` 且白名单命中才 `DELETE`（用游标里的平台侧 `appliedName`） |
| 目标服务 `403` | 目标只读档：本批全部 `skipped_not_s3` + `target_unavailable{reason="read_only"}`；打开目标写开关后自动重推 |
| 目标批 `400/413` | 本批 `failed` + `lastError` 写入游标；修正后下一轮幂等重推（内容寻址，重复推送只多一个 `revision`） |
| 游标 `PUT` 失败 | 本轮 `cycle_total{result="error"}`，游标保持旧值，下轮幂等重推 |
| 代理超时 | `NACOS_SYNC_PROXY_TIMEOUT` 必须 > 20s（启动期硬校验），单轮上限由 `NACOS_SYNC_ROUND_TIMEOUT` 兜底 |

## 已知风险登记

- **改 `NACOS_SYNC_NAMESPACE` 会全量重推一次**：游标主键含 `namespace`，旧行变陈旧但无害，新行全部判为需下载（`revision` 跳增）。改前先 dry-run 观察。
- **单写者**：游标无 CAS，副本数必须为 1（chart 对 `replicas>1` 直接 fail）。
- **代理无调用方鉴权**：网络层是唯一防线；如集群 CNI 支持 NetworkPolicy 可另行加固（flannel 集群跳过）。
- **淘汰只认 `code=="20004"`**：`404` 一律按部署错误处理（本轮中止），不会被当作"上游已删除"。

设计文档：`docs/design/` 索引见 `docs/design/README.md`。
