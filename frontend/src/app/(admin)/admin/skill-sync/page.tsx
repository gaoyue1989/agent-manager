"use client";
import { useCallback, useEffect, useState } from "react";
import { api, type ServiceRec, type SkillSyncConfigView, type SkillSyncCursorRow, type SkillSyncTargetsView } from "@/lib/api";
import {
  buildConfigPayload,
  dedupeTargets,
  filterTargetServices,
  missingTargetServices,
  passwordPlaceholder,
  targetListGrew,
  toggleTargetService,
  validateSyncConfigForm,
  type SyncConfigForm,
} from "@/lib/skill-sync";
import { formatDateTime } from "@/lib/time";
import { Btn, PageHead } from "@/components/ui";

const EMPTY_FORM: SyncConfigForm = {
  proxyBaseUrl: "",
  namespace: "",
  username: "",
  password: "",
  proxyTimeout: "",
  targetServices: [],
};

export default function SkillSyncPage() {
  const [config, setConfig] = useState<SkillSyncConfigView | null>(null);
  const [form, setForm] = useState<SyncConfigForm>(EMPTY_FORM);
  const [configMsg, setConfigMsg] = useState("");
  const [configConflict, setConfigConflict] = useState(false);
  const [savingConfig, setSavingConfig] = useState(false);

  const [services, setServices] = useState<ServiceRec[]>([]);
  const [servicesMsg, setServicesMsg] = useState("");
  const [targetSearch, setTargetSearch] = useState("");

  const [targets, setTargets] = useState<SkillSyncTargetsView | null>(null);
  const [cursors, setCursors] = useState<SkillSyncCursorRow[]>([]);

  const loadConfig = useCallback(async () => {
    try {
      const view = await api.admin.skillSync.getConfig();
      setConfig(view);
      setForm({
        proxyBaseUrl: view.proxyBaseUrl ?? "",
        namespace: view.namespace ?? "",
        username: view.username ?? "",
        password: "",
        proxyTimeout: view.proxyTimeout ?? "",
        targetServices: dedupeTargets(view.targetServices ?? []),
      });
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

  const saveConfig = async () => {
    if (!config) return;
    const err = validateSyncConfigForm(form, config.configured);
    if (err) {
      setConfigMsg(err);
      setConfigConflict(false);
      return;
    }
    const selected = dedupeTargets(form.targetServices ?? []);
    if (targetListGrew(config.targetServices ?? [], selected)) {
      if (!confirm("新增目标服务后，下一轮将向该服务同步该 namespace 的全部技能，确认？")) return;
    }
    setSavingConfig(true);
    setConfigMsg("");
    setConfigConflict(false);
    try {
      await api.admin.skillSync.saveConfig(buildConfigPayload({ ...form, targetServices: selected }, config));
      setForm((prev) => ({ ...prev, password: "" }));
      setConfigMsg("已保存，同步器将在下一轮自动同步该 namespace 下的全部技能（约 1 分钟内生效）");
      await Promise.all([loadConfig(), loadTargets(), loadCursors()]);
    } catch (e: unknown) {
      const message = e instanceof Error ? e.message : String(e);
      if (/conflict/i.test(message)) {
        setConfigConflict(true);
        setConfigMsg("配置已被其他人修改，点击刷新后重试");
      } else {
        setConfigMsg(`保存失败: ${message}`);
      }
    } finally {
      setSavingConfig(false);
    }
  };

  const reloadConfig = async () => {
    setConfigMsg("");
    setConfigConflict(false);
    await loadConfig();
  };

  const selectedTargets = dedupeTargets(form.targetServices ?? []);
  const missingTargets = missingTargetServices(selectedTargets, services.map((service) => service.k8sName));
  const visibleServices = filterTargetServices(services, targetSearch);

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
        <h2 className="mb-3 text-[13px] font-semibold">同步源配置</h2>
        {configMsg && (
          <div data-testid="sync-config-msg" className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-sm text-amber-700">
            {configMsg}
          </div>
        )}
        <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
          <label className="text-xs text-gray-600 md:col-span-2">proxy baseUrl
            <input
              data-testid="sync-proxy-base-url"
              value={form.proxyBaseUrl}
              onChange={(e) => setForm({ ...form, proxyBaseUrl: e.target.value })}
              placeholder="http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080"
              className="mt-1 w-full rounded border p-1.5 font-mono text-[12px]"
            />
          </label>
          <label className="text-xs text-gray-600">默认 namespace
            <input
              data-testid="sync-namespace"
              value={form.namespace}
              onChange={(e) => setForm({ ...form, namespace: e.target.value })}
              placeholder="public"
              className="mt-1 w-full rounded border p-1.5 text-[13px]"
            />
          </label>
          <label className="text-xs text-gray-600">username
            <input
              data-testid="sync-username"
              value={form.username}
              onChange={(e) => setForm({ ...form, username: e.target.value })}
              className="mt-1 w-full rounded border p-1.5 text-[13px]"
            />
          </label>
          <label className="text-xs text-gray-600">密码
            <input
              data-testid="sync-password"
              type="password"
              autoComplete="new-password"
              value={form.password}
              onChange={(e) => setForm({ ...form, password: e.target.value })}
              placeholder={passwordPlaceholder(config?.passwordConfigured ?? false)}
              className="mt-1 w-full rounded border p-1.5 text-[13px]"
            />
          </label>
          <label className="text-xs text-gray-600">proxy 超时
            <input
              data-testid="sync-timeout"
              value={form.proxyTimeout}
              onChange={(e) => setForm({ ...form, proxyTimeout: e.target.value })}
              placeholder="30s"
              className="mt-1 w-full rounded border p-1.5 text-[13px]"
            />
          </label>
        </div>

        <div className="mt-4 border-t border-gray-100 pt-3">
          <h3 className="text-[13px] font-semibold">目标服务</h3>
          <p data-testid="sync-targets-hint" className="mt-1 text-xs text-gray-500">
            {"保存后同步器会自动同步该 namespace 下的全部技能，并跟随 `latest` 标签追新版本。真实写入仍受集群环境变量 `NACOS_SYNC_APPLY` / `NACOS_SYNC_ALLOWLIST` / `NACOS_SYNC_EVICT` 控制，页面不可开关。"}
          </p>
          <div data-testid="sync-targets-selected" className="mt-2 flex flex-wrap items-center gap-1.5">
            {selectedTargets.map((name) => {
              const missing = missingTargets.includes(name);
              return (
                <span
                  key={name}
                  data-testid="sync-target-chip"
                  data-missing={missing ? "1" : undefined}
                  className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[12px] ${missing ? "border-red-200 bg-red-50 text-red-700" : "border-gray-200 bg-gray-50 text-gray-700"}`}
                >
                  <span data-testid="sync-target-chip-name" className="font-mono">{missing ? `${name}（不存在）` : name}</span>
                  <button
                    type="button"
                    data-testid="sync-target-chip-remove"
                    onClick={() => setForm((prev) => ({ ...prev, targetServices: toggleTargetService(prev.targetServices, name) }))}
                    className="text-gray-400 hover:text-gray-700"
                  >
                    ×
                  </button>
                </span>
              );
            })}
            {selectedTargets.length === 0 && (
              <span className="text-xs text-gray-400">至少选择一个目标服务</span>
            )}
          </div>
          <input
            data-testid="sync-target-search"
            value={targetSearch}
            onChange={(e) => setTargetSearch(e.target.value)}
            placeholder="搜索服务名"
            className="mt-2 w-full rounded border p-1.5 text-[13px] md:w-1/2"
          />
          {servicesMsg && <div className="mt-2 text-xs text-red-600">{servicesMsg}</div>}
          <div data-testid="sync-targets-picker" className="mt-2 max-h-56 space-y-1 overflow-y-auto rounded border border-gray-100 p-2">
            {visibleServices.map((service) => (
              <label
                key={service.k8sName}
                data-testid="sync-target-option"
                className="flex cursor-pointer items-center gap-2 rounded px-1 py-0.5 text-[13px] hover:bg-gray-50"
              >
                <input
                  data-testid="sync-target-option-checkbox"
                  type="checkbox"
                  checked={selectedTargets.includes(service.k8sName)}
                  onChange={() => setForm((prev) => ({ ...prev, targetServices: toggleTargetService(prev.targetServices, service.k8sName) }))}
                />
                <span>{`${service.displayName || service.k8sName}（${service.status}）`}</span>
              </label>
            ))}
            {visibleServices.length === 0 && (
              <div className="p-2 text-center text-xs text-gray-400">没有匹配的服务</div>
            )}
          </div>
        </div>

        <div className="mt-3 flex gap-2">
          <Btn kind="pri" testid="sync-config-save" disabled={savingConfig || !config} onClick={saveConfig}>保存</Btn>
          {configConflict && (
            <Btn testid="sync-config-reload" onClick={reloadConfig}>刷新</Btn>
          )}
        </div>
      </section>

      <section className="space-y-3">
        <details className="rounded-xl border border-gray-200 bg-white p-4">
          <summary className="cursor-pointer text-[13px] font-semibold">生效目标</summary>
          <div className="mt-3 overflow-x-auto">
            <table data-testid="sync-targets" className="w-full text-sm">
              <thead>
                <tr className="border-b border-gray-200 bg-gray-50 text-left text-xs text-gray-500">
                  <th className="p-2">服务</th>
                  <th className="p-2">storageType</th>
                  <th className="p-2">syncEnabled</th>
                </tr>
              </thead>
              <tbody>
                {(targets?.targets ?? []).map((target) => (
                  <tr key={target.service} className="border-b border-gray-100 last:border-0">
                    <td className="p-2 font-mono text-[12px]">{target.service}</td>
                    <td className="p-2">{target.storageType}</td>
                    <td className="p-2">{target.syncEnabled ? "是" : "否"}</td>
                  </tr>
                ))}
                {(targets?.targets ?? []).length === 0 && (
                  <tr>
                    <td colSpan={3} className="p-4 text-center text-sm text-gray-400">暂无生效目标</td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </details>
        <details className="rounded-xl border border-gray-200 bg-white p-4">
          <summary className="cursor-pointer text-[13px] font-semibold">游标</summary>
          <div className="mt-3 overflow-x-auto">
            <table data-testid="sync-cursors" className="w-full text-sm">
              <thead>
                <tr className="border-b border-gray-200 bg-gray-50 text-left text-xs text-gray-500">
                  <th className="p-2">namespace</th>
                  <th className="p-2">skill</th>
                  <th className="p-2">target</th>
                  <th className="p-2">state</th>
                  <th className="p-2">appliedVersion</th>
                  <th className="p-2">updatedAt</th>
                </tr>
              </thead>
              <tbody>
                {cursors.map((row) => (
                  <tr key={`${row.namespace}-${row.skillName}-${row.target}`} className="border-b border-gray-100 last:border-0">
                    <td className="p-2">{row.namespace}</td>
                    <td className="p-2">{row.skillName}</td>
                    <td className="p-2 font-mono text-[12px]">{row.target}</td>
                    <td className="p-2">{row.state}</td>
                    <td className="p-2">{row.appliedVersion}</td>
                    <td className="p-2 text-[12px] text-gray-500">{formatDateTime(row.updatedAt, "—")}</td>
                  </tr>
                ))}
                {cursors.length === 0 && (
                  <tr>
                    <td colSpan={6} className="p-4 text-center text-sm text-gray-400">暂无游标</td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </details>
      </section>
    </div>
  );
}
