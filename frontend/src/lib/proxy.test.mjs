import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import { test } from "node:test";

// proxy.ts 以打包器口径书写（"next/server" 与无扩展名相对导入），Node 原生 ESM 不解析：
// 这里只补解析规则，不改被测代码。
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === "next/server") return nextResolve("next/server.js", context);
    if (specifier.startsWith("./") && !/\.[cm]?[jt]sx?$/.test(specifier)) {
      try {
        return nextResolve(specifier, context);
      } catch {
        return nextResolve(`${specifier}.ts`, context);
      }
    }
    return nextResolve(specifier, context);
  },
});

const { NextRequest } = await import("next/server.js");
const { proxy } = await import("../proxy.ts");

function sessionCookie(payload) {
  const encode = (part) => Buffer.from(JSON.stringify(part)).toString("base64url");
  return `${encode({ alg: "HS256", typ: "JWT" })}.${encode(payload)}.signature`;
}

function forward(pathname, cookie) {
  const res = proxy(new NextRequest(`http://console.local${pathname}`, {
    headers: cookie ? { cookie } : {},
  }));
  const names = (res.headers.get("x-middleware-override-headers") ?? "").split(",").filter(Boolean);
  return {
    target: res.headers.get("x-middleware-rewrite"),
    headers: Object.fromEntries(names.map((name) => [name, res.headers.get(`x-middleware-request-${name}`)])),
  };
}

test("发布助手数据面 /agent/release-agent/* 注入 X-User-Id 与 Authorization", () => {
  const session = sessionCookie({ uid: 42, role: "user" });
  const { target, headers } = forward(
    "/agent/release-agent/threads/s-1/history", `oaf_session=${session}`);

  assert.equal(target, "http://oaf-release-agent-svc.agent-platform.svc.cluster.local:8100/threads/s-1/history");
  assert.equal(headers["x-user-id"], "u-42");
  assert.equal(headers.authorization, `Bearer ${session}`);
});

test("控制台调试数据面 /agent/{short}/* 注入口径与发布助手一致", () => {
  const session = sessionCookie({ uid: 7, role: "admin" });
  const { target, headers } = forward("/agent/cs-ticket/threads/s-2/status", `oaf_session=${session}`);

  assert.equal(target, "http://oaf-cs-ticket-svc.agent-platform.svc.cluster.local:8100/threads/s-2/status");
  assert.deepEqual(
    { user: headers["x-user-id"], auth: headers.authorization },
    { user: "u-7", auth: `Bearer ${session}` });
});

test("无 oaf_session cookie 时两条分支都不注入身份", () => {
  for (const pathname of ["/agent/release-agent/threads", "/agent/cs-ticket/threads"]) {
    const { headers } = forward(pathname, undefined);
    assert.equal("x-user-id" in headers, false, pathname);
    assert.equal("authorization" in headers, false, pathname);
  }
});

test("cookie 解不出 uid 时只带 Authorization，不伪造 X-User-Id", () => {
  const { headers } = forward("/agent/release-agent/threads", "oaf_session=not-a-jwt");

  assert.equal(headers.authorization, "Bearer not-a-jwt");
  assert.equal("x-user-id" in headers, false);
});
