export const DEFAULT_BUDDY_MARKET_URL = "http://buddy-market.agent-platform.svc.cluster.local:8092";
export const DEFAULT_BUDDY_CHAT_URL = "http://buddy-chat.agent-platform.svc.cluster.local:8093";
export const DEFAULT_BUDDY_ADMIN_URL = "http://buddy-admin.agent-platform.svc.cluster.local:8091";

export interface BuddySessionPayload {
  uid?: number | string;
  deptId?: string | number;
  dept_id?: string | number;
}

export function parseBuddySessionToken(token: string | undefined): BuddySessionPayload | null {
  if (!token) return null;
  try {
    const parts = token.split(".");
    if (parts.length !== 3) return null;
    const json = Buffer.from(parts[1].replace(/-/g, "+").replace(/_/g, "/"), "base64").toString("utf8");
    const parsed = JSON.parse(json);
    return parsed && typeof parsed === "object" ? parsed : null;
  } catch {
    return null;
  }
}

export function buddyIdentityHeaders(payload: BuddySessionPayload | null): Record<string, string> {
  if (!payload || payload.uid === undefined || payload.uid === null) return {};
  const userId = String(payload.uid);
  if (!/^\d+$/.test(userId)) return {};
  const headers: Record<string, string> = { "X-Buddy-User-Id": userId };
  const dept = payload.deptId ?? payload.dept_id;
  if (dept !== undefined && dept !== null && String(dept).trim() !== "") {
    headers["X-Buddy-Dept-Id"] = String(dept).trim();
  }
  return headers;
}

export function rewriteTarget(base: string, pathAndQuery: string): string {
  return `${base.replace(/\/+$/, "")}${pathAndQuery}`;
}

export function buildBuddyProxyPlan(pathname: string, env: Record<string, string | undefined>): {
  kind: "market" | "chat" | "admin";
  targetBase: string;
} {
  if (pathname.startsWith("/api/buddy-market")) {
    return { kind: "market", targetBase: env.BUDDY_MARKET_INTERNAL_URL || DEFAULT_BUDDY_MARKET_URL };
  }
  if (pathname.startsWith("/api/buddy-chat")) {
    return { kind: "chat", targetBase: env.BUDDY_CHAT_INTERNAL_URL || DEFAULT_BUDDY_CHAT_URL };
  }
  return { kind: "admin", targetBase: env.BUDDY_ADMIN_INTERNAL_URL || DEFAULT_BUDDY_ADMIN_URL };
}
