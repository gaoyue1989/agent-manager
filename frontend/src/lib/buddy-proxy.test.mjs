import test from "node:test";
import assert from "node:assert/strict";
import {
  buddyIdentityHeaders,
  buildBuddyProxyPlan,
  parseBuddySessionToken,
  rewriteTarget,
} from "./buddy-proxy.ts";

function jwt(payload) {
  const b64 = (v) => Buffer.from(JSON.stringify(v)).toString("base64url");
  return `${b64({ alg: "HS256" })}.${b64(payload)}.sig`;
}

test("buddyIdentityHeaders injects numeric userId and optional deptId from trusted session", () => {
  assert.deepEqual(buddyIdentityHeaders(parseBuddySessionToken(jwt({ uid: 1001, deptId: "D01" }))), {
    "X-Buddy-User-Id": "1001",
    "X-Buddy-Dept-Id": "D01",
  });
  assert.deepEqual(buddyIdentityHeaders(parseBuddySessionToken(jwt({ uid: 7 }))), { "X-Buddy-User-Id": "7" });
  assert.deepEqual(buddyIdentityHeaders(parseBuddySessionToken(jwt({ uid: "abc" }))), {});
  assert.deepEqual(buddyIdentityHeaders(parseBuddySessionToken(undefined)), {});
});

test("buddyIdentityHeaders accepts snake_case dept claim and ignores malformed tokens", () => {
  assert.deepEqual(buddyIdentityHeaders(parseBuddySessionToken(jwt({ uid: "42", dept_id: "dept-9" }))), {
    "X-Buddy-User-Id": "42",
    "X-Buddy-Dept-Id": "dept-9",
  });
  assert.equal(parseBuddySessionToken("not-a-jwt"), null);
  assert.equal(parseBuddySessionToken("a.!!!.c"), null);
});

test("buildBuddyProxyPlan routes three buddy prefixes with env override", () => {
  assert.deepEqual(buildBuddyProxyPlan("/api/buddy-market/v1/market/skills", {}), {
    kind: "market",
    targetBase: "http://buddy-market.agent-platform.svc.cluster.local:8092",
  });
  assert.equal(
    buildBuddyProxyPlan("/api/buddy-chat/v1/agui/runs", { BUDDY_CHAT_INTERNAL_URL: "http://chat:8093/" }).targetBase,
    "http://chat:8093/",
  );
  assert.equal(buildBuddyProxyPlan("/api/buddy-admin/v1/auth/login", {}).kind, "admin");
  assert.equal(rewriteTarget("http://chat:8093/", "/api/buddy-chat/v1/agui/runs?x=1"), "http://chat:8093/api/buddy-chat/v1/agui/runs?x=1");
});
