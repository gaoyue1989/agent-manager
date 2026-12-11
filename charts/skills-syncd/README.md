# skills-syncd Helm Chart

节点级技能增量同步守护进程（DaemonSet），独立于 `oaf-platform` 部署与升级。

## 工作原理

- 以 `SKILLSYNC_MODE=s3-daemonset` 启动，自动发现 `s3://{bucket}/{prefix}{serviceName}/_manifest.json`；
- 按服务维度维护 ETag（无变更时 `304 Not Modified`），仅增量下载新 `_bundles/{sha256}.tar.gz`；
- 在宿主机 `{hostRoot}/{serviceName}/` 下以 `.objects/{sha256}` + 相对软链 `CURRENT -> v-{version}` 原子切换；
- 配合 OpenSandbox `hostpath` 模式，将 `{hostRoot}/{k8sName}` 以 `readOnly: true` 挂载到沙箱 `/skills-store`。

## 安装示例

```bash
kubectl -n opensandbox create secret generic skills-syncd-s3 \
  --from-literal=accessKey='<S3_ACCESS_KEY>' \
  --from-literal=secretKey='<S3_SECRET_KEY>'

helm upgrade --install skills-syncd charts/skills-syncd \
  -n opensandbox --create-namespace \
  --set s3.endpoint=http://minio.agent-platform.svc.cluster.local:9000 \
  --set s3.bucket=agent-files \
  --set s3.existingSecret=skills-syncd-s3 \
  --set hostRoot=/var/lib/agent-skills
```

## 仅调度到沙箱节点池

```bash
helm upgrade --install skills-syncd charts/skills-syncd \
  -n opensandbox \
  --set s3.endpoint=http://minio.agent-platform.svc.cluster.local:9000 \
  --set s3.existingSecret=skills-syncd-s3 \
  --set nodeSelector.workload=opensandbox \
  --set 'tolerations[0].key=workload' \
  --set 'tolerations[0].value=opensandbox' \
  --set 'tolerations[0].effect=NoSchedule'
```

## 关键参数

| 参数 | 默认值 | 说明 |
|---|---|---|
| `image.repository` / `image.tag` | `gaoyue1989/skills-syncd:0.1.0` | 守护进程镜像 |
| `hostRoot` | `/var/lib/agent-skills` | 宿主机技能根目录（须与平台 `SKILLSYNC_HOST_ROOT` 一致） |
| `interval` | `15s` | 轮询间隔 |
| `gcKeepVersions` | `2` | 宿主机保留的历史版本目录数 |
| `s3.endpoint` | （必填） | S3 / MinIO 访问地址 |
| `s3.bucket` | `agent-files` | 技能存储桶 |
| `s3.region` | `us-east-1` | S3 Region |
| `s3.prefix` | `oaf-skills/` | 多服务技能根前缀 |
| `s3.existingSecret` | `""` | 已有 Secret 名（默认键 `accessKey` / `secretKey`） |
| `nodeSelector` / `tolerations` / `affinity` | `{}` / `[]` / `{}` | 节点调度约束 |

## 构建镜像

```bash
docker build -f skills-syncd/Dockerfile.daemonset -t gaoyue1989/skills-syncd:0.1.0 skills-syncd
```
