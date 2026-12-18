"use client";

import { useEffect, useState } from "react";
import {
  marketApi,
  type BuddyDetail,
  type BuddySkillDetail,
  type BuddyConnectorDetail,
  type PersonalBuddyDetail,
} from "@/lib/buddy-api";

type Tab = "buddies" | "my-buddies" | "skills" | "my-skills" | "connectors";

const TABS: { key: Tab; label: string }[] = [
  { key: "buddies", label: "伙伴市场" },
  { key: "my-buddies", label: "我的伙伴" },
  { key: "skills", label: "技能市场" },
  { key: "my-skills", label: "我的技能" },
  { key: "connectors", label: "连接器市场" },
];

function parseRefs(text: string, keyField: "skillKey" | "connectorKey"): any[] {
  if (!text.trim()) return [];
  const parsed = JSON.parse(text);
  if (!Array.isArray(parsed)) throw new Error("引用必须是 JSON 数组");
  return parsed.map((item) => typeof item === "string" ? { [keyField]: item } : item);
}

export default function BuddyMarketPage() {
  const [tab, setTab] = useState<Tab>("buddies");
  const [keyword, setKeyword] = useState("");
  const [message, setMessage] = useState("");
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(false);

  const [buddies, setBuddies] = useState<any[]>([]);
  const [buddyDetail, setBuddyDetail] = useState<BuddyDetail | null>(null);
  const [myBuddies, setMyBuddies] = useState<any[]>([]);
  const [editingBuddy, setEditingBuddy] = useState<PersonalBuddyDetail | null>(null);
  const [buddyForm, setBuddyForm] = useState({ name: "", description: "", category: "", agentMd: "", skillRefs: "[]", connectorRefs: "[]" });
  const [skills, setSkills] = useState<any[]>([]);
  const [skillDetail, setSkillDetail] = useState<BuddySkillDetail | null>(null);
  const [mySkills, setMySkills] = useState<any[]>([]);
  const [connectors, setConnectors] = useState<any[]>([]);
  const [connectorDetail, setConnectorDetail] = useState<BuddyConnectorDetail | null>(null);

  async function run(action: () => Promise<void>, okMessage?: string) {
    setError("");
    setMessage("");
    setLoading(true);
    try {
      await action();
      if (okMessage) setMessage(okMessage);
    } catch (e: any) {
      setError(e?.message || "操作失败");
    } finally {
      setLoading(false);
    }
  }

  async function loadCurrent() {
    const q = keyword.trim() ? `keyword=${encodeURIComponent(keyword.trim())}&page=1&pageSize=50` : "page=1&pageSize=50";
    if (tab === "buddies") setBuddies((await marketApi.listBuddies(q))?.items || []);
    if (tab === "my-buddies") setMyBuddies((await marketApi.myBuddies(q))?.items || []);
    if (tab === "skills") setSkills((await marketApi.listSkills(q))?.items || []);
    if (tab === "my-skills") setMySkills((await marketApi.mySkills(q))?.items || []);
    if (tab === "connectors") setConnectors((await marketApi.listConnectors(q))?.items || []);
  }

  useEffect(() => {
    run(loadCurrent);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tab]);

  const resetBuddyForm = () => {
    setEditingBuddy(null);
    setBuddyForm({ name: "", description: "", category: "", agentMd: "", skillRefs: "[]", connectorRefs: "[]" });
  };

  function editPersonalBuddy(detail: PersonalBuddyDetail) {
    setEditingBuddy(detail);
    setBuddyForm({
      name: detail.name,
      description: detail.description || "",
      category: detail.category || "",
      agentMd: detail.agentMd || "",
      skillRefs: JSON.stringify((detail.skillRefs || []).map((r) => ({
        scope: r.scope === "PERSONAL" ? "PERSONAL" : "MARKET",
        skillKey: r.assetKey,
        ...(r.version ? { version: r.version } : {}),
      }))),
      connectorRefs: JSON.stringify((detail.connectorRefs || []).map((r) => ({
        connectorKey: r.assetKey,
        ...(r.version ? { version: r.version } : {}),
      }))),
    });
  }

  function buddyPayload() {
    return {
      name: buddyForm.name,
      description: buddyForm.description,
      category: buddyForm.category,
      agentMd: buddyForm.agentMd,
      skillRefs: parseRefs(buddyForm.skillRefs, "skillKey"),
      connectorRefs: parseRefs(buddyForm.connectorRefs, "connectorKey"),
    };
  }

  return (
    <div className="space-y-4 p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h1 className="text-xl font-semibold">伙伴与技能市场</h1>
        <div className="flex gap-2">
          <input value={keyword} onChange={(e) => setKeyword(e.target.value)} placeholder="搜索关键字"
            className="rounded border px-2 py-1 text-sm" onKeyDown={(e) => { if (e.key === "Enter") run(loadCurrent); }} />
          <button onClick={() => run(loadCurrent)} disabled={loading} className="rounded bg-blue-600 px-3 py-1 text-sm text-white">搜索</button>
        </div>
      </div>
      <div className="flex flex-wrap gap-2 border-b pb-2">
        {TABS.map((t) => (
          <button key={t.key} onClick={() => { setTab(t.key); setBuddyDetail(null); setSkillDetail(null); setConnectorDetail(null); }}
            className={`rounded px-3 py-1 text-sm ${tab === t.key ? "bg-blue-600 text-white" : "bg-gray-100"}`}>
            {t.label}
          </button>
        ))}
      </div>
      {message && <div className="rounded bg-green-50 p-2 text-sm text-green-700">{message}</div>}
      {error && <div className="rounded bg-red-50 p-2 text-sm text-red-700">{error}</div>}

      {tab === "buddies" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-2">
            {buddies.map((b) => (
              <div key={b.buddyKey} className="rounded border p-3">
                <div className="font-medium">{b.name} <span className="text-xs text-gray-500">{b.buddyKey}</span></div>
                <div className="text-sm text-gray-600">{b.description}</div>
                <div className="mt-2 flex flex-wrap gap-2 text-sm">
                  <button className="text-blue-600" onClick={() => run(async () => setBuddyDetail(await marketApi.buddyDetail(b.buddyKey)))}>详情</button>
                  <button className="text-blue-600" onClick={() => run(async () => { await marketApi.cloneBuddy(b.buddyKey); await loadCurrent(); }, "已克隆为个人伙伴并自动召唤")}>克隆</button>
                  <button className="text-blue-600" onClick={() => run(async () => { await marketApi.summon(b.buddyKey); }, "已召唤")}>召唤</button>
                  <button className="text-gray-500" onClick={() => run(async () => { await marketApi.cancelSummon(b.buddyKey); }, "已取消召唤")}>取消召唤</button>
                </div>
              </div>
            ))}
            {!buddies.length && <div className="text-sm text-gray-500">暂无伙伴</div>}
          </div>
          {buddyDetail && (
            <div className="rounded border p-3 text-sm">
              <div className="font-medium">{buddyDetail.buddy.name} (v{buddyDetail.releaseVersion})</div>
              <p className="mt-1 whitespace-pre-wrap text-gray-600">{buddyDetail.buddy.description}</p>
              <h3 className="mt-3 font-medium">技能引用</h3>
              <ul className="list-disc pl-5">{buddyDetail.skillRefs.map((r) => <li key={r.assetKey}>{r.assetKey}@{r.version}</li>)}</ul>
              <h3 className="mt-2 font-medium">连接器引用</h3>
              <ul className="list-disc pl-5">{buddyDetail.connectorRefs.map((r) => <li key={r.assetKey}>{r.assetKey}@{r.version}</li>)}</ul>
            </div>
          )}
        </div>
      )}

      {tab === "my-buddies" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-3">
            {myBuddies.map((b) => (
              <div key={b.buddyKey} className="rounded border p-3">
                <div className="font-medium">{b.name} <span className="text-xs text-gray-500">{b.buddyKey} · {b.scope}</span></div>
                <div className="text-sm text-gray-600">{b.description}</div>
                <div className="mt-2 flex flex-wrap gap-2 text-sm">
                  {b.scope === "PERSONAL" && (
                    <button className="text-blue-600" onClick={() => run(async () => editPersonalBuddy(await marketApi.myBuddyDetail(b.buddyKey)))}>编辑</button>
                  )}
                  <button className="text-blue-600" onClick={() => run(async () => { await marketApi.summon(b.buddyKey); }, "已召唤")}>{b.summoned ? "保持召唤" : "召唤"}</button>
                  <button className="text-gray-500" onClick={() => run(async () => { await marketApi.cancelSummon(b.buddyKey); }, "已取消召唤")}>取消召唤</button>
                  {b.scope === "PERSONAL" && (
                    <button className="text-red-600" onClick={() => run(async () => { await marketApi.deleteBuddy(b.buddyKey); await loadCurrent(); }, "已删除")}>删除</button>
                  )}
                </div>
              </div>
            ))}
            {!myBuddies.length && <div className="text-sm text-gray-500">暂无伙伴</div>}
          </div>
          <div className="space-y-2 rounded border p-3 text-sm">
            <div className="font-medium">{editingBuddy ? `编辑 ${editingBuddy.buddyKey}` : "创建个人伙伴"}</div>
            <input className="w-full rounded border px-2 py-1" placeholder="名称" value={buddyForm.name} onChange={(e) => setBuddyForm({ ...buddyForm, name: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="描述" value={buddyForm.description} onChange={(e) => setBuddyForm({ ...buddyForm, description: e.target.value })} />
            <input className="w-full rounded border px-2 py-1" placeholder="分类" value={buddyForm.category} onChange={(e) => setBuddyForm({ ...buddyForm, category: e.target.value })} />
            <textarea className="h-28 w-full rounded border px-2 py-1" placeholder="Agent.md" value={buddyForm.agentMd} onChange={(e) => setBuddyForm({ ...buddyForm, agentMd: e.target.value })} />
            <textarea className="h-20 w-full rounded border px-2 py-1 font-mono text-xs" placeholder='skillRefs JSON，例如 [{"scope":"MARKET","skillKey":"release-audit"}]' value={buddyForm.skillRefs} onChange={(e) => setBuddyForm({ ...buddyForm, skillRefs: e.target.value })} />
            <textarea className="h-20 w-full rounded border px-2 py-1 font-mono text-xs" placeholder='connectorRefs JSON，例如 [{"connectorKey":"jira","version":"1.2.0"}]' value={buddyForm.connectorRefs} onChange={(e) => setBuddyForm({ ...buddyForm, connectorRefs: e.target.value })} />
            <div className="flex gap-2">
              <button className="rounded bg-blue-600 px-3 py-1 text-white" onClick={() => run(async () => {
                const payload = buddyPayload();
                if (editingBuddy) await marketApi.updateBuddy(editingBuddy.buddyKey, payload);
                else await marketApi.createBuddy(payload);
                resetBuddyForm();
                await loadCurrent();
              }, editingBuddy ? "已保存新版本" : "已创建并召唤")}>{editingBuddy ? "保存新版本" : "创建"}</button>
              {editingBuddy && <button className="rounded border px-3 py-1" onClick={resetBuddyForm}>取消</button>}
            </div>
          </div>
        </div>
      )}

      {tab === "skills" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-2">
            {skills.map((s) => (
              <div key={s.skillKey} className="rounded border p-3">
                <div className="font-medium">{s.name} <span className="text-xs text-gray-500">{s.skillKey}</span></div>
                <div className="text-sm text-gray-600">{s.description}</div>
                <div className="mt-2 flex flex-wrap gap-2 text-sm">
                  <button className="text-blue-600" onClick={() => run(async () => setSkillDetail(await marketApi.skillDetail(s.skillKey)))}>详情</button>
                  <button className="text-blue-600" onClick={() => run(async () => { await marketApi.installSkill(s.skillKey); }, "已安装")}>安装</button>
                  <button className="text-blue-600" onClick={() => run(async () => { await marketApi.updateInstalledSkill(s.skillKey); }, "已更新")}>更新</button>
                  <button className="text-gray-500" onClick={() => run(async () => { await marketApi.uninstallSkill(s.skillKey); }, "已卸载")}>卸载</button>
                  <a className="text-blue-600" href={`/api/buddy-market/v1/market/skills/${encodeURIComponent(s.skillKey)}/versions/${encodeURIComponent(s.currentVersion || "")}/download`}>下载</a>
                </div>
              </div>
            ))}
            {!skills.length && <div className="text-sm text-gray-500">暂无技能</div>}
          </div>
          {skillDetail && (
            <div className="rounded border p-3 text-sm">
              <div className="font-medium">{skillDetail.skill.name} (v{skillDetail.skill.currentVersion})</div>
              <p className="mt-1 whitespace-pre-wrap text-gray-600">{skillDetail.skill.description}</p>
              <div className="mt-2">{(skillDetail.versions || []).map((v: any) => <div key={v.version}>v{v.version} · {v.fileCount} files · {v.packageSize} bytes</div>)}</div>
            </div>
          )}
        </div>
      )}

      {tab === "my-skills" && (
        <div className="space-y-3">
          <label className="inline-flex cursor-pointer items-center gap-2 rounded border px-3 py-1 text-sm">
            上传个人技能 ZIP
            <input type="file" accept=".zip" className="hidden" onChange={(e) => {
              const file = e.target.files?.[0];
              e.target.value = "";
              if (file) run(async () => { await marketApi.uploadPersonalSkill(file); await loadCurrent(); }, "个人技能已保存");
            }} />
          </label>
          <div className="grid gap-2 md:grid-cols-2">
            {mySkills.map((s) => (
              <div key={`${s.source}-${s.skillKey}`} className="rounded border p-3">
                <div className="font-medium">{s.name} <span className="text-xs text-gray-500">{s.skillKey} · {s.source}</span></div>
                <div className="text-sm text-gray-600">{s.description}</div>
                <div className="mt-2 flex flex-wrap gap-2 text-sm">
                  {s.source === "PERSONAL" && (
                    <>
                      <label className="cursor-pointer text-blue-600">上传新版本
                        <input type="file" accept=".zip" className="hidden" onChange={(e) => {
                          const file = e.target.files?.[0];
                          e.target.value = "";
                          if (file) run(async () => { await marketApi.uploadPersonalSkill(file, s.skillKey); await loadCurrent(); }, "已上传新版本");
                        }} />
                      </label>
                      <button className="text-red-600" onClick={() => run(async () => { await marketApi.deletePersonalSkill(s.skillKey); await loadCurrent(); }, "已删除")}>删除</button>
                    </>
                  )}
                  {s.source === "MARKET" && (
                    <>
                      <button className="text-blue-600" onClick={() => run(async () => { await marketApi.updateInstalledSkill(s.skillKey); await loadCurrent(); }, "已更新")}>更新 {s.hasUpdate ? "(有更新)" : ""}</button>
                      <button className="text-gray-500" onClick={() => run(async () => { await marketApi.uninstallSkill(s.skillKey); await loadCurrent(); }, "已卸载")}>卸载</button>
                    </>
                  )}
                  <a className="text-blue-600" href={`/api/buddy-market/v1/my/skills/${encodeURIComponent(s.skillKey)}/download`}>下载</a>
                </div>
              </div>
            ))}
            {!mySkills.length && <div className="text-sm text-gray-500">暂无技能</div>}
          </div>
        </div>
      )}

      {tab === "connectors" && (
        <div className="grid gap-4 md:grid-cols-2">
          <div className="space-y-2">
            {connectors.map((c) => (
              <div key={c.connectorKey} className="rounded border p-3">
                <div className="font-medium">{c.name} <span className="text-xs text-gray-500">{c.connectorKey}</span></div>
                <div className="text-sm text-gray-600">{c.description}</div>
                <button className="mt-2 text-sm text-blue-600" onClick={() => run(async () => setConnectorDetail(await marketApi.connectorDetail(c.connectorKey)))}>详情</button>
              </div>
            ))}
            {!connectors.length && <div className="text-sm text-gray-500">暂无连接器</div>}
          </div>
          {connectorDetail && (
            <div className="rounded border p-3 text-sm">
              <div className="font-medium">{connectorDetail.connector.name}</div>
              <p className="text-gray-600">{connectorDetail.connector.description}</p>
              <div className="mt-2">{(connectorDetail.versions || []).map((v: any) => <div key={v.version}>v{v.version} · {v.status}</div>)}</div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
