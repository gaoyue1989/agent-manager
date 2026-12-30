"use client";
// 用户侧 · Agent 详情六 Tab（M4 §3.1，demo c/detail 还原）：
// 概览（kv + Pod 实时表 + 事件时间线）/ 调试（ChatPane 复用，agentBase 直连业务运行时）/
// 会话（threads 前端直取，按 userId 隔离）/ 技能（包级只读 + L4）/ 版本（copy-on-write 链 + 升级）/
// 调用凭证（API Key 作用域过滤 + curl 示例）。tab 经 URL query 同步（刷新保位）。
import { formatDate, formatDateTime } from "@/lib/time";
import { useCallback, useEffect, useMemo, useState } from "react";
import Link from "next/link";
import { useParams, useRouter, useSearchParams } from "next/navigation";
import { api, type ApiKeyView, type ServiceDetail, type PackageRec, type PodInfo } from "@/lib/api";
import { DEFAULT_SKILLS_PAGE_SIZE, SKILLS_PAGE_SIZE_OPTIONS, clampSkillsPage, filterSkillsByName, normalizeRuntimeSkills, paginateSkills, type RuntimeSkill } from "@/lib/agent-skills";
import { useConsoleWs, useConsoleWsRole, useMe } from "@/lib/useMe";
import { Badge, Btn, Card, CopyBtn, Note, PageHead, Tag } from "@/components/ui";
import { buildAguiClientSnippet, buildAguiRunsEndpoint, isAguiProtocol, normalizeThreadProtocol, type ThreadProtocol } from "@/lib/thread-protocol";
import ChatPane from "@/components/chat/ChatPane";
import PackageUploadButton from "@/components/PackageUploadButton";

const TABS = [
  { id: "overview", label: "概览" },
  { id: "debug", label: "调试" },
  { id: "threads", label: "会话" },
  { id: "skills", label: "技能" },
  { id: "versions", label: "版本" },
  { id: "credentials", label: "调用凭证" },
  { id: "memory", label: "记忆" },
];

export default function AgentDetailPage() {
  const { id } = useParams<{ id: string }>();
  const sid = Number(id);
  const ws = useConsoleWs();
  const wsRole = useConsoleWsRole();
  const { me } = useMe();
  const router = useRouter();
  const params = useSearchParams();
  const tab = params.get("tab") ?? "overview";
  const [detail, setDetail] = useState<ServiceDetail | null>(null);
  const [msg, setMsg] = useState("");
  const [loadErr, setLoadErr] = useState("");
  // 删除确认后置位：暂停页面级 5s 轮询（徽标/Pod 表/时间线同一 detail 状态派生），
  // 避免删除进行中打出 agentDetail 404（issue #377；#376 起 SSOT 派生）
  const [deleting, setDeleting] = useState(false);
  const writable = wsRole === "owner" || wsRole === "admin";

  const load = useCallback(async () => {
    try { setDetail(await api.console.agentDetail(ws, sid)); setLoadErr(""); }
    catch (e: any) { setLoadErr(`加载失败: ${e.message}`); }
  }, [ws, sid]);
  // 非法 ID（NaN/0/负数）直接进错误态（issue #152：曾既不请求也不置错误，永久「加载中…」）
  const invalidId = !Number.isInteger(sid) || sid <= 0;
  useEffect(() => {
    if (invalidId) { setMsg("Agent 不存在：非法 ID"); return; }
    if (ws) load();
  }, [ws, sid, load, invalidId]);
  useEffect(() => {
    if (invalidId || !ws || deleting) return;
    const t = setInterval(load, 5000);
    return () => clearInterval(t);
  }, [load, invalidId, ws, deleting]);

  const act = async (action: "publish" | "unpublish" | "republish" | "register", okMsg: string) => {
    try {
      await api.console.agentAction(ws, sid, action);
      await load();
      setMsg(okMsg);
    } catch (e: any) { setMsg(`操作失败: ${e.message}`); }
  };
  const remove = async () => {
    if (!confirm(`确认删除 Agent「${detail?.displayName}」？将删除全部 K8s 资源与记录。`)) return;
    setDeleting(true);
    try { await api.console.deleteAgent(ws, sid); router.push("/console/agents"); }
    catch (e: any) { setDeleting(false); setMsg(`删除失败: ${e.message}`); }
  };

  if (invalidId && !detail) return (
    <div data-testid="agent-detail-invalid" className="rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">
      Agent 不存在：非法 ID（{String(id)}）
    </div>
  );
  if ((msg || loadErr) && !detail) return <div className="rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">{msg || loadErr}</div>;
  if (!detail) return <p className="text-sm text-gray-400">加载中…</p>;

  const model = (() => { try { return JSON.parse(detail.envJson || "{}")["LLM_MODEL"] || "—"; } catch { return "—"; } })();

  return (
    <div data-testid="agent-detail">
      <PageHead
        title={<>
          <span className="flex size-[30px] items-center justify-center rounded-lg bg-gradient-to-br from-blue-600 to-blue-400 text-[13px] font-semibold text-white">
            {(detail.displayName || "?").slice(0, 1)}
          </span>
          {detail.displayName}
          <Badge status={detail.status} />
          <Tag>{detail.packageId ? `包 #${detail.packageId}` : ""}</Tag>
        </>}
        sub={<span className="font-mono">
          Endpoint：{detail.endpoint || "（仅集群内）"}
          {detail.endpoint && (
            <span className="ml-2 inline-flex align-middle"><CopyBtn sm text={detail.endpoint} /></span>
          )}
        </span>}
        actions={<>
          <Link href={`/console/agents/${sid}/export`} data-testid="detail-export"
            className="inline-flex items-center gap-1.5 rounded-md border border-gray-300 bg-white px-3 py-1.5 text-[13px] text-gray-600 hover:border-blue-200 hover:text-blue-600">导出发布</Link>
          {writable && <Link href={`/console/agents/${sid}/edit`} data-testid="detail-edit"
            className="inline-flex items-center gap-1.5 rounded-md border border-blue-600 bg-blue-600 px-3 py-1.5 text-[13px] text-white hover:bg-blue-700">编辑</Link>}
          {writable && (detail.status === "stopped" || detail.status === "error" || detail.status === "deploy_failed" || detail.status === "register_failed"
            ? <Btn onClick={() => act("publish", "上线中")}>上线</Btn>
            : <Btn onClick={() => act("republish", "重发布中")}>重发布</Btn>)}
          {writable && detail.status !== "stopped" && <Btn kind="danger" onClick={() => act("unpublish", "已下线")}>下线</Btn>}
          {writable && <Btn kind="danger" onClick={remove}>删除</Btn>}
        </>} />
      {(msg || loadErr) && <div className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">{msg || loadErr}</div>}

      <div className="mb-4 flex gap-0.5 overflow-x-auto border-b border-gray-200" data-testid="detail-tabs">
        {TABS.map((t) => (
          <Link key={t.id} href={`/console/agents/${sid}?tab=${t.id}`} data-testid={`tab-${t.id}`}
            className={`whitespace-nowrap border-b-2 px-3.5 py-2 text-[13px] ${tab === t.id ? "border-blue-600 font-medium text-blue-600" : "border-transparent text-gray-500 hover:text-gray-900"}`}>
            {t.label}
          </Link>
        ))}
      </div>

      {tab === "overview" && <OverviewTab detail={detail} model={model} />}
      {tab === "debug" && (
        <>
          <Note>调试流量直连业务运行时（SSE，不经控制面后端）；身份以平台用户注入（X-User-Id: u-{me?.user.id}），会话与记忆按用户隔离。</Note>
          {/* key 按 Agent 重挂载（issue #385）：同一 SPA 路由切换 Agent 时复用实例会
              把上一 Agent 的消息/会话列表残留进当前调试面板 */}
          <ChatPane key={detail.shortName} agentBase={`/agent/${detail.shortName}`} persistKey={`oaf-debug-sid-${detail.shortName}`}
            title="调试对话" subtitle={`直连 ${detail.shortName} · durable SSE`}
            userId={`u-${me?.user.id ?? 0}`} testId="debug-pane" />
        </>
      )}
      {tab === "threads" && <ThreadsTab shortName={detail.shortName || ""} uid={`u-${me?.user.id ?? 0}`} />}
      {tab === "skills" && <SkillsTab shortName={detail.shortName || ""} />}
      {tab === "versions" && <VersionsTab ws={ws} sid={sid} detail={detail} writable={writable} isPlatformAdmin={me?.user.role === "admin"} onReload={load} />}
      {tab === "credentials" && <CredentialsTab ws={ws} sid={sid} detail={detail} writable={writable} />}
      {tab === "memory" && <MemoryTab ws={ws} sid={sid} detail={detail} />}
    </div>
  );
}

function OverviewTab({ detail, model }: { detail: ServiceDetail; model: string }) {
  return (
    <div className="grid grid-cols-1 gap-3.5 lg:grid-cols-[1.6fr_1fr]">
      <div className="flex flex-col gap-3.5">
        <Card title="基本信息">
          <dl className="grid grid-cols-1 gap-2.5 text-[13px] md:grid-cols-2">
            <Kv k="状态" v={<Badge status={detail.status} />} />
            <Kv k="模型" v={model} />
            <Kv k="规格 / 副本" v={`${detail.spec || "平台默认"} · ${detail.replicas} 副本`} />
            <Kv k="运行镜像" v={<span className="break-all font-mono text-xs">{detail.image}</span>} />
            <Kv k="对外入口" v={detail.endpoint ? <span className="break-all font-mono text-xs">{detail.endpoint}</span> : "仅集群内"} />
            <Kv k="A2A 注册" v={detail.registeredName ? `已注册 · ${detail.registeredName}@${detail.registeredVersion}` : "未注册"} />
          </dl>
        </Card>
        <Card title="实时 Pod（5s 轮询）">
          <PodTable pods={detail.pods ?? []} />
        </Card>
      </div>
      <Card title="事件时间线">
        <ul className="pl-1.5">
          {detail.events.map((e) => (
            <li key={e.id} className="relative border-l border-gray-200 pb-3.5 pl-5">
              <span className={`absolute -left-[3.5px] top-1.5 size-1.5 rounded-full ${["running", "deploying", "created"].includes(e.toStatus) ? "bg-emerald-500" : e.toStatus === "stopped" ? "bg-gray-300" : "bg-red-500"}`} />
              <span className="text-[13px]">{e.reason || `${e.fromStatus} → ${e.toStatus}`}</span>
              <small className="block text-[11px] text-gray-400">{formatDateTime(e.createdAt)}</small>
            </li>
          ))}
          {detail.events.length === 0 && <p className="text-sm text-gray-400">暂无事件</p>}
        </ul>
      </Card>
    </div>
  );
}

function Kv({ k, v }: { k: string; v: React.ReactNode }) {
  return (
    <div>
      <dt className="text-[11.5px] text-gray-400">{k}</dt>
      <dd className="mt-0.5 break-all">{v}</dd>
    </div>
  );
}

function PodTable({ pods }: { pods: PodInfo[] }) {
  if (pods.length === 0) return <p className="text-sm text-gray-400">暂无 Pod（未部署或已下线）</p>;
  return (
    <div className="overflow-x-auto">
    <table className="w-full text-sm">
      <thead><tr className="border-b text-left text-xs text-gray-500"><th className="p-2">Pod</th><th className="p-2">状态</th><th className="p-2">重启</th><th className="p-2">就绪</th></tr></thead>
      <tbody>
        {pods.map((p) => (
          <tr key={p.name} className="border-b last:border-0">
            <td className="p-2 font-mono text-xs">{p.name}</td>
            <td className="p-2"><Badge status={p.phase === "Running" ? "running" : "error"}>{p.phase}</Badge></td>
            <td className="p-2">{p.restarts}</td>
            <td className="p-2">{p.ready ? "1/1" : "0/1"}</td>
          </tr>
        ))}
      </tbody>
    </table>
    </div>
  );
}

type ThreadRow = { session_id: string; title?: string; user_id?: string; model?: string; protocol?: string; message_count?: number; updated_at?: string };

function ThreadsTab({ shortName, uid }: { shortName: string; uid: string }) {
  const [rows, setRows] = useState<ThreadRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [replayTarget, setReplayTarget] = useState<{ sid: string; protocol: ThreadProtocol } | null>(null);
  const [loadErr, setLoadErr] = useState("");
  const [actionErr, setActionErr] = useState("");
  const load = useCallback(async () => {
    try {
      // 前端直取业务面（经统一入口/前端 proxy 注入 X-User-Id，按用户隔离）
      const resp = await fetch(`/agent/${shortName}/threads?userId=${encodeURIComponent(uid)}`);
      if (!resp.ok) {
        setLoadErr(`会话加载失败（HTTP ${resp.status}）`);
        setRows([]);
      } else {
        const list = await resp.json();
        setRows(Array.isArray(list) ? list : []);
        setLoadErr("");
      }
    } catch (e: any) { setLoadErr(`会话加载失败: ${e.message}`); }
    setLoading(false);
  }, [shortName, uid]);
  useEffect(() => { load(); }, [load]);

  const removeThread = async (sid: string) => {
    if (!confirm(`确认删除会话 ${sid}？（业务面真删）`)) return;
    setActionErr("");
    const resp = await fetch(`/agent/${shortName}/threads/${encodeURIComponent(sid)}`, { method: "DELETE" }).catch(() => null);
    if (!resp || !resp.ok) setActionErr(`删除失败（HTTP ${resp ? resp.status : "网络错误"}）`);
    await load();
  };

  if (replayTarget) {
    return (
      <>
        <Btn data-testid="threads-back" onClick={() => setReplayTarget(null)}>返回会话列表</Btn>
        <div className="mt-3">
          <ChatPane agentBase={`/agent/${shortName}`} persistKey={`oaf-debug-sid-${shortName}`}
            title="会话回放" subtitle={`回放 ${replayTarget.sid}`}
            initialSessionId={replayTarget.sid}
            initialProtocol={replayTarget.protocol}
            userId={uid} testId="replay-pane" key={replayTarget.sid} />
        </div>
      </>
    );
  }
  return (
    <>
      <div className="overflow-x-auto">
      <table className="w-full rounded-lg border border-gray-200 bg-white text-sm" data-testid="threads-table">
        <thead><tr className="border-b bg-gray-50 text-left text-xs text-gray-500">
          <th className="p-2.5">会话</th><th className="p-2.5">标题</th><th className="p-2.5">用户</th>
          <th className="p-2.5">模型</th><th className="p-2.5">消息数</th><th className="p-2.5">更新时间</th><th className="p-2.5 text-right">操作</th>
        </tr></thead>
        <tbody>
          {rows.map((t) => (
            <tr key={t.session_id} className="border-b last:border-0 hover:bg-gray-50">
              <td className="p-2.5 font-mono text-xs">
                <span className="inline-flex items-center gap-1.5">
                  <span>{t.session_id.slice(0, 24)}{t.session_id.length > 24 ? "…" : ""}</span>
                  {isAguiProtocol(t.protocol) && (
                    <span data-testid="threads-row-protocol-agui" className="rounded bg-indigo-50 px-1.5 py-0.5 font-sans text-[10px] font-medium text-indigo-700 ring-1 ring-inset ring-indigo-200">
                      AG-UI
                    </span>
                  )}
                </span>
              </td>
              <td className="p-2.5">{t.title || "—"}</td>
              <td className="p-2.5 font-mono text-xs">{t.user_id || uid}</td>
              <td className="p-2.5 text-xs">{t.model || "system"}</td>
              <td className="p-2.5">{t.message_count ?? "—"}</td>
              <td className="p-2.5 text-xs text-gray-500">{formatDateTime(t.updated_at)}</td>
              <td className="p-2.5 text-right">
                <span className="inline-flex gap-1">
                  <Btn sm data-testid={`thread-replay-${t.session_id}`} onClick={() => setReplayTarget({ sid: t.session_id, protocol: normalizeThreadProtocol(t.protocol) })}>回放</Btn>
                  <Btn sm kind="danger" onClick={() => removeThread(t.session_id)}>删除</Btn>
                </span>
              </td>
            </tr>
          ))}
          {loadErr ? <tr><td colSpan={7} className="p-6 text-center text-sm text-red-600">{loadErr}</td></tr>
            : rows.length === 0 && !loading && <tr><td colSpan={7} className="p-6 text-center text-sm text-gray-400">当前用户暂无会话（去「调试」发一句话即可建立）</td></tr>}
        </tbody>
      </table>
      </div>
      {actionErr && <div className="mt-2 text-xs text-red-600">{actionErr}</div>}
      <div className="mt-2.5 text-xs text-gray-400">会话数据存于服务 checkpoint 库与 Redis Streams，跨副本可续传；此处为按用户过滤视图。</div>
    </>
  );
}

function SkillPager({
  testIdPrefix, total, page, totalPages, pageSize, onPageChange, onPageSizeChange,
}: {
  testIdPrefix: string; total: number; page: number; totalPages: number; pageSize: number;
  onPageChange: (page: number) => void; onPageSizeChange: (pageSize: number) => void;
}) {
  if (total <= 0) return null;
  return (
    <div className="mt-3 flex flex-wrap items-center justify-between gap-2 text-xs text-gray-600" data-testid={`${testIdPrefix}-pagination`}>
      <div>共 {total} 条，第 {page} / {totalPages} 页</div>
      <div className="flex items-center gap-2">
        <select
          value={pageSize}
          onChange={(e) => onPageSizeChange(Number(e.target.value))}
          data-testid={`${testIdPrefix}-page-size`}
          className="rounded border border-gray-300 px-1.5 py-1 text-xs"
        >
          {SKILLS_PAGE_SIZE_OPTIONS.map((n) => (
            <option key={n} value={n}>{n} 条/页</option>
          ))}
        </select>
        <button
          disabled={page <= 1}
          onClick={() => onPageChange(page - 1)}
          data-testid={`${testIdPrefix}-prev-page`}
          className="rounded border border-gray-300 px-2 py-1 disabled:opacity-40 hover:bg-gray-100"
        >
          上一页
        </button>
        <button
          disabled={page >= totalPages}
          onClick={() => onPageChange(page + 1)}
          data-testid={`${testIdPrefix}-next-page`}
          className="rounded border border-gray-300 px-2 py-1 disabled:opacity-40 hover:bg-gray-100"
        >
          下一页
        </button>
      </div>
    </div>
  );
}

function SkillsTab({ shortName }: { shortName: string }) {
  const [l4, setL4] = useState<{ name: string; description?: string }[]>([]);
  const [l4Err, setL4Err] = useState("");
  const [l4Page, setL4Page] = useState(1);
  const [l4PageSize, setL4PageSize] = useState(DEFAULT_SKILLS_PAGE_SIZE);
  const [l4Keyword, setL4Keyword] = useState("");
  const [pkgSkills, setPkgSkills] = useState<RuntimeSkill[]>([]);
  const [pkgLoading, setPkgLoading] = useState(true);
  const [pkgErr, setPkgErr] = useState("");
  const [pkgPage, setPkgPage] = useState(1);
  const [pkgPageSize, setPkgPageSize] = useState(DEFAULT_SKILLS_PAGE_SIZE);
  const [pkgKeyword, setPkgKeyword] = useState("");
  const l4Filtered = filterSkillsByName(l4, l4Keyword);
  const pkgFiltered = filterSkillsByName(pkgSkills, pkgKeyword);
  const l4Paged = paginateSkills(l4Filtered, l4Page, l4PageSize);
  const pkgPaged = paginateSkills(pkgFiltered, pkgPage, pkgPageSize);
  useEffect(() => {
    setL4Page((prev) => clampSkillsPage(prev, l4Filtered.length, l4PageSize));
  }, [l4Filtered.length, l4PageSize]);
  useEffect(() => {
    setPkgPage((prev) => clampSkillsPage(prev, pkgFiltered.length, pkgPageSize));
  }, [pkgFiltered.length, pkgPageSize]);
  useEffect(() => {
    setL4Page(1);
    setPkgPage(1);
    setL4Keyword("");
    setPkgKeyword("");
  }, [shortName]);
  useEffect(() => {
    fetch(`/agent/${shortName}/skills/users`)
      .then(async (r) => {
        if (!r.ok) { setL4Err(`用户技能加载失败（HTTP ${r.status}）`); return []; }
        setL4Err("");
        const d = await r.json();
        return Array.isArray(d) ? d : d?.skills ?? [];
      })
      .then((d) => setL4(d))
      .catch(() => setL4Err("用户技能加载失败（网络错误）"));
  }, [shortName]);
  useEffect(() => {
    let cancelled = false;
    setPkgLoading(true);
    setPkgErr("");
    setPkgSkills([]);
    fetch(`/agent/${shortName}/skills`)
      .then(async (r) => {
        if (cancelled) return;
        if (!r.ok) { setPkgErr(`运行时技能加载失败（HTTP ${r.status}）`); setPkgSkills([]); setPkgLoading(false); return; }
        const d = await r.json();
        if (cancelled) return;
        setPkgSkills(normalizeRuntimeSkills(d));
        setPkgErr("");
        setPkgLoading(false);
      })
      .catch(() => {
        if (cancelled) return;
        setPkgErr("运行时技能加载失败（网络错误）");
        setPkgSkills([]);
        setPkgLoading(false);
      });
    return () => { cancelled = true; };
  }, [shortName]);
  const removeL4 = async (name: string) => {
    if (!confirm(`确认删除用户技能 ${name}？`)) return;
    await fetch(`/agent/${shortName}/skills/users/${encodeURIComponent(name)}`, { method: "DELETE" }).catch(() => {});
    setL4((cur) => cur.filter((s) => s.name !== name));
  };
  return (
    <div className="grid grid-cols-1 gap-3.5 lg:grid-cols-2">
      <Card title="包级技能（L2/L3 · 随包只读）">
        <div className="mb-2 flex flex-wrap items-center gap-2">
          <input
            value={pkgKeyword}
            onChange={(e) => { setPkgKeyword(e.target.value); setPkgPage(1); }}
            placeholder="按技能名检索"
            data-testid="pkg-skills-search"
            className="w-[220px] rounded-md border border-gray-300 px-2.5 py-1.5 text-[13px]"
          />
          {pkgKeyword.trim() !== "" && (
            <span className="text-xs text-gray-400" data-testid="pkg-skills-match-count">
              匹配 {pkgFiltered.length} 条
            </span>
          )}
        </div>
        <div className="overflow-x-auto">
        <table className="w-full text-sm">
          <thead><tr className="border-b text-left text-xs text-gray-500"><th className="p-2">技能</th><th className="p-2">来源</th><th className="p-2">状态</th></tr></thead>
          <tbody>
            {pkgPaged.items.map((s, i) => (
              <tr key={`${s.name}-${i}`} className="border-b last:border-0">
                <td className="p-2 font-medium">{s.name}</td>
                <td className="p-2 font-mono text-xs text-gray-500">{s.source}</td>
                <td className="p-2">{s.enabled ? <Badge status="running">启用</Badge> : <Badge status="disabled">停用</Badge>}</td>
              </tr>
            ))}
            {pkgErr ? <tr><td colSpan={3} className="p-4 text-xs text-red-600">{pkgErr}</td></tr>
              : pkgLoading ? <tr><td colSpan={3} className="p-4 text-xs text-gray-400">加载中…</td></tr>
              : pkgSkills.length === 0 ? <tr><td colSpan={3} className="p-4 text-xs text-gray-400">当前无可用技能</td></tr>
              : pkgFiltered.length === 0 && <tr><td colSpan={3} className="p-4 text-xs text-gray-400" data-testid="pkg-skills-no-match">未找到匹配「{pkgKeyword.trim()}」的技能</td></tr>}
          </tbody>
        </table>
        </div>
        <SkillPager
          testIdPrefix="pkg-skills"
          total={pkgPaged.total}
          page={pkgPaged.page}
          totalPages={pkgPaged.totalPages}
          pageSize={pkgPageSize}
          onPageChange={setPkgPage}
          onPageSizeChange={(size) => { setPkgPageSize(size); setPkgPage(1); }}
        />
        <div className="mt-2.5 text-xs text-gray-400">来源：运行时 GET /skills（/config/skills 目录实时扫描）；沙箱模式下于下次会话沙箱启动时生效</div>
      </Card>
      <Card title="用户级技能（L4 · 当前登录用户的技能集）">
        <div className="mb-2 flex flex-wrap items-center gap-2">
          <input
            value={l4Keyword}
            onChange={(e) => { setL4Keyword(e.target.value); setL4Page(1); }}
            placeholder="按技能名检索"
            data-testid="l4-skills-search"
            className="w-[220px] rounded-md border border-gray-300 px-2.5 py-1.5 text-[13px]"
          />
          {l4Keyword.trim() !== "" && (
            <span className="text-xs text-gray-400" data-testid="l4-skills-match-count">
              匹配 {l4Filtered.length} 条
            </span>
          )}
        </div>
        <div className="overflow-x-auto">
        <table className="w-full text-sm">
          <thead><tr className="border-b text-left text-xs text-gray-500"><th className="p-2">技能</th><th className="p-2">描述</th><th className="p-2 text-right">操作</th></tr></thead>
          <tbody>
            {l4Paged.items.map((s) => (
              <tr key={s.name} className="border-b last:border-0">
                <td className="p-2 font-medium">{s.name}</td>
                <td className="p-2 max-w-[220px] truncate text-xs text-gray-500">{s.description || "—"}</td>
                <td className="p-2 text-right"><Btn sm kind="danger" onClick={() => removeL4(s.name)}>删除</Btn></td>
              </tr>
            ))}
            {l4Err ? <tr><td colSpan={3} className="p-4 text-xs text-red-600">{l4Err}</td></tr>
              : l4.length === 0 ? <tr><td colSpan={3} className="p-4 text-xs text-gray-400">暂无用户级技能（上传入口见「资产管理 → Skill 管理」，L4 按用户隔离）</td></tr>
              : l4Filtered.length === 0 && <tr><td colSpan={3} className="p-4 text-xs text-gray-400" data-testid="l4-skills-no-match">未找到匹配「{l4Keyword.trim()}」的技能</td></tr>}
          </tbody>
        </table>
        </div>
        <SkillPager
          testIdPrefix="l4-skills"
          total={l4Paged.total}
          page={l4Paged.page}
          totalPages={l4Paged.totalPages}
          pageSize={l4PageSize}
          onPageChange={setL4Page}
          onPageSizeChange={(size) => { setL4PageSize(size); setL4Page(1); }}
        />
      </Card>
    </div>
  );
}

function VersionsTab({ ws, sid, detail, writable, isPlatformAdmin, onReload }: {
  ws: number; sid: number; detail: ServiceDetail; writable: boolean; isPlatformAdmin: boolean; onReload: () => void;
}) {
  const [versions, setVersions] = useState<(PackageRec & { current: boolean })[]>([]);
  const [msg, setMsg] = useState("");
  const [upgradingId, setUpgradingId] = useState<number | null>(null);
  const load = useCallback(async () => {
    try {
      const vs = await api.console.agentVersions(ws, sid);
      setVersions(vs);
      return vs;
    } catch (e: any) {
      setMsg(e.message);
      return null;
    }
  }, [ws, sid]);
  useEffect(() => { load(); }, [load]);

  const upgrade = async (pkgId: number) => {
    if (upgradingId !== null) return;
    if (!confirm(`升级到包版本 #${pkgId}（= republish 到该版本，Endpoint 不变）？`)) return;
    setUpgradingId(pkgId);
    try {
      await api.console.upgradeVersion(ws, sid, pkgId);
      setMsg("已发起升级（republish）");
      await load();
      onReload();
    } catch (e: any) {
      setMsg(`升级失败: ${e.message}`);
    } finally {
      setUpgradingId(null);
    }
  };

  return (
    <>
      {writable && (
        <div className="mb-3 flex items-center justify-end">
          <PackageUploadButton
            uploadFn={(file) => api.console.uploadPackage(ws, file)}
            label="上传新版本"
            testId="versions-upload-pkg-btn"
            className="rounded border border-blue-600 px-3 py-1.5 text-xs text-blue-600 hover:bg-blue-50 disabled:opacity-50"
            onUploaded={async (rec, warning) => {
              const latest = (await load()) ?? versions;
              const currentSlug = latest.find((v) => v.current)?.slug || latest[0]?.slug;
              const matched = latest.some((v) => v.id === rec.id) || (!!currentSlug && rec.slug === currentSlug);
              const warnSuffix = warning ? `（校验警告：${warning}）` : "";
              if (!matched) {
                setMsg(`已上传 ${rec.slug}@${rec.version} 到空间包库${warnSuffix}，但 slug 与当前 Agent（${currentSlug || "未知"}）不一致，不会出现在本页版本表中`);
                return;
              }
              setMsg(
                isPlatformAdmin
                  ? `已上传 ${rec.slug}@${rec.version}${warnSuffix}；可先在包编辑器修改，确认后点「升级到此版本」生效`
                  : `已上传 ${rec.slug}@${rec.version}${warnSuffix}；确认后点「升级到此版本」生效`
              );
            }}
            onError={(e) => setMsg(`上传失败: ${e.message}`)}
          />
        </div>
      )}
      {msg && <div className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">{msg}</div>}
      <div className="overflow-x-auto">
      <table className="w-full rounded-lg border border-gray-200 bg-white text-sm" data-testid="versions-table">
        <thead><tr className="border-b bg-gray-50 text-left text-xs text-gray-500">
          <th className="p-2.5">包版本</th><th className="p-2.5">包 ID</th><th className="p-2.5">派生自</th>
          <th className="p-2.5">发布状态</th><th className="p-2.5 text-right">操作</th>
        </tr></thead>
        <tbody>
          {versions.map((v) => (
            <tr key={v.id} className="border-b last:border-0 hover:bg-gray-50">
              <td className="p-2.5">
                <b>v{v.version}</b>
                {v.current && <Tag>当前</Tag>}
              </td>
              <td className="p-2.5 font-mono text-xs">#{v.id}</td>
              <td className="p-2.5 text-xs">{v.sourcePackageId ? `#${v.sourcePackageId}` : "—（初始）"}</td>
              <td className="p-2.5">{v.current ? <Badge status={detail.status} /> : <span className="text-xs text-gray-400">—</span>}</td>
              <td className="p-2.5 text-right">
                <span className="inline-flex gap-1">
                  {writable && v.current && (
                    <Link href={`/console/agents/${sid}/edit`}
                      className="rounded border border-blue-600 bg-blue-600 px-2 py-1 text-xs text-white hover:bg-blue-700">编辑</Link>
                  )}
                  {writable && !v.current && (
                    <Btn sm disabled={upgradingId !== null} onClick={() => upgrade(v.id)}>
                      {upgradingId === v.id ? "升级中…" : "升级到此版本"}
                    </Btn>
                  )}
                  {writable && isPlatformAdmin && (
                    <Link href={`/admin/packages/${v.id}`} className="rounded border border-gray-300 px-2 py-1 text-xs text-gray-600 hover:border-blue-200">包编辑器</Link>
                  )}
                </span>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      </div>
      <div className="mt-2.5 text-xs text-gray-400">
        编辑 = 表单级 copy-on-write 派生新版本 + republish（提示词/Skill/SubAgent/MCP 热生效；镜像/规格/副本滚动重启）；包编辑器为文件级高级入口，两者共用版本链。
      </div>
    </>
  );
}

function CredentialsTab({ ws, sid, detail, writable }: { ws: number; sid: number; detail: ServiceDetail; writable: boolean }) {
  const [keys, setKeys] = useState<ApiKeyView[]>([]);
  const [creating, setCreating] = useState(false);
  const [name, setName] = useState("");
  const [days, setDays] = useState(90);
  const [plaintext, setPlaintext] = useState("");
  const [msg, setMsg] = useState("");

  const load = useCallback(async () => {
    try { setKeys(await api.console.apiKeys.list(ws, sid)); } catch (e: any) { setMsg(e.message); }
  }, [ws, sid]);
  useEffect(() => { load(); }, [load]);

  const issue = async () => {
    try {
      const out = await api.console.apiKeys.create(ws, { name, agentId: sid, expiresInDays: days });
      setPlaintext(out.plaintext);
      setCreating(false);
      setName("");
      await load();
    } catch (e: any) { setMsg(e.message); }
  };
  const revoke = async (id: number) => {
    if (!confirm("确认吊销该 Key？（即时生效——吊销后不可恢复）")) return;
    try { await api.console.apiKeys.revoke(ws, id); await load(); } catch (e: any) { setMsg(e.message); }
  };

  return (
    <>
      <Note tone="warn">一期凭证仅用于身份标识与控制台内调用记账；对外数据面网关鉴权（auth_request + API Key 校验）在二期生效（设计 §5.4）。</Note>
      {msg && <div className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">{msg}</div>}
      {writable && <div className="mb-3"><Btn kind="pri" onClick={() => setCreating(true)}>+ 签发 API Key（作用域：本 Agent）</Btn></div>}
      <div className="overflow-x-auto">
      <table className="w-full rounded-lg border border-gray-200 bg-white text-sm" data-testid="cred-table">
        <thead><tr className="border-b bg-gray-50 text-left text-xs text-gray-500">
          <th className="p-2.5">名称</th><th className="p-2.5">Key</th><th className="p-2.5">状态</th>
          <th className="p-2.5">过期时间</th><th className="p-2.5 text-right">操作</th>
        </tr></thead>
        <tbody>
          {keys.map((k) => (
            <tr key={k.id} className="border-b last:border-0 hover:bg-gray-50">
              <td className="p-2.5 font-medium">{k.name}</td>
              <td className="p-2.5 font-mono text-xs">{k.keyPrefix}****（仅创建时可见明文）</td>
              <td className="p-2.5"><Badge status={k.status === "active" ? "running" : "stopped"}>{k.status === "active" ? "启用" : k.status === "revoked" ? "已吊销" : "已过期"}</Badge></td>
              <td className="p-2.5 text-xs">{k.expiresAt ? formatDate(k.expiresAt) : "永不过期"}</td>
              <td className="p-2.5 text-right">{k.status === "active" && <Btn sm kind="danger" onClick={() => revoke(k.id)}>吊销</Btn>}</td>
            </tr>
          ))}
          {keys.length === 0 && <tr><td colSpan={5} className="p-6 text-center text-sm text-gray-400">本 Agent 暂无调用凭证</td></tr>}
        </tbody>
      </table>
      </div>
      <div className="mt-4 rounded-lg border border-indigo-200/80 bg-indigo-50/40 p-3.5" data-testid="agui-integration-guide">
        <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <span className="text-xs font-semibold text-gray-900">标准 AG-UI 协议（默认开启，推荐）</span>
            <span className="rounded bg-indigo-100 px-1.5 py-0.5 text-[10px] font-medium text-indigo-700">AG-UI</span>
          </div>
          <CopyBtn sm text={buildAguiClientSnippet(detail.endpoint, detail.shortName, keys[0]?.keyPrefix)} />
        </div>
        <div className="mb-2 flex flex-wrap items-center gap-2 text-xs text-gray-600">
          <span>运行端点：</span>
          <code className="rounded bg-white px-2 py-0.5 font-mono text-[11.5px] text-indigo-700 ring-1 ring-indigo-200/70">
            {buildAguiRunsEndpoint(detail.endpoint, detail.shortName)}
          </code>
          <CopyBtn sm text={buildAguiRunsEndpoint(detail.endpoint, detail.shortName)} />
        </div>
        <div className="mb-1.5 text-xs text-gray-500">使用 <code className="font-mono">@oaf/agui-client</code>（兼容 CopilotKit v2 / 标准 AG-UI 客户端）最小接入示例：</div>
        <pre className="overflow-x-auto rounded-lg bg-[#0d1526] p-3 font-mono text-[11.5px] leading-6 text-[#c9d6f2]">
{buildAguiClientSnippet(detail.endpoint, detail.shortName, keys[0]?.keyPrefix)}
        </pre>
      </div>
      <div className="mt-3.5">
        <div className="mb-1.5 text-xs text-gray-400">调用示例（A2A JSON-RPC · 二期网关生效后需携带 Bearer）</div>
        <pre className="overflow-x-auto rounded-lg bg-[#0d1526] p-3 font-mono text-[11.5px] leading-6 text-[#c9d6f2]">
{`curl -N -X POST ${detail.endpoint || "http://{INGRESS_HOST}/agent/" + detail.shortName + "/"} \\
  -H "Authorization: Bearer ${keys[0]?.keyPrefix ?? "ak-..."}..." -H "Content-Type: application/json" \\
  -d '{"jsonrpc":"2.0","method":"message/send","params":{"message":{"role":"user","parts":[{"kind":"text","text":"查下工单8821"}]}},"id":1}'`}
        </pre>
      </div>

      {creating && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30 p-4">
          <Card title="签发 API Key（作用域：本 Agent）" className="w-[380px]">
            <label className="mb-1 block text-xs font-medium">名称 *</label>
            <input value={name} onChange={(e) => setName(e.target.value)} className="mb-3 w-full rounded-md border border-gray-300 px-2.5 py-1.5 text-sm" />
            <label className="mb-1 block text-xs font-medium">有效期（天，0 = 永不过期）</label>
            <input type="number" min={0} value={days} onChange={(e) => setDays(Number(e.target.value))}
              className="mb-4 w-full rounded-md border border-gray-300 px-2.5 py-1.5 text-sm" />
            <div className="flex justify-end gap-2">
              <Btn onClick={() => setCreating(false)}>取消</Btn>
              <Btn kind="pri" disabled={!name.trim()} onClick={issue}>签发</Btn>
            </div>
          </Card>
        </div>
      )}
      {plaintext && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4">
          <Card title="凭证已签发 · 明文仅此一次展示" className="w-[460px]">
            <div className="mb-2 break-all rounded-md bg-gray-900 p-3 font-mono text-xs text-emerald-300">{plaintext}</div>
            <Note tone="warn">关闭后不再可见，请立即复制保存。</Note>
            <div className="flex justify-end gap-2">
              <CopyBtn text={plaintext} />
              <Btn kind="pri" onClick={() => setPlaintext("")}>我已保存，关闭</Btn>
            </div>
          </Card>
        </div>
      )}
    </>
  );
}

// OpenViking 记忆供给 Tab（openviking-memory-integration-design §11.1）：供给状态只读
// 展示 + 当前登录人自助签发个人访问凭证（userId 固定 u-{uid}，与数据面身份同源）。
// provider 切换属平台管理键，走运维侧服务详情的 env 编辑，此处不提供。
function MemoryTab({ ws, sid, detail }: { ws: number; sid: number; detail: ServiceDetail }) {
  const { me } = useMe();
  const env = useMemo(() => {
    try { return JSON.parse(detail.envJson || "{}") as Record<string, string>; } catch { return {}; }
  }, [detail.envJson]);
  const provider = env.AGENT_MEMORY_PROVIDER || "local";
  const enabled = provider === "openviking";
  const [issuing, setIssuing] = useState(false);
  const [issued, setIssued] = useState<{ userKey: string; openVikingUrl: string } | null>(null);
  const [msg, setMsg] = useState("");

  const issue = async () => {
    try {
      const out = await api.console.issueMemoryKey(ws, sid);
      setIssued({ userKey: out.userKey, openVikingUrl: out.openVikingUrl });
      setIssuing(false);
    } catch (e: any) { setMsg(e.message); setIssuing(false); }
  };

  if (!enabled) {
    return (
      <>
        <Note tone="info">当前记忆供给为「本地文件记忆」（AGENT_MEMORY_PROVIDER={provider || "local"}）。
        切换为 OpenViking 托管需管理员在运维侧修改服务环境变量后滚动重启；切换前产生的记忆不迁移。</Note>
        {msg && <div className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">{msg}</div>}
      </>
    );
  }

  const flags: [string, string][] = [
    ["记忆供给", "OpenViking 托管"],
    ["会话归档+自动提取", env.OVK_SESSION_COMMIT === "true" ? "开启" : "逐轮提取"],
    ["包内知识导入（发布期）", env.OVK_KNOWLEDGE_IMPORT === "true" ? "已导入" : "未导入"],
    ["服务级共享检索（MCP）", env.OVK_MCP_SHARED_CONTEXT === "true" ? "已注入" : "未注入"],
  ];
  return (
    <>
      {msg && <div className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700">{msg}</div>}
      <div className="mb-4 overflow-hidden rounded-lg border border-gray-200 bg-white" data-testid="memory-status">
        <table className="w-full text-sm"><tbody>
          {flags.map(([k, v]) => (
            <tr key={k} className="border-b last:border-0">
              <td className="w-64 p-2.5 text-xs text-gray-500">{k}</td>
              <td className="p-2.5 font-medium">{v}</td>
            </tr>
          ))}
        </tbody></table>
      </div>
      <Card title="我的记忆访问凭证" className="mb-4">
        <Note tone="info">签发个人 OpenViking 访问 Key（身份 = 你在对话中的身份 u-{me?.user.id ?? 0}），用于登录
        OpenViking Studio 或外部 MCP 客户端查看/管理自己的长期记忆。Key 明文仅签发时展示一次；
        同一身份重复签发得到相同 Key，管理员轮换后旧 Key 即失效。</Note>
        <Btn kind="pri" data-testid="memory-issue-btn" disabled={issuing}
          onClick={() => { setIssuing(true); issue(); }}>
          {issuing ? "签发中…" : "签发我的记忆访问 Key"}
        </Btn>
      </Card>
      <Card title="OpenViking Studio 使用指引">
        <ol className="list-decimal space-y-1 pl-5 text-xs leading-6 text-gray-600">
          <li>打开 OpenViking Studio（地址：<code className="rounded bg-gray-100 px-1 font-mono">{env.OPENVIKING_URL || "（由管理员提供）"}</code>）</li>
          <li>选择自托管服务地址并粘贴签发的 Key 登录</li>
          <li>浏览 <code className="rounded bg-gray-100 px-1 font-mono">viking://~/memories</code> 查看与管理自己的长期记忆</li>
        </ol>
      </Card>
      {issued && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4" data-testid="memory-key-dialog">
          <Card title="记忆访问 Key 已签发 · 明文仅此一次展示" className="w-[520px]">
            <div className="mb-2 break-all rounded-md bg-gray-900 p-3 font-mono text-xs text-emerald-300">{issued.userKey}</div>
            <Note tone="warn">关闭后不再可见，请立即复制保存。</Note>
            <div className="flex justify-end gap-2">
              <CopyBtn text={issued.userKey} />
              <Btn kind="pri" onClick={() => setIssued(null)}>我已保存，关闭</Btn>
            </div>
          </Card>
        </div>
      )}
    </>
  );
}
