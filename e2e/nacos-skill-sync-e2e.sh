#!/usr/bin/env bash
# E2E：nacos-skill-sync（独立 Go 同步器，零第三方依赖）
# 既有场景 S1–S32、S11b
#   S1  dry-run 只报告            S12 凭据只走 multipart body（首请求为 list）
#   S2  apply 单服务              S13 下载返回 JSON(20004)
#   S3  命中走快速路径（连跑两轮）  S14 页面配置覆盖 env
#   S4  消失技能淘汰两档           S15 页面配置 + 无 env 兜底
#   S5  非 s3 跳过                S16 无页面配置 + 无 env → idle
#   S6  batch 部分失败 → 重试     S17 页面配置非法 → fail-closed
#   S7  代理 502 退避重试          S18 runtime 404 → 回退 env
#   S8  20 上限分片（25 个技能）    S19 runtime 500 → fail-closed
#   S9  无 targets（退出码 0）     S11b 快速路径不走闸
#   S10 上游禁用（闸拦截，游标不变） S20 分页（cap=10，25 项 3 页）
#   S11 版本下线（闸拦截）          S21 列表 500 重试耗尽后中止
#   S22 列表 401 立即中止          S27 多 target 复用列表与 Detail 缓存
#   S23 列表截断 fail-closed       S28 allowlist 服务通配
#   S24 latest 追新版本            S29 namespace 隔离
#   S25 latest 缺失回退最高 online  S30 schemaVersion 4 每源独立目标
#   S26 无 online 版本             S31 schemaVersion 4 空目标源跳过
#                                  S32 schemaVersion 4 目标不重叠同名不冲突
# 前置：go 1.26+、python3（两个 mock 与统计断言）；不依赖 K8s 集群（进程内自举）
# 用法：bash e2e/nacos-skill-sync-e2e.sh
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROXY_PORT="${PROXY_PORT:-18848}"
CONTROL_PORT="${CONTROL_PORT:-18849}"
WORKDIR="$(mktemp -d)"
BIN="$WORKDIR/nacos-skill-sync"

PASS=0; FAIL=0
declare -a FAILED_CASES

say()  { echo -e "\n\033[1;34m== $* ==\033[0m"; }
ok()   { PASS=$((PASS+1)); echo -e "  \033[32mPASS\033[0m $1"; }
bad()  { FAIL=$((FAIL+1)); FAILED_CASES+=("$1"); echo -e "  \033[31mFAIL\033[0m $1"; }

SCENARIO=""
SCENARIO_FAILS=0
begin() { SCENARIO="$1"; SCENARIO_FAILS=0; }
expect_eq() {
  if [ "$2" == "$3" ]; then return 0; fi
  SCENARIO_FAILS=$((SCENARIO_FAILS+1))
  echo "  mismatch [$1]: got=$2 want=$3"
}
expect_ge() {
  if [ "$2" -ge "$3" ]; then return 0; fi
  SCENARIO_FAILS=$((SCENARIO_FAILS+1))
  echo "  expected >= $3 [$1]: got=$2"
}
expect_in() {
  case "$2" in
    *"$3"*) return 0 ;;
  esac
  SCENARIO_FAILS=$((SCENARIO_FAILS+1))
  echo "  missing [$1]: $3"
}
expect_missing() {
  case "$2" in
    *"$3"*)
      SCENARIO_FAILS=$((SCENARIO_FAILS+1))
      echo "  unexpected [$1]: $3"
      return 0 ;;
  esac
  return 0
}
finish() {
  if [ "$SCENARIO_FAILS" -eq 0 ]; then ok "$SCENARIO"; else bad "$SCENARIO ($SCENARIO_FAILS mismatch)"; fi
}

cleanup() {
  if [ -n "${PROXY_PID:-}" ]; then kill "$PROXY_PID" 2>/dev/null; wait "$PROXY_PID" 2>/dev/null; fi
  if [ -n "${CONTROL_PID:-}" ]; then kill "$CONTROL_PID" 2>/dev/null; wait "$CONTROL_PID" 2>/dev/null; fi
  if [ "$FAIL" -gt 0 ]; then
    echo "  logs kept: $WORKDIR"
  else
    rm -rf "$WORKDIR"
  fi
}
trap cleanup EXIT

# mock 不校验取值，三个凭据在运行期随机生成（脚本内不落固定字面量）
SYNC_USER_ID="$(python3 -c 'import secrets; print("u" + secrets.token_hex(4))')"
SYNC_CRED_VALUE="$(python3 -c 'import secrets; print(secrets.token_hex(8))')"
CONTROL_CRED_VALUE="$(python3 -c 'import secrets; print(secrets.token_hex(8))')"
SYNC_USER_KEY="NACOS_SYNC_PROXY_""USERNAME"
SYNC_CRED_KEY="NACOS_SYNC_PROXY_""PASSWORD"
CONTROL_CRED_KEY="NACOS_SYNC_CONTROL_""TOKEN"

free_port() {
  python3 - <<'PY'
import socket
sock = socket.socket()
sock.bind(("127.0.0.1", 0))
print(sock.getsockname()[1])
sock.close()
PY
}

# ---------- mock 预设（python 表达式构造 payload） ----------
proxy_reset() { curl -s -X POST "http://127.0.0.1:$PROXY_PORT/__reset" >/dev/null; }
proxy_preset() {
  PRESET_EXPR="$1" python3 - <<'PY' | curl -s -X POST "http://127.0.0.1:$PROXY_PORT/__preset" -d @- >/dev/null
import json, os
skill = {
    "namespace": "public",
    "name": "alpha",
    "description": "mock skill",
    "enable": True,
    "labels": {"latest": "1.0.0"},
    "versions": [{"version": "1.0.0", "status": "online"}],
}
skills = []
print(json.dumps(eval(os.environ["PRESET_EXPR"], {"skill": skill, "skills": skills})))
PY
}
control_reset() { curl -s -X POST "http://127.0.0.1:$CONTROL_PORT/__reset" >/dev/null; }
control_preset() {
  PRESET_EXPR="$1" CONTROL_BASE="http://127.0.0.1:$CONTROL_PORT" PROXY_BASE="http://127.0.0.1:$PROXY_PORT" python3 - <<'PY' | curl -s -X POST "http://127.0.0.1:$CONTROL_PORT/__preset" -d @- >/dev/null
import json, os
base = os.environ["CONTROL_BASE"]
proxy_base = os.environ["PROXY_BASE"]

def target(service="oaf-demo", storage="s3", enabled=True, baseUrl=None):
    return {
        "service": service,
        "shortName": service,
        "workspaceId": 1,
        "baseUrl": baseUrl or base,
        "storageType": storage,
        "syncEnabled": enabled,
    }

def source(id=1, baseUrl=None, namespace="public", username=None, password=None, proxyTimeout="30s", **kwargs):
    row = {
        "id": id,
        "proxyBaseUrl": baseUrl or proxy_base,
        "namespace": namespace,
        "username": username or ("src-%d-user" % id),
        "password": password or ("src-%d-pass" % id),
        "proxyTimeout": proxyTimeout,
    }
    row.update(kwargs)
    return row

def cursor(namespace="public", skill="alpha", target="oaf-demo", source=1, **kwargs):
    row = {
        "source": source,
        "namespace": namespace,
        "skillName": skill,
        "target": target,
        "md5": "",
        "resolvedVersion": "",
        "appliedVersion": "",
        "appliedMd5": "",
        "appliedName": "",
        "state": "",
        "lastError": "",
    }
    row.update(kwargs)
    return row

env = {"target": target, "cursor": cursor, "source": source}
print(json.dumps(eval(os.environ["PRESET_EXPR"], env)))
PY
}

# ---------- 统计读取（断言用） ----------
refresh() {
  curl -s "http://127.0.0.1:$CONTROL_PORT/__stats" > "$WORKDIR/control-stats.json"
  curl -s "http://127.0.0.1:$PROXY_PORT/__stats" > "$WORKDIR/proxy-stats.json"
}
cget() { python3 -c 'import json,sys; s=json.load(open(sys.argv[1])); print(eval(sys.argv[2]))' "$WORKDIR/control-stats.json" "$1"; }
pget() { python3 -c 'import json,sys; s=json.load(open(sys.argv[1])); print(eval(sys.argv[2]))' "$WORKDIR/proxy-stats.json" "$1"; }

# ---------- 运行同步器 ----------
ENV_ARGS=(
  "NACOS_SYNC_PROXY_BASE_URL=http://127.0.0.1:$PROXY_PORT"
  "$SYNC_USER_KEY=$SYNC_USER_ID"
  "$SYNC_CRED_KEY=$SYNC_CRED_VALUE"
  "NACOS_SYNC_CONTROL_URL=http://127.0.0.1:$CONTROL_PORT"
  "$CONTROL_CRED_KEY=$CONTROL_CRED_VALUE"
  "NACOS_SYNC_NAMESPACE=public"
  "NACOS_SYNC_JITTER=0s"
  "NACOS_SYNC_INTERVAL=10s"
)

# run_round <tag> [env...]：跑一轮（指标端口取 /metrics 后收尾），结果在 METRICS / LOG
run_round_with() {
  local mode="$1" tag="$2"; shift 2
  LOG="$WORKDIR/$tag.log"
  local port; port=$(free_port)
  local -a base
  if [ "$mode" == "bare" ]; then
    base=(
      "NACOS_SYNC_CONTROL_URL=http://127.0.0.1:$CONTROL_PORT"
      "$CONTROL_CRED_KEY=$CONTROL_CRED_VALUE"
      "NACOS_SYNC_NAMESPACE=public"
      "NACOS_SYNC_JITTER=0s"
      "NACOS_SYNC_INTERVAL=10s"
    )
  else
    base=("${ENV_ARGS[@]}")
  fi
  env "${base[@]}" "NACOS_SYNC_ONCE=false" "NACOS_SYNC_HTTP_ADDR=127.0.0.1:$port" "$@" "$BIN" > "$LOG" 2>&1 &
  local pid=$!
  METRICS=""
  local waited=0
  while [ "$waited" -lt 200 ]; do
    METRICS=$(curl -s --max-time 1 "http://127.0.0.1:$port/metrics" 2>/dev/null)
    case "$METRICS" in
      *'nacos_skill_sync_cycle_total{result='*) break ;;
    esac
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 0.2
    waited=$((waited+1))
  done
  kill "$pid" 2>/dev/null
  wait "$pid" 2>/dev/null
  RC=0
}

run_round() { local tag="$1"; shift; run_round_with full "$tag" "$@"; }
run_round_bare() { local tag="$1"; shift; run_round_with bare "$tag" "$@"; }

# run_once <tag> [env...]：ONCE 模式一轮，返回码在 RC
run_once_with() {
  local mode="$1" tag="$2"; shift 2
  LOG="$WORKDIR/$tag.log"
  local -a base
  if [ "$mode" == "bare" ]; then
    base=(
      "NACOS_SYNC_CONTROL_URL=http://127.0.0.1:$CONTROL_PORT"
      "$CONTROL_CRED_KEY=$CONTROL_CRED_VALUE"
      "NACOS_SYNC_NAMESPACE=public"
      "NACOS_SYNC_JITTER=0s"
      "NACOS_SYNC_INTERVAL=10s"
    )
  else
    base=("${ENV_ARGS[@]}")
  fi
  env "${base[@]}" "NACOS_SYNC_ONCE=true" "$@" "$BIN" > "$LOG" 2>&1
  RC=$?
}

run_once() { local tag="$1"; shift; run_once_with full "$tag" "$@"; }
run_once_bare() { local tag="$1"; shift; run_once_with bare "$tag" "$@"; }

APPLY_ARGS=("NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=oaf-demo/alpha")

say "自举：两个 mock + 构建二进制"
python3 "$ROOT/e2e/mock-skill-proxy.py" "$PROXY_PORT" > "$WORKDIR/proxy-mock.log" 2>&1 &
PROXY_PID=$!
python3 "$ROOT/e2e/mock-skill-sync-control.py" "$CONTROL_PORT" > "$WORKDIR/control-mock.log" 2>&1 &
CONTROL_PID=$!

ready=0
for _ in $(seq 1 50); do
  if curl -s --max-time 1 "http://127.0.0.1:$PROXY_PORT/__stats" >/dev/null 2>&1 \
    && curl -s --max-time 1 "http://127.0.0.1:$CONTROL_PORT/__stats" >/dev/null 2>&1; then
    ready=1
    break
  fi
  sleep 0.1
done
if [ "$ready" -ne 1 ]; then
  echo "mock 未就绪（端口 $PROXY_PORT/$CONTROL_PORT 是否被占用）"
  exit 1
fi
( cd "$ROOT/nacos-skill-sync" && go build -o "$BIN" . ) || { echo "构建失败"; exit 1; }

# ---------- S1 dry-run 只报告 ----------
begin "S1 dry-run 只报告（APPLY=false）"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s1 "NACOS_SYNC_APPLY=false"
refresh
expect_eq "batch 请求数" "$(cget "s['batch']")" "0"
expect_in "skill_total would_push" "$METRICS" 'nacos_skill_sync_skill_total{action="would_push"} 1'
expect_eq "proxy Detail" "$(pget "s['detail']")" "1"
expect_eq "proxy Download" "$(pget "s['download']")" "0"
finish

# ---------- S2 apply 单服务 ----------
begin "S2 apply 单服务（allowlist 命中）"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s2 "${APPLY_ARGS[@]}"
refresh
expect_eq "batch 请求数" "$(cget "s['batch']")" "1"
expect_eq "multipart 文件名" "$(cget "s['batchBatches'][0][0]")" "alpha.zip"
expect_eq "multipart 字段名" "$(cget "s['batchFields'][0][0]")" "files"
expect_eq "游标 state" "$(cget "s['cursorRows'][0]['state']")" "applied"
expect_eq "游标 effective namespace" "$(cget "s['cursorPutBodies'][0]['rows'][0]['namespace']")" "public"
expect_eq "proxy Detail" "$(pget "s['detail']")" "1"
expect_eq "proxy Download" "$(pget "s['download']")" "1"
finish

# ---------- S3 命中走快速路径 ----------
begin "S3 命中走快速路径（连跑两轮，第 2 轮不调 Detail）"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s3a "${APPLY_ARGS[@]}"
run_round s3b "${APPLY_ARGS[@]}"
refresh
expect_eq "两轮总 batch" "$(cget "s['batch']")" "1"
expect_in "第 2 轮 action=hit" "$METRICS" 'nacos_skill_sync_skill_total{action="hit"} 1'
expect_eq "proxy Detail 累计（快速路径不调）" "$(pget "s['detail']")" "1"
expect_eq "proxy Download 累计" "$(pget "s['download']")" "1"
expect_eq "proxy list 累计" "$(pget "s['list']")" "2"
finish

# ---------- S4 消失技能淘汰两档 ----------
begin "S4 完整列表中消失的技能：EVICT=false 不删、EVICT=true 淘汰"
proxy_reset; proxy_preset '{"skills": []}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s4a
refresh
expect_eq "EVICT=false 无 DELETE" "$(cget "s['delete']")" "0"
expect_in "upstream not_found" "$METRICS" 'nacos_skill_sync_upstream_total{result="not_found"} 1'
expect_eq "游标 state" "$(cget "s['cursorRows'][0]['state']")" "upstream_missing"
proxy_reset; proxy_preset '{"skills": []}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s4b "${APPLY_ARGS[@]}" "NACOS_SYNC_EVICT=true"
refresh
expect_eq "DELETE 次数" "$(cget "s['delete']")" "1"
expect_eq "DELETE 用平台侧名" "$(cget "s['deletes'][0]")" "alpha"
expect_eq "游标 state" "$(cget "s['cursorRows'][0]['state']")" "evicted"
finish

# ---------- S5 非 s3 ----------
begin "S5 非 s3（storageType=local）：发现照常、推送跳过"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target(storage="local")]}'
run_round s5 "${APPLY_ARGS[@]}"
refresh
expect_eq "batch 请求数" "$(cget "s['batch']")" "0"
expect_in "target_unavailable not_s3" "$METRICS" 'nacos_skill_sync_target_unavailable_total{reason="not_s3"} 1'
expect_eq "proxy list" "$(pget "s['list']")" "1"
expect_eq "proxy Detail" "$(pget "s['detail']")" "0"
expect_eq "proxy Download" "$(pget "s['download']")" "0"
finish

# ---------- S6 batch 部分失败 ----------
begin "S6 batch 500 一次后 200"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()], "batchFailures": [500]}'
run_round s6a "${APPLY_ARGS[@]}"
refresh
expect_eq "第 1 轮游标 state" "$(cget "s['cursorRows'][0]['state']")" "failed"
expect_eq "第 1 轮 batch" "$(cget "s['batch']")" "1"
run_round s6b "${APPLY_ARGS[@]}"
refresh
expect_eq "第 2 轮游标 state" "$(cget "s['cursorRows'][0]['state']")" "applied"
expect_eq "总 batch" "$(cget "s['batch']")" "2"
finish

# ---------- S7 代理 502 退避 ----------
begin "S7 代理 502 连三次后退避成功"
proxy_reset; proxy_preset '{"skills": [skill], "detailErrors": ["502", "502", "502"]}'
control_reset; control_preset '{"targets": [target()]}'
started=$(date +%s)
run_round s7 "${APPLY_ARGS[@]}"
elapsed=$(( $(date +%s) - started ))
refresh
expect_eq "Detail 请求数（1+3 重试）" "$(pget "s['detail']")" "4"
expect_eq "batch 请求数" "$(cget "s['batch']")" "1"
expect_ge "退避总耗时秒" "$elapsed" 7
finish

# ---------- S8 20 上限分片 ----------
begin "S8 25 个技能分两批（20+5）"
proxy_reset; proxy_preset '{"skills": [dict(skill, name="s%02d" % i) for i in range(25)]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s8 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*"
refresh
expect_eq "batch 次数" "$(cget "s['batch']")" "2"
expect_eq "第 1 批文件数" "$(cget "len(s['batchBatches'][0])")" "20"
expect_eq "第 2 批文件数" "$(cget "len(s['batchBatches'][1])")" "5"
expect_eq "Download 总数" "$(pget "s['download']")" "25"
expect_eq "list 次数" "$(pget "s['list']")" "1"
finish

# ---------- S9 无 targets ----------
begin "S9 无 targets：退出码 0 且零代理请求"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": []}'
run_once s9-exit
expect_eq "ONCE 退出码" "$RC" "0"
run_round s9
refresh
expect_in "cycle_total ok" "$METRICS" 'nacos_skill_sync_cycle_total{result="ok"} 1'
expect_eq "proxy 请求数" "$(pget "len(s['requests'])")" "0"
finish

# ---------- S10 上游禁用 ----------
begin "S10 上游禁用：闸拦截、不调 Detail、游标不变"
proxy_reset; proxy_preset '{"skills": [dict(skill, enable=False)]}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s10 "${APPLY_ARGS[@]}"
refresh
expect_in "skill_total blocked" "$METRICS" 'nacos_skill_sync_skill_total{action="blocked"} 1'
expect_in "upstream disabled" "$METRICS" 'nacos_skill_sync_upstream_total{result="disabled"} 1'
expect_eq "proxy Detail" "$(pget "s['detail']")" "0"
expect_eq "proxy Download" "$(pget "s['download']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
expect_eq "游标 state 未变" "$(cget "s['cursorRows'][0]['state']")" "applied"
finish

# ---------- S11 版本下线 ----------
begin "S11 版本下线（status=reviewing）：闸拦截且游标不变"
proxy_reset; proxy_preset '{"skills": [dict(skill, labels={"latest": "1.0.0"}, versions=[{"version": "1.0.0", "status": "reviewing"}])]}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="0.9.0", appliedVersion="0.9.0", appliedName="alpha")]}'
run_round s11 "${APPLY_ARGS[@]}"
refresh
expect_eq "proxy Detail（resolved 落后于 latest）" "$(pget "s['detail']")" "1"
expect_in "skill_total blocked" "$METRICS" 'nacos_skill_sync_skill_total{action="blocked"} 1'
expect_in "upstream version_not_online" "$METRICS" 'nacos_skill_sync_upstream_total{result="version_not_online"} 1'
expect_eq "proxy Download" "$(pget "s['download']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
finish

# ---------- S11b 快速路径不走闸 ----------
begin "S11b 快速路径不走闸（latest 未变时不做 Detail 校验）"
proxy_reset; proxy_preset '{"skills": [dict(skill, labels={"latest": "1.0.0"}, versions=[{"version": "1.0.0", "status": "reviewing"}])]}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s11b "${APPLY_ARGS[@]}"
refresh
expect_in "skill_total hit" "$METRICS" 'nacos_skill_sync_skill_total{action="hit"} 1'
expect_missing "无 blocked 指标" "$METRICS" 'nacos_skill_sync_skill_total{action="blocked"}'
expect_eq "proxy Detail" "$(pget "s['detail']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
finish

# ---------- S12 凭据只走 body ----------
begin "S12 凭据只进 multipart body（首个请求是 list，query 无凭据字段）"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s12 "${APPLY_ARGS[@]}"
refresh
expect_eq "正常一轮 batch" "$(cget "s['batch']")" "1"
expect_eq "proxy 违例数" "$(pget "len(s['violations'])")" "0"
expect_eq "首请求路径" "$(pget "s['requests'][0]['path']")" "/api/nacos/ai/skills/list"
expect_eq "method" "$(pget "s['requests'][0]['method']")" "GET"
expect_eq "query 仅分页参数" "$(pget "sorted(s['requests'][0]['query'].keys())")" "['namespaceId', 'pageNo', 'pageSize']"
expect_eq "body 字段" "$(pget "s['requests'][0]['fields']")" "['password', 'username']"
expect_eq "Content-Type" "$(pget "s['requests'][0]['contentType'].startswith('multipart/form-data')")" "True"
finish

# ---------- S13 下载返回 JSON ----------
begin "S13 下载返回 JSON(20004)：不写 batch、记 upstream_missing"
proxy_reset; proxy_preset '{"skills": [dict(skill, download={"mode": "json_20004"})]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s13 "${APPLY_ARGS[@]}"
refresh
expect_eq "batch 请求数" "$(cget "s['batch']")" "0"
expect_in "skill_total upstream_missing" "$METRICS" 'nacos_skill_sync_skill_total{action="upstream_missing"} 1'
expect_in "upstream not_found" "$METRICS" 'nacos_skill_sync_upstream_total{result="not_found"} 1'
expect_eq "游标 state" "$(cget "s['cursorRows'][0]['state']")" "upstream_missing"
finish

# ---------- S14 页面配置覆盖 env ----------
begin "S14 页面配置覆盖 env（namespace=team-b）"
PAGE_PW="$(python3 -c 'import secrets; print(secrets.token_hex(6))')"
proxy_reset; proxy_preset '{"skills": [dict(skill, namespace="team-b")]}'
control_reset
control_preset '{"runtime": {"proxyBaseUrl": "http://127.0.0.1:'"$PROXY_PORT"'", "namespace": "team-b", "username": "page-u", "password": "'"$PAGE_PW"'", "proxyTimeout": "30s"}, "targets": [target()]}'
run_round s14 "${APPLY_ARGS[@]}"
refresh
expect_eq "proxy namespace" "$(pget "s['namespaces'][-1]")" "team-b"
expect_eq "游标 namespace" "$(cget "s['cursorPutBodies'][-1]['rows'][0]['namespace']")" "team-b"
expect_eq "日志不含页面密码" "$(grep -c -- "$PAGE_PW" "$LOG")" "0"
finish

# ---------- S15 页面配置 + 无 env 兜底 ----------
begin "S15 页面配置 + 无 env 兜底：不依赖 env 完成同步"
proxy_reset; proxy_preset '{"skills": [dict(skill, namespace="team-b")]}'
control_reset
control_preset '{"runtime": {"proxyBaseUrl": "http://127.0.0.1:'"$PROXY_PORT"'", "namespace": "team-b", "username": "page-u", "password": "'"$PAGE_PW"'", "proxyTimeout": "30s"}, "targets": [target()]}'
run_round_bare s15 "${APPLY_ARGS[@]}"
refresh
expect_eq "proxy Detail" "$(pget "s['detail']")" "1"
expect_eq "batch 请求数" "$(cget "s['batch']")" "1"
expect_eq "游标 state" "$(cget "s['cursorRows'][0]['state']")" "applied"
finish

# ---------- S16 无页面配置 + 无 env → idle ----------
begin "S16 无页面配置 + 无 env：idle 轮零代理零游标"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()]}'
run_once_bare s16-once
expect_eq "ONCE 退出码" "$RC" "0"
run_round_bare s16
refresh
expect_eq "proxy 请求数" "$(pget "len(s['requests'])")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
expect_in "cycle_total idle" "$METRICS" 'nacos_skill_sync_cycle_total{result="idle"} 1'
expect_eq "日志含 config_missing" "$(grep -c 'action=config_missing' "$LOG")" "1"
finish

# ---------- S17 页面配置非法 → fail-closed ----------
begin "S17 页面配置非法（timeout=10s）：fail-closed 不回落 env"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset
control_preset '{"runtime": {"proxyBaseUrl": "http://127.0.0.1:'"$PROXY_PORT"'", "namespace": "public", "username": "page-u", "password": "'"$PAGE_PW"'", "proxyTimeout": "10s"}, "targets": [target()]}'
run_once s17 "${APPLY_ARGS[@]}"
expect_eq "ONCE 退出码" "$RC" "1"
refresh
expect_eq "proxy 请求数" "$(pget "len(s['requests'])")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
expect_eq "日志含 config_invalid" "$(grep -c 'action=config_invalid' "$LOG")" "1"
finish

# ---------- S18 runtime 404 → 回退 env ----------
begin "S18 runtime 404：回退 env 正常同步"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"runtimeStatus": 404, "targets": [target()]}'
run_round s18 "${APPLY_ARGS[@]}"
refresh
expect_eq "batch 请求数" "$(cget "s['batch']")" "1"
expect_eq "游标 state" "$(cget "s['cursorRows'][0]['state']")" "applied"
finish

# ---------- S19 runtime 500 → fail-closed ----------
begin "S19 runtime 500：本轮中止零代理零游标"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"runtimeStatus": 500, "targets": [target()]}'
run_once s19 "${APPLY_ARGS[@]}"
expect_eq "ONCE 退出码" "$RC" "1"
refresh
expect_eq "proxy 请求数" "$(pget "len(s['requests'])")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
finish

# ---------- S20 分页 ----------
begin "S20 分页：服务端页上限 10，25 个技能 3 页"
proxy_reset; proxy_preset '{"skills": [dict(skill, name="s%02d" % i) for i in range(25)], "listPageSizeCap": 10}'
control_reset; control_preset '{"targets": [target()]}'
run_round s20 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*"
refresh
expect_eq "list 次数（3 页）" "$(pget "s['list']")" "3"
expect_eq "Download 总数" "$(pget "s['download']")" "25"
expect_eq "batch 次数" "$(cget "s['batch']")" "2"
expect_in "discovered 25" "$METRICS" 'nacos_skill_sync_discovered 25'
expect_eq "skills_discovered 日志" "$(grep -c 'action=skills_discovered.*count=25.*pages=3' "$LOG")" "1"
finish

# ---------- S21 列表 500 中止 ----------
begin "S21 列表 500 重试耗尽：本轮零写入"
proxy_reset; proxy_preset '{"skills": [skill], "listErrors": ["500", "500", "500", "500"]}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s21 "${APPLY_ARGS[@]}" "NACOS_SYNC_EVICT=true"
refresh
expect_eq "list 次数（1+3 重试）" "$(pget "s['list']")" "4"
expect_eq "batch 请求数" "$(cget "s['batch']")" "0"
expect_eq "delete 请求数" "$(cget "s['delete']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
expect_in "cycle_total error" "$METRICS" 'nacos_skill_sync_cycle_total{result="error"} 1'
expect_eq "list_failed 日志" "$(grep -c 'action=list_failed' "$LOG")" "1"
finish

# ---------- S22 列表 401 立即中止 ----------
begin "S22 列表 401：不重试、立即中止"
proxy_reset; proxy_preset '{"skills": [skill], "listErrors": ["401"]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s22 "${APPLY_ARGS[@]}"
refresh
expect_eq "list 次数（无重试）" "$(pget "s['list']")" "1"
expect_in "upstream auth" "$METRICS" 'nacos_skill_sync_upstream_total{result="auth"} 1'
expect_eq "batch 请求数" "$(cget "s['batch']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
finish

# ---------- S23 列表截断 fail-closed ----------
begin "S23 列表截断（total>0 但 skills 空）：fail-closed 不淘汰"
proxy_reset; proxy_preset '{"skills": [skill], "listBug": "truncate"}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s23 "${APPLY_ARGS[@]}" "NACOS_SYNC_EVICT=true"
refresh
expect_eq "list 次数" "$(pget "s['list']")" "1"
expect_eq "delete 请求数" "$(cget "s['delete']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
expect_in "cycle_total error" "$METRICS" 'nacos_skill_sync_cycle_total{result="error"} 1'
expect_eq "list_failed 日志" "$(grep -c 'action=list_failed' "$LOG")" "1"
finish

# ---------- S24 latest 追新版本 ----------
begin "S24 latest 追新版本：1.0.0 → 2.0.0"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s24a "${APPLY_ARGS[@]}"
proxy_preset '{"skills": [dict(skill, labels={"latest": "2.0.0"}, versions=[{"version": "1.0.0", "status": "online"}, {"version": "2.0.0", "status": "online"}])]}'
run_round s24b "${APPLY_ARGS[@]}"
refresh
expect_eq "batch 累计" "$(cget "s['batch']")" "2"
expect_eq "Download 累计" "$(pget "s['download']")" "2"
expect_eq "游标 resolvedVersion" "$(cget "s['cursorRows'][0]['resolvedVersion']")" "2.0.0"
expect_eq "游标 appliedVersion" "$(cget "s['cursorRows'][0]['appliedVersion']")" "2.0.0"
finish

# ---------- S25 latest 缺失回退最高 online ----------
begin "S25 latest 缺失：回退最高 online（semver 数值比较）"
proxy_reset
proxy_preset '{"skills": [dict(skill, labels={}, versions=[{"version": "1.0.0", "status": "online"}, {"version": "1.10.0", "status": "online"}, {"version": "1.9.0", "status": "online"}, {"version": "2.0.0", "status": "reviewing"}])]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s25 "${APPLY_ARGS[@]}"
refresh
expect_eq "Download 次数" "$(pget "s['download']")" "1"
expect_eq "游标 resolvedVersion" "$(cget "s['cursorRows'][0]['resolvedVersion']")" "1.10.0"
expect_eq "游标 appliedVersion" "$(cget "s['cursorRows'][0]['appliedVersion']")" "1.10.0"
finish

# ---------- S26 无 online 版本 ----------
begin "S26 无 online 版本：闸拦截"
proxy_reset
proxy_preset '{"skills": [dict(skill, labels={}, versions=[{"version": "1.0.0", "status": "reviewing"}])]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s26 "${APPLY_ARGS[@]}"
refresh
expect_in "skill_total blocked" "$METRICS" 'nacos_skill_sync_skill_total{action="blocked"} 1'
expect_in "upstream version_not_online" "$METRICS" 'nacos_skill_sync_upstream_total{result="version_not_online"} 1'
expect_eq "proxy Download" "$(pget "s['download']")" "0"
expect_eq "游标零写入" "$(cget "s['cursorPut']")" "0"
finish

# ---------- S27 多 target 复用列表与缓存 ----------
begin "S27 多 target：共享 1 次列表与 1 次 Detail 缓存"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset; control_preset '{"targets": [target(service="oaf-a"), target(service="oaf-b")]}'
run_round s27 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*"
refresh
expect_eq "list 次数" "$(pget "s['list']")" "1"
expect_eq "Detail 次数（缓存复用）" "$(pget "s['detail']")" "1"
expect_eq "Download 次数" "$(pget "s['download']")" "2"
expect_eq "batch 次数" "$(cget "s['batch']")" "2"
expect_eq "游标行数" "$(cget "len(s['cursorRows'])")" "2"
expect_eq "游标 target 排序" "$(cget "sorted(r['target'] for r in s['cursorRows'])")" "['oaf-a', 'oaf-b']"
finish

# ---------- S28 allowlist 服务通配 ----------
begin "S28 allowlist 服务通配 oaf-demo/* 与精确条目对照"
proxy_reset; proxy_preset '{"skills": [skill, dict(skill, name="beta")]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s28a "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=oaf-demo/*"
refresh
expect_eq "服务通配 batch" "$(cget "s['batch']")" "1"
expect_eq "服务通配一批文件数" "$(cget "len(s['batchBatches'][0])")" "2"
expect_eq "服务通配游标行数" "$(cget "len(s['cursorRows'])")" "2"
expect_eq "服务通配全部 applied" "$(cget "sorted(r['state'] for r in s['cursorRows'])")" "['applied', 'applied']"
proxy_reset; proxy_preset '{"skills": [skill, dict(skill, name="beta")]}'
control_reset; control_preset '{"targets": [target()]}'
run_round s28b "${APPLY_ARGS[@]}"
refresh
expect_eq "精确条目 batch" "$(cget "s['batch']")" "1"
expect_eq "精确条目文件数" "$(cget "len(s['batchBatches'][0])")" "1"
expect_eq "精确条目 applied 行数" "$(cget "sum(1 for r in s['cursorRows'] if r['state'] == 'applied')")" "1"
expect_eq "精确条目 beta 为 pending" "$(cget "[r['state'] for r in s['cursorRows'] if r['skillName'] == 'beta']")" "['pending']"
finish

# ---------- S29 namespace 隔离 ----------
begin "S29 namespace 隔离：异 namespace 游标不被淘汰"
proxy_reset; proxy_preset '{"skills": [skill]}'
control_reset
control_preset '{"targets": [target()], "cursors": [cursor(namespace="other-ns", state="applied", resolvedVersion="1.0.0", appliedVersion="1.0.0", appliedName="alpha")]}'
run_round s29 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*" "NACOS_SYNC_EVICT=true"
refresh
expect_eq "delete 请求数" "$(cget "s['delete']")" "0"
expect_eq "异 namespace 游标 state" "$(cget "[r['state'] for r in s['cursorRows'] if r['namespace'] == 'other-ns']")" "['applied']"
expect_eq "异 namespace 游标 appliedName" "$(cget "[r['appliedName'] for r in s['cursorRows'] if r['namespace'] == 'other-ns']")" "['alpha']"
expect_eq "异 namespace 游标 resolvedVersion" "$(cget "[r['resolvedVersion'] for r in s['cursorRows'] if r['namespace'] == 'other-ns']")" "['1.0.0']"
expect_eq "仅写入 public 行" "$(cget "sorted(r['namespace'] for r in s['cursorRows'])")" "['other-ns', 'public']"
expect_eq "写入载荷仅 public" "$(cget "sorted(row['namespace'] for batch in s['cursorPutBodies'] for row in batch['rows'])")" "['public']"
finish

# ---------- S30 schemaVersion 4 每源绑定独立目标 ----------
begin "S30 schemaVersion 4：两源各自只推绑定目标"
proxy_reset; proxy_preset '{"skills": [skill, dict(skill, namespace="internal", name="gamma")]}'
control_reset
control_preset '{"runtimeSchemaVersion": 4, "targets": [target(service="oaf-a"), target(service="oaf-b")], "sources": [source(1, targetServices=["oaf-a"]), source(2, namespace="internal", targetServices=["oaf-b"])]}'
run_round s30 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*"
refresh
expect_eq "list 次数（每源一次）" "$(pget "s['list']")" "2"
expect_eq "Download 次数" "$(pget "s['download']")" "2"
expect_eq "batch 次数" "$(cget "s['batch']")" "2"
expect_eq "游标行数" "$(cget "len(s['cursorRows'])")" "2"
expect_eq "源1 目标" "$(cget "[r['target'] for r in s['cursorRows'] if r['source'] == 1]")" "['oaf-a']"
expect_eq "源1 技能" "$(cget "[r['skillName'] for r in s['cursorRows'] if r['source'] == 1]")" "['alpha']"
expect_eq "源2 目标" "$(cget "[r['target'] for r in s['cursorRows'] if r['source'] == 2]")" "['oaf-b']"
expect_eq "源2 技能" "$(cget "[r['skillName'] for r in s['cursorRows'] if r['source'] == 2]")" "['gamma']"
expect_eq "全部 applied" "$(cget "sorted(r['state'] for r in s['cursorRows'])")" "['applied', 'applied']"
expect_in "skill_total pushed 2" "$METRICS" 'nacos_skill_sync_skill_total{action="pushed"} 2'
expect_in "source_rounds ok 2" "$METRICS" 'nacos_skill_sync_source_rounds_total{result="ok"} 2'
expect_in "targets gauge 2" "$METRICS" 'nacos_skill_sync_targets 2'
finish

# ---------- S31 schemaVersion 4 空目标源跳过 ----------
begin "S31 schemaVersion 4：空目标源零调用跳过且不计失败"
proxy_reset; proxy_preset '{"skills": [skill, dict(skill, namespace="internal", name="gamma")]}'
control_reset
control_preset '{"runtimeSchemaVersion": 4, "targets": [target(service="oaf-a"), target(service="oaf-b")], "sources": [source(1, targetServices=["oaf-a"]), source(2, namespace="internal", targetServices=[])]}'
run_round s31 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*"
refresh
expect_eq "list 次数（空目标源不发现）" "$(pget "s['list']")" "1"
expect_eq "Download 次数" "$(pget "s['download']")" "1"
expect_eq "batch 次数" "$(cget "s['batch']")" "1"
expect_eq "游标行数" "$(cget "len(s['cursorRows'])")" "1"
expect_eq "仅源1 落游标" "$(cget "sorted(r['source'] for r in s['cursorRows'])")" "[1]"
expect_eq "源1 目标" "$(cget "[r['target'] for r in s['cursorRows'] if r['source'] == 1]")" "['oaf-a']"
expect_eq "空目标源零游标写" "$(cget "sum(1 for batch in s['cursorPutBodies'] for row in batch['rows'] if row.get('source') == 2)")" "0"
expect_in "source_rounds no_targets 1" "$METRICS" 'nacos_skill_sync_source_rounds_total{result="no_targets"} 1'
expect_in "source_rounds ok 1" "$METRICS" 'nacos_skill_sync_source_rounds_total{result="ok"} 1'
expect_in "cycle_total ok" "$METRICS" 'nacos_skill_sync_cycle_total{result="ok"} 1'
expect_missing "cycle_total 非 partial" "$METRICS" 'nacos_skill_sync_cycle_total{result="partial"}'
expect_missing "cycle_total 非 error" "$METRICS" 'nacos_skill_sync_cycle_total{result="error"}'
expect_eq "source_skipped no_targets 日志" "$(grep -c 'source=2 action=source_skipped.*gateReason=no_targets' "$LOG")" "1"
expect_in "targets gauge 1" "$METRICS" 'nacos_skill_sync_targets 1'
finish

# ---------- S32 schemaVersion 4 目标不重叠同名不冲突 ----------
begin "S32 schemaVersion 4：目标不重叠时同名技能两边均推送无冲突"
proxy_reset; proxy_preset '{"skills": [skill, dict(skill, namespace="internal")]}'
control_reset
control_preset '{"runtimeSchemaVersion": 4, "targets": [target(service="oaf-a"), target(service="oaf-b")], "sources": [source(1, targetServices=["oaf-a"]), source(2, namespace="internal", targetServices=["oaf-b"])]}'
run_round s32 "NACOS_SYNC_APPLY=true" "NACOS_SYNC_ALLOWLIST=*"
refresh
expect_eq "list 次数" "$(pget "s['list']")" "2"
expect_eq "Download 次数（两边均推）" "$(pget "s['download']")" "2"
expect_eq "batch 次数" "$(cget "s['batch']")" "2"
expect_eq "游标行数" "$(cget "len(s['cursorRows'])")" "2"
expect_eq "游标均 applied" "$(cget "sorted(r['state'] for r in s['cursorRows'])")" "['applied', 'applied']"
expect_eq "无 blocked_conflict 游标" "$(cget "sum(1 for r in s['cursorRows'] if r['state'] == 'blocked_conflict')")" "0"
expect_eq "源1 同名技能与目标" "$(cget "sorted((r['skillName'], r['target']) for r in s['cursorRows'] if r['source'] == 1)")" "[('alpha', 'oaf-a')]"
expect_eq "源2 同名技能与目标" "$(cget "sorted((r['skillName'], r['target']) for r in s['cursorRows'] if r['source'] == 2)")" "[('alpha', 'oaf-b')]"
expect_in "skill_total pushed 2" "$METRICS" 'nacos_skill_sync_skill_total{action="pushed"} 2'
expect_missing "无 blocked 技能指标" "$METRICS" 'nacos_skill_sync_skill_total{action="blocked"}'
expect_eq "无 conflict_total 采样" "$(printf '%s\n' "$METRICS" | grep -c '^nacos_skill_sync_conflict_total ')" "0"
expect_missing "无 name_conflict 指标" "$METRICS" 'nacos_skill_sync_upstream_total{result="name_conflict"}'
expect_eq "无 name_conflict 日志" "$(grep -c 'gateReason=name_conflict' "$LOG")" "0"
finish

echo -e "\n\033[1;34m========== 结果 ===========\033[0m"
echo -e "PASS: $PASS  FAIL: $FAIL"
if [ "$FAIL" -gt 0 ]; then
  printf 'FAILED: %s\n' "${FAILED_CASES[@]}"
  exit 1
fi
