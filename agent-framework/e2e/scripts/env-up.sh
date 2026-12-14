#!/usr/bin/env bash
# e2e 环境编排（e2e-ci-plan §3.4）：CI 与本地同一路径。
# 前置：MySQL/Redis 由外部提供（CI: actions services；本地: scripts/local-infra.sh）。
#
# 用法：E2E_GROUP=core|multi|sandbox ./scripts/env-up.sh
# 产物：.runtime/env.json（端口/pid/日志路径）；各进程日志在 .runtime/logs/
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$(pwd)

E2E_GROUP="${E2E_GROUP:-core}"
E2E_BASE_PORT="${E2E_BASE_PORT:-8100}"
LLM_MOCK_PORT="${LLM_MOCK_PORT:-18081}"
BENCH_MCP_PORT="${BENCH_MCP_PORT:-18082}"
APPROVAL_MCP_PORT="${APPROVAL_MCP_PORT:-8813}"
DIRECT_MCP_PORT="${DIRECT_MCP_PORT:-8814}"
SANDBOX_MOCK_PORT="${SANDBOX_MOCK_PORT:-8090}"
MYSQL_URL="${MYSQL_URL:-jdbc:mysql://127.0.0.1:3306/agent_framework_e2e}"
MYSQL_USER="${MYSQL_USER:-e2e}"
MYSQL_PASS="${MYSQL_PASS:-e2e-pass}"
REDIS_URL="${REDIS_URL:-redis://127.0.0.1:6379}"
SANDBOX_ENABLED="${SANDBOX_ENABLED:-false}"
# 沙箱生命周期组参数（sandbox-pool-opensandbox-design §9.3 环境参数：加速变体）
SANDBOX_USER_QUOTA="${SANDBOX_USER_QUOTA:-5}"
SANDBOX_TIMEOUT_MINUTES="${SANDBOX_TIMEOUT_MINUTES:-1}"
SANDBOX_RENEW_INTERVAL_SECONDS="${SANDBOX_RENEW_INTERVAL_SECONDS:-3}"
SANDBOX_CONFIRM_HOLD_MINUTES="${SANDBOX_CONFIRM_HOLD_MINUTES:-1}"
SANDBOX_POOL_REF="${SANDBOX_POOL_REF:-}"
# JVM 系统属性：grace 下限压至 6s（生产 120s）、注册表超龄下限压至 2min（生产 2h）——
# 仅生命周期链路读取，对非 lifecycle 组无行为影响；lifecycle 两组追加 turn_lease 硬寿命 1min
# （L12 租约硬释放场景，属性已存在于 TurnLeaseGuard.java，默认 15min）；先例同 turn-lease TTL 压低
AGENT_JVM_OPTS="${AGENT_JVM_OPTS:--Dagent.sandbox.lifecycle.grace-floor-seconds=6 -Dagent.sandbox.lifecycle.registry-overage-minutes=2}"
case "$E2E_GROUP" in lifecycle|lifecycle-reuse) AGENT_JVM_OPTS="$AGENT_JVM_OPTS -Dagent.cleanup.turn-lease-max-lifetime-minutes=1";; esac
# start-agent.sh（R4 retry 重建副本）复用同组变量，export 透传子进程保持覆盖语义一致
export LLM_MOCK_PORT MYSQL_URL MYSQL_USER MYSQL_PASS REDIS_URL SANDBOX_ENABLED SANDBOX_MOCK_PORT
export SANDBOX_USER_QUOTA SANDBOX_TIMEOUT_MINUTES SANDBOX_RENEW_INTERVAL_SECONDS SANDBOX_CONFIRM_HOLD_MINUTES SANDBOX_POOL_REF AGENT_JVM_OPTS SANDBOX_GUARD_LEASE_SECONDS SANDBOX_LIFECYCLE_E2E_HOOKS
[ "$E2E_GROUP" = "sandbox" ] && SANDBOX_ENABLED=true
# lifecycle 两组（§9.3）：沙箱开 + 生命周期加速参数（QUOTA=2/TTL=1min/RENEW=3s/HOLD=1min/POOL_REF=pool-e2e）
# + /debug 写钩子门控开（issue #293：POST /debug/sandbox-cleanup 仅显式 env 才注册，L11 依赖）
case "$E2E_GROUP" in lifecycle|lifecycle-reuse) SANDBOX_ENABLED=true; SANDBOX_USER_QUOTA=2; SANDBOX_POOL_REF="pool-e2e"; SANDBOX_LIFECYCLE_E2E_HOOKS=true;; esac
[ "$E2E_GROUP" = "multi" ] && SANDBOX_ENABLED=true && SANDBOX_USER_QUOTA=2 && SANDBOX_TIMEOUT_MINUTES=30 && SANDBOX_POOL_REF=""
# multi 组守卫租约压低（默认 900s）：R4 kill 场景下被 kill 副本的守卫锁无法主动释放，
# 900s 泄漏会锁死同会话接管后的下一次 acquire——20s 自愈，先例同 turn-lease TTL 压低
[ "$E2E_GROUP" = "multi" ] && SANDBOX_GUARD_LEASE_SECONDS=20
# AG 组（agui-native-parity-design §12.4）：api-agui 项目独立组（e2e-agui job，先非必需），
# 单实例 + AGENT_AGUI_ENABLED=true；core/sandbox 组不开（关闭时 /agui/* 404，存量组不受影响）
[ "$E2E_GROUP" = "agui" ] && export AGENT_AGUI_ENABLED=true
[ "$E2E_GROUP" = "core" ] && export AGENT_DEBUG_AGUI_ENABLED=true


RUNTIME="$ROOT/.runtime"
LOGS="$RUNTIME/logs"
mkdir -p "$LOGS" "$RUNTIME/files" "$RUNTIME/sandboxes"

JAR=$(ls -t "$ROOT"/../target/agent-framework-*.jar 2>/dev/null | head -1)
[ -n "${JAR:-}" ] || { echo "未找到 jar（先 mvn -DskipTests package）"; exit 1; }

# ---------- -1. 数据重置：清空上一轮 E2E 遗留数据（防脏数据污染 ASK/租约语义） ----------
# 用 node 直连（无 mysql/redis-cli 依赖）；表由实例启动时 Flyway 迁移重建（db/migration）
if [ "${E2E_RESET_DATA:-true}" = "true" ]; then
  node "$ROOT/scripts/reset-data.mjs" "$MYSQL_URL" "$MYSQL_USER" "$MYSQL_PASS" "$REDIS_URL" || true
fi

# ---------- 0. 清场：杀掉上一轮残留的同端口进程（陈旧 mock/实例会让新进程绑定失败且难以察觉） ----------
for PORT_CLEAN in "$LLM_MOCK_PORT" "$BENCH_MCP_PORT" "$APPROVAL_MCP_PORT" "$DIRECT_MCP_PORT" "$SANDBOX_MOCK_PORT" "$E2E_BASE_PORT" "$((E2E_BASE_PORT + 1))" "$((E2E_BASE_PORT + 2))" "$((E2E_BASE_PORT + 100))" "$((E2E_BASE_PORT + 101))" "$((E2E_BASE_PORT + 102))"; do
  PIDS=$(ss -ltnp 2>/dev/null | grep ":${PORT_CLEAN} " | grep -oP 'pid=\K[0-9]+' | sort -u || true)
  for p in $PIDS; do kill -9 "$p" 2>/dev/null || true; done
done
sleep 1

# ---------- 1. 渲染 agent-config（MCP 地址按实际端口） ----------
AGENT_CFG="$RUNTIME/agent-config"
rm -rf "$AGENT_CFG"
cp -r "$ROOT/fixtures/agent-config" "$AGENT_CFG"
for f in "$AGENT_CFG"/mcp-configs/*/config.yaml; do
  sed -i "s|http://127.0.0.1:8813|http://127.0.0.1:${APPROVAL_MCP_PORT}|g; s|http://127.0.0.1:8814|http://127.0.0.1:${DIRECT_MCP_PORT}|g; s|http://172.17.0.1:18082/mcp|http://127.0.0.1:${BENCH_MCP_PORT}/mcp|g; s|http://127.0.0.1:18082/mcp|http://127.0.0.1:${BENCH_MCP_PORT}/mcp|g" "$f"
done


# ---------- 1.5 最小 logback 配置（仅控制台）：应用自带配置强写 /applog，CI 非 root 不可写 ----------
cat > "$AGENT_CFG/logback-e2e.xml" <<'XML'
<configuration>
  <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
    <encoder><pattern>%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n</pattern></encoder>
  </appender>
  <root level="INFO"><appender-ref ref="CONSOLE"/></root>
</configuration>
XML

# ---------- 1.2 protocol-multi 组：lead 副本注入远程 subAgents（指向 member LB，协议 token） ----------
# lead fixture 无 agents 声明（core/protocol 组不需要）；P 组经 lead LB 随机路由 spawn
# → member LB 随机路由受理，跨副本登记/落卡/唤醒由 P1-P4 断言（§18.4）。
if [ "$E2E_GROUP" = "protocol-multi" ]; then
  MEMBER_LB="http://127.0.0.1:$((E2E_BASE_PORT + 1))"
  for NAME in lead1 lead2; do
    CFG="$RUNTIME/agent-config-$NAME"
    rm -rf "$CFG"; cp -r "$AGENT_CFG" "$CFG"
    python3 - "$CFG/AGENTS.md" "$MEMBER_LB" <<'PY'
import sys
path, member_lb = sys.argv[1], sys.argv[2]
s = open(path, encoding='utf-8').read()
decl = f"""agents:
  - vendor: "agentmanager"
    agent: "e2e-agent"
    version: "1.0.0"
    role: "远程子 agent（P 组委派目标，指向 member LB）"
    endpoint: "{member_lb}"

"""
s = s.replace("mcpServers:", decl + "mcpServers:", 1)
open(path, 'w', encoding='utf-8').write(s)
PY
  done
fi
# ---------- 2. mock 进程 ----------
MOCK_LLM_PORT="$LLM_MOCK_PORT" BENCH_MCP_PORT="$BENCH_MCP_PORT" node "$ROOT/mock/llm-server.mjs" > "$LOGS/mock-llm.log" 2>&1 &
echo $! > "$RUNTIME/mock-llm.pid"
MOCK_MCP_PORT="$BENCH_MCP_PORT" node "$ROOT/../bench/mock-mcp/server.js" > "$LOGS/mock-bench-mcp.log" 2>&1 &
echo $! > "$RUNTIME/mock-bench-mcp.pid"
python3 "$ROOT/mock/approval-mcp.py" > "$LOGS/mock-approval-mcp.log" 2>&1 &
echo $! > "$RUNTIME/mock-approval-mcp.pid"
DIRECT_MCP_PORT="$DIRECT_MCP_PORT" python3 "$ROOT/mock/direct-return-mcp.py" > "$LOGS/mock-direct-mcp.log" 2>&1 &
echo $! > "$RUNTIME/mock-direct-mcp.pid"

"$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${LLM_MOCK_PORT}/health" 30 mock-llm
"$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${BENCH_MCP_PORT}/health" 30 mock-bench-mcp
"$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:8813/stats" 30 mock-approval-mcp
"$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${DIRECT_MCP_PORT}/calls" 30 mock-direct-mcp

# approval MCP 地址跟随端口：python 版端口固定 8813，非默认端口经 socat 转发兜底
if [ "$APPROVAL_MCP_PORT" != "8813" ]; then
  nohup python3 -c "
import socket, threading

def pipe(a, b):
    try:
        while True:
            d = a.recv(65536)
            if not d: break
            b.sendall(d)
    except Exception:
        pass
    finally:
        a.close(); b.close()

srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(('127.0.0.1', ${APPROVAL_MCP_PORT})); srv.listen(64)
while True:
    a, _ = srv.accept()
    b = socket.socket(); b.connect(('127.0.0.1', 8813))
    threading.Thread(target=pipe, args=(a, b), daemon=True).start()
    threading.Thread(target=pipe, args=(b, a), daemon=True).start()
" > "$LOGS/approval-port-fwd.log" 2>&1 &
  echo $! > "$RUNTIME/approval-fwd.pid"
  "$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${APPROVAL_MCP_PORT}/stats" 30 approval-fwd
fi

SANDBOX_PID=""
if [ "$SANDBOX_ENABLED" = "true" ]; then
  MOCK_SANDBOX_PORT="$SANDBOX_MOCK_PORT" MOCK_SANDBOX_ROOT="$RUNTIME/sandboxes" \
    node "$ROOT/mock/sandbox-server.mjs" > "$LOGS/mock-sandbox.log" 2>&1 &
  SANDBOX_PID=$!
  echo "$SANDBOX_PID" > "$RUNTIME/mock-sandbox.pid"
  "$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${SANDBOX_MOCK_PORT}/health" 30 mock-sandbox
fi

# ---------- 3. 被测实例 ----------
start_jar() { # $1=端口 $2=名字（启动逻辑独立为 scripts/start-agent.sh，R4 retry 重建副本复用同一语义）
  "$ROOT/scripts/start-agent.sh" "$2" "$1"
}

start_lb() { # $1=对外端口 $2/$3=upstream 副本端口 $4=容器名（protocol-multi P 组：随机路由 LB）
  NGINX_CONF="$RUNTIME/nginx-$4.conf"
  sed "s|__UPSTREAM_A__|host.docker.internal:$2|g; s|__UPSTREAM_B__|host.docker.internal:$3|g" \
    "$ROOT/fixtures/nginx-lb.conf.template" > "$NGINX_CONF"
  docker rm -f "e2e-$4" >/dev/null 2>&1 || true
  docker run -d --name "e2e-$4" -p "$1:80" --add-host=host.docker.internal:host-gateway \
    -v "$NGINX_CONF:/etc/nginx/nginx.conf:ro" nginx:alpine > /dev/null
  "$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:$1/health" 30 "$4"
}

case "$E2E_GROUP" in
  core|sandbox|agui)
    start_jar "$E2E_BASE_PORT" "a"
    ;;
  lifecycle)
    # L 组（sandbox-pool-opensandbox-design §9.3）：a = 生命周期开（E2E_BASE 主断言实例）；
    # off = SANDBOX_LIFECYCLE_ENABLED=false 基线对照（L8 总开关回退，同参沙箱环境）
    start_jar "$E2E_BASE_PORT" "a"
    SANDBOX_LIFECYCLE_ENABLED=false start_jar "$((E2E_BASE_PORT + 1))" "off"
    ;;
  lifecycle-reuse)
    start_jar "$E2E_BASE_PORT" "a"
    ;;
  router)
    # RT 组（subpath-routing-design §9.3 本地变体）：单实例 + platform-router nginx
    # （fixtures/nginx-router.conf.template，与 manifests/platform-router.yaml 语义同源）。
    # 端口分配：8100 agent / 8101 router（routerBase 写入 env.json，全部用例走 /agent/{short} 前缀）。
    start_jar "$E2E_BASE_PORT" "a"
    ROUTER_PORT="$((E2E_BASE_PORT + 1))"
    NGINX_CONF="$RUNTIME/nginx-router.conf"
    sed "s|__UPSTREAM__|host.docker.internal:$E2E_BASE_PORT|g" \
      "$ROOT/fixtures/nginx-router.conf.template" > "$NGINX_CONF"
    docker rm -f e2e-router >/dev/null 2>&1 || true
    docker run -d --name e2e-router -p "$ROUTER_PORT:80" --add-host=host.docker.internal:host-gateway \
      -v "$NGINX_CONF:/etc/nginx/nginx.conf:ro" nginx:1.27.1-alpine > /dev/null
    "$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${ROUTER_PORT}/agent/e2e-x/health" 30 router
    ;;
  multi)
    start_jar "$((E2E_BASE_PORT + 1))" "a"
    start_jar "$((E2E_BASE_PORT + 2))" "b"
    # nginx 轮询 LB（刷新续传必须由基础设施真实发生随机路由）
    NGINX_CONF="$RUNTIME/nginx-lb.conf"
    sed "s|__UPSTREAM_A__|host.docker.internal:$((E2E_BASE_PORT + 1))|g; s|__UPSTREAM_B__|host.docker.internal:$((E2E_BASE_PORT + 2))|g" "$ROOT/fixtures/nginx-lb.conf.template" > "$NGINX_CONF"
    docker rm -f e2e-lb >/dev/null 2>&1 || true
    docker run -d --name e2e-lb -p "$E2E_BASE_PORT:80" --add-host=host.docker.internal:host-gateway \
      -v "$NGINX_CONF:/etc/nginx/nginx.conf:ro" nginx:alpine > /dev/null
    "$ROOT/scripts/wait-ready.sh" "http://127.0.0.1:${E2E_BASE_PORT}/health" 30 nginx-lb
    ;;
  protocol)
    # T 组先行（travel-fulfillment 设计 §11 M1 / PR #62 遗留 P1-1 切片）：
    # a = 存量形态（协议关，断言 /tasks 404 + 基础链路零影响）；
    # p = 协议实例（AGENT_PROTOCOL_ENABLED=true + 固定 token，断言无/错 token 401、
    #     卡片透出 agent_protocol）。spawn/确认/拒绝/超时/父崩溃五场景需 mock-LLM
    #     双进程脚本化编排，属 T 组二期。
    # p 同时开启 A2A Job（Issue #69 §6：E2E 双副本同键收敛在阶段 3 P7；
    #     此处单实例覆盖 401/400/幂等命中/GET 404 等 HTTP 面）
    start_jar "$E2E_BASE_PORT" "a"
    AGENT_PROTOCOL_ENABLED=true AGENT_PROTOCOL_AUTH_TOKEN="e2e-protocol-token" \
      AGENT_A2A_JOB_ENABLED=true AGENT_A2A_JOB_TOKEN="e2e-a2ajob-token" \
      start_jar "$((E2E_BASE_PORT + 1))" "p"
    ;;
  protocol-multi)
    # P 组（travel-fulfillment 设计 §18.4 多副本门禁）：lead×2 + member×2，
    # 各自 nginx 轮询 LB（随机路由无粘性）、共享同一 MySQL/Redis（多副本语义前提，
    # 与 R 组同款）。端口分配（E2E_BASE_PORT=8100）：8100 lead LB / 8101 member LB /
    # 8102 存量对照实例 / 8103-8104 member 副本 / 8105-8106 lead 副本。
    start_jar "$((E2E_BASE_PORT + 2))" "a"
    for i in 1 2; do
      AGENT_PROTOCOL_ENABLED=true AGENT_PROTOCOL_AUTH_TOKEN="e2e-protocol-token" \
        AGENT_A2A_JOB_ENABLED=true AGENT_A2A_JOB_TOKEN="e2e-a2ajob-token" \
        AGENT_PROTOCOL_EVENT_BUS=redis \
        start_jar "$((E2E_BASE_PORT + 2 + i))" "member$i"
      E2E_AGENT_CONFIG_DIR="$RUNTIME/agent-config-lead$i" \
        AGENT_PROTOCOL_ENABLED=true AGENT_PROTOCOL_AUTH_TOKEN="e2e-protocol-token" \
        AGENT_REMOTE_HEADERS_JSON='{"X-Agent-Protocol-Token":"e2e-protocol-token"}' \
        AGENT_REMOTE_POLL_SECONDS=1 \
        start_jar "$((E2E_BASE_PORT + 4 + i))" "lead$i"
    done
    start_lb "$((E2E_BASE_PORT + 0))" "$((E2E_BASE_PORT + 5))" "$((E2E_BASE_PORT + 6))" leadlb
    start_lb "$((E2E_BASE_PORT + 1))" "$((E2E_BASE_PORT + 3))" "$((E2E_BASE_PORT + 4))" memberlb
    ;;
  *) echo "E2E_GROUP 必须是 core|multi|sandbox|lifecycle|lifecycle-reuse|protocol|protocol-multi|router"; exit 1;;
esac

# ---------- 4. env.json ----------
# mysql*/redis* 字段供 start-agent.sh 与种子设施回读：本地两段式运行（env-up 与
# playwright 分属两条命令）时 DB/Redis 地址经此文件传递，无须手工贯穿环境变量；
# 显式注入的 env 仍然优先（回读只作缺省来源，见 start-agent.sh / lib/archive-seed.ts）
cat > "$RUNTIME/env.json" <<EOF
{
  "group": "$E2E_GROUP",
  "base": "http://127.0.0.1:${E2E_BASE_PORT}",
  "routerBase": "http://127.0.0.1:$((E2E_BASE_PORT + 1))",
  "replicaA": "http://127.0.0.1:$((E2E_BASE_PORT + 1))",
  "replicaB": "http://127.0.0.1:$((E2E_BASE_PORT + 2))",
  "protocolBase": "http://127.0.0.1:$((E2E_BASE_PORT + 1))",
  "protoMemberLB": "http://127.0.0.1:$((E2E_BASE_PORT + 1))",
  "protoMemberA": "http://127.0.0.1:$((E2E_BASE_PORT + 3))",
  "protoMemberB": "http://127.0.0.1:$((E2E_BASE_PORT + 4))",
  "protoLeadLB": "http://127.0.0.1:$((E2E_BASE_PORT + 0))",
  "protoLeadA": "http://127.0.0.1:$((E2E_BASE_PORT + 5))",
  "protoLeadB": "http://127.0.0.1:$((E2E_BASE_PORT + 6))",
  "llmMock": "http://127.0.0.1:${LLM_MOCK_PORT}",
  "benchMcp": "http://127.0.0.1:${BENCH_MCP_PORT}",
  "approvalMcp": "http://127.0.0.1:${APPROVAL_MCP_PORT}",
  "sandboxMock": "http://127.0.0.1:${SANDBOX_MOCK_PORT}",
  "lifecycleOffBase": "http://127.0.0.1:$((E2E_BASE_PORT + 1))",
  "sandboxEnabled": $SANDBOX_ENABLED,
  "mysqlUrl": "$MYSQL_URL",
  "mysqlUser": "$MYSQL_USER",
  "mysqlPass": "$MYSQL_PASS",
  "redisUrl": "$REDIS_URL"
}
EOF
echo "[env-up] group=$E2E_GROUP base=http://127.0.0.1:${E2E_BASE_PORT} 就绪"
