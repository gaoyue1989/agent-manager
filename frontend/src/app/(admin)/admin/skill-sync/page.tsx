"use client";
import { useCallback, useEffect, useState } from "react";
import { api, type ServiceRec, type SkillSyncConfigView, type SkillSyncCursorRow, type SkillSyncTargetsView } from "@/lib/api";
import {
  bindingsHaveApply,
  buildBindingsPayload,
  buildConfigPayload,
  emptyBindingRow,
  passwordPlaceholder,
  validateSyncConfigForm,
  type BindingRow,
  type PinKind,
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
};

export default function SkillSyncPage() {
  const [config, setConfig] = useState<SkillSyncConfigView | null>(null);
  const [form, setForm] = useState<SyncConfigForm>(EMPTY_FORM);
  const [configMsg, setConfigMsg] = useState("");
  const [configConflict, setConfigConflict] = useState(false);
  const [savingConfig, setSavingConfig] = useState(false);

  const [services, setServices] = useState<ServiceRec[]>([]);
  const [bindings, setBindings] = useState<BindingRow[]>([]);
  const [pinKinds, setPinKinds] = useState<PinKind[]>([]);
  const [bindingsMsg, setBindingsMsg] = useState("");
  const [savingBindings, setSavingBindings] = useState(false);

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
      });
      setConfigConflict(false);
    } catch (e: unknown) {
      setConfigMsg(`加载配置失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }, []);

  const loadBindings = useCallback(async () => {
    try {
      const res = await api.admin.skillSync.bindings();
      const rows = res.bindings ?? [];
      setBindings(rows);
      setPinKinds(rows.map((row) => (row.labelPin ? "label" : "version")));
    } catch (e: unknown) {
      setBindingsMsg(`加载绑定失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }, []);

  const loadServices = useCallback(async () => {
    try {
      setServices(await api.listServices());
    } catch (e: unknown) {
      setBindingsMsg(`加载服务失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }, []);

  const loadTargets = useCallback(async () => {
    try {
      setTargets(await api.admin.skillSync.targets());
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
    Promise.all([loadConfig(), loadBindings(), loadServices(), loadTargets(), loadCursors()]).catch(() => {});
  }, [loadConfig, loadBindings, loadServices, loadTargets, loadCursors]);

  const saveConfig = async () => {
    if (!config) return;
    const err = validateSyncConfigForm(form, config.configured);
    if (err) {
      setConfigMsg(err);
      setConfigConflict(false);
      return;
    }
    setSavingConfig(true);
    setConfigMsg("");
    setConfigConflict(false);
    try {
      await api.admin.skillSync.saveConfig(buildConfigPayload(form, config));
      setForm((prev) => ({ ...prev, password: "" }));
      setConfigMsg("已保存，同步器将在下一轮生效（约 1 分钟内）");
      await loadConfig();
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

  const patchBinding = (index: number, patch: Partial<BindingRow>) => {
    setBindings((rows) => rows.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  };

  const changePinKind = (index: number, kind: PinKind) => {
    setPinKinds((kinds) => kinds.map((k, i) => (i === index ? kind : k)));
    setBindings((rows) => rows.map((row, i) => (i === index ? { ...row, versionPin: "", labelPin: "" } : row)));
  };

  const addBinding = () => {
    const firstService = services[0]?.k8sName ?? "";
    setBindings((rows) => [...rows, emptyBindingRow(firstService)]);
    setPinKinds((kinds) => [...kinds, "version"]);
  };

  const removeBinding = (index: number) => {
    setBindings((rows) => rows.filter((_, i) => i !== index));
    setPinKinds((kinds) => kinds.filter((_, i) => i !== index));
  };

  const saveBindings = async () => {
    if (bindingsHaveApply(bindings)) {
      if (!confirm("包含 apply 模式绑定，保存后将真实写入目标服务技能，确认？")) return;
    }
    setSavingBindings(true);
    setBindingsMsg("");
    try {
      await api.admin.skillSync.saveBindings(buildBindingsPayload(bindings, pinKinds));
      await Promise.all([loadBindings(), loadTargets(), loadCursors()]);
      setBindingsMsg("已保存");
    } catch (e: unknown) {
      setBindingsMsg(`保存失败: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setSavingBindings(false);
    }
  };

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
        <div className="mt-3 flex gap-2">
          <Btn kind="pri" testid="sync-config-save" disabled={savingConfig || !config} onClick={saveConfig}>保存</Btn>
          {configConflict && (
            <Btn testid="sync-config-reload" onClick={reloadConfig}>刷新</Btn>
          )}
        </div>
      </section>

      <section data-testid="sync-bindings" className="rounded-xl border border-gray-200 bg-white p-4">
        <div className="mb-3 flex items-center justify-between gap-2">
          <h2 className="text-[13px] font-semibold">绑定表</h2>
          <div className="flex gap-2">
            <Btn sm testid="sync-binding-add" disabled={savingBindings} onClick={addBinding}>新增绑定</Btn>
            <Btn sm kind="pri" testid="sync-bindings-save" disabled={savingBindings} onClick={saveBindings}>保存绑定</Btn>
          </div>
        </div>
        {bindingsMsg && (
          <div data-testid="sync-bindings-msg" className="mb-3 rounded border border-amber-200 bg-amber-50 p-2 text-sm text-amber-700">
            {bindingsMsg}
          </div>
        )}
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead>
              <tr className="border-b border-gray-200 bg-gray-50 text-left text-xs text-gray-500">
                <th className="p-2">服务</th>
                <th className="p-2">技能 namespace</th>
                <th className="p-2">技能名</th>
                <th className="p-2">pin 类型</th>
                <th className="p-2">pin 值</th>
                <th className="p-2">mode</th>
                <th className="p-2">启用</th>
                <th className="p-2">备注</th>
                <th className="p-2"></th>
              </tr>
            </thead>
            <tbody>
              {bindings.map((row, index) => {
                const kind: PinKind = pinKinds[index] ?? "version";
                const missingService = !!row.serviceK8sName && !services.some((s) => s.k8sName === row.serviceK8sName);
                return (
                  <tr key={`${row.id ?? "new"}-${index}`} data-testid="sync-binding-row" className="border-b border-gray-100 align-top last:border-0">
                    <td className="p-2">
                      <select
                        data-testid="sync-binding-service"
                        value={row.serviceK8sName}
                        onChange={(e) => patchBinding(index, { serviceK8sName: e.target.value })}
                        className="w-full rounded border p-1.5 text-[12px]"
                      >
                        {!row.serviceK8sName && <option value="">请选择服务</option>}
                        {missingService && <option value={row.serviceK8sName}>{row.serviceK8sName}（不存在）</option>}
                        {services.map((service) => (
                          <option key={service.k8sName} value={service.k8sName}>
                            {`${service.displayName || service.k8sName}（${service.status}）`}
                          </option>
                        ))}
                      </select>
                    </td>
                    <td className="p-2">
                      <input
                        data-testid="sync-binding-namespace"
                        value={row.skillNamespace}
                        onChange={(e) => patchBinding(index, { skillNamespace: e.target.value })}
                        placeholder="继承默认"
                        className="w-full rounded border p-1.5 text-[12px]"
                      />
                    </td>
                    <td className="p-2">
                      <input
                        data-testid="sync-binding-skill"
                        value={row.skillName}
                        onChange={(e) => patchBinding(index, { skillName: e.target.value })}
                        className="w-full rounded border p-1.5 text-[12px]"
                      />
                    </td>
                    <td className="p-2">
                      <select
                        data-testid="sync-binding-pin-kind"
                        value={kind}
                        onChange={(e) => changePinKind(index, e.target.value as PinKind)}
                        className="w-full rounded border p-1.5 text-[12px]"
                      >
                        <option value="version">version</option>
                        <option value="label">label</option>
                      </select>
                    </td>
                    <td className="p-2">
                      <input
                        data-testid="sync-binding-pin"
                        value={kind === "label" ? row.labelPin : row.versionPin}
                        onChange={(e) => patchBinding(index, kind === "label" ? { labelPin: e.target.value } : { versionPin: e.target.value })}
                        className="w-full rounded border p-1.5 text-[12px]"
                      />
                    </td>
                    <td className="p-2">
                      <select
                        data-testid="sync-binding-mode"
                        value={row.mode || "dry-run"}
                        onChange={(e) => patchBinding(index, { mode: e.target.value })}
                        className="w-full rounded border p-1.5 text-[12px]"
                      >
                        <option value="dry-run">dry-run</option>
                        <option value="apply">apply</option>
                      </select>
                    </td>
                    <td className="p-2 text-center">
                      <input
                        data-testid="sync-binding-enabled"
                        type="checkbox"
                        checked={row.enabled}
                        onChange={(e) => patchBinding(index, { enabled: e.target.checked })}
                      />
                    </td>
                    <td className="p-2">
                      <input
                        data-testid="sync-binding-note"
                        value={row.note}
                        onChange={(e) => patchBinding(index, { note: e.target.value })}
                        className="w-full rounded border p-1.5 text-[12px]"
                      />
                    </td>
                    <td className="p-2 text-right">
                      <Btn sm kind="danger" testid="sync-binding-remove" disabled={savingBindings} onClick={() => removeBinding(index)}>删除</Btn>
                    </td>
                  </tr>
                );
              })}
              {bindings.length === 0 && (
                <tr>
                  <td colSpan={9} className="p-4 text-center text-sm text-gray-400">暂无绑定</td>
                </tr>
              )}
            </tbody>
          </table>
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
                  <th className="p-2">技能数</th>
                </tr>
              </thead>
              <tbody>
                {(targets?.targets ?? []).map((target) => (
                  <tr key={target.service} className="border-b border-gray-100 last:border-0">
                    <td className="p-2 font-mono text-[12px]">{target.service}</td>
                    <td className="p-2">{target.storageType}</td>
                    <td className="p-2">{target.syncEnabled ? "是" : "否"}</td>
                    <td className="p-2">{target.skills?.length ?? 0}</td>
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
