export const SKILL_SYNC_NAMESPACE_RE = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;

export const SKILL_SYNC_TARGET_SERVICE_LIMIT = 20;

export const SKILL_SYNC_SOURCE_LIMIT = 10;

export const SKILL_SYNC_SOURCE_NAME_LIMIT = 64;

export interface SyncSourceForm {
  id?: number;
  localKey?: string;
  name: string;
  proxyBaseUrl: string;
  namespace: string;
  username: string;
  password: string;
  passwordConfigured: boolean;
  proxyTimeout: string;
  targetServices: string[];
}

export interface SyncConfigForm {
  sources: SyncSourceForm[];
}

export interface SkillSyncSourceViewLike {
  id: number;
  name?: string;
  proxyBaseUrl: string;
  namespace: string;
  username: string;
  passwordConfigured: boolean;
  proxyTimeout: string;
  sortOrder?: number;
  targetServices?: string[];
}

export interface SyncConfigViewLike {
  version: number;
  configured?: boolean;
  sources?: SkillSyncSourceViewLike[];
  proxyBaseUrl?: string;
  namespace?: string;
  username?: string;
  passwordConfigured?: boolean;
  proxyTimeout?: string;
  targetServices?: string[];
}

export interface SavedSourceSnapshot {
  id: number;
  proxyBaseUrl: string;
  namespace: string;
  username: string;
}

export interface SkillSyncSourcePayloadLike {
  id?: number;
  name: string;
  proxyBaseUrl: string;
  namespace: string;
  username: string;
  password: string;
  proxyTimeout: string;
  targetServices: string[];
}

export interface SkillSyncConfigPayloadLike {
  version: number;
  targetServices: string[];
  sources: SkillSyncSourcePayloadLike[];
}

export interface SkillSyncVerifyPayloadLike {
  sourceId?: number;
  proxyBaseUrl: string;
  namespace: string;
  username: string;
  password: string;
  proxyTimeout: string;
}

export interface SkillSyncVerifyResultLike {
  ok: boolean;
  status: string;
  message?: string;
  skillCount?: number;
  durationMs?: number;
}

export interface SourceVerifyState {
  phase: "idle" | "verifying" | "done";
  result?: SkillSyncVerifyResultLike;
  notice?: string;
  dirty?: boolean;
  stale?: boolean;
}

export interface TargetServiceOption {
  k8sName: string;
  displayName?: string;
  status?: string;
  envJson?: string;
}

const DURATION_UNIT_SECONDS: Record<string, number> = {
  ns: 1e-9,
  us: 1e-6,
  "µs": 1e-6,
  "μs": 1e-6,
  ms: 1e-3,
  s: 1,
  m: 60,
  h: 3600,
};

const DURATION_TOKEN_RE = /^(\d+(?:\.\d+)?)(ns|us|µs|μs|ms|s|m|h)/;

const VERIFY_STATUS_LABELS: Record<string, string> = {
  ok: "通过",
  auth_failed: "认证失败",
  config_error: "配置错误",
  not_found: "未找到",
  timeout: "请求超时",
  network_error: "网络错误",
  upstream_error: "上游异常",
};

let localKeySeq = 0;

function byteLength(value: string): number {
  return new TextEncoder().encode(value).length;
}

export function parseDurationSeconds(raw: string): number | null {
  const text = raw.trim();
  if (!text) return null;
  let index = 0;
  let total = 0;
  while (index < text.length) {
    const match = DURATION_TOKEN_RE.exec(text.slice(index));
    if (!match) return null;
    total += Number(match[1]) * DURATION_UNIT_SECONDS[match[2]];
    index += match[0].length;
  }
  return index === text.length && index > 0 ? total : null;
}

export function normalizeBaseUrl(raw: string): string {
  return (raw ?? "").trim().replace(/\/+$/, "");
}

export function nextSourceLocalKey(): string {
  localKeySeq += 1;
  return `local-${localKeySeq}`;
}

export function blankSource(localKey?: string): SyncSourceForm {
  return {
    localKey: localKey ?? nextSourceLocalKey(),
    name: "",
    proxyBaseUrl: "",
    namespace: "",
    username: "",
    password: "",
    passwordConfigured: false,
    proxyTimeout: "",
    targetServices: [],
  };
}

export function sourceKey(source: SyncSourceForm, index: number): string {
  if (source.id && source.id > 0) return `id-${source.id}`;
  if (source.localKey) return source.localKey;
  return `new-${index}`;
}

export function migrateTargetSearchKey(
  searches: Record<string, string>,
  fromKey: string,
  toKey: string,
): Record<string, string> {
  if (fromKey === toKey) return searches;
  if (!(fromKey in searches)) return searches;
  const next: Record<string, string> = { ...searches };
  next[toKey] = next[fromKey];
  delete next[fromKey];
  return next;
}

export function isNewSource(source: SyncSourceForm): boolean {
  return !(source.id && source.id > 0) && !source.passwordConfigured;
}

export function sourceDisplayName(source: { name?: string | null }, index: number): string {
  const name = (source.name ?? "").trim();
  return name || `同步源 #${index + 1}`;
}

export function sourceReferenceLabel(source: { name?: string | null }, index: number): string {
  const name = (source.name ?? "").trim();
  return name ? `同步源「${name}」` : `同步源 #${index + 1}`;
}

export function sourcesFromView(view: SyncConfigViewLike | null | undefined): SyncSourceForm[] {
  if (!view) return [blankSource()];
  const rows = view.sources ?? [];
  const legacyTargets = dedupeTargets(view.targetServices ?? []);
  const mapped: SyncSourceForm[] = rows.map((src) => ({
    id: src.id,
    name: src.name ?? "",
    proxyBaseUrl: src.proxyBaseUrl ?? "",
    namespace: src.namespace ?? "",
    username: src.username ?? "",
    password: "",
    passwordConfigured: !!src.passwordConfigured,
    proxyTimeout: src.proxyTimeout ?? "",
    targetServices: dedupeTargets(src.targetServices ?? []),
  }));
  if (mapped.length > 0) {
    const legacyBackend = rows.every((src) => src.targetServices === undefined);
    if (legacyBackend && legacyTargets.length > 0) mapped[0].targetServices = legacyTargets;
    return mapped;
  }

  const legacyUrl = view.proxyBaseUrl ?? "";
  const legacyNamespace = view.namespace ?? "";
  const legacyUsername = view.username ?? "";
  if (!view.configured && !legacyUrl && !legacyNamespace && !legacyUsername) return [blankSource()];
  return [
    {
      name: "",
      proxyBaseUrl: legacyUrl,
      namespace: legacyNamespace,
      username: legacyUsername,
      password: "",
      passwordConfigured: !!view.passwordConfigured,
      proxyTimeout: view.proxyTimeout ?? "",
      targetServices: legacyTargets,
    },
  ];
}

export function savedSourcesFromView(view: SyncConfigViewLike | null | undefined): SavedSourceSnapshot[] {
  if (!view) return [];
  const rows = view.sources ?? [];
  const mapped: SavedSourceSnapshot[] = rows.map((src) => ({
    id: src.id,
    proxyBaseUrl: normalizeBaseUrl(src.proxyBaseUrl ?? ""),
    namespace: (src.namespace ?? "").trim(),
    username: (src.username ?? "").trim(),
  }));
  if (mapped.length > 0) return mapped;
  if (!view.configured) return [];
  return [
    {
      id: 0,
      proxyBaseUrl: normalizeBaseUrl(view.proxyBaseUrl ?? ""),
      namespace: (view.namespace ?? "").trim(),
      username: (view.username ?? "").trim(),
    },
  ];
}

export function savedSourceFor(source: SyncSourceForm, saved: SavedSourceSnapshot[]): SavedSourceSnapshot | null {
  if (!source.id || source.id <= 0) return null;
  const hit = saved.filter((item) => item.id === source.id);
  return hit.length > 0 ? hit[0] : null;
}

export function dedupeTargets(names: string[]): string[] {
  const seen: string[] = [];
  names.forEach((raw) => {
    const name = raw.trim();
    if (!name) return;
    if (seen.includes(name)) return;
    seen.push(name);
  });
  return seen;
}

export function toggleTargetService(selected: string[], name: string): string[] {
  const trimmed = name.trim();
  if (!trimmed) return dedupeTargets(selected);
  const current = dedupeTargets(selected);
  if (current.includes(trimmed)) return current.filter((item) => item !== trimmed);
  return [...current, trimmed];
}

export function targetOwnerSource(sources: SyncSourceForm[], serviceName: string, exceptIndex?: number): number {
  const name = (serviceName ?? "").trim();
  if (!name) return -1;
  for (let index = 0; index < sources.length; index += 1) {
    if (exceptIndex !== undefined && index === exceptIndex) continue;
    if (dedupeTargets(sources[index].targetServices ?? []).includes(name)) return index;
  }
  return -1;
}

export function allSourceTargets(sources: SyncSourceForm[]): string[] {
  const result: string[] = [];
  (sources ?? []).forEach((source) => {
    dedupeTargets(source.targetServices ?? []).forEach((name) => {
      if (!result.includes(name)) result.push(name);
    });
  });
  return result;
}

export function sourcesTargetsUniqueError(sources: SyncSourceForm[]): string | null {
  const owners: { name: string; index: number }[] = [];
  for (let index = 0; index < sources.length; index += 1) {
    const targets = dedupeTargets(sources[index].targetServices ?? []);
    for (let t = 0; t < targets.length; t += 1) {
      const name = targets[t];
      const hit = owners.filter((item) => item.name === name);
      if (hit.length > 0) {
        return `目标服务 "${name}" 只能绑定一个同步源，已在同步源 #${hit[0].index + 1} 与同步源 #${index + 1} 中选中`;
      }
      owners.push({ name, index });
    }
  }
  return null;
}

export function targetListGrew(prev: string[], next: string[]): boolean {
  const previous = dedupeTargets(prev);
  return dedupeTargets(next).some((name) => !previous.includes(name));
}

export function missingTargetServices(selected: string[], known: string[]): string[] {
  const knownSet = known.map((item) => item.trim());
  return dedupeTargets(selected).filter((name) => !knownSet.includes(name));
}

export function isS3SkillStorageEnv(envJson?: string): boolean {
  if (!envJson || !envJson.trim()) return false;
  try {
    const parsed: unknown = JSON.parse(envJson);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return false;
    const value = (parsed as Record<string, unknown>).SKILL_STORAGE_TYPE;
    return typeof value === "string" && value.trim().toLowerCase() === "s3";
  } catch {
    return false;
  }
}

export function nonS3SelectedTargets(selected: string[], services: TargetServiceOption[]): string[] {
  const byName = new Map<string, TargetServiceOption>();
  for (const service of services) {
    if (!byName.has(service.k8sName)) byName.set(service.k8sName, service);
  }
  return dedupeTargets(selected).filter((name) => {
    const service = byName.get(name);
    return !!service && !isS3SkillStorageEnv(service.envJson);
  });
}

export function filterSyncCursorsBySkillName<T extends { skillName: string }>(
  rows: readonly T[],
  keyword: string,
): T[] {
  const needle = keyword.trim().toLowerCase();
  if (needle === "") return rows.slice();
  return rows.filter((row) => row.skillName.toLowerCase().includes(needle));
}

export function filterTargetServices<T extends TargetServiceOption>(services: T[], keyword: string): T[] {
  const needle = keyword.trim().toLowerCase();
  if (!needle) return services;
  return services.filter((service) => {
    const name = service.k8sName.toLowerCase();
    const display = (service.displayName ?? "").toLowerCase();
    return name.includes(needle) || display.includes(needle);
  });
}

export function validateSource(source: SyncSourceForm, isNew?: boolean): string | null {
  const baseUrl = normalizeBaseUrl(source.proxyBaseUrl);
  if (!baseUrl) return "proxyBaseUrl 不能为空";
  if (!/^https?:\/\//i.test(baseUrl)) return "proxyBaseUrl 必须以 http:// 或 https:// 开头";
  let host = "";
  try {
    host = new URL(baseUrl).host;
  } catch {
    return "proxyBaseUrl 不是合法 URL";
  }
  if (!host) return "proxyBaseUrl 缺少主机名";
  if (byteLength(baseUrl) > 512) return "proxyBaseUrl 不能超过 512 字节";

  const namespace = source.namespace.trim();
  if (namespace && !SKILL_SYNC_NAMESPACE_RE.test(namespace)) return "namespace 格式非法";

  const username = source.username.trim();
  if (!username) return "username 不能为空";
  if (byteLength(username) > 128) return "username 不能超过 128 字节";

  const requiresPassword = isNew === undefined ? isNewSource(source) : isNew;
  if (requiresPassword && !source.password.trim()) return "新同步源必须填写密码";
  if (byteLength(source.password) > 256) return "password 不能超过 256 字节";

  const timeout = source.proxyTimeout.trim();
  if (timeout) {
    const seconds = parseDurationSeconds(timeout);
    if (seconds === null || seconds <= 20) return "proxyTimeout 必须大于 20s";
  }
  return null;
}

export function sourcesUniqueError(sources: SyncSourceForm[]): string | null {
  const seen: { key: string; index: number }[] = [];
  for (let index = 0; index < sources.length; index += 1) {
    const source = sources[index];
    const baseUrl = normalizeBaseUrl(source.proxyBaseUrl);
    if (!baseUrl) continue;
    const namespace = source.namespace.trim() || "public";
    const key = `${baseUrl}|${namespace}`;
    const hit = seen.filter((item) => item.key === key);
    if (hit.length > 0) {
      return `同步源 #${index + 1}：与同步源 #${hit[0].index + 1} 的 proxyBaseUrl 与 namespace 重复`;
    }
    seen.push({ key, index });
  }
  return null;
}

export function validateSourceName(source: SyncSourceForm, index: number): string | null {
  const name = (source.name ?? "").trim();
  if (Array.from(name).length > SKILL_SYNC_SOURCE_NAME_LIMIT) {
    return `同步源 #${index + 1}：名称不能超过 ${SKILL_SYNC_SOURCE_NAME_LIMIT} 个字符`;
  }
  return null;
}

export function sourcesNameUniqueError(sources: SyncSourceForm[]): string | null {
  const seen: { name: string; index: number }[] = [];
  for (let index = 0; index < sources.length; index += 1) {
    const name = (sources[index].name ?? "").trim();
    if (!name) continue;
    const hit = seen.filter((item) => item.name === name);
    if (hit.length > 0) {
      return `同步源 #${index + 1}：名称 "${name}" 与同步源 #${hit[0].index + 1} 重复`;
    }
    seen.push({ name, index });
  }
  return null;
}

export function savedFormSourcesFromView(view: SyncConfigViewLike | null | undefined): SyncSourceForm[] {
  if (!view) return [];
  const rows = view.sources ?? [];
  if (rows.length > 0) return sourcesFromView(view);
  if (!view.configured) return [];
  return sourcesFromView(view);
}

export interface SingleSourceSavePlan {
  sources: SyncSourceForm[];
  index: number;
  isNew: boolean;
}

export function planSingleSourceSave(
  formSources: SyncSourceForm[],
  targetIndex: number,
  persistedSources: SyncSourceForm[],
): SingleSourceSavePlan | null {
  const target = formSources[targetIndex];
  if (!target) return null;
  const id = target.id && target.id > 0 ? target.id : 0;
  if (id) {
    const idx = persistedSources.findIndex((item) => item.id === id);
    if (idx >= 0) {
      const sources = persistedSources.slice();
      sources[idx] = target;
      return { sources, index: idx, isNew: false };
    }
  }
  return { sources: [...persistedSources, target], index: persistedSources.length, isNew: true };
}

export function validateSingleSourceSave(plan: SingleSourceSavePlan, configured = false): string | null {
  const sources = plan.sources ?? [];
  if (sources.length === 0) return "至少配置一个同步源";
  if (sources.length > SKILL_SYNC_SOURCE_LIMIT) return `最多配置 ${SKILL_SYNC_SOURCE_LIMIT} 个同步源`;
  const source = sources[plan.index];
  if (!source) return "同步源不存在";
  const nameErr = validateSourceName(source, plan.index);
  if (nameErr) return nameErr;
  const requiresPassword = isNewSource(source) || (!configured && !(source.id && source.id > 0));
  const err = validateSource(source, requiresPassword);
  if (err) return `同步源 #${plan.index + 1}：${err}`;
  const targets = dedupeTargets(source.targetServices ?? []);
  if (targets.length > SKILL_SYNC_TARGET_SERVICE_LIMIT) {
    return `同步源 #${plan.index + 1}：最多选择 ${SKILL_SYNC_TARGET_SERVICE_LIMIT} 个目标服务`;
  }
  const targetName = (source.name ?? "").trim();
  if (targetName) {
    for (let i = 0; i < sources.length; i += 1) {
      if (i === plan.index) continue;
      if ((sources[i].name ?? "").trim() === targetName) {
        return `同步源 #${plan.index + 1}：名称 "${targetName}" 与同步源 #${i + 1} 重复`;
      }
    }
  }
  const baseUrl = normalizeBaseUrl(source.proxyBaseUrl);
  if (baseUrl) {
    const namespace = source.namespace.trim() || "public";
    for (let i = 0; i < sources.length; i += 1) {
      if (i === plan.index) continue;
      const otherUrl = normalizeBaseUrl(sources[i].proxyBaseUrl);
      if (!otherUrl) continue;
      const otherNamespace = sources[i].namespace.trim() || "public";
      if (otherUrl === baseUrl && otherNamespace === namespace) {
        return `同步源 #${plan.index + 1}：与同步源 #${i + 1} 的 proxyBaseUrl 与 namespace 重复`;
      }
    }
  }
  for (let t = 0; t < targets.length; t += 1) {
    const targetNameValue = targets[t];
    for (let i = 0; i < sources.length; i += 1) {
      if (i === plan.index) continue;
      if (dedupeTargets(sources[i].targetServices ?? []).includes(targetNameValue)) {
        return `目标服务 "${targetNameValue}" 只能绑定一个同步源，已在同步源 #${i + 1} 与同步源 #${plan.index + 1} 中选中`;
      }
    }
  }
  return null;
}

export function validateSyncConfigForm(form: SyncConfigForm, configured = false): string | null {
  const sources = form.sources ?? [];
  if (sources.length === 0) return "至少配置一个同步源";
  if (sources.length > SKILL_SYNC_SOURCE_LIMIT) return `最多配置 ${SKILL_SYNC_SOURCE_LIMIT} 个同步源`;
  for (let index = 0; index < sources.length; index += 1) {
    const source = sources[index];
    const nameErr = validateSourceName(source, index);
    if (nameErr) return nameErr;
    const requiresPassword = isNewSource(source) || (!configured && !(source.id && source.id > 0));
    const err = validateSource(source, requiresPassword);
    if (err) return `同步源 #${index + 1}：${err}`;
  }
  const duplicateName = sourcesNameUniqueError(sources);
  if (duplicateName) return duplicateName;
  const duplicate = sourcesUniqueError(sources);
  if (duplicate) return duplicate;

  for (let index = 0; index < sources.length; index += 1) {
    const targets = dedupeTargets(sources[index].targetServices ?? []);
    if (targets.length === 0) return `同步源 #${index + 1}：至少选择一个目标服务`;
    if (targets.length > SKILL_SYNC_TARGET_SERVICE_LIMIT) {
      return `同步源 #${index + 1}：最多选择 ${SKILL_SYNC_TARGET_SERVICE_LIMIT} 个目标服务`;
    }
  }
  const duplicateTarget = sourcesTargetsUniqueError(sources);
  if (duplicateTarget) return duplicateTarget;
  return null;
}

export function buildConfigPayload(form: SyncConfigForm, view: SyncConfigViewLike): SkillSyncConfigPayloadLike {
  const sources: SkillSyncSourcePayloadLike[] = (form.sources ?? []).map((source) => {
    const item: SkillSyncSourcePayloadLike = {
      name: (source.name ?? "").trim(),
      proxyBaseUrl: source.proxyBaseUrl.trim(),
      namespace: source.namespace.trim(),
      username: source.username.trim(),
      password: source.password.trim() ? source.password : "",
      proxyTimeout: source.proxyTimeout.trim(),
      targetServices: dedupeTargets(source.targetServices ?? []),
    };
    if (source.id && source.id > 0) item.id = source.id;
    return item;
  });
  return {
    version: view.version,
    targetServices: allSourceTargets(form.sources ?? []),
    sources,
  };
}

export function buildVerifyPayload(source: SyncSourceForm): SkillSyncVerifyPayloadLike {
  const payload: SkillSyncVerifyPayloadLike = {
    proxyBaseUrl: source.proxyBaseUrl.trim(),
    namespace: source.namespace.trim(),
    username: source.username.trim(),
    password: source.password.trim() ? source.password : "",
    proxyTimeout: source.proxyTimeout.trim(),
  };
  if (source.id && source.id > 0) payload.sourceId = source.id;
  return payload;
}

export function canVerifySource(source: SyncSourceForm, saved: SavedSourceSnapshot | null): string | null {
  if (source.password.trim()) return null;
  if (!saved || !saved.id) return "新同步源需先填写密码后再验证";
  if (normalizeBaseUrl(source.proxyBaseUrl) !== saved.proxyBaseUrl) {
    return "proxyBaseUrl 与已保存的源不一致，需重新填写密码后验证";
  }
  if (source.username.trim() !== saved.username) {
    return "username 与已保存的源不一致，需重新填写密码后验证";
  }
  return null;
}

export function verifyPrecheckError(source: SyncSourceForm, saved: SavedSourceSnapshot | null): string | null {
  const invalid = validateSource(source, false);
  if (invalid) return invalid;
  return canVerifySource(source, saved);
}

export function verifyStatusLabel(status: string): string {
  const hit = VERIFY_STATUS_LABELS[status];
  return hit ?? "验证失败";
}

export function verifyBadge(result: SkillSyncVerifyResultLike): "ok" | "error" {
  return result.ok || result.status === "ok" ? "ok" : "error";
}

export function verifyResultText(result: SkillSyncVerifyResultLike): string {
  if (verifyBadge(result) === "ok") {
    const count = result.skillCount ?? 0;
    const duration = result.durationMs ?? 0;
    return `已验证 · 技能 ${count} 个 · ${duration}ms`;
  }
  const prefix = verifyStatusLabel(result.status);
  const message = (result.message ?? "").trim();
  if (!message) return prefix;
  if (message.startsWith(prefix)) return message;
  return `${prefix}：${message}`;
}

export function verifyStateText(state: SourceVerifyState | null | undefined): string {
  if (!state) return "";
  if (state.phase === "verifying") return "验证中…";
  if (state.phase === "idle") return state.dirty ? "表单已修改，请重新验证" : "";
  const base = state.notice ? state.notice : state.result ? verifyResultText(state.result) : "";
  if (!base) return "";
  if (state.stale) return `${base}（表单已修改，结果已过期）`;
  return base;
}

export function verifyStateTone(state: SourceVerifyState | null | undefined): "ok" | "error" | "pending" {
  if (!state) return "pending";
  if (state.phase !== "done") return "pending";
  if (state.notice) return "error";
  if (!state.result) return "pending";
  return verifyBadge(state.result);
}

export function passwordPlaceholder(configured: boolean, isNew = false): string {
  if (configured) return "已配置，留空不修改";
  return isNew ? "未配置，必填" : "未配置，首次保存必填";
}
