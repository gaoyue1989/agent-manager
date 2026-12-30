"use client";
import { useCallback, useEffect, useRef, useState } from "react";
import {
  api,
  type ServiceRec,
  type SkillSyncConfigView,
  type SkillSyncCursorRow,
  type SkillSyncTargetsView,
} from "@/lib/api";
import {
  SKILL_SYNC_SOURCE_LIMIT,
  allSourceTargets,
  blankSource,
  buildConfigPayload,
  buildVerifyPayload,
  dedupeTargets,
  filterSyncCursorsBySkillName,
  filterTargetServices,
  isS3SkillStorageEnv,
  nonS3SelectedTargets,
  missingTargetServices,
  migrateTargetSearchKey,
  normalizeBaseUrl,
  passwordPlaceholder,
  planSingleSourceSave,
  savedFormSourcesFromView,
  savedSourceFor,
  savedSourcesFromView,
  sourceDisplayName,
  sourceKey,
  sourceReferenceLabel,
  sourcesFromView,
  targetListGrew,
  targetOwnerSource,
  toggleTargetService,
  validateSingleSourceSave,
  verifyPrecheckError,
  verifyStateText,
  verifyStateTone,
  type SourceVerifyState,
  type SyncConfigForm,
  type SyncSourceForm,
} from "@/lib/skill-sync";
import { DEFAULT_SKILLS_PAGE_SIZE, SKILLS_PAGE_SIZE_OPTIONS, paginateSkills } from "@/lib/agent-skills";
import { formatDateTime } from "@/lib/time";
import { Btn, PageHead } from "@/components/ui";

const EMPTY_FORM: SyncConfigForm = {
  sources: [],
};

const TONE_CLASS: Record<string, string> = {
  ok: "text-emerald-600",
  error: "text-red-600",
  pending: "text-gray-500",
};

function SyncCursorPager({
  total, page, totalPages, pageSize, onPageChange, onPageSizeChange,
}: {
  total: number; page: number; totalPages: number; pageSize: number;
  onPageChange: (page: number) => void; onPageSizeChange: (pageSize: number) => void;
}) {
  if (total <= 0) return null;
  return (
    <div className="mt-3 flex flex-wrap items-center justify-between gap-2 text-xs text-gray-600" data-testid="sync-cursors-pagination">
      <div>共 {total} 条，第 {page} / {totalPages} 页</div>
      <div className="flex items-center gap-2">
        <select
          value={pageSize}
          onChange={(e) => onPageSizeChange(Number(e.target.value))}
          data-testid="sync-cursors-page-size"
          className="rounded border border-gray-300 px-1.5 py-1 text-xs"
        >
          {SKILLS_PAGE_SIZE_OPTIONS.map((n) => (
            <option key={n} value={n}>{n} 条/页</option>
          ))}
        </select>
        <button
          disabled={page <= 1}
          onClick={() => onPageChange(page - 1)}
          data-testid="sync-cursors-prev-page"
          className="rounded border border-gray-300 px-2 py-1 disabled:opacity-40 hover:bg-gray-100"
        >
          上一页
        </button>
        <button
          disabled={page >= totalPages}
          onClick={() => onPageChange(page + 1)}
          data-testid="sync-cursors-next-page"
          className="rounded border border-gray-300 px-2 py-1 disabled:opacity-40 hover:bg-gray-100"
        >
          下一页
        </button>
      </div>
    </div>
  );
}

export default function SkillSyncPage() {
  const [config, setConfig] = useState<SkillSyncConfigView | null>(null);
  const [form, setForm] = useState<SyncConfigForm>(EMPTY_FORM);
  const [configMsg, setConfigMsg] = useState("");
  const [configConflict, setConfigConflict] = useState(false);
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const [verify, setVerify] = useState<Record<string, SourceVerifyState>>({});
  const verifyEpochRef = useRef<Record<string, number>>({});

  const [services, setServices] = useState<ServiceRec[]>([]);
  const [servicesMsg, setServicesMsg] = useState("");
  const [targetSearches, setTargetSearches] = useState<Record<string, string>>({});

  const [targets, setTargets] = useState<SkillSyncTargetsView | null>(null);
  const [cursors, setCursors] = useState<SkillSyncCursorRow[]>([]);
  const [cursorKeyword, setCursorKeyword] = useState("");
  const [cursorPage, setCursorPage] = useState(1);
  const [cursorPageSize, setCursorPageSize] = useState(DEFAULT_SKILLS_PAGE_SIZE);
  const filteredCursors = filterSyncCursorsBySkillName(cursors, cursorKeyword);
  const pagedCursors = paginateSkills(filteredCursors, cursorPage, cursorPageSize);

  const bumpEpoch = (key: string) => {
    const current = verifyEpochRef.current[key] ?? 0;
    verifyEpochRef.current = { ...verifyEpochRef.current, [key]: current + 1 };
  };

  const loadConfig = useCallback(async () => {
    try {
      const view = await api.admin.skillSync.getConfig();
      setConfig(view);
      setForm({
        sources: sourcesFromView(view),
      });
      setVerify({});
      verifyEpochRef.current = {};
      setConfigConflict(false);
    } catch (e: unknown) {
      setConfigMsg(`加载配置失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }, []);

  const loadServices = useCallback(async () => {
    try {
      setServices(await api.listServices());
      setServicesMsg("");
    } catch (e: unknown) {
      setServices([]);
      setServicesMsg(`加载服务失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }, []);

  const loadTargets = useCallback(async () => {
    try {
      setTargets(await api.admin.skillSync.targets(true));
    } catch {
      setTargets(null);
    }
  }, []);

  const loadCursors = useCallback(async () => {
    try {
      const res = await api.admin.skillSync.cursors();
      setCursors(res.rows ?? []);
    } catch {
      setCursors([]);
    }
  }, []);

  useEffect(() => {
    Promise.all([loadConfig(), loadServices(), loadTargets(), loadCursors()]).catch(() => {});
  }, [loadConfig, loadServices, loadTargets, loadCursors]);

  useEffect(() => {
    setCursorPage((prev) => Math.min(Math.max(1, prev), pagedCursors.totalPages));
  }, [pagedCursors.totalPages]);

  const savedSnapshots = savedSourcesFromView(config);

  const updateSourceField = (index: number, patch: Partial<SyncSourceForm>) => {
    const current = form.sources[index];
    if (!current) return;
    const key = sourceKey(current, index);
    bumpEpoch(key);
    setForm((prev) => ({
      ...prev,
      sources: prev.sources.map((item, i) => (i === index ? { ...item, ...patch } : item)),
    }));
    setVerify((prev) => {
      const state = prev[key];
      if (!state) return prev;
      if (state.phase === "idle" && !state.notice && !state.result) return prev;
      return { ...prev, [key]: { phase: "idle", dirty: true } };
    });
  };

  const updateSourceName = (index: number, value: string) => {
    setForm((prev) => ({
      ...prev,
      sources: prev.sources.map((item, i) => (i === index ? { ...item, name: value } : item)),
    }));
  };

  const toggleSourceTarget = (index: number, serviceName: string) => {
    const current = form.sources[index];
    if (!current) return;
    const owner = targetOwnerSource(form.sources, serviceName, index);
    if (owner >= 0) return;
    const targetName = serviceName.trim();
    if (dedupeTargets(current.targetServices ?? []).includes(targetName)) {
      if (!confirm(`确认从${sourceReferenceLabel(current, index)}移除目标服务「${targetName}」？保存后该源不再向该服务同步，已下发的技能不会被回收。`)) return;
    }
    setForm((prev) => ({
      ...prev,
      sources: prev.sources.map((item, i) =>
        i === index ? { ...item, targetServices: toggleTargetService(item.targetServices ?? [], serviceName) } : item,
      ),
    }));
  };

  const addSource = () => {
    if (form.sources.length >= SKILL_SYNC_SOURCE_LIMIT) return;
    setForm((prev) => ({ ...prev, sources: [...prev.sources, blankSource()] }));
  };

  const removeLocalSource = (index: number) => {
    const current = form.sources[index];
    if (!current) return;
    const key = sourceKey(current, index);
    bumpEpoch(key);
    setForm((prev) => ({ ...prev, sources: prev.sources.filter((_, i) => i !== index) }));
    setTargetSearches((prev) => {
      const next: Record<string, string> = { ...prev };
      delete next[key];
      return next;
    });
    setVerify((prev) => {
      const next: Record<string, SourceVerifyState> = { ...prev };
      delete next[key];
      return next;
    });
  };

  const showSaveError = (e: unknown) => {
    const message = e instanceof Error ? e.message : String(e);
    if (/conflict/i.test(message)) {
      setConfigConflict(true);
      setConfigMsg("配置已被其他人修改，点击刷新后重试");
    } else {
      setConfigMsg(`保存失败: ${message}`);
    }
  };

  const removeSource = async (index: number) => {
    if (form.sources.length <= 1) return;
    const current = form.sources[index];
    if (!current) return;
    if (!confirm(`删除${sourceReferenceLabel(current, index)}后，该源绑定的目标服务将被释放，已同步的技能不会被回收；重新添加同一地址与 namespace 将视为新源并重新推送。确认删除？`)) return;
    if (!current.id) {
      removeLocalSource(index);
      return;
    }
    if (!config) return;
    const persisted = savedFormSourcesFromView(config);
    if (persisted.length <= 1) {
      setConfigMsg("至少保留一个已保存的同步源，请先保存其他新同步源后再删除");
      setConfigConflict(false);
      return;
    }
    const key = sourceKey(current, index);
    setBusyKey(key);
    setConfigMsg("");
    setConfigConflict(false);
    try {
      const remaining = persisted.filter((item) => item.id !== current.id);
      const view = await api.admin.skillSync.saveConfig(
        buildConfigPayload({ sources: remaining }, config),
      );
      setConfig(view && Array.isArray(view.sources) ? view : await api.admin.skillSync.getConfig());
      removeLocalSource(index);
      setConfigMsg(`已删除${sourceReferenceLabel(current, index)}，同步器将在下一轮自动同步（约 1 分钟内生效）`);
      await Promise.all([loadTargets(), loadCursors()]);
    } catch (e: unknown) {
      showSaveError(e);
    } finally {
      setBusyKey(null);
    }
  };

  const runVerify = async (index: number) => {
    const source = form.sources[index];
    if (!source) return;
    const key = sourceKey(source, index);
    const precheck = verifyPrecheckError(source, savedSourceFor(source, savedSnapshots));
    if (precheck) {
      setVerify((prev) => ({ ...prev, [key]: { phase: "done", notice: precheck } }));
      return;
    }
    const epoch = verifyEpochRef.current[key] ?? 0;
    setVerify((prev) => ({ ...prev, [key]: { phase: "verifying" } }));
    try {
      const result = await api.admin.skillSync.verify(buildVerifyPayload(source));
      if ((verifyEpochRef.current[key] ?? 0) !== epoch) return;
      setVerify((prev) => ({ ...prev, [key]: { phase: "done", result } }));
    } catch (e: unknown) {
      if ((verifyEpochRef.current[key] ?? 0) !== epoch) return;
      const message = e instanceof Error ? e.message : String(e);
      setVerify((prev) => ({ ...prev, [key]: { phase: "done", notice: `验证请求失败：${message}` } }));
    }
  };

  const saveSource = async (index: number) => {
    if (!config) return;
    const target = form.sources[index];
    if (!target) return;
    const persisted = savedFormSourcesFromView(config);
    const plan = planSingleSourceSave(form.sources, index, persisted);
    if (!plan) return;
    const err = validateSingleSourceSave(plan, config.configured);
    if (err) {
      setConfigMsg(err);
      setConfigConflict(false);
      return;
    }
    const selected = allSourceTargets(plan.sources);
    if (targetListGrew(config.targetServices ?? [], selected)) {
      if (!confirm("新增目标服务后，下一轮将向对应目标服务同步所绑定同步源 namespace 下的全部技能，确认？")) return;
    }
    const key = sourceKey(target, index);
    setBusyKey(key);
    setConfigMsg("");
    setConfigConflict(false);
    try {
      const savedView = await api.admin.skillSync.saveConfig(
        buildConfigPayload({ sources: plan.sources }, config),
      );
      const nextView = savedView && Array.isArray(savedView.sources)
        ? savedView
        : await api.admin.skillSync.getConfig();
      const rows = nextView.sources ?? [];
      const oldIds = persisted.map((item) => item.id).filter((id): id is number => typeof id === "number");
      let row = target.id ? rows.find((item) => item.id === target.id) : undefined;
      if (!row && plan.isNew) {
        row = rows.find((item) => !oldIds.includes(item.id))
          ?? rows.find((item) => normalizeBaseUrl(item.proxyBaseUrl ?? "") === normalizeBaseUrl(target.proxyBaseUrl) && (item.namespace ?? "") === target.namespace.trim());
      }
      let savedSource: SyncSourceForm = { ...target, password: "" };
      if (row) {
        savedSource = {
          id: row.id,
          localKey: target.localKey,
          name: row.name ?? "",
          proxyBaseUrl: row.proxyBaseUrl ?? "",
          namespace: row.namespace ?? "",
          username: row.username ?? "",
          password: "",
          passwordConfigured: !!row.passwordConfigured,
          proxyTimeout: row.proxyTimeout ?? "",
          targetServices: (row.targetServices ?? []).slice(),
        };
      }
      setConfig(nextView);
      setForm((prev) => ({
        ...prev,
        sources: prev.sources.map((item, i) => (i === index ? savedSource : item)),
      }));
      const nextKey = sourceKey(savedSource, index);
      setTargetSearches((prev) => migrateTargetSearchKey(prev, key, nextKey));
      bumpEpoch(key);
      if (nextKey !== key) bumpEpoch(nextKey);
      setVerify((prev) => {
        if (!(key in prev) && !(nextKey in prev)) return prev;
        const next: Record<string, SourceVerifyState> = { ...prev };
        delete next[key];
        delete next[nextKey];
        return next;
      });
      setConfigMsg(`已保存${sourceReferenceLabel(savedSource, index)}，同步器将在下一轮自动同步（约 1 分钟内生效）`);
      await Promise.all([loadTargets(), loadCursors()]);
    } catch (e: unknown) {
      showSaveError(e);
    } finally {
      setBusyKey(null);
    }
  };

  const reloadConfig = async () => {
    setConfigMsg("");
    setConfigConflict(false);
    await loadConfig();
  };

  const sourceLimitReached = form.sources.length >= SKILL_SYNC_SOURCE_LIMIT;
  const persistedSourceCount = savedFormSourcesFromView(config).length;
  const knownServiceNames = services.map((service) => service.k8sName);
  const targetOwnerLabels: Record<string, string> = {};
  (config?.sources ?? []).forEach((item, index) => {
    dedupeTargets(item.targetServices ?? []).forEach((name) => {
      if (!(name in targetOwnerLabels)) targetOwnerLabels[name] = sourceReferenceLabel(item, index);
    });
  });

  return (
    <div className="space-y-6" data-testid="skill-sync-page">
      <PageHead
        title="技能同步"
        actions={config ? (
          <span className="text-xs text-gray-500" data-testid="sync-config-meta">
            version {config.version}
            {config.updatedBy ? ` · ${config.updatedBy}` : ""}
            {config.updatedAt ? ` · ${formatDateTime(config.updatedAt)}` : ""}
          </span>
        ) : undefined}
      />

      <section data-testid="sync-config-form" className="rounded-xl border border-gray-200 bg-white p-4">
        <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
          <h2 className="text-[13px] font-semibold">同步源配置</h2>
          <span data-testid="sync-source-count" className="text-xs text-gray-500">
            {`${form.sources.length} / ${SKILL_SYNC_SOURCE_LIMIT}`}
          </span>
        </div>
        {configMsg && (
          <div data-testid="sync-config-msg" className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-sm text-amber-700">
            {configMsg}
          </div>
        )}

        <div className="space-y-3" data-testid="sync-source-list">
          {form.sources.map((source, index) => {
            const key = sourceKey(source, index);
            const state = verify[key];
            const tone = verifyStateTone(state);
            const text = verifyStateText(state);
            const verifying = state?.phase === "verifying";
            const sourceTargets = dedupeTargets(source.targetServices ?? []);
            const emptyTargetsHint = "可不选目标服务，保存后该源暂不同步";
            const missingTargets = missingTargetServices(sourceTargets, knownServiceNames);
            const searchKeyword = targetSearches[key] ?? "";
            const visibleServices = filterTargetServices(services, searchKeyword);
            const nonS3Targets = nonS3SelectedTargets(sourceTargets, services);
            return (
              <div
                key={key}
                data-testid="sync-source-card"
                data-source-key={key}
                data-source-index={index}
                className="rounded-lg border border-gray-200 p-3"
              >
                <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-2">
                    <span data-testid="sync-source-title" className="text-[13px] font-semibold">{sourceDisplayName(source, index)}</span>
                    <span data-testid="sync-source-id" className="text-xs text-gray-400">
                      {source.id ? `id=${source.id}` : "未保存"}
                    </span>
                    {index === 0 && (
                      <span data-testid="sync-source-priority" className="rounded bg-blue-50 px-1.5 py-0.5 text-[11px] text-blue-600">
                        最高优先级
                      </span>
                    )}
                  </div>
                  <div className="flex items-center gap-2">
                    <Btn sm testid="sync-source-verify" dataSourceIndex={index} disabled={verifying || busyKey !== null} onClick={() => { runVerify(index).catch(() => {}); }}>
                      {verifying ? "验证中…" : "验证"}
                    </Btn>
                    <Btn sm kind="pri" testid="sync-source-save" dataSourceIndex={index} disabled={busyKey !== null || !config} onClick={() => { saveSource(index).catch(() => {}); }}>
                      {busyKey === key ? "保存中…" : "保存"}
                    </Btn>
                    <Btn sm kind="danger" testid="sync-source-remove" dataSourceIndex={index} disabled={busyKey !== null || form.sources.length <= 1 || (!!source.id && persistedSourceCount <= 1)} onClick={() => { removeSource(index).catch(() => {}); }}>
                      删除
                    </Btn>
                  </div>
                </div>
                <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                  <label className="text-xs text-gray-600 md:col-span-2">名称
                    <input
                      data-testid="sync-source-name"
                      data-source-index={index}
                      value={source.name}
                      onChange={(e) => updateSourceName(index, e.target.value)}
                      placeholder={`可选，默认 同步源 #${index + 1}`}
                      className="mt-1 w-full rounded border p-1.5 text-[13px]"
                    />
                  </label>
                  <label className="text-xs text-gray-600 md:col-span-2">proxy baseUrl
                    <input
                      data-testid="sync-source-url"
                      data-source-index={index}
                      value={source.proxyBaseUrl}
                      onChange={(e) => updateSourceField(index, { proxyBaseUrl: e.target.value })}
                      placeholder="http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080"
                      className="mt-1 w-full rounded border p-1.5 font-mono text-[12px]"
                    />
                  </label>
                  <label className="text-xs text-gray-600">namespace
                    <input
                      data-testid="sync-source-namespace"
                      data-source-index={index}
                      value={source.namespace}
                      onChange={(e) => updateSourceField(index, { namespace: e.target.value })}
                      placeholder="public"
                      className="mt-1 w-full rounded border p-1.5 text-[13px]"
                    />
                  </label>
                  <label className="text-xs text-gray-600">username
                    <input
                      data-testid="sync-source-username"
                      data-source-index={index}
                      value={source.username}
                      onChange={(e) => updateSourceField(index, { username: e.target.value })}
                      className="mt-1 w-full rounded border p-1.5 text-[13px]"
                    />
                  </label>
                  <label className="text-xs text-gray-600">密码
                    <input
                      data-testid="sync-source-password"
                      data-source-index={index}
                      type="password"
                      autoComplete="new-password"
                      value={source.password}
                      onChange={(e) => updateSourceField(index, { password: e.target.value })}
                      placeholder={passwordPlaceholder(source.passwordConfigured, !source.id)}
                      className="mt-1 w-full rounded border p-1.5 text-[13px]"
                    />
                  </label>
                  <label className="text-xs text-gray-600">proxy 超时
                    <input
                      data-testid="sync-source-timeout"
                      data-source-index={index}
                      value={source.proxyTimeout}
                      onChange={(e) => updateSourceField(index, { proxyTimeout: e.target.value })}
                      placeholder="30s"
                      className="mt-1 w-full rounded border p-1.5 text-[13px]"
                    />
                  </label>
                </div>
                <div className="mt-3 rounded-lg border border-gray-100 p-3">
                  <h3 className="text-[13px] font-semibold">目标服务</h3>
                  <p
                    data-testid="sync-source-targets-hint"
                    data-source-index={index}
                    className="mt-1 text-xs text-gray-500"
                  >
                    {"该同步源只同步到下方所选的目标服务；一个目标服务只能绑定一个同步源。解绑、删除同步源或改绑不会回收已下发的技能。"}
                  </p>
                  <div
                    data-testid="sync-source-targets-selected"
                    data-source-index={index}
                    className="mt-2 flex flex-wrap items-center gap-1.5"
                  >
                    {sourceTargets.map((name) => {
                      const missing = missingTargets.includes(name);
                      return (
                        <span
                          key={name}
                          data-testid="sync-source-target-chip"
                          data-source-index={index}
                          data-missing={missing ? "1" : undefined}
                          className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[12px] ${missing ? "border-red-200 bg-red-50 text-red-700" : "border-gray-200 bg-gray-50 text-gray-700"}`}
                        >
                          <span data-testid="sync-source-target-chip-name" className="font-mono">
                            {missing ? `${name}（不存在）` : name}
                          </span>
                          <button
                            type="button"
                            data-testid="sync-source-target-chip-remove"
                            data-source-index={index}
                            onClick={() => toggleSourceTarget(index, name)}
                            className="text-gray-400 hover:text-gray-700"
                          >
                            ×
                          </button>
                        </span>
                      );
                    })}
                    {sourceTargets.length === 0 && (
                      <span data-testid="sync-source-targets-empty" data-source-index={index} className="text-xs text-gray-400">
                        {emptyTargetsHint}
                      </span>
                    )}
                  </div>
                  {nonS3Targets.length > 0 && (
                    <div
                      data-testid="sync-source-non-s3-hint"
                      data-source-index={index}
                      role="status"
                      className="mt-2 rounded border border-amber-200 bg-amber-50 p-2 text-xs text-amber-700"
                    >
                      {`已选目标服务未配置 S3 技能存储（SKILL_STORAGE_TYPE=s3），保存后不会同步：${nonS3Targets.join("、")}。请先到「运维侧 → 服务 → 对应服务 → 环境变量」配置 S3 并保存、滚动重启，再回来同步。`}
                    </div>
                  )}
                  <input
                    data-testid="sync-source-target-search"
                    data-source-index={index}
                    value={searchKeyword}
                    onChange={(e) => {
                      const value = e.target.value;
                      setTargetSearches((prev) => ({ ...prev, [key]: value }));
                    }}
                    placeholder="搜索服务名"
                    className="mt-2 w-full rounded border p-1.5 text-[13px] md:w-1/2"
                  />
                  {servicesMsg && <div className="mt-2 text-xs text-red-600">{servicesMsg}</div>}
                  <div
                    data-testid="sync-source-targets-picker"
                    data-source-index={index}
                    className="mt-2 max-h-56 space-y-1 overflow-y-auto rounded border border-gray-100 p-2"
                  >
                    {visibleServices.map((service) => {
                      const owner = targetOwnerSource(form.sources, service.k8sName, index);
                      const bound = owner >= 0;
                      return (
                        <label
                          key={service.k8sName}
                          data-testid="sync-target-option"
                          data-source-index={index}
                          data-bound-source-index={bound ? owner : undefined}
                          className={`flex items-center gap-2 rounded px-1 py-0.5 text-[13px] ${bound ? "cursor-not-allowed text-gray-400" : "cursor-pointer hover:bg-gray-50"}`}
                        >
                          <input
                            data-testid="sync-target-option-checkbox"
                            data-source-index={index}
                            data-bound-source-index={bound ? owner : undefined}
                            type="checkbox"
                            disabled={bound}
                            checked={sourceTargets.includes(service.k8sName)}
                            onChange={() => toggleSourceTarget(index, service.k8sName)}
                          />
                          <span>
                            {`${service.displayName || service.k8sName}（${service.status}）${bound ? ` · 已绑定${sourceReferenceLabel(form.sources[owner], owner)}` : ""}`}
                          </span>
                          {!isS3SkillStorageEnv(service.envJson) && (
                            <span
                              data-testid="sync-target-option-non-s3"
                              data-source-index={index}
                              className="rounded bg-amber-50 px-1 text-[11px] text-amber-700"
                            >
                              未配置 S3
                            </span>
                          )}
                        </label>
                      );
                    })}
                    {visibleServices.length === 0 && (
                      <div className="p-2 text-center text-xs text-gray-400">没有匹配的服务</div>
                    )}
                  </div>
                </div>
                {text && (
                  <div
                    data-testid="sync-source-verify-result"
                    data-source-index={index}
                    data-tone={tone}
                    className={`mt-2 text-xs ${TONE_CLASS[tone]}`}
                  >
                    {text}
                  </div>
                )}
              </div>
            );
          })}
          {form.sources.length === 0 && (
            <div className="rounded-lg border border-dashed border-gray-200 p-4 text-center text-xs text-gray-400">暂无同步源</div>
          )}
        </div>

        <div className="mt-3 flex flex-wrap items-center gap-2">
          <Btn testid="sync-source-add" disabled={sourceLimitReached} onClick={addSource}>+ 添加同步源</Btn>
          {sourceLimitReached && (
            <span data-testid="sync-source-limit-hint" className="text-xs text-amber-600">
              {`最多 ${SKILL_SYNC_SOURCE_LIMIT} 个同步源`}
            </span>
          )}
        </div>

        {configConflict && (
          <div className="mt-3 flex gap-2">
            <Btn testid="sync-config-reload" onClick={reloadConfig}>刷新</Btn>
          </div>
        )}
      </section>

      <section className="space-y-3">
        <details className="rounded-xl border border-gray-200 bg-white p-4">
          <summary className="cursor-pointer text-[13px] font-semibold">生效目标</summary>
          <div className="mt-3 overflow-x-auto">
            <table data-testid="sync-targets" className="w-full text-sm">
              <thead>
                <tr className="border-b border-gray-200 bg-gray-50 text-left text-xs text-gray-500">
                  <th className="p-2">服务</th>
                  <th className="p-2">同步源</th>
                  <th className="p-2">storageType</th>
                  <th className="p-2">syncEnabled</th>
                </tr>
              </thead>
              <tbody>
                {(targets?.targets ?? []).map((target) => (
                  <tr key={target.service} className="border-b border-gray-100 last:border-0">
                    <td className="p-2 font-mono text-[12px]">{target.service}</td>
                    <td className="p-2" data-testid="sync-target-owner">{targetOwnerLabels[target.service] ?? "—"}</td>
                    <td className="p-2">{target.storageType}</td>
                    <td className="p-2">{target.syncEnabled ? "是" : "否"}</td>
                  </tr>
                ))}
                {(targets?.targets ?? []).length === 0 && (
                  <tr>
                    <td colSpan={4} className="p-4 text-center text-sm text-gray-400">暂无生效目标</td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </details>
        <details className="rounded-xl border border-gray-200 bg-white p-4">
          <summary className="cursor-pointer text-[13px] font-semibold">游标</summary>
          <div className="mt-3 flex flex-wrap items-center gap-2">
            <input
              value={cursorKeyword}
              onChange={(e) => { setCursorKeyword(e.target.value); setCursorPage(1); }}
              placeholder="按技能名检索"
              data-testid="sync-cursors-search"
              className="w-[220px] rounded-md border border-gray-300 px-2.5 py-1.5 text-[13px]"
            />
            {cursorKeyword.trim() !== "" && (
              <span className="text-xs text-gray-400" data-testid="sync-cursors-match-count">
                匹配 {filteredCursors.length} 条
              </span>
            )}
          </div>
          <div className="mt-2 overflow-x-auto">
            <table data-testid="sync-cursors" className="w-full text-sm">
              <thead>
                <tr className="border-b border-gray-200 bg-gray-50 text-left text-xs text-gray-500">
                  <th className="p-2">source</th>
                  <th className="p-2">namespace</th>
                  <th className="p-2">skill</th>
                  <th className="p-2">target</th>
                  <th className="p-2">state</th>
                  <th className="p-2">appliedVersion</th>
                  <th className="p-2">updatedAt</th>
                </tr>
              </thead>
              <tbody>
                {pagedCursors.items.map((row) => (
                  <tr
                    key={`${row.source ?? 1}-${row.namespace}-${row.skillName}-${row.target}`}
                    className="border-b border-gray-100 last:border-0"
                  >
                    <td className="p-2" data-testid="sync-cursor-source">{row.source ?? "—"}</td>
                    <td className="p-2">{row.namespace}</td>
                    <td className="p-2">{row.skillName}</td>
                    <td className="p-2 font-mono text-[12px]">{row.target}</td>
                    <td className={`p-2 ${row.state === "blocked_conflict" ? "font-semibold text-amber-600" : ""}`} data-testid="sync-cursor-state">{row.state}</td>
                    <td className="p-2">{row.appliedVersion}</td>
                    <td className="p-2 text-[12px] text-gray-500">{formatDateTime(row.updatedAt, "—")}</td>
                  </tr>
                ))}
                {cursors.length === 0 && (
                  <tr>
                    <td colSpan={7} className="p-4 text-center text-sm text-gray-400">暂无游标</td>
                  </tr>
                )}
                {cursors.length > 0 && filteredCursors.length === 0 && (
                  <tr>
                    <td colSpan={7} className="p-4 text-center text-sm text-gray-400" data-testid="sync-cursors-no-match">
                      未找到匹配「{cursorKeyword.trim()}」的游标
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
          <SyncCursorPager
            total={pagedCursors.total}
            page={pagedCursors.page}
            totalPages={pagedCursors.totalPages}
            pageSize={cursorPageSize}
            onPageChange={setCursorPage}
            onPageSizeChange={(size) => { setCursorPageSize(size); setCursorPage(1); }}
          />
        </details>
      </section>
    </div>
  );
}
