#!/usr/bin/env bash
# M5 · 模型连接（实施文档 06 §4/§5，DoD：e2e 脚本 model-switch）
# 覆盖：CRUD 唯一性/掩码/apiKey 清除；test 三分支（真实 ok / 坏端点 failed / 不可达）；
#       创建 Agent 勾选→usage pending→synced；deliver 幂等（重复 200 不重复建）；
#       删除保护（默认连接 409）；Agent /models 回读；调试会话级切换两轮断言 model
source "$(dirname "$0")/lib.sh"

TS=$(date +%s)
TOKEN=$(admin_login)
[ -n "$TOKEN" ] || { say "❌ admin 登录失败"; exit 1; }
say "-- M5 模型连接"

WS=$(seed_ws "$TOKEN" "m5-ws-$TS")
WS2=$(seed_ws "$TOKEN" "m5-ws2-$TS")
resolve_llm_env
if [ -z "$LLM_KEY" ] || [ -z "$LLM_BASE" ]; then
  skip "LLM 凭据不可得——跳过（置 LLM_API_KEY/LLM_BASE_URL/LLM_MODEL 后重跑）"; finish "M5-model-connection"; exit 2
fi

# ---- CRUD / 掩码 / 唯一性 ----
C1=$(req POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"conn-a-$TS\",\"modelId\":\"$LLM_MODEL\",\"baseUrl\":\"$LLM_BASE\",\"apiKey\":\"$LLM_KEY\"}" "" "$TOKEN")
C1_ID=$(echo "$C1" | jqr "['data']['id']")
assert_eq "建连接 201" "$([ -n "$C1_ID" ] && echo yes || echo no)" "yes"
# 掩码断言按 maskKey 公式算期望值（首3+***+尾4）；真实 key（供应商已拒绝占位 key，
# 「真实端点 ok=true」需要可用凭据）
MASK=$(python3 -c "k='$LLM_KEY'.strip();print(k[:3]+'***'+k[-4:])")
assert_contains "apiKeyMasked 掩码（无明文）" "$(echo "$C1" | head -c 2000)" "$MASK"
assert_not_contains "响应体无 apiKey 明文" "$C1" "$LLM_KEY"
assert_eq "空间内重名 400" "$(code POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"conn-a-$TS\",\"modelId\":\"m\",\"baseUrl\":\"http://x/v1\"}" "" "$TOKEN")" "400"
assert_eq "非法 baseUrl 400" "$(code POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"b-$TS\",\"modelId\":\"m\",\"baseUrl\":\"ftp://x\"}" "" "$TOKEN")" "400"
assert_eq "无主机 baseUrl 400（#156，http:// 曾漏过校验）" "$(code POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"hostless-$TS\",\"modelId\":\"m\",\"baseUrl\":\"http://\"}" "" "$TOKEN")" "400"
assert_eq "https:// 无主机同样 400（#156）" "$(code POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"hostless2-$TS\",\"modelId\":\"m\",\"baseUrl\":\"https://\"}" "" "$TOKEN")" "400"
assert_eq "超长连接名 400（#149，原 500）" "$(code POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"$(printf 'x%.0s' $(seq 200))-$TS\",\"modelId\":\"m\",\"baseUrl\":\"http://x/v1\"}" "" "$TOKEN")" "400"
assert_eq "跨空间隔离（他空间列表不含）" "$(req GET /console/workspaces/$WS2/model-connections "" "$TOKEN" | grep -c "conn-a-$TS")" "0"
assert_eq "跨空间同名连接允许（唯一性按空间）" "$(code POST /console/workspaces/$WS2/model-connections \
  "{\"name\":\"conn-a-$TS\",\"modelId\":\"$LLM_MODEL\",\"baseUrl\":\"$LLM_BASE\",\"apiKey\":\"$LLM_KEY\"}" "" "$TOKEN")" "201"

# ---- test 三分支 ----
TR=$(req POST /console/workspaces/$WS/model-connections/$C1_ID/test "" "$TOKEN")
assert_contains "真实端点 ok=true" "$TR" '"ok":true'
assert_contains "延迟毫秒返回" "$TR" '"latencyMs"'
if ! echo "$TR" | grep -q '"ok":true'; then
  skip "LLM 供应商连续 3 次不可达，跳过本模块（网络恢复后重跑）"; finish "M5-model-connection"; exit 2
fi
C2=$(req POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"conn-bad-$TS\",\"modelId\":\"$LLM_MODEL\",\"baseUrl\":\"https://invalid.m5test.invalid/v1\",\"apiKey\":\"k\"}" "" "$TOKEN" | jqr "['data']['id']")
TR2=$(req POST /console/workspaces/$WS/model-connections/$C2/test "" "$TOKEN")
assert_contains "不可达端点 ok=false" "$TR2" '"ok":false'
assert_eq "失败状态回写 failed" "$(req GET /console/workspaces/$WS/model-connections "" "$TOKEN" | python3 -c "import sys,json;print([c['status'] for c in json.load(sys.stdin)['data'] if c['id']==$C2][0])")" "failed"

# ---- PATCH：改字段 → delivery 重置 pending / apiKey 清除语义 ----
req POST /console/workspaces/$WS/model-connections/$C1_ID/test "" "$TOKEN" >/dev/null
P=$(req PATCH /console/workspaces/$WS/model-connections/$C1_ID "{\"modelId\":\"$LLM_MODEL\",\"apiKey\":\"\"}" "" "$TOKEN")
assert_contains "PATCH 清除 apiKey → 掩码为空" "$P" '"apiKeyMasked":""'
# 重新写回 key（后续 deliver 需要）
req PATCH /console/workspaces/$WS/model-connections/$C1_ID "{\"apiKey\":\"$LLM_KEY\"}" "" "$TOKEN" >/dev/null

# ---- 创建 Agent 勾选 → usage pending→synced ----
FORM="{\"mode\":\"harness\",\"name\":\"m5agent-$TS\",\"description\":\"M5\",\"modelConnections\":[{\"connectionId\":$C1_ID,\"isDefault\":true}],\"prompt\":\"你是 M5 e2e 助手，问候时回答 ok。\",\"skills\":[],\"subAgents\":[],\"mcpServers\":[],\"replicas\":1}"
SVC=$(req POST /console/workspaces/$WS/agents "$FORM" "" "$TOKEN" | jqr "['data']['service']['id']")
assert_eq "勾选连接创建 Agent" "$([ -n "$SVC" ] && echo yes || echo no)" "yes"
ST=$(wait_status "$TOKEN" "$WS" "$SVC" 240 running register_failed deploy_failed)
assert_eq "Agent running" "$ST" "running"
USAGE=$(req GET /console/workspaces/$WS/model-connections/usage "" "$TOKEN")
assert_contains "usage 含该 Agent" "$USAGE" "m5agent-$TS"
assert_contains "usage 状态 synced" "$USAGE" '"status":"synced"'
assert_contains "usage connections 为数组（非 null）" "$USAGE" '"connections":['

# ---- PATCH 任一字段 → delivery 回 pending；重新 test/deliver → synced ----
req PATCH /console/workspaces/$WS/model-connections/$C1_ID '{"timeoutSeconds":121}' "" "$TOKEN" >/dev/null
PENDING=$(req GET /console/workspaces/$WS/model-connections/usage "" "$TOKEN" | python3 -c "
import sys,json
rows=json.load(sys.stdin)['data']
row=[r for r in rows if r['serviceId']==$SVC][0]
print(row['connections'][0]['status'])")
assert_eq "PATCH 后 delivery 回 pending" "$PENDING" "pending"
ensure_verified "$TOKEN" "$WS" "$C1_ID" >/dev/null
req POST /console/workspaces/$WS/model-connections/$C1_ID/deliver "{\"serviceId\":$SVC}" "" "$TOKEN" >/dev/null
RESYNC=$(req GET /console/workspaces/$WS/model-connections/usage "" "$TOKEN" | python3 -c "
import sys,json
rows=json.load(sys.stdin)['data']
row=[r for r in rows if r['serviceId']==$SVC][0]
print(row['connections'][0]['status'])")
assert_eq "重新下发回 synced" "$RESYNC" "synced"

# ---- deliver 幂等：重复下发 200 且 usage 仍 synced 单条 ----
req POST /console/workspaces/$WS/model-connections/$C1_ID/deliver "{\"serviceId\":$SVC}" "" "$TOKEN" >/dev/null
D2=$(req POST /console/workspaces/$WS/model-connections/$C1_ID/deliver "{\"serviceId\":$SVC}" "" "$TOKEN")
assert_eq "重复下发 202 幂等" "$(echo "$D2" | jqr "['data']['status']")" "synced"
assert_eq "usage 连接条数=1（无重复）" \
  "$(req GET /console/workspaces/$WS/model-connections/usage "" "$TOKEN" | python3 -c "import sys,json;print(len([r for r in json.load(sys.stdin)['data'] if r['serviceId']==$SVC][0]['connections']))")" "1"

# ---- Agent /models 回读（含下发连接）----
MODELS=$(req GET "/console/workspaces/$WS/model-connections/models?serviceId=$SVC" "" "$TOKEN")
assert_contains "Agent models 含下发连接名" "$MODELS" "conn-a-$TS"

# ---- structuredOutputMode（#1104）：POST 合法/非法 + 交付契约 PATCH→pending→deliver→synced ----
C4=$(req POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"conn-so-$TS\",\"modelId\":\"$LLM_MODEL\",\"baseUrl\":\"$LLM_BASE\",\"apiKey\":\"$LLM_KEY\",\"structuredOutputMode\":\"off\"}" "" "$TOKEN")
assert_eq "POST structuredOutputMode=off 回显" "$(echo "$C4" | jqr "['data']['structuredOutputMode']")" "off"
assert_contains "console 列表回显 structuredOutputMode（camelCase connView）" \
  "$(req GET /console/workspaces/$WS/model-connections "" "$TOKEN")" '"structuredOutputMode":"off"'
assert_eq "POST 非法 structuredOutputMode 400" "$(code POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"conn-so-bad-$TS\",\"modelId\":\"m\",\"baseUrl\":\"http://x/v1\",\"structuredOutputMode\":\"bogus\"}" "" "$TOKEN")" "400"
req PATCH /console/workspaces/$WS/model-connections/$C1_ID '{"structuredOutputMode":"off"}' "" "$TOKEN" >/dev/null
SO_PEND=$(req GET /console/workspaces/$WS/model-connections/usage "" "$TOKEN" | python3 -c "
import sys,json
rows=json.load(sys.stdin)['data']
row=[r for r in rows if r['serviceId']==$SVC][0]
print(row['connections'][0]['status'])")
assert_eq "PATCH structuredOutputMode 后 delivery 回 pending" "$SO_PEND" "pending"
ensure_verified "$TOKEN" "$WS" "$C1_ID" >/dev/null
req POST /console/workspaces/$WS/model-connections/$C1_ID/deliver "{\"serviceId\":$SVC}" "" "$TOKEN" >/dev/null
SO_SYNC=$(req GET /console/workspaces/$WS/model-connections/usage "" "$TOKEN" | python3 -c "
import sys,json
rows=json.load(sys.stdin)['data']
row=[r for r in rows if r['serviceId']==$SVC][0]
print(row['connections'][0]['status'])")
assert_eq "deliver 后 delivery 回 synced" "$SO_SYNC" "synced"
# 跨服务交付契约：真实 af /models/{id} 详情回读 structured_output_mode（snake_case，managedView）。
# console models 端点仅透传 af 列表（无该字段），须 port-forward 直连 af 详情端点；
# mock 兜底镜像无此字段，跳过。
if runtime_is_real && [ "$KUBE_OK" = "1" ]; then
  SO_SHORT=$(req GET /console/workspaces/$WS/agents/$SVC "" "$TOKEN" | jqr "['data']['shortName']")
  SO_REMOTE=$(echo "$MODELS" | python3 -c "import sys,json;print([m['id'] for m in json.load(sys.stdin)['data']['models'] if m.get('name')=='conn-a-$TS'][0])" 2>/dev/null)
  SO_POD=$(kubectl -n $KNS get pod -l "app.kubernetes.io/name=oaf-$SO_SHORT" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  [ -z "$SO_POD" ] && SO_POD=$(kubectl -n $KNS get pod -l "app=$SO_SHORT" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  if [ -n "$SO_REMOTE" ] && [ "$SO_REMOTE" != "None" ] && [ -n "$SO_POD" ]; then
    kubectl -n $KNS port-forward "pod/$SO_POD" 18115:8100 >/dev/null 2>&1 &
    PF=$!
    AF_READY=0
    for _ in $(seq 1 15); do
      curl -s --max-time 2 http://127.0.0.1:18115/health >/dev/null 2>&1 && { AF_READY=1; break; }
      sleep 1
    done
    if [ "$AF_READY" = "1" ]; then
      AF_VIEW=$(curl -s -m 5 "http://127.0.0.1:18115/models/$SO_REMOTE")
      assert_contains "真实 af /models/{id} 回读 structured_output_mode=off（交付契约）" "$AF_VIEW" '"structured_output_mode":"off"'
    else
      skip "agent pod port-forward 未就绪，跳过 af structured_output_mode 回读"
    fi
    kill $PF 2>/dev/null
  else
    skip "remote id 或 agent pod 未定位到，跳过 af structured_output_mode 回读"
  fi
else
  skip "mock 兜底运行时或 kubectl 不可用：跳过 af structured_output_mode 回读"
fi

# ---- 会话级切换两轮断言 model（DoD：model-switch；mock 兜底镜像无会话面）----
if ! runtime_is_real; then
  skip "E2E_AGENT_RUNTIME=mock：跳过会话级模型切换断言"
else
E2EUID=$(echo "$TOKEN" | python3 -c "import sys,json,base64;print(json.loads(base64.b64decode(sys.stdin.read().split('.')[1]+'==').decode())['uid'])")
FE="${FRONTEND_BASE:-http://localhost:8911}"
SHORT=$(req GET /console/workspaces/$WS/agents/$SVC "" "$TOKEN" | jqr "['data']['shortName']")
REMOTE_ID=$(echo "$MODELS" | python3 -c "import sys,json;print([m['id'] for m in json.load(sys.stdin)['data']['models'] if m.get('name')=='conn-a-$TS'][0])" 2>/dev/null)
if [ -n "$REMOTE_ID" ] && [ "$REMOTE_ID" != "None" ]; then
  curl -s -N -m 45 "$FE/agent/$SHORT/threads/chat" -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
    -d "{\"message\":\"hi\",\"userId\":\"u-$E2EUID\",\"sessionId\":\"m5-switch-$TS\",\"model\":\"$REMOTE_ID\"}" >/dev/null 2>&1
  GOT=$(curl -s -m 10 "$FE/agent/$SHORT/threads?userId=u-$E2EUID" -H "Authorization: Bearer $TOKEN" 2>/dev/null)
  assert_contains "切换到下发模型（session model=remote id）" "$GOT" "$REMOTE_ID"
  curl -s -N -m 45 "$FE/agent/$SHORT/threads/chat" -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
    -d "{\"message\":\"hi again\",\"userId\":\"u-$E2EUID\",\"sessionId\":\"m5-switch-$TS\",\"model\":\"\"}" >/dev/null 2>&1
  GOT2=$(curl -s -m 10 "$FE/agent/$SHORT/threads?userId=u-$E2EUID" -H "Authorization: Bearer $TOKEN" 2>/dev/null)
  SWITCH_MODEL=$(echo "$GOT2" | python3 -c "
import sys,json
try:
    d=json.load(sys.stdin)
    items=d if isinstance(d,list) else d.get('threads',[])
    m=[t.get('model') for t in items if isinstance(t,dict) and t.get('session_id')=='m5-switch-$TS']
    print('MODEL:' + (m[0] or '') if m else '__NOT_FOUND__')
except Exception:
    print('__PARSE_ERROR__')
")
  assert_eq "切回系统默认（m5-switch-$TS model 置空回默认）" "$SWITCH_MODEL" "MODEL:"
else
  skip "Agent /models 未枚举到下发连接（deliver 未 synced？），跳过会话切换"
fi
fi

# ---- 删除保护：默认连接 409；非默认连接可删 ----
# #387 回归：与已发布 agent env 同 modelId+baseUrl 但未勾选下发的连接 → 可删（200）；
# 旧逻辑按 env LLM_* 字符串匹配全空间服务会误拦本形态
C3=$(req POST /console/workspaces/$WS/model-connections \
  "{\"name\":\"conn-same-$TS\",\"modelId\":\"$LLM_MODEL\",\"baseUrl\":\"$LLM_BASE\",\"apiKey\":\"$LLM_KEY\"}" "" "$TOKEN" | jqr "['data']['id']")
assert_eq "#387 同 modelId+baseUrl 未下发连接删除 200" \
  "$(code DELETE /console/workspaces/$WS/model-connections/$C3 "" "$TOKEN")" "200"
assert_eq "默认连接删除 409" "$(code DELETE /console/workspaces/$WS/model-connections/$C1_ID "" "$TOKEN")" "409"
assert_eq "非默认连接删除 200" "$(code DELETE /console/workspaces/$WS/model-connections/$C2 "" "$TOKEN")" "200"

# ---- 清理 ----
code DELETE /console/workspaces/$WS/agents/$SVC "" "$TOKEN" >/dev/null

finish "M5-model-connection"
