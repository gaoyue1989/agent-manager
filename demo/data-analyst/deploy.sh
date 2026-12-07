#!/usr/bin/env bash
# data-analyst 一键部署：数据网关 + 沙箱镜像 + OAF 包发布（经平台 API）
#
# 用法：
#   ./deploy.sh             # 幂等部署/更新
#   RECREATE=1 ./deploy.sh  # 已存在同名服务时先删除再发布
#   ./deploy.sh down        # 下线并删除演示服务（保留 data-gateway）
#
# 前置：
#   1. kind 集群与平台已就绪，宿主 nginx :8911 可访问 API；
#   2. .env.secrets 含 OPENSANDBOX_API_KEY 与 LLM/Checkpoint 配置（沿用 release-agent 服务环境）；
#   3. data-gateway 的只读库账号与密码已按 manifests/data-gateway.yaml 头部注释配置。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
API="${API:-http://127.0.0.1:8911/api/v1}"
NS="${NS:-agent-platform}"
SERVICE="${SERVICE:-data-analyst}"
IMAGE="${IMAGE:-172.20.0.1:5001/agent-framework:latest}"
GATEWAY_IMAGE="${GATEWAY_IMAGE:-172.20.0.1:5001/oaf-data-gateway:latest}"
SANDBOX_IMAGE="${SANDBOX_IMAGE:-172.20.0.1:5001/oaf-data-analyst-sandbox:v1}"
KIND_NODE="${KIND_NODE:-agent-manager-control-plane}"
SECRETS_FILE="${SECRETS_FILE:-$REPO/.env.secrets}"
OSB_SERVER_URL="${OSB_SERVER_URL:-http://opensandbox-server.opensandbox-system.svc:80}"
PUBLIC_BASE="${PUBLIC_BASE:-http://127.0.0.1:30080/data-gateway}"

log() { echo "[$(date '+%H:%M:%S')] $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

require() {
  for bin in "$@"; do
    command -v "$bin" >/dev/null 2>&1 || die "缺少 $bin"
  done
}

env_from_secrets() {
  grep -E "^$1=" "$SECRETS_FILE" | head -1 | cut -d= -f2- | tr -d '"'
}

service_id_by_name() {
  curl -sf "$API/services?keyword=$SERVICE" | python3 -c "
import json, sys
name = sys.argv[1]
for item in (json.load(sys.stdin).get('data') or []):
    if item.get('name') == name:
        print(item['id'])
        break
" "$SERVICE"
}

import_kind() {
  local img="$1" force="${2:-0}"
  if [ "$force" != "1" ] && docker exec "$KIND_NODE" ctr --namespace=k8s.io images ls -q 2>/dev/null | grep -qxF "$img"; then
    log "kind 已有镜像: $img"
    return 0
  fi
  docker save "$img" | docker exec -i "$KIND_NODE" ctr --namespace=k8s.io images import --digests - >/dev/null
  log "已导入 kind: $img"
}

build_gateway() {
  log "构建数据网关镜像: $GATEWAY_IMAGE"
  docker build -t "$GATEWAY_IMAGE" "$REPO/data-gateway"
  import_kind "$GATEWAY_IMAGE"
  kubectl apply -f "$REPO/manifests/data-gateway.yaml" >/dev/null
  kubectl -n "$NS" rollout restart deploy/data-gateway >/dev/null
  kubectl -n "$NS" rollout status deploy/data-gateway --timeout=180s >/dev/null
  log "data-gateway 就绪"
}

build_sandbox() {
  if docker image inspect "$SANDBOX_IMAGE" >/dev/null 2>&1 && [ "${IMAGE_FORCE:-0}" != "1" ]; then
    log "沙箱镜像已存在: $SANDBOX_IMAGE（IMAGE_FORCE=1 可重建）"
  else
    log "构建沙箱镜像: $SANDBOX_IMAGE"
    docker build -t "$SANDBOX_IMAGE" "$HERE/sandbox-image"
  fi
  import_kind "$SANDBOX_IMAGE"
}

upload_package() {
  local zip id
  zip="$(mktemp -t data-analyst-XXXXXX.zip)"
  python3 - "$HERE" "$zip" <<'PY'
import os, sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
include = ("AGENTS.md", "skills", "mcp-configs")
with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as z:
    for entry in include:
        path = os.path.join(src, entry)
        if os.path.isfile(path):
            z.write(path, entry)
            continue
        for root, _, files in os.walk(path):
            for f in sorted(files):
                p = os.path.join(root, f)
                z.write(p, os.path.relpath(p, src))
PY
  id=$(curl -sf -X POST "$API/packages" -F "file=@$zip" | python3 -c "import json,sys; print(json.load(sys.stdin)['data']['id'])")
  rm -f "$zip"
  echo "$id"
}

gateway_token() {
  kubectl -n "$NS" get secret data-gateway-secret -o jsonpath='{.data.GATEWAY_AUTH_TOKEN}' | base64 -d
}

derive_env() {
  local osb_key="$1" token="$2"
  NS="$NS" python3 - "$SANDBOX_IMAGE" "$OSB_SERVER_URL" "$osb_key" "$token" <<'PY'
import base64, json, os, subprocess, sys
ns = os.environ["NS"]

def get(kind, name):
    return json.loads(subprocess.check_output(["kubectl", "-n", ns, "get", kind, name, "-o", "json"], text=True))

cm = get("cm", "oaf-release-agent-env")["data"]
sec = {k: base64.b64decode(v).decode() for k, v in get("secret", "oaf-release-agent-env-secret")["data"].items()}
merged = dict(cm)
merged.update(sec)

keep = ["LLM_API_KEY", "LLM_BASE_URL", "LLM_MODEL", "LLM_MODEL_ID",
        "CHECKPOINT_JDBC_URL", "CHECKPOINT_USERNAME", "CHECKPOINT_PASSWORD", "AGENT_REDIS_URL"]
env = {k: merged[k] for k in keep if merged.get(k)}
env.update({
    "SANDBOX_ENABLED": "true",
    "SANDBOX_IMAGE": sys.argv[1],
    "SANDBOX_MEMORY_MB": "2048",
    "SANDBOX_CPU_COUNT": "2",
    "SANDBOX_TIMEOUT_MINUTES": "60",
    "SANDBOX_USER_QUOTA": "2",
    "OPENSANDBOX_SERVER_URL": sys.argv[2],
    "OPENSANDBOX_API_KEY": sys.argv[3],
    "GATEWAY_AUTH_TOKEN": sys.argv[4],
})
secret_keys = ["LLM_API_KEY", "CHECKPOINT_PASSWORD", "AGENT_REDIS_URL", "OPENSANDBOX_API_KEY", "GATEWAY_AUTH_TOKEN"]
print(json.dumps({"env": env, "secretKeys": secret_keys}))
PY
}

wait_running() {
  local id="$1"
  for _ in $(seq 1 90); do
    local status
    status=$(curl -sf "$API/services/$id" | python3 -c "import json,sys; print(json.load(sys.stdin)['data']['status'])" 2>/dev/null || echo unknown)
    case "$status" in
      running|registered) log "服务状态: $status"; return 0 ;;
      failed) die "服务发布失败（status=failed），查看 kubectl -n $NS logs deploy/oaf-$SERVICE" ;;
    esac
    sleep 5
  done
  die "等待服务 running 超时"
}

down() {
  require kubectl curl python3
  local id
  id="$(service_id_by_name || true)"
  [ -n "${id:-}" ] || { log "服务 $SERVICE 不存在"; return 0; }
  curl -sf -X POST "$API/services/$id/unpublish" >/dev/null 2>&1 || true
  curl -sf -X DELETE "$API/services/$id" >/dev/null
  log "已删除服务 $SERVICE (id=$id)"
}

up() {
  require kubectl docker curl python3
  [ -f "$SECRETS_FILE" ] || die "未找到 $SECRETS_FILE"

  local osb_key token
  osb_key="$(env_from_secrets OPENSANDBOX_API_KEY)"
  [ -n "$osb_key" ] || die ".env.secrets 缺 OPENSANDBOX_API_KEY"

  build_gateway
  kubectl -n "$NS" set env deploy/data-gateway "GATEWAY_PUBLIC_BASE_URL=$PUBLIC_BASE" >/dev/null
  kubectl -n "$NS" rollout status deploy/data-gateway --timeout=120s >/dev/null
  token="$(gateway_token)"
  [ -n "$token" ] || die "data-gateway-secret 缺 GATEWAY_AUTH_TOKEN"

  build_sandbox
  log "复用 agent-framework 镜像: $IMAGE（WITH_AGENT_FRAMEWORK=1 未实现，按需自行构建）"
  docker image inspect "$IMAGE" >/dev/null 2>&1 || die "本地无 $IMAGE，先构建 agent-framework 镜像"
  import_kind "$IMAGE"

  local package_id env_json existing
  log "上传 OAF 包"
  package_id="$(upload_package)"
  log "packageId=$package_id"

  env_json="$(derive_env "$osb_key" "$token")"
  existing="$(service_id_by_name || true)"

  if [ -n "$existing" ] && [ "${RECREATE:-0}" = "1" ]; then
    log "RECREATE=1：删除旧服务 id=$existing"
    curl -sf -X POST "$API/services/$existing/unpublish" >/dev/null 2>&1 || true
    curl -sf -X DELETE "$API/services/$existing" >/dev/null
    existing=""
  fi

  if [ -n "$existing" ]; then
    log "更新既有服务 id=$existing 的环境变量并重新发布"
    curl -sf -X PATCH "$API/services/$existing/env" -H 'Content-Type: application/json' \
      -d "$(python3 -c "import json,sys; e=json.loads(sys.argv[1]); print(json.dumps({'env': e['env'], 'secretKeys': e['secretKeys']}))" "$env_json")" >/dev/null
    curl -sf -X POST "$API/services/$existing/republish" -H 'Content-Type: application/json' -d '{}' >/dev/null
  else
    log "发布服务 $SERVICE"
    existing=$(curl -sf -X POST "$API/services" -H 'Content-Type: application/json' \
      -d "$(python3 -c "import json,sys; e=json.loads(sys.argv[1]); print(json.dumps({'packageId': int(sys.argv[2]), 'name': sys.argv[3], 'image': sys.argv[4], 'replicas': 1, 'env': e['env'], 'secretKeys': e['secretKeys']}))" "$env_json" "$package_id" "$SERVICE" "$IMAGE")" \
      | python3 -c "import json,sys; print(json.load(sys.stdin)['data']['id'])")
  fi

  log "等待服务就绪"
  wait_running "$existing"

  cat <<EOF

服务已发布：$SERVICE (id=$existing)
对话入口：http://127.0.0.1:8911/agent/$SERVICE/
网关健康检查：kubectl -n $NS port-forward svc/data-gateway 8080:8080，浏览器打开 http://127.0.0.1:8080/health
报表下载前缀：$PUBLIC_BASE

示例问题：
  - 用 sales 库统计 11 月每天 GMV 和订单数，输出 HTML 报告
  - 看 sales.orders 各渠道客单价，做成可交互看板
  - 用 ES 日志统计最近 24 小时 5xx 错误 Top10 服务
EOF
}

case "${1:-up}" in
  up) up ;;
  down) down ;;
  *) die "未知命令: $1（可用：up|down）" ;;
esac
