export const SKILL_SYNC_NAMESPACE_RE = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;

export const SKILL_SYNC_TARGET_SERVICE_LIMIT = 20;

export interface SyncConfigForm {
  proxyBaseUrl: string;
  namespace: string;
  username: string;
  password: string;
  proxyTimeout: string;
  targetServices: string[];
}

export interface SyncConfigViewLike {
  version: number;
}

export interface TargetServiceOption {
  k8sName: string;
  displayName?: string;
  status?: string;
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

export function targetListGrew(prev: string[], next: string[]): boolean {
  const previous = dedupeTargets(prev);
  return dedupeTargets(next).some((name) => !previous.includes(name));
}

export function missingTargetServices(selected: string[], known: string[]): string[] {
  const knownSet = known.map((item) => item.trim());
  return dedupeTargets(selected).filter((name) => !knownSet.includes(name));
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

export function validateSyncConfigForm(form: SyncConfigForm, configured: boolean): string | null {
  const baseUrl = form.proxyBaseUrl.trim().replace(/\/+$/, "");
  if (!baseUrl) return "proxyBaseUrl 不能为空";
  if (!/^https?:\/\//i.test(baseUrl)) return "proxyBaseUrl 必须以 http:// 或 https:// 开头";
  let host = "";
  try {
    host = new URL(baseUrl).host;
  } catch {
    return "proxyBaseUrl 不是合法 URL";
  }
  if (!host) return "proxyBaseUrl 缺少主机名";
  if (new TextEncoder().encode(baseUrl).length > 512) return "proxyBaseUrl 不能超过 512 字节";

  const namespace = form.namespace.trim();
  if (namespace && !SKILL_SYNC_NAMESPACE_RE.test(namespace)) return "namespace 格式非法";

  const username = form.username.trim();
  if (!username) return "username 不能为空";
  if (new TextEncoder().encode(username).length > 128) return "username 不能超过 128 字节";

  if (!configured && !form.password.trim()) return "首次保存必须填写密码";
  if (new TextEncoder().encode(form.password).length > 256) return "password 不能超过 256 字节";

  const timeout = form.proxyTimeout.trim();
  if (timeout) {
    const seconds = parseDurationSeconds(timeout);
    if (seconds === null || seconds <= 20) return "proxyTimeout 必须大于 20s";
  }

  const targets = dedupeTargets(form.targetServices ?? []);
  if (targets.length === 0) return "至少选择一个目标服务";
  if (targets.length > SKILL_SYNC_TARGET_SERVICE_LIMIT) {
    return `最多选择 ${SKILL_SYNC_TARGET_SERVICE_LIMIT} 个目标服务`;
  }
  return null;
}

export function buildConfigPayload(form: SyncConfigForm, view: SyncConfigViewLike) {
  return {
    proxyBaseUrl: form.proxyBaseUrl.trim(),
    namespace: form.namespace.trim(),
    username: form.username.trim(),
    password: form.password.trim() ? form.password : "",
    proxyTimeout: form.proxyTimeout.trim(),
    targetServices: dedupeTargets(form.targetServices ?? []),
    version: view.version,
  };
}

export function passwordPlaceholder(configured: boolean): string {
  return configured ? "已配置，留空不修改" : "未配置，首次保存必填";
}
