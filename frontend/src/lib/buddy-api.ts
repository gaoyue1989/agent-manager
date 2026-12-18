export interface BuddySkillView {
  id: number; skillKey: string; name: string; description: string; category: string; tags: string[];
  iconUri?: string | null; status: string; currentVersion?: string | null; installCount?: number; downloadCount?: number;
}
export interface BuddyVersionView { id: number; version: string; status: string; changelog?: string; fileCount?: number; packageSize?: number; }
export interface BuddySkillDetail { skill: BuddySkillView; currentVersion?: BuddyVersionView | null; versions?: any[]; installation?: any; }
export interface BuddyConnectorView { id: number; connectorKey: string; name: string; description: string; category: string; tags: string[]; status: string; currentVersion?: string | null; }
export interface BuddyConnectorDetail { connector: BuddyConnectorView; versions: any[]; }
export interface BuddyView {
  id: number; buddyKey: string; name: string; description: string; category: string; tags: string[];
  iconUri?: string | null; scope: string; status: string; releaseVersion?: string; summoned: boolean;
}
export interface BuddyDetail { buddy: BuddyView; releaseVersion?: string; skillRefs: any[]; connectorRefs: any[]; }
export interface PersonalBuddyDetail {
  id: number; buddyKey: string; name: string; description: string; category: string; tags: string[];
  scope: string; status: string; releaseVersion: string; agentMd: string; skillRefs: any[]; connectorRefs: any[]; summoned: boolean;
}
export interface BuddySession { id: number; sessionKey: string; buddyKey: string; title: string; status: string; messageCount: number; startedAt?: string; lastMessageAt?: string; updatedAt?: string; }
export interface BuddyMessage { id: number; seq?: number; kind?: string; role?: string; content?: any; runtimeCreatedAt?: string; archivedAt?: string; }

const MARKET = "/api/buddy-market/v1";
const CHAT = "/api/buddy-chat/v1";
const ADMIN = "/api/buddy-admin/v1";

export async function buddyRequest<T = any>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, {
    ...init,
    headers: {
      ...(init?.body instanceof FormData ? {} : { "Content-Type": "application/json" }),
      ...(init?.headers || {}),
    },
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
  return body?.data as T;
}

export const marketApi = {
  listBuddies: (q = "") => buddyRequest<any>(`${MARKET}/market/buddies?${q}`),
  buddyDetail: (key: string) => buddyRequest<BuddyDetail>(`${MARKET}/market/buddies/${encodeURIComponent(key)}`),
  cloneBuddy: (key: string) => buddyRequest<PersonalBuddyDetail>(`${MARKET}/market/buddies/${encodeURIComponent(key)}/clone`, { method: "POST" }),
  myBuddies: (q = "") => buddyRequest<any>(`${MARKET}/my/buddies?${q}`),
  myBuddyDetail: (key: string) => buddyRequest<PersonalBuddyDetail>(`${MARKET}/my/buddies/${encodeURIComponent(key)}`),
  createBuddy: (body: any) => buddyRequest<PersonalBuddyDetail>(`${MARKET}/my/buddies`, { method: "POST", body: JSON.stringify(body) }),
  updateBuddy: (key: string, body: any) => buddyRequest<PersonalBuddyDetail>(`${MARKET}/my/buddies/${encodeURIComponent(key)}`, { method: "PUT", body: JSON.stringify(body) }),
  deleteBuddy: (key: string) => buddyRequest<void>(`${MARKET}/my/buddies/${encodeURIComponent(key)}`, { method: "DELETE" }),
  summon: (key: string) => buddyRequest<any>(`${MARKET}/my/buddies/${encodeURIComponent(key)}/summon`, { method: "POST" }),
  cancelSummon: (key: string) => buddyRequest<void>(`${MARKET}/my/buddies/${encodeURIComponent(key)}/summon`, { method: "DELETE" }),
  listSkills: (q = "") => buddyRequest<any>(`${MARKET}/market/skills?${q}`),
  skillDetail: (key: string) => buddyRequest<BuddySkillDetail>(`${MARKET}/market/skills/${encodeURIComponent(key)}`),
  installSkill: (key: string, version?: string) => buddyRequest<any>(`${MARKET}/market/skills/${encodeURIComponent(key)}/install`, { method: "POST", body: JSON.stringify(version ? { version } : {}) }),
  uninstallSkill: (key: string) => buddyRequest<void>(`${MARKET}/my/skills/${encodeURIComponent(key)}/install`, { method: "DELETE" }),
  mySkills: (q = "") => buddyRequest<any>(`${MARKET}/my/skills?${q}`),
  updateInstalledSkill: (key: string) => buddyRequest<any>(`${MARKET}/my/skills/${encodeURIComponent(key)}/update`, { method: "POST" }),
  uploadPersonalSkill: (file: File, key?: string) => {
    const fd = new FormData();
    fd.append("file", file);
    return buddyRequest<any>(key ? `${MARKET}/my/skills/${encodeURIComponent(key)}` : `${MARKET}/my/skills`, { method: key ? "PUT" : "POST", body: fd });
  },
  deletePersonalSkill: (key: string) => buddyRequest<void>(`${MARKET}/my/skills/${encodeURIComponent(key)}`, { method: "DELETE" }),
  listConnectors: (q = "") => buddyRequest<any>(`${MARKET}/market/connectors?${q}`),
  connectorDetail: (key: string) => buddyRequest<BuddyConnectorDetail>(`${MARKET}/market/connectors/${encodeURIComponent(key)}`),
};

export const chatApi = {
  listSessions: (q = "") => buddyRequest<any>(`${CHAT}/sessions?${q}`),
  createSession: (buddyKey: string, derivedFromSessionKey?: string) => buddyRequest<BuddySession>(`${CHAT}/sessions`, {
    method: "POST",
    headers: { "X-Buddy-Key": buddyKey },
    body: JSON.stringify(derivedFromSessionKey ? { derivedFromSessionKey } : {}),
  }),
  sessionDetail: (key: string) => buddyRequest<BuddySession>(`${CHAT}/sessions/${encodeURIComponent(key)}`),
  messages: (key: string, before?: number) => buddyRequest<any>(`${CHAT}/sessions/${encodeURIComponent(key)}/messages${before ? `?before=${before}&limit=50` : "?limit=50"}`),
  renameSession: (key: string, title: string) => buddyRequest<BuddySession>(`${CHAT}/sessions/${encodeURIComponent(key)}`, { method: "PATCH", body: JSON.stringify({ title }) }),
  deleteSession: (key: string) => buddyRequest<void>(`${CHAT}/sessions/${encodeURIComponent(key)}`, { method: "DELETE" }),
  stopSession: (key: string) => buddyRequest<any>(`${CHAT}/sessions/${encodeURIComponent(key)}/stop`, { method: "POST" }),
  uploadFile: (key: string, file: File) => {
    const fd = new FormData();
    fd.append("file", file);
    return buddyRequest<{ fileKey: string; fileName: string; mimeType: string; size: number }>(`${CHAT}/sessions/${encodeURIComponent(key)}/files`, { method: "POST", body: fd });
  },
};

export async function streamAguiRun(
  body: any,
  buddyKey: string,
  onEvent: (event: any) => void,
  signal?: AbortSignal,
): Promise<Response> {
  const res = await fetch(`${CHAT}/agui/runs`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Buddy-Key": buddyKey },
    body: JSON.stringify(body),
    signal,
  });
  if (!res.ok || !res.body) {
    const text = await res.text().catch(() => "");
    let message = `HTTP ${res.status}`;
    try { message = JSON.parse(text)?.message || message; } catch { /* keep status */ }
    throw new Error(message);
  }
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let idx;
    while ((idx = buffer.indexOf("\n")) >= 0) {
      const line = buffer.slice(0, idx).trim();
      buffer = buffer.slice(idx + 1);
      if (!line.startsWith("data:")) continue;
      const payload = line.slice(5).trim();
      if (!payload) continue;
      try {
        const parsed = JSON.parse(payload);
        if (Array.isArray(parsed)) parsed.forEach(onEvent);
        else onEvent(parsed);
      } catch {
        onEvent({ type: "raw", payload });
      }
    }
  }
  return res;
}

const ADMIN_TOKEN_KEY = "buddy_admin_token";

export function getBuddyAdminToken(): string {
  if (typeof window === "undefined") return "";
  return window.localStorage.getItem(ADMIN_TOKEN_KEY) || "";
}

export function setBuddyAdminToken(token: string): void {
  if (typeof window === "undefined") return;
  if (token) window.localStorage.setItem(ADMIN_TOKEN_KEY, token);
  else window.localStorage.removeItem(ADMIN_TOKEN_KEY);
}

export async function adminRequest<T = any>(path: string, init?: RequestInit): Promise<T> {
  const token = getBuddyAdminToken();
  const res = await fetch(`${ADMIN}${path}`, {
    ...init,
    headers: {
      ...(init?.body instanceof FormData ? {} : { "Content-Type": "application/json" }),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(init?.headers || {}),
    },
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
  return body?.data as T;
}
