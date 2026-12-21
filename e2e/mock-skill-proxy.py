# -*- coding: utf-8 -*-
"""nacos-skill-proxy mock（Python 标准库，零依赖）。

模拟 nacos-skill-proxy 的只读接口，用于 nacos-skill-sync 的本地 e2e：

  GET /api/nacos/ai/skills                      详情（code 为字符串的 JSON 信封，HTTP 恒 200）
  GET /api/nacos/ai/skills/version/download     下载（Content-Type 为 zip 时返回字节，否则返回 JSON 信封）
  GET /api/nacos/ai/skills/list                 列表（运维/curl 用，同步器不调用）
  GET /__stats                                  请求计数、违例与最近入参
  POST /__preset                                设置技能集与错误队列
  POST /__reset                                 清空状态

入参断言（违反即返回 code=400 并记录到 /__stats 的 violations）：
  method == GET、Content-Type 以 multipart/form-data 开头、body 含 username/password、
  query 不含 username/password。

用法：python3 mock-skill-proxy.py [port]
"""
import hashlib
import io
import json
import re
import sys
import threading
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18848

DETAIL_PATH = "/api/nacos/ai/skills"
DOWNLOAD_PATH = "/api/nacos/ai/skills/version/download"
LIST_PATH = "/api/nacos/ai/skills/list"

LOCK = threading.Lock()
STATE = {
    "skills": [],
    "detailErrors": [],
    "downloadErrors": [],
    "detail": 0,
    "download": 0,
    "list": 0,
    "violations": [],
    "requests": [],
    "namespaces": [],
}


def reset_state():
    with LOCK:
        STATE["skills"] = []
        STATE["detailErrors"] = []
        STATE["downloadErrors"] = []
        STATE["detail"] = 0
        STATE["download"] = 0
        STATE["list"] = 0
        STATE["violations"] = []
        STATE["requests"] = []
        STATE["namespaces"] = []


def parse_multipart(body, content_type):
    fields = {}
    match = re.search(r"boundary=([^;]+)", content_type or "")
    if not match:
        return fields
    boundary = match.group(1).strip('"').encode("utf-8")
    for part in body.split(b"--" + boundary):
        if b"Content-Disposition" not in part:
            continue
        head, _, data = part.partition(b"\r\n\r\n")
        name_match = re.search(rb'name="([^"]+)"', head)
        if not name_match:
            continue
        fields[name_match.group(1).decode("utf-8")] = data.rstrip(b"\r\n").decode("utf-8", "replace")
    return fields


def build_skill_zip(name, version):
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        info = zipfile.ZipInfo("SKILL.md", date_time=(2026, 1, 1, 0, 0, 0))
        archive.writestr(info, "---\nname: %s\nversion: %s\ndescription: mock skill\n---\nbody\n" % (name, version))
        notes = zipfile.ZipInfo("skills/%s/notes.md" % name, date_time=(2026, 1, 1, 0, 0, 0))
        archive.writestr(notes, "mock payload for %s@%s\n" % (name, version))
    return buffer.getvalue()


def find_skill(namespace, name):
    for skill in STATE["skills"]:
        if skill.get("namespace", "public") == namespace and skill.get("name") == name:
            return skill
    return None


def next_error(queue_name):
    queue = STATE[queue_name]
    if queue:
        return queue.pop(0)
    return None


def envelope(code, message, data=None):
    payload = {"code": str(code), "message": message}
    if data is not None:
        payload["data"] = data
    return json.dumps(payload, ensure_ascii=False).encode("utf-8")


def detail_data(skill):
    return {
        "namespaceId": skill.get("namespace", "public"),
        "name": skill.get("name"),
        "description": skill.get("description", "mock skill"),
        "enable": bool(skill.get("enable", True)),
        "labels": skill.get("labels", {}),
        "versions": skill.get("versions", []),
        "onlineCnt": len([v for v in skill.get("versions", []) if v.get("status") == "online"]),
    }


class Handler(BaseHTTPRequestHandler):

    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return

    def _write(self, body, content_type="application/json", status=200, headers=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def _json(self, payload, status=200):
        self._write(json.dumps(payload, ensure_ascii=False).encode("utf-8"), status=status)

    def _read_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return b""
        return self.rfile.read(length)

    def _check_credentials(self, query, body):
        content_type = self.headers.get("Content-Type", "")
        violations = []
        if self.command != "GET":
            violations.append("method=%s" % self.command)
        if not content_type.startswith("multipart/form-data"):
            violations.append("contentType=%s" % content_type)
        fields = parse_multipart(body, content_type)
        if not fields.get("username"):
            violations.append("body.username missing")
        if not fields.get("password"):
            violations.append("body.password missing")
        if "password" in query or "username" in query:
            violations.append("query contains credentials")
        return fields, violations

    def _record(self, path, query, fields, violations):
        with LOCK:
            STATE["requests"].append({
                "path": path,
                "query": {key: value[0] for key, value in query.items()},
                "method": self.command,
                "contentType": self.headers.get("Content-Type", ""),
                "fields": sorted(fields.keys()),
            })
            if violations:
                STATE["violations"].append({"path": path, "violations": violations})
            namespace = (query.get("namespaceId") or [""])[0]
            if namespace and namespace not in STATE["namespaces"]:
                STATE["namespaces"].append(namespace)

    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        if path == "/__stats":
            with LOCK:
                snapshot = {
                    "detail": STATE["detail"],
                    "download": STATE["download"],
                    "list": STATE["list"],
                    "violations": list(STATE["violations"]),
                    "requests": list(STATE["requests"]),
                    "namespaces": list(STATE["namespaces"]),
                    "pendingDetailErrors": list(STATE["detailErrors"]),
                    "pendingDownloadErrors": list(STATE["downloadErrors"]),
                }
            self._json(snapshot)
            return
        body = self._read_body()
        fields, violations = self._check_credentials(query, body)
        self._record(path, query, fields, violations)
        if violations:
            self._write(envelope("400", "缺少必填参数: password"))
            return
        if path == DETAIL_PATH:
            self._handle_detail(query)
            return
        if path == DOWNLOAD_PATH:
            self._handle_download(query)
            return
        if path == LIST_PATH:
            with LOCK:
                STATE["list"] += 1
                skills = [detail_data(skill) for skill in STATE["skills"]]
            self._write(envelope("0", "ok", {"totalCount": len(skills), "pageItems": skills}))
            return
        self._write(envelope("404", "no such proxy path"))

    def do_POST(self):
        parsed = urlparse(self.path)
        body = self._read_body()
        if parsed.path == "/__preset":
            payload = json.loads(body.decode("utf-8") or "{}")
            with LOCK:
                STATE["skills"] = payload.get("skills", [])
                STATE["detailErrors"] = list(payload.get("detailErrors", []))
                STATE["downloadErrors"] = list(payload.get("downloadErrors", []))
            self._json({"ok": True})
            return
        if parsed.path == "/__reset":
            reset_state()
            self._json({"ok": True})
            return
        self._json({"ok": False, "message": "unknown control path"}, status=404)

    def _handle_detail(self, query):
        namespace = (query.get("namespaceId") or [""])[0]
        name = (query.get("skillName") or [""])[0]
        with LOCK:
            STATE["detail"] += 1
            queued = next_error("detailErrors")
        if queued is not None:
            if queued == "20004":
                self._write(envelope("20004", "skill not found"))
                return
            self._write(envelope(queued, "queued error %s" % queued))
            return
        with LOCK:
            skill = find_skill(namespace, name)
        if skill is None:
            self._write(envelope("20004", "skill not found"))
            return
        self._write(envelope("0", "ok", detail_data(skill)))

    def _handle_download(self, query):
        namespace = (query.get("namespaceId") or [""])[0]
        name = (query.get("skillName") or [""])[0]
        version = (query.get("version") or [""])[0]
        with LOCK:
            STATE["download"] += 1
            queued = next_error("downloadErrors")
        if queued is not None:
            if queued == "20004":
                self._write(envelope("20004", "version not found"))
                return
            self._write(envelope(queued, "queued error %s" % queued))
            return
        with LOCK:
            skill = find_skill(namespace, name)
        if skill is None:
            self._write(envelope("20004", "skill not found"))
            return
        config = skill.get("download", {})
        mode = config.get("mode", "zip")
        if mode == "json_20004":
            self._write(envelope("20004", "version not found"))
            return
        if mode == "json_400":
            self._write(envelope("400", "缺少必填参数: version"))
            return
        if mode == "json_0":
            self._write(envelope("0", "ok", {"version": version}))
            return
        payload = build_skill_zip(name, version)
        headers = {}
        if config.get("md5Header", True):
            digest = config.get("md5") or hashlib.md5(payload).hexdigest()
            headers["X-Nacos-Skill-Md5"] = digest
        resolved = config.get("resolvedVersion") or version
        if config.get("resolvedVersionHeader", True):
            headers["X-Nacos-Skill-Resolved-Version"] = resolved
        self._write(payload, content_type="application/zip", headers=headers)


def main():
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    server.serve_forever()


if __name__ == "__main__":
    main()
