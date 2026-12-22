export const SKILL_SYNC_NAMESPACE_RE = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;

export interface SyncConfigForm {
  proxyBaseUrl: string;
  namespace: string;
  username: string;
  password: string;
  proxyTimeout: string;
}

export interface SyncConfigViewLike {
  version: number;
}

export type PinKind = "version" | "label";

export interface BindingRow {
  id?: number;
  serviceK8sName: string;
  skillNamespace: string;
  skillName: string;
  versionPin: string;
  labelPin: string;
  mode: string;
  enabled: boolean;
  note: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface BindingPayload {
  serviceK8sName: string;
  skillNamespace: string;
  skillName: string;
  versionPin: string;
  labelPin: string;
  mode: string;
  enabled: boolean;
  note: string;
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
  return null;
}

export function buildConfigPayload(form: SyncConfigForm, view: SyncConfigViewLike) {
  return {
    proxyBaseUrl: form.proxyBaseUrl.trim(),
    namespace: form.namespace.trim(),
    username: form.username.trim(),
    password: form.password.trim() ? form.password : "",
    proxyTimeout: form.proxyTimeout.trim(),
    version: view.version,
  };
}

export function emptyBindingRow(serviceK8sName: string): BindingRow {
  return {
    serviceK8sName,
    skillNamespace: "",
    skillName: "",
    versionPin: "",
    labelPin: "",
    mode: "dry-run",
    enabled: true,
    note: "",
  };
}

export function buildBindingsPayload(rows: BindingRow[], pinKinds: PinKind[]): BindingPayload[] {
  return rows.map((row, index) => {
    const kind = pinKinds[index];
    return {
      serviceK8sName: row.serviceK8sName.trim(),
      skillNamespace: row.skillNamespace.trim(),
      skillName: row.skillName.trim(),
      versionPin: kind === "label" ? "" : row.versionPin.trim(),
      labelPin: kind === "label" ? row.labelPin.trim() : "",
      mode: row.mode.trim() || "dry-run",
      enabled: row.enabled,
      note: row.note.trim(),
    };
  });
}

export function bindingsHaveApply(rows: { mode: string; enabled: boolean }[]): boolean {
  return rows.some((row) => row.mode === "apply" && row.enabled);
}

export function passwordPlaceholder(configured: boolean): string {
  return configured ? "已配置，留空不修改" : "未配置，首次保存必填";
}
