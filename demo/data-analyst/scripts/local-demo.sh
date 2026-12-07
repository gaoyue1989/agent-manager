#!/usr/bin/env bash
# 本地无集群验证：Docker MySQL + data-gateway + 端到端取数与交付链路。
#
# 用法：
#   ./scripts/local-demo.sh up       # 启动并跑一遍验证（幂等，可重复执行）
#   ./scripts/local-demo.sh restart  # 只重启网关（改代码/改数据源配置后）
#   ./scripts/local-demo.sh status   # 查看容器/网关/最近报告
#   ./scripts/local-demo.sh down     # 停止网关并删除演示容器（保留 .runtime 报告）
#
# 依赖：docker、python3（3.11+）、curl；不需要 kubectl / kind / 集群。
# 端口可用 MYSQL_PORT（默认 13306）、GATEWAY_PORT（默认 18090）覆盖。
set -euo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
RUNTIME="${RUNTIME:-$HERE/.runtime}"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-dg-mysql}"
MYSQL_PORT="${MYSQL_PORT:-13306}"
MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:-demo}"
MYSQL_READONLY_PASSWORD="${MYSQL_READONLY_PASSWORD:-readonlypw}"
GATEWAY_PORT="${GATEWAY_PORT:-18090}"
GATEWAY_AUTH_TOKEN="${GATEWAY_AUTH_TOKEN:-devtoken}"
VENV="${VENV:-$REPO/data-gateway/.venv}"
GATEWAY_URL="http://127.0.0.1:$GATEWAY_PORT"
# 沙箱内访问宿主网关用 GATEWAY_INTERNAL_BASE_URL（Docker Desktop 下为 host.docker.internal）
GATEWAY_INTERNAL_BASE_URL="${GATEWAY_INTERNAL_BASE_URL:-$GATEWAY_URL}"
CONFIG_PATH="$RUNTIME/datasources.yaml"

log() { echo "[$(date '+%H:%M:%S')] $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

require() {
  for bin in "$@"; do
    command -v "$bin" >/dev/null 2>&1 || die "缺少 $bin"
  done
}

mysql_exec() {
  docker exec -i "$MYSQL_CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PASSWORD" \
    --default-character-set=utf8mb4 "$@"
}

wait_mysql() {
  for _ in $(seq 1 60); do
    if mysql_exec -N -e "select 1" >/dev/null 2>&1; then
      return 0
    fi
    sleep 2
  done
  die "MySQL 启动超时：docker logs $MYSQL_CONTAINER"
}

start_mysql() {
  if docker ps --format '{{.Names}}' | grep -qx "$MYSQL_CONTAINER"; then
    log "复用运行中的容器 $MYSQL_CONTAINER"
  elif docker ps -a --format '{{.Names}}' | grep -qx "$MYSQL_CONTAINER"; then
    log "启动已有容器 $MYSQL_CONTAINER"
    docker start "$MYSQL_CONTAINER" >/dev/null
  else
    log "创建 MySQL 容器 ${MYSQL_CONTAINER}（端口 ${MYSQL_PORT}）"
    docker run -d --name "$MYSQL_CONTAINER" \
      -e MYSQL_ROOT_PASSWORD="$MYSQL_ROOT_PASSWORD" -e TZ=Asia/Shanghai \
      -p "$MYSQL_PORT:3306" mysql:8.0 \
      --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci >/dev/null
  fi
  wait_mysql
}

seed_mysql() {
  log "灌入演示数据（sales.orders / sales.order_items）"
  mysql_exec <"$HERE/scripts/seed-demo.sql" 2>/dev/null
  mysql_exec -e "
    CREATE USER IF NOT EXISTS 'readonly'@'%' IDENTIFIED BY '$MYSQL_READONLY_PASSWORD';
    ALTER USER 'readonly'@'%' IDENTIFIED BY '$MYSQL_READONLY_PASSWORD';
    GRANT SELECT ON sales.* TO 'readonly'@'%';
    FLUSH PRIVILEGES;" 2>/dev/null
  local count
  count="$(mysql_exec -N -e "SELECT COUNT(*) FROM sales.orders" 2>/dev/null)"
  [ "$count" = "12" ] || die "演示数据行数异常：${count}（期望 12）"
  log "演示数据就绪：12 条订单"
}

ensure_venv() {
  if [ -x "$VENV/bin/python" ]; then
    return 0
  fi
  log "创建 venv 并安装 data-gateway（首次约 30 秒）"
  python3 -m venv "$VENV"
  "$VENV/bin/pip" install -q -e "$REPO/data-gateway"
}

write_config() {
  mkdir -p "$RUNTIME/files" "$RUNTIME/report"
  cat >"$CONFIG_PATH" <<YAML
datasources:
  - id: sales
    type: mysql
    description: 本地演示交易库（Docker MySQL 8.0）
    host: 127.0.0.1
    port: $MYSQL_PORT
    database: sales
    username: readonly
    password_env: SALES_MYSQL_PASSWORD
    allowed_schemas:
      - sales
    max_rows: 500
    max_export_rows: 100000
    statement_timeout_seconds: 30
YAML
}

stop_gateway() {
  if [ -f "$RUNTIME/gateway.pid" ]; then
    local pid
    pid="$(cat "$RUNTIME/gateway.pid")"
    if kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      for _ in $(seq 1 20); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 0.2
      done
    fi
    rm -f "$RUNTIME/gateway.pid"
  fi
}

start_gateway() {
  stop_gateway
  if curl -sf -m 2 "$GATEWAY_URL/health" >/dev/null 2>&1; then
    die "端口 $GATEWAY_PORT 已被其它进程占用（health 有响应但不是本次启动），换 GATEWAY_PORT= 再试"
  fi
  log "启动 data-gateway（端口 ${GATEWAY_PORT}，Bearer 鉴权）"
  GATEWAY_CONFIG="$CONFIG_PATH" \
  GATEWAY_AUTH_TOKEN="$GATEWAY_AUTH_TOKEN" \
  GATEWAY_EXPORT_DIR="$RUNTIME/files" \
  GATEWAY_PUBLIC_BASE_URL="$GATEWAY_URL" \
  GATEWAY_INTERNAL_BASE_URL="$GATEWAY_INTERNAL_BASE_URL" \
  GATEWAY_PORT="$GATEWAY_PORT" \
  SALES_MYSQL_PASSWORD="$MYSQL_READONLY_PASSWORD" \
    nohup "$VENV/bin/python" -m data_gateway >"$RUNTIME/gateway.log" 2>&1 &
  echo $! >"$RUNTIME/gateway.pid"
  for _ in $(seq 1 40); do
    if curl -sf -m 2 "$GATEWAY_URL/health" >/dev/null 2>&1; then
      log "网关就绪：$GATEWAY_URL/health"
      return 0
    fi
    sleep 1
  done
  tail -20 "$RUNTIME/gateway.log" >&2 || true
  die "网关启动失败"
}

restart() {
  require curl python3
  [ -x "$VENV/bin/python" ] || die "${VENV} 不存在，先跑 ./scripts/local-demo.sh up"
  mkdir -p "$RUNTIME/files" "$RUNTIME/report"
  if [ -n "${GATEWAY_CONFIG:-}" ]; then
    [ -f "$GATEWAY_CONFIG" ] || die "GATEWAY_CONFIG 指向的文件不存在：${GATEWAY_CONFIG}"
    CONFIG_PATH="$GATEWAY_CONFIG"
    log "换用外部数据源配置：${CONFIG_PATH}"
  fi
  start_gateway
}

run_flow() {
  log "跑端到端链路（MCP 取数 → 报告/看板 → 签名上传）"
  GATEWAY_URL="$GATEWAY_URL" \
  GATEWAY_AUTH_TOKEN="$GATEWAY_AUTH_TOKEN" \
  DEMO_OUT="$RUNTIME/report" \
    "$VENV/bin/python" "$HERE/scripts/demo_flow.py"
}

status() {
  docker ps --filter "name=$MYSQL_CONTAINER" --format 'MySQL: {{.Names}} {{.Status}} {{.Ports}}' || true
  if [ -f "$RUNTIME/gateway.pid" ] && kill -0 "$(cat "$RUNTIME/gateway.pid")" 2>/dev/null; then
    echo "Gateway: running pid=$(cat "$RUNTIME/gateway.pid") $GATEWAY_URL"
    curl -s "$GATEWAY_URL/health" || true
    echo
  else
    echo "Gateway: not running"
  fi
  ls -lh "$RUNTIME/report" 2>/dev/null || true
}

up() {
  require docker python3 curl
  mkdir -p "$RUNTIME"
  start_mysql
  seed_mysql
  ensure_venv
  write_config
  start_gateway
  local rc=0
  run_flow || rc=$?
  cat <<EOF

————————————————————————————————————————————
验证入口（保持本机运行即可反复打开）：
  健康检查：$GATEWAY_URL/health
  审计日志：$RUNTIME/gateway.log（JSON 行，含 tool/datasource/user/status）
  报告目录：$RUNTIME/report

测试 MCP 工具（模型走的同一条链路，Bearer 鉴权）：
  curl -s -X POST $GATEWAY_URL/mcp \\
    -H "Authorization: Bearer $GATEWAY_AUTH_TOKEN" \\
    -H "Content-Type: application/json" \\
    -H "Accept: application/json, text/event-stream" \\
    -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"1"}}}'

重跑验证：./scripts/local-demo.sh up
停止清理：./scripts/local-demo.sh down
————————————————————————————————————————————
EOF
  [ "$rc" = "0" ] || die "端到端验证有失败项，见上方 FAIL 行"
}

down() {
  require docker
  stop_gateway
  if docker ps -a --format '{{.Names}}' | grep -qx "$MYSQL_CONTAINER"; then
    docker rm -f "$MYSQL_CONTAINER" >/dev/null
    log "已删除容器 $MYSQL_CONTAINER"
  fi
  log "已停止网关（报告保留在 $RUNTIME/report）"
}

case "${1:-up}" in
  up) up ;;
  down) down ;;
  status) status ;;
  restart) restart ;;
  *) die "未知命令: $1（可用：up|restart|status|down）" ;;
esac
