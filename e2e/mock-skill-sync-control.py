# -*- coding: utf-8 -*-
"""nacos-skill-sync 控制面与目标服务 mock（Python 标准库，零依赖）。

模拟 platform-backend 的 /api/v1/admin/skill-sync/* 与目标服务的写入口，供本地 e2e 使用：

  GET    /api/v1/admin/skill-sync/targets    目标列表（信封 data.targets，schemaVersion 2，不含 skills）
  GET    /api/v1/admin/skill-sync/runtime    运行时配置 + 目标（信封 data.sources/data.config/data.targets；schemaVersion 默认 3，可预设 4：>=4 时每源携带 targets——优先源预设 targets，其次按源 targetServices 名称从 STATE targets 按名序过滤，全部源均未声明时沿用顶层 targets；顶层 targets 在预设显式给 targets 时取 STATE targets，否则取各源 targets 首现去重并集；schemaVersion<=3 保持现状；sources 不输出 name，与后端一致）
  GET    /api/v1/admin/skill-sync/config     同步源配置视图（脱敏，data.sources[] 每项含 name 与 targetServices：name 取自源记录、缺失为空串；targetServices 取自源记录，缺失时单源回落 STATE 顶层 targetServices、多源为空列表；顶层镜像字段 + targetServices 并集）
  PUT    /api/v1/admin/skill-sync/config     同步源配置整表替换（数组顺序 = 优先级，缺失的源即删除；每源 name 与 targetServices 落 STATE runtimeSources；name 缺失/null 时已有源保留旧名、新源为空串，显式空串清空；校验与后端同文案（name 超 64 字符/非空重名、targetServices 空/超限/重复/跨源重复/并集为空返回 400 且不落盘））
  GET    /api/v1/admin/skill-sync/cursor     游标（信封 data.rows，支持 source/namespace/skill/state 过滤，schemaVersion 2，行含 source）
  PUT    /api/v1/admin/skill-sync/cursor     游标 upsert（全字段覆盖，按 (source,namespace,skillName,target) 归并，source 缺省兜底为第一源）
  POST   /skills/batch                       目标服务批量写入（multipart 字段 files）
  DELETE /skills/{name}                      目标服务删除（淘汰路径）
  GET    /__stats                            计数、请求明细与当前游标行
  POST   /__preset                           设置 targets/runtime/sources（sources 可带 name、targetServices 名称列表或 targets 目标对象列表）/cursors/runtimeSchemaVersion（默认 3）与故障队列
  POST   /__reset                            清空全部状态

用法：python3 mock-skill-sync-control.py [port]
"""
import json
import re
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlparse

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18849

TARGETS_PATH = "/api/v1/admin/skill-sync/targets"
RUNTIME_PATH = "/api/v1/admin/skill-sync/runtime"
CONFIG_PATH = "/api/v1/admin/skill-sync/config"
CURSOR_PATH = "/api/v1/admin/skill-sync/cursor"
SKILLS_PREFIX = "/skills/"
STATS_PATH = "/__stats"
PRESET_PATH = "/__preset"
RESET_PATH = "/__reset"
BATCH_PATH = "/skills/batch"

LOCK = threading.Lock()


def fresh_state():
    return {
        "targets": [],
        "targetsExplicit": False,
        "runtimeConfig": None,
        "runtimeSources": [],
        "runtimeSchemaVersion": 3,
        "runtimeStatus": 0,
        "runtimeCalls": 0,
        "configVersion": 1,
        "configUpdatedBy": "mock",
        "targetServices": [],
        "cursorIndex": {},
        "batchFailures": [],
        "deleteFailures": [],
        "batchReadOnly": False,
        "deleteReadOnly": False,
        "revision": 0,
        "targetsCalls": 0,
        "cursorGets": 0,
        "cursorPuts": 0,
        "batchCalls": 0,
        "deleteCalls": 0,
        "cursorGetQueries": [],
        "cursorPutBodies": [],
        "batchBatches": [],
        "batchFields": [],
        "deletes": [],
        "authorizations": [],
    }


STATE = fresh_state()


def row_source(row):
    value = row.get("source")
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        return 1
    return value


def default_source_id():
    with LOCK:
        sources = sorted(STATE["runtimeSources"], key=lambda item: (item.get("sortOrder", 0), item.get("id", 0)))
        for source in sources:
            return source.get("id", 1)
    return 1


def cursor_key(row):
    return "%s|%s|%s|%s" % (row_source(row), row.get("namespace", ""), row.get("skillName", ""), row.get("target", ""))


def source_declares_targets(row):
    return row.get("targets") is not None or row.get("targetServices") is not None


def resolve_source_targets(row, targets, declared):
    if row.get("targets") is not None:
        return [dict(item) for item in row.get("targets") or []]
    if row.get("targetServices") is not None:
        by_service = {}
        for target in targets:
            service = target.get("service")
            if service not in by_service:
                by_service[service] = target
        out = []
        for name in row.get("targetServices") or []:
            target = by_service.get(name)
            if target is not None:
                out.append(dict(target))
        return out
    if not declared:
        return [dict(item) for item in targets]
    return []


def union_services(sources):
    names = []
    for source in sources:
        for name in source.get("targetServices") or []:
            if name not in names:
                names.append(name)
        for target in source.get("targets") or []:
            service = target.get("service")
            if service and service not in names:
                names.append(service)
    return names


def validate_target_services(sources):
    owner = {}
    for index, source in enumerate(sources):
        names = source.get("targetServices") or []
        if len(names) > 20:
            return "invalid form: sources[%d]: targetServices must be at most 20 services" % index
        seen = set()
        for position, name in enumerate(names):
            if not name:
                return "invalid form: sources[%d]: targetServices[%d] must not be empty" % (index, position)
            if len(name) > 63:
                return "invalid form: sources[%d]: targetServices[%d] must be at most 63 chars" % (index, position)
            if name in seen:
                return 'invalid form: sources[%d]: targetServices[%d] "%s" is duplicated' % (index, position, name)
            if name in owner:
                return 'invalid form: sources[%d]: targetServices[%d] "%s" is already bound to sources[%d]' % (index, position, name, owner[name])
            seen.add(name)
            owner[name] = index
    return None


def validate_source_names(sources):
    seen = {}
    for index, source in enumerate(sources):
        name = source.get("name") or ""
        if len(name) > 64:
            return "invalid form: sources[%d]: name must be at most 64 chars" % index
        if not name:
            continue
        if name in seen:
            return 'invalid form: sources[%d]: name "%s" is duplicated with sources[%d]' % (index, name, seen[name])
        seen[name] = index
    return None


def runtime_payload():
    with LOCK:
        schema = STATE["runtimeSchemaVersion"]
        sources = [dict(item) for item in STATE["runtimeSources"]]
        targets = [dict(item) for item in STATE["targets"]]
        explicit = STATE["targetsExplicit"]
        config = STATE["runtimeConfig"]
        version = STATE["configVersion"]
    ordered = sorted(sources, key=lambda item: (item.get("sortOrder", 0), item.get("id", 0)))
    payload_targets = [dict(item) for item in targets]
    if schema >= 4:
        declared = any(source_declares_targets(item) for item in ordered)
        annotated = []
        for item in ordered:
            row = dict(item)
            row["targets"] = resolve_source_targets(item, targets, declared)
            annotated.append(row)
        ordered = annotated
        if not explicit:
            payload_targets = []
            seen = set()
            for item in ordered:
                for target in item["targets"]:
                    service = target.get("service")
                    if service in seen:
                        continue
                    seen.add(service)
                    payload_targets.append(target)
    if ordered:
        first = ordered[0]
        config = {
            "proxyBaseUrl": first.get("proxyBaseUrl", ""),
            "namespace": first.get("namespace", ""),
            "username": first.get("username", ""),
            "password": first.get("password", ""),
            "proxyTimeout": first.get("proxyTimeout", "30s"),
        }
    if not ordered and not config:
        version = 0
    return {
        "schemaVersion": schema,
        "generatedAt": "2026-01-01T00:00:00Z",
        "configVersion": version,
        "sources": ordered,
        "config": config,
        "targets": payload_targets,
    }


def source_view(row, index, total):
    services = row.get("targetServices")
    if services is None:
        if total == 1:
            with LOCK:
                services = list(STATE["targetServices"])
        else:
            services = []
    return {
        "id": row.get("id", index + 1),
        "name": row.get("name") or "",
        "proxyBaseUrl": row.get("proxyBaseUrl", ""),
        "namespace": row.get("namespace", ""),
        "username": row.get("username", ""),
        "passwordConfigured": bool(row.get("password")),
        "proxyTimeout": row.get("proxyTimeout", "30s"),
        "sortOrder": index,
        "targetServices": list(services),
    }


def config_payload():
    payload = runtime_payload()
    rows = payload["sources"]
    sources = [source_view(row, index, len(rows)) for index, row in enumerate(rows)]
    view = {
        "configured": bool(sources),
        "sources": sources,
        "proxyBaseUrl": "",
        "namespace": "",
        "username": "",
        "passwordConfigured": False,
        "proxyTimeout": "",
        "targetServices": [],
        "version": 0,
        "updatedBy": "",
        "updatedAt": "2026-01-01T00:00:00Z",
    }
    if sources:
        first = sources[0]
        view["proxyBaseUrl"] = first["proxyBaseUrl"]
        view["namespace"] = first["namespace"]
        view["username"] = first["username"]
        view["passwordConfigured"] = first["passwordConfigured"]
        view["proxyTimeout"] = first["proxyTimeout"]
    with LOCK:
        view["targetServices"] = list(STATE["targetServices"])
        view["version"] = STATE["configVersion"] if sources else 0
        view["updatedBy"] = STATE["configUpdatedBy"]
    return view


def apply_config(payload):
    with LOCK:
        current = {item.get("id"): item for item in STATE["runtimeSources"]}
        next_id = max([item.get("id", 0) for item in STATE["runtimeSources"]] or [0])
        raws = list(payload.get("sources") or [])
        explicit = [raw.get("targetServices") for raw in raws]
        top_services = list(payload.get("targetServices") or [])
        if raws and all(item is None for item in explicit) and top_services:
            explicit[0] = top_services
        replaced = []
        for index, raw in enumerate(raws):
            source_id = raw.get("id") or 0
            stored = current.get(source_id) or {}
            if not source_id:
                next_id += 1
                source_id = next_id
            password = raw.get("password") or stored.get("password", "")
            raw_name = raw.get("name")
            if raw_name is None:
                name = str(stored.get("name") or "")
            else:
                name = str(raw_name).strip()
            if explicit[index] is not None:
                services = [str(item).strip() for item in explicit[index]]
            elif stored.get("targetServices") is not None:
                services = list(stored.get("targetServices") or [])
            else:
                services = []
            replaced.append({
                "id": source_id,
                "name": name,
                "sortOrder": index,
                "proxyBaseUrl": raw.get("proxyBaseUrl", ""),
                "namespace": raw.get("namespace", ""),
                "username": raw.get("username", ""),
                "password": password,
                "proxyTimeout": raw.get("proxyTimeout", "30s"),
                "targetServices": services,
            })
        conflict = validate_target_services(replaced)
        if conflict:
            return conflict
        name_error = validate_source_names(replaced)
        if name_error:
            return name_error
        if replaced and not union_services(replaced):
            return "invalid form: targetServices must contain at least 1 service"
        STATE["runtimeSources"] = replaced
        if replaced:
            STATE["targetServices"] = union_services(replaced)
        elif "targetServices" in payload:
            STATE["targetServices"] = list(top_services)
        else:
            STATE["targetServices"] = []
        STATE["configVersion"] += 1
        STATE["configUpdatedBy"] = "mock"
    return None


def snapshot():
    with LOCK:
        rows = [STATE["cursorIndex"][key] for key in sorted(STATE["cursorIndex"].keys())]
        names = [name for batch in STATE["batchBatches"] for name in batch]
        return {
            "targets": STATE["targetsCalls"],
            "runtimeCalls": STATE["runtimeCalls"],
            "runtimeConfig": STATE["runtimeConfig"],
            "runtimeSources": list(STATE["runtimeSources"]),
            "runtimeSchemaVersion": STATE["runtimeSchemaVersion"],
            "configVersion": STATE["configVersion"],
            "targetServices": list(STATE["targetServices"]),
            "cursorGet": STATE["cursorGets"],
            "cursorPut": STATE["cursorPuts"],
            "batch": STATE["batchCalls"],
            "delete": STATE["deleteCalls"],
            "cursorRows": rows,
            "cursorGetQueries": list(STATE["cursorGetQueries"]),
            "cursorPutBodies": list(STATE["cursorPutBodies"]),
            "batchBatches": list(STATE["batchBatches"]),
            "batchFields": list(STATE["batchFields"]),
            "batchFileNames": names,
            "deletes": list(STATE["deletes"]),
            "revision": STATE["revision"],
            "remainingBatchFailures": list(STATE["batchFailures"]),
            "authorizations": list(STATE["authorizations"]),
        }


def parse_multipart(body, content_type):
    files = []
    fields = []
    match = re.search(r"boundary=([^;]+)", content_type or "")
    if not match:
        return files, fields
    boundary = match.group(1).strip('"').encode("utf-8")
    for part in body.split(b"--" + boundary):
        if b"Content-Disposition" not in part:
            continue
        head, _, _ = part.partition(b"\r\n\r\n")
        name_match = re.search(rb'name="([^"]+)"', head)
        if not name_match:
            continue
        fields.append(name_match.group(1).decode("utf-8"))
        file_match = re.search(rb'filename="([^"]+)"', head)
        if file_match:
            files.append(file_match.group(1).decode("utf-8"))
    return files, fields


def strip_zip(name):
    return name[:-4] if name.endswith(".zip") else name


class Handler(BaseHTTPRequestHandler):

    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return

    def _write(self, payload, status=200):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _json(self, payload, status=200):
        self._write(payload, status)

    def _envelope(self, data, status=200):
        self._write({"code": 0, "message": "ok", "data": data}, status)

    def _read_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return b""
        return self.rfile.read(length)

    def _record_auth(self):
        value = self.headers.get("Authorization", "")
        with LOCK:
            STATE["authorizations"].append(value)

    def do_GET(self):
        parsed = urlparse(self.path)
        if parsed.path == STATS_PATH:
            self._json(snapshot())
            return
        if parsed.path == TARGETS_PATH:
            self._record_auth()
            with LOCK:
                STATE["targetsCalls"] += 1
                targets = list(STATE["targets"])
            self._envelope({
                "schemaVersion": 2,
                "generatedAt": "2026-01-01T00:00:00Z",
                "targets": targets,
            })
            return
        if parsed.path == RUNTIME_PATH:
            self._record_auth()
            with LOCK:
                STATE["runtimeCalls"] += 1
                status = STATE["runtimeStatus"]
            if status:
                self._json({"code": status, "message": "injected"}, status=int(status))
                return
            payload = runtime_payload()
            for item in payload.get("sources") or []:
                item.pop("name", None)
            self._envelope(payload)
            return
        if parsed.path == CONFIG_PATH:
            self._record_auth()
            self._envelope(config_payload())
            return
        if parsed.path == CURSOR_PATH:
            self._record_auth()
            query = parse_qs(parsed.query)
            with LOCK:
                STATE["cursorGets"] += 1
                STATE["cursorGetQueries"].append({key: value[0] for key, value in query.items()})
                rows = [STATE["cursorIndex"][key] for key in sorted(STATE["cursorIndex"].keys())]
            source = (query.get("source") or [""])[0]
            namespace = (query.get("namespace") or [""])[0]
            skill = (query.get("skill") or [""])[0]
            state = (query.get("state") or [""])[0]
            filtered = [
                row for row in rows
                if (not source or str(row_source(row)) == source)
                and (not namespace or row.get("namespace") == namespace)
                and (not skill or row.get("skillName") == skill)
                and (not state or row.get("state") == state)
            ]
            self._envelope({"schemaVersion": 2, "rows": filtered})
            return
        self._json({"code": 404, "message": "no such control path"}, status=404)

    def do_PUT(self):
        parsed = urlparse(self.path)
        body = self._read_body()
        if parsed.path == CURSOR_PATH:
            self._record_auth()
            payload = json.loads(body.decode("utf-8") or "{}")
            rows = payload.get("rows") or []
            fallback = default_source_id()
            with LOCK:
                STATE["cursorPuts"] += 1
                STATE["cursorPutBodies"].append(payload)
                for row in rows:
                    stored = dict(row)
                    stored["source"] = row_source(row) if row.get("source") else fallback
                    STATE["cursorIndex"][cursor_key(stored)] = stored
            self._envelope({"upserted": len(rows)})
            return
        if parsed.path == CONFIG_PATH:
            self._record_auth()
            error_message = apply_config(json.loads(body.decode("utf-8") or "{}"))
            if error_message:
                self._json({"code": 400, "message": error_message}, status=400)
                return
            self._envelope(config_payload())
            return
        self._json({"code": 404, "message": "no such control path"}, status=404)

    def do_POST(self):
        parsed = urlparse(self.path)
        body = self._read_body()
        if parsed.path == PRESET_PATH:
            self._preset(json.loads(body.decode("utf-8") or "{}"))
            self._json({"ok": True})
            return
        if parsed.path == RESET_PATH:
            with LOCK:
                STATE.clear()
                STATE.update(fresh_state())
            self._json({"ok": True})
            return
        if parsed.path == BATCH_PATH:
            self._handle_batch(body)
            return
        self._json({"ok": False, "message": "unknown control path"}, status=404)

    def do_DELETE(self):
        parsed = urlparse(self.path)
        if not parsed.path.startswith(SKILLS_PREFIX):
            self._json({"code": 404, "message": "no such path"}, status=404)
            return
        name = unquote(parsed.path[len(SKILLS_PREFIX):])
        with LOCK:
            STATE["deleteCalls"] += 1
            STATE["deletes"].append(name)
            read_only = STATE["deleteReadOnly"]
            failure = STATE["deleteFailures"].pop(0) if STATE["deleteFailures"] else None
        if read_only:
            self._json({"code": 403, "message": "read_only"}, status=403)
            return
        if failure is not None:
            self._json({"code": failure, "message": "delete_failed"}, status=int(failure))
            return
        self._json({"code": 0, "message": "ok"})

    def _preset(self, payload):
        with LOCK:
            STATE["targetsExplicit"] = "targets" in payload
            if "targets" in payload:
                STATE["targets"] = payload["targets"]
            if "cursors" in payload:
                index = {}
                for row in payload["cursors"]:
                    index[cursor_key(row)] = row
                STATE["cursorIndex"] = index
            STATE["batchFailures"] = list(payload.get("batchFailures", []))
            STATE["deleteFailures"] = list(payload.get("deleteFailures", []))
            STATE["batchReadOnly"] = bool(payload.get("batchReadOnly", False))
            STATE["deleteReadOnly"] = bool(payload.get("deleteReadOnly", False))
            STATE["runtimeConfig"] = payload.get("runtime", None)
            STATE["runtimeSources"] = [dict(item) for item in (payload.get("sources") or [])]
            STATE["runtimeSchemaVersion"] = int(payload.get("runtimeSchemaVersion", 3))
            STATE["runtimeStatus"] = int(payload.get("runtimeStatus", 0))
            STATE["configVersion"] = int(payload.get("configVersion", 1))
            if "targetServices" in payload:
                STATE["targetServices"] = list(payload.get("targetServices") or [])
            else:
                STATE["targetServices"] = union_services(STATE["runtimeSources"])

    def _handle_batch(self, body):
        content_type = self.headers.get("Content-Type", "")
        files, fields = parse_multipart(body, content_type)
        with LOCK:
            STATE["batchCalls"] += 1
            STATE["batchBatches"].append(files)
            STATE["batchFields"].append(fields)
            read_only = STATE["batchReadOnly"]
            failure = STATE["batchFailures"].pop(0) if STATE["batchFailures"] else None
            revision = STATE["revision"]
            if failure is None and not read_only:
                STATE["revision"] += 1
                revision = STATE["revision"]
        if read_only:
            self._json({"code": 403, "message": "read_only"}, status=403)
            return
        if failure is not None:
            self._json({"code": failure, "message": "upload_failed"}, status=int(failure))
            return
        names = [strip_zip(name) for name in files]
        self._json({"names": names, "count": len(names), "revision": revision})


def main():
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    server.serve_forever()


if __name__ == "__main__":
    main()
