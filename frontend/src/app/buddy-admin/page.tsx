"use client";

import { useEffect, useState } from "react";
import { adminRequest, getBuddyAdminToken, setBuddyAdminToken } from "@/lib/buddy-api";

type Tab = "buddies" | "skills" | "connectors" | "stats";

async function adminLogin(username: string, password: string): Promise<string> {
  const res = await fetch("/api/buddy-admin/v1/auth/login", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ username, password }),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
  return body?.data?.token || "";
}

export default function BuddyAdminPage() {
  const [tokenReady, setTokenReady] = useState(false);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [tab, setTab] = useState<Tab>("buddies");
  const [error, setError] = useState("");
  const [message, setMessage] = useState("");
  const [buddies, setBuddies] = useState<any[]>([]);
  const [skills, setSkills] = useState<any[]>([]);
  const [connectors, setConnectors] = useState<any[]>([]);
  const [stats, setStats] = useState<any>(null);
  const [buddyForm, setBuddyForm] = useState({ buddyKey: "", version: "1.0.0", name: "", description: "", category: "", agentMd: "", skillRefs: "", connectorRefs: "" });
  const [skillFile, setSkillFile] = useState<File | null>(null);
  const [skillVersion, setSkillVersion] = useState("");
  const [connectorForm, setConnectorForm] = useState({ connectorKey: "", name: "", description: "", version: "1.0.0", definition: '{"mcpServers":[{"key":"","url":"https://example.com/mcp"}],"credentialKeys":["token"]}', credentials: '{"token":""}' });
  const [selectedKey, setSelectedKey] = useState("");

  useEffect(() => { setTokenReady(!!getBuddyAdminToken()); }, []);

  async function safe(action: () => Promise<void>, ok?: string) {
    setError("");
    setMessage("");
    try {
      await action();
      if (ok) setMessage(ok);
    } catch (e: any) {
      setError(e?.message || "操作失败");
    }
  }

  async function loadTab(nextTab = tab) {
    if (nextTab === "buddies") setBuddies((await adminRequest<any>("/buddies?page=1&pageSize=50"))?.items || []);
    if (nextTab === "skills") setSkills((await adminRequest<any>("/skills?page=1&pageSize=50"))?.items || []);
    if (nextTab === "connectors") setConnectors((await adminRequest<any>("/connectors?page=1&pageSize=50"))?.items || []);
    if (nextTab === "stats") {
      const overview = await adminRequest<any>("/stats/overview");
      const audit = await adminRequest<any>("/audit-log?page=1&pageSize=20");
      setStats({ overview, audit });
    }
  }

  useEffect(() => {
    if (tokenReady) safe(() => loadTab(tab));
    /* eslint-disable-next-line react-hooks/exhaustive-deps */
  }, [tokenReady, tab]);

  async function login() {
    await safe(async () => {
      const token = await adminLogin(username, password);
      if (!token) throw new Error("登录响应缺少 token");
      setBuddyAdminToken(token);
      setTokenReady(true);
    }, "登录成功");
  }

  async function createBuddy() {
    await safe(async () => {
      const refs = (text: string) => text.split(",").map((s) => s.trim()).filter(Boolean).map((assetKey) => ({ assetKey }));
      await adminRequest("/buddies", {
        method: "POST",
        body: JSON.stringify({
          buddyKey: buddyForm.buddyKey,
          version: buddyForm.version,
          name: buddyForm.name,
          description: buddyForm.description,
          category: buddyForm.category,
          agentMd: buddyForm.agentMd,
          skillRefs: refs(buddyForm.skillRefs),
          connectorRefs: refs(buddyForm.connectorRefs),
          tags: [],
        }),
      });
      await loadTab("buddies");
    }, "伙伴草稿已创建");
  }

  async function publishBuddy(key: string) {
    await safe(async () => {
      await adminRequest(`/buddies/${encodeURIComponent(key)}/publish`, { method: "POST", body: JSON.stringify({ reason: "console publish" }) });
      await loadTab("buddies");
    }, "伙伴已发布");
  }

  async function setBuddyVisibility(key: string) {
    const subjectType = (window.prompt("可见范围类型 ALL / USER / DEPT", "ALL") || "ALL").toUpperCase();
    const subjectId = subjectType === "ALL" ? "" : (window.prompt("用户或部门 ID", "") || "");
    await safe(async () => {
      await adminRequest(`/buddies/${encodeURIComponent(key)}/visibility`, {
        method: "PUT",
        body: JSON.stringify({ rules: [{ subjectType, subjectId }] }),
      });
      await loadTab("buddies");
    }, "可见范围已更新");
  }

  async function uploadSkill() {
    if (!skillFile) throw new Error("请选择技能 ZIP");
    await safe(async () => {
      const fd = new FormData();
      fd.append("file", skillFile);
      if (skillVersion.trim()) fd.append("version", skillVersion.trim());
      await adminRequest("/skills", { method: "POST", body: fd });
      setSkillFile(null);
      setSkillVersion("");
      await loadTab("skills");
    }, "技能版本已上传");
  }

  async function publishSkill(skillKey: string) {
    await safe(async () => {
      const detail = await adminRequest<any>(`/skills/${encodeURIComponent(skillKey)}`);
      const draft = (detail?.versions || []).find((v: any) => v.status === "DRAFT");
      await adminRequest(`/skills/${encodeURIComponent(skillKey)}/publish`, {
        method: "POST",
        body: JSON.stringify({ version: draft?.version, reason: "console publish" }),
      });
      await loadTab("skills");
    }, "技能已发布");
  }

  async function createConnector() {
    await safe(async () => {
      await adminRequest("/connectors", {
        method: "POST",
        body: JSON.stringify({
          connectorKey: connectorForm.connectorKey,
          name: connectorForm.name,
          description: connectorForm.description,
          category: "tools",
          tags: [],
        }),
      });
      const definition = JSON.parse(connectorForm.definition || "{}");
      const credentialKeys = Array.isArray(definition.credentialKeys) ? definition.credentialKeys : ["token"];
      await adminRequest(`/connectors/${encodeURIComponent(connectorForm.connectorKey)}/versions`, {
        method: "POST",
        body: JSON.stringify({ version: connectorForm.version, definition, credentialKeys }),
      });
      const credentials = JSON.parse(connectorForm.credentials || "{}");
      const entries = Object.entries(credentials).map(([key, value]) => ({ key, value: String(value) }));
      if (entries.length) {
        await adminRequest(`/connectors/${encodeURIComponent(connectorForm.connectorKey)}/credentials`, {
          method: "PUT",
          body: JSON.stringify({ credentials: entries }),
        });
      }
      await loadTab("connectors");
    }, "连接器版本与凭证已保存");
  }

  async function publishConnector(key: string) {
    await safe(async () => {
      const detail = await adminRequest<any>(`/connectors/${encodeURIComponent(key)}`);
      const draft = (detail?.versions || []).find((v: any) => v.status === "DRAFT");
      await adminRequest(`/connectors/${encodeURIComponent(key)}/publish`, {
        method: "POST",
        body: JSON.stringify({ version: draft?.version, reason: "console publish" }),
      });
      await loadTab("connectors");
    }, "连接器已发布");
  }

  if (!tokenReady) {
    return (
      <div className="mx-auto mt-20 max-w-sm space-y-3 rounded border p-5">
        <h1 className="text-lg font-semibold">伙伴平台管理端登录</h1>
        {error && <div className="rounded bg-red-50 p-2 text-sm text-red-700">{error}</div>}
        <input value={username} onChange={(e) => setUsername(e.target.value)} placeholder="管理员账号" className="w-full rounded border px-2 py-1.5 text-sm" />
        <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} placeholder="密码" onKeyDown={(e) => { if (e.key === "Enter") login(); }} className="w-full rounded border px-2 py-1.5 text-sm" />
        <button onClick={login} className="w-full rounded bg-blue-600 py-2 text-sm text-white">登录</button>
      </div>
    );
  }

  return (
    <div className="mx-auto max-w-6xl space-y-4 p-4">
      <div className="flex items-center justify-between">
        <h1 className="text-xl font-semibold">伙伴平台管理端</h1>
        <button className="text-sm text-gray-500" onClick={() => { setBuddyAdminToken(""); setTokenReady(false); }}>退出</button>
      </div>
      <div className="flex gap-2 border-b pb-2 text-sm">
        {(["buddies", "skills", "connectors", "stats"] as Tab[]).map((t) => (
          <button key={t} onClick={() => setTab(t)} className={`rounded px-3 py-1 ${tab === t ? "bg-blue-600 text-white" : "bg-gray-100"}`}>
            {{ buddies: "伙伴", skills: "技能", connectors: "连接器", stats: "统计与审计" }[t]}
          </button>
        ))}
      </div>
      {error && <div className="rounded bg-red-50 p-2 text-sm text-red-700">{error}</div>}
      {message && <div className="rounded bg-green-50 p-2 text-sm text-green-700">{message}</div>}

      {tab === "buddies" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-2">
            {buddies.map((b) => (
              <div key={b.buddyKey} className="rounded border p-3 text-sm">
                <div className="font-medium">{b.name} <span className="text-xs text-gray-500">{b.buddyKey} · {b.status}</span></div>
                <div className="text-gray-600">{b.description}</div>
                <div className="mt-2 flex gap-2">
                  <button className="text-blue-600" onClick={() => publishBuddy(b.buddyKey)}>发布</button>
                  <button className="text-blue-600" onClick={() => setBuddyVisibility(b.buddyKey)}>可见范围</button>
                </div>
              </div>
            ))}
            {!buddies.length && <div className="text-sm text-gray-500">暂无伙伴</div>}
          </div>
          <div className="space-y-2 rounded border p-3 text-sm">
            <div className="font-medium">创建全局伙伴</div>
            <input className="w-full rounded border px-2 py-1" placeholder="buddyKey" value={buddyForm.buddyKey} onChange={(e) => setBuddyForm({ ...buddyForm, buddyKey: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="版本，如 1.0.0" value={buddyForm.version} onChange={(e) => setBuddyForm({ ...buddyForm, version: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="名称" value={buddyForm.name} onChange={(e) => setBuddyForm({ ...buddyForm, name: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="描述" value={buddyForm.description} onChange={(e) => setBuddyForm({ ...buddyForm, description: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="分类" value={buddyForm.category} onChange={(e) => setBuddyForm({ ...buddyForm, category: e.target.value })} />
            <textarea className="h-24 w-full rounded border px-2 py-1" placeholder="Agent.md" value={buddyForm.agentMd} onChange={(e) => setBuddyForm({ ...buddyForm, agentMd: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="技能 key，逗号分隔" value={buddyForm.skillRefs} onChange={(e) => setBuddyForm({ ...buddyForm, skillRefs: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="连接器 key，逗号分隔" value={buddyForm.connectorRefs} onChange={(e) => setBuddyForm({ ...buddyForm, connectorRefs: e.target.value })} />
            <button onClick={createBuddy} className="rounded bg-blue-600 px-3 py-1 text-white">保存草稿</button>
          </div>
        </div>
      )}

      {tab === "skills" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-2">
            {skills.map((s) => (
              <div key={s.skillKey} className="rounded border p-3 text-sm">
                <div className="font-medium">{s.name} <span className="text-xs text-gray-500">{s.skillKey} · {s.status}</span></div>
                <div className="mt-2 flex gap-2">
                  <button className="text-blue-600" onClick={() => publishSkill(s.skillKey)}>发布草稿</button>
                  <a className="text-blue-600" href={`/api/buddy-admin/v1/skills/${encodeURIComponent(s.skillKey)}`} target="_blank" rel="noreferrer">详情</a>
                </div>
              </div>
            ))}
            {!skills.length && <div className="text-sm text-gray-500">暂无技能</div>}
          </div>
          <div className="space-y-2 rounded border p-3 text-sm">
            <div className="font-medium">上传全局技能 ZIP</div>
            <input type="file" accept=".zip" onChange={(e) => setSkillFile(e.target.files?.[0] || null)} className="text-sm" />
            <input className="w-full rounded border px-2 py-1" placeholder="可选版本号，缺省自动递增" value={skillVersion} onChange={(e) => setSkillVersion(e.target.value)} />
            <button onClick={uploadSkill} className="rounded bg-blue-600 px-3 py-1 text-white">上传</button>
          </div>
        </div>
      )}

      {tab === "connectors" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-2">
            {connectors.map((c) => (
              <div key={c.connectorKey} className="rounded border p-3 text-sm">
                <div className="font-medium">{c.name} <span className="text-xs text-gray-500">{c.connectorKey} · {c.status}</span></div>
                <div className="mt-2 flex gap-2">
                  <button className="text-blue-600" onClick={() => publishConnector(c.connectorKey)}>发布草稿</button>
                  <button className="text-blue-600" onClick={() => setSelectedKey(c.connectorKey)}>查看</button>
                </div>
                {selectedKey === c.connectorKey && <div className="mt-1 text-xs text-gray-500">凭证只写不回显</div>}
              </div>
            ))}
            {!connectors.length && <div className="text-sm text-gray-500">暂无连接器</div>}
          </div>
          <div className="space-y-2 rounded border p-3 text-sm">
            <div className="font-medium">创建连接器与版本</div>
            <input className="w-full rounded border px-2 py-1" placeholder="connectorKey" value={connectorForm.connectorKey} onChange={(e) => setConnectorForm({ ...connectorForm, connectorKey: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="名称" value={connectorForm.name} onChange={(e) => setConnectorForm({ ...connectorForm, name: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="描述" value={connectorForm.description} onChange={(e) => setConnectorForm({ ...connectorForm, description: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="版本" value={connectorForm.version} onChange={(e) => setConnectorForm({ ...connectorForm, version: e.target.value })} />
            <textarea className="h-24 w-full rounded border px-2 py-1 font-mono text-xs" placeholder="definition JSON" value={connectorForm.definition} onChange={(e) => setConnectorForm({ ...connectorForm, definition: e.target.value })} />
            <textarea className="h-16 w-full rounded border px-2 py-1 font-mono text-xs" placeholder='凭证 JSON（只写不回显），如 {"token":"..."}' value={connectorForm.credentials} onChange={(e) => setConnectorForm({ ...connectorForm, credentials: e.target.value })} />
            <button onClick={createConnector} className="rounded bg-blue-600 px-3 py-1 text-white">保存</button>
          </div>
        </div>
      )}

      {tab === "stats" && (
        <div className="grid gap-4 md:grid-cols-2">
          <pre className="overflow-auto rounded border p-3 text-xs">{JSON.stringify(stats?.overview ?? null, null, 2)}</pre>
          <pre className="overflow-auto rounded border p-3 text-xs">{JSON.stringify(stats?.audit ?? null, null, 2)}</pre>
        </div>
      )}
    </div>
  );
}
