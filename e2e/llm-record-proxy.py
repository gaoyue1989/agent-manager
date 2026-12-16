#!/usr/bin/env python3
import http.client
import json
import ssl
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

PORT = int(sys.argv[1])
UPSTREAM = sys.argv[2].rstrip("/")
UPSTREAM_PARSED = urlparse(UPSTREAM)
CALLS = []
LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        return

    def do_GET(self):
        if self.path == "/_recorded/calls":
            with LOCK:
                body = json.dumps({"calls": list(CALLS)}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/_recorded/health":
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"ok")
            return
        self._proxy("GET", b"")

    def do_POST(self):
        if self.path == "/_recorded/reset":
            with LOCK:
                CALLS.clear()
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"ok")
            return
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length) if length > 0 else b""
        if "chat/completions" in self.path and body:
            try:
                req_json = json.loads(body.decode("utf-8"))
                with LOCK:
                    CALLS.append({"request": req_json})
            except Exception:
                pass
        self._proxy("POST", body)

    def _proxy(self, method, body):
        is_https = UPSTREAM_PARSED.scheme == "https"
        host = UPSTREAM_PARSED.hostname
        port = UPSTREAM_PARSED.port or (443 if is_https else 80)
        base_path = UPSTREAM_PARSED.path.rstrip("/")
        target_path = self.path if self.path.startswith(base_path) and base_path else base_path + self.path
        conn = (
            http.client.HTTPSConnection(host, port, timeout=120, context=ssl.create_default_context())
            if is_https
            else http.client.HTTPConnection(host, port, timeout=120)
        )
        headers = {}
        for k, v in self.headers.items():
            lk = k.lower()
            if lk in ("host", "content-length", "connection", "accept-encoding"):
                continue
            headers[k] = v
        headers["Host"] = UPSTREAM_PARSED.netloc
        if body:
            headers["Content-Length"] = str(len(body))
        try:
            conn.request(method, target_path, body=body, headers=headers)
            resp = conn.getresponse()
            self.send_response(resp.status)
            for k, v in resp.getheaders():
                lk = k.lower()
                if lk in ("transfer-encoding", "connection", "content-length"):
                    continue
                self.send_header(k, v)
            self.end_headers()
            while True:
                chunk = resp.read1(4096) if hasattr(resp, 'read1') else resp.read(4096)
                if not chunk:
                    break
                self.wfile.write(chunk)
                self.wfile.flush()
        finally:
            conn.close()


if __name__ == "__main__":
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    server.serve_forever()
