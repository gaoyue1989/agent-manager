// 平台 REST API 客户端（对齐 backend /api/v1 契约）
// M0 起新增 auth / console / admin 三组方法；401 统一跳 /login（非登录页）。
const BASE = process.env.NEXT_PUBLIC_API_URL || "/api/v1";

async function request<T = any>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(`${BASE}${path}`, { ...init, headers: { "Content-Type": "application/json", ...(init?.headers || {}) } });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) {
    if (res.status === 401 && typeof window !== "undefined" && !window.location.pathname.startsWith("/login")) {
      window.location.href = "/login";
    }
    throw new Error(body?.message || `HTTP ${res.status}`);
  }
  return body?.data as T;
}

async function requestRaw<T = any>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(`${BASE}${path}`, { ...init, headers: { "Content-Type": "application/json", ...(init?.headers || {}) } });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
  return body?.data as T;
}

async function upload<T = any>(path: string, file: File): Promise<T> {
  const fd = new FormData();
  fd.append("file", file);
  const res = await fetch(`${BASE}${path}`, { method: "POST", body: fd });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
  return body?.data as T;
}

export interface PackageRec { id: number; name: string; slug: string; version: string; description: string; refCount: number; fileCount: number; totalSize?: number; sourcePackageId?: number; checksum?: string; workspaceId?: number; isTemplate?: boolean; warningsJson?: string; createdAt: string; }
export interface PackageDetail { package: PackageRec; tree: any[]; agentsMd: string; }
export interface FileEntry { name: string; path: string; isDir: boolean; size?: number; readOnly?: boolean; children?: FileEntry[]; }
export interface PackageFileContent { path: string; size: number; binary: boolean; content?: string; }
export interface VersionUpsert { path: string; content: string; encoding?: string; }
export interface CreateVersionResult { package: PackageRec; warnings: string[]; }
export interface ServiceRec {
  id: number; k8sName: string; displayName: string; packageId: number; image: string;
  envJson: string; replicas: number; status: string; endpoint: string; clusterUrl: string;
  registeredName?: string; registeredVersion?: string; agentCardJson?: string;
  registeredAt?: string | null; createdAt: string;
  shortName?: string; skillsJson?: string; updatedAt?: string;
  workspaceId?: number; createdBy?: number; spec?: string; publicEndpoint?: boolean | null;
  // 服务级敏感键掩码视图（值永不回传，仅键名 + hasValue）
  envSecretKeys?: EnvSecretKey[];
}
export interface PodInfo { name: string; phase: string; ready: boolean; restarts: number; }
export interface ServiceEvent { id: number; fromStatus: string; toStatus: string; reason: string; createdAt: string; }
export interface ServiceDetail extends ServiceRec { pods?: PodInfo[]; events: ServiceEvent[]; }
export interface ImageOption { Image: string; Label: string }
// 平台默认配置（R3：仅作为发布/编辑 env 时的表单默认填入，不经 envFrom 注入、不影响存量服务）
export interface EnvSecretKey { key: string; hasValue: boolean; }
export interface PlatformConfigField {
  envKey: string; label: string; required: boolean; sensitive: boolean; multiline: boolean;
  placeholder?: string; hasValue: boolean; value?: string; updatedAt?: string;
}
export interface PlatformConfigGroup { name: string; title: string; fields: PlatformConfigField[]; }
export interface PlatformConfigView { groups: PlatformConfigGroup[]; updatedAt?: string; }
// ---- 工具调用观测（tool-call-observability-design）----
export interface ToolCallTotals { calls: number; errors: number; errorRate: number; toolKinds: number; serviceNum: number; }
export interface ToolCallToolRow { tool: string; calls: number; errors: number; }
export interface ToolCallServiceRow { service: string; name: string; status: string; calls: number; errors: number; hasData: boolean; }
export interface ToolCallTrendPoint { bucket: string; timestamp?: string; calls: number; errors: number; }
export interface ToolCallRecent { at: string; service: string; name: string; tool: string; sessionId: string; result: string; }
export interface ToolCallStatsView {
  range: string;
  totals: ToolCallTotals;
  byTool: ToolCallToolRow[];
  byService: ToolCallServiceRow[];
  trend: ToolCallTrendPoint[];
  recent: ToolCallRecent[];
}

// ---- 沙箱管理面（sandbox-pool-opensandbox-design §5/§6）----
// 池容量四键（上游 capacitySpec，int32 全必填；校验链 0 ≤ poolMin ≤ bufferMin ≤ bufferMax ≤ poolMax）
export interface SandboxCapacitySpec { bufferMin: number; bufferMax: number; poolMin: number; poolMax: number; }
// 池运行状态（上游 PoolResponse.status 仅 total/allocated/available/revision——d19：无 updated；
// 未 reconcile 时 status 缺失）
export interface SandboxPoolStatus { total?: number; allocated?: number; available?: number; revision?: string; }
// 建池技能同步三键（空 = 后端缺省：BASE_URL 按池名派生 / INTERVAL 1m / STORE_DIR 不注入）
export interface SandboxPoolSkillsyncInput { baseUrl?: string; interval?: string; storeDir?: string; }
// 平台侧池模板参数（后端 config 字段；外部创建的池无 config）
export interface SandboxPoolConfig {
  image: string; taskExecutorImage: string; execdImage: string;
  skillsync?: SandboxPoolSkillsyncInput; extraEnv?: { name: string; value: string }[];
  disableSyncd: boolean;
}
// 编辑池模板入参（全量替换语义；缺省字段 = 后端缺省回落）
export interface SandboxPoolTemplateInput {
  image?: string; taskExecutorImage?: string; execdImage?: string;
  skillsync?: SandboxPoolSkillsyncInput; extraEnv?: { name: string; value: string }[];
  disableSyncd?: boolean;
}
export interface SandboxPool {
  name: string; capacitySpec: SandboxCapacitySpec;
  status?: SandboxPoolStatus | null; createdAt?: string;
  config?: SandboxPoolConfig;
}
export interface SandboxSummary { pools: number; warmAvailable: number; allocated: number; runningSandboxes: number; }
// 上游 GET /v1/sandboxes 分页响应（d15：page/pageSize 语法）
export interface SandboxListPage {
  items: { id: string; status: { state: string }; metadata?: Record<string, string>; expiresAt?: string; createdAt?: string }[];
  pagination: { page: number; pageSize: number; totalItems: number; totalPages: number; hasNextPage: boolean };
}
// console 只读视图（§5.3 投影，无任何操作端点）
export interface SandboxInstance { id: string; state: string; service?: string; sessionId?: string; expiresAt?: string; createdAt?: string; }

// ---- 控制面拆分新增类型（M0–M8）----
export interface UserView { id: number; username: string; displayName: string; email?: string; role: "admin" | "user"; status: string; lastLoginAt?: string | null; workspaces?: WorkspaceBrief[]; }
export interface WorkspaceBrief { id: number; slug: string; name: string; role: string; }
export interface MeResponse { user: UserView; workspaces: WorkspaceBrief[]; }
export interface LoginResponse { token: string; user: UserView; workspaces: WorkspaceBrief[]; }
export interface MemorySupplyItem {
  serviceId: number; displayName: string; k8sName: string; status: string;
  provider: "openviking" | "local" | string;
  sessionCommit: boolean; knowledgeImport: boolean; sharedSkills: boolean; mcpSharedCtx: boolean;
  provisioned: boolean; openVikingUrl?: string;
}
export interface VikingFsEntry { uri: string; size: number; isDir: boolean; modTime?: string; abstract?: string; }
export interface WorkspaceAdminView {
  id: number; slug: string; name: string; description?: string; status: string;
  owner?: UserView | null; memberCount: number; agentCount: number;
  quota: Record<string, number | undefined>; createdAt: string;
}
export interface AgentListItem {
  id: number; displayName: string; k8sName: string; shortName: string; status: string;
  endpoint: string; model: string; version: string; replicas: number;
  cardSummary: { name: string; description: string }; updatedAt: string;
}
export interface ConsoleSummary {
  agents: { total: number; running: number; error: number; stopped: number };
  recentEvents: { id: number; reason: string; toStatus: string; displayName: string; serviceId: number; createdAt: string }[];
  todaySessions: null;
}
export type StructuredOutputMode = "always" | "without_tools" | "off";
export interface ModelConnectionView {
  id: number; workspaceId: number; name: string; provider: string; modelId: string; baseUrl: string;
  apiKeyMasked: string; temperature: number; maxTokens: number; timeoutSeconds: number;
  structuredOutputMode: StructuredOutputMode;
  status: string; lastTestedAt?: string | null; deliveryCount: number;
}
export interface RuntimeModel { id: string; name: string; source: string; modelId: string; baseUrl?: string; isDefault: boolean; delivered: boolean; }
export interface ModelConnUsageRow {
  serviceId: number; displayName: string; defaultConnectionName: string;
  connections: { connectionId: number; name: string; status: string; remoteModelId: string; error: string; syncedAt?: string | null }[];
  /** Agent 运行时 /models 实际清单（含存量/手动配置；null = 业务面拉取失败） */
  runtimeModels?: RuntimeModel[] | null;
}
export interface McpConnectorView {
  id: number; workspaceId: number; name: string; transport: string; endpoint: string;
  authType: string; timeoutSec: number; toolScope: string; permissions: string; directReturn: string;
  status: string; lastVerifyError?: string | null; lastVerifiedAt?: string | null; refCount: number;
}
export interface BuiltinPlatformDecl {
  server: string;
  tools: Record<string, string>;
}
export type ToolPerm = Record<string, string>;
export interface IntegrationView {
  id: number; workspaceId: number; memberServiceId: number; name: string; endpointUrl: string;
  askPolicy: string; remoteStreaming: boolean; authHeaderKey: string; enabled: boolean;
  referencedBy: number[];
}
export interface IntegrationCandidate {
  serviceId: number; displayName: string; shortName: string; k8sName: string;
  protocolEnabled: boolean; probe: "online" | "unreachable" | "skipped"; endpointUrl: string;
}
export interface ApiKeyView {
  id: number; name: string; keyPrefix: string; agentId?: number | null; agentName?: string;
  status: string; lastUsedAt?: string | null; expiresAt?: string | null; createdAt: string;
}
export interface MemberView {
  id: number; workspaceId: number; userId: number; role: string; createdAt: string;
  user?: UserView | null;
}
export interface SandboxFormPayload {
  enabled: boolean | null;
  image?: string;
  timeoutMinutes?: number;
  memoryMb?: number;
  cpuCount?: number;
  pool?: { poolMin: number; bufferMin: number; bufferMax: number; poolMax: number };
}
export interface MemoryFormPayload {
  provider: "" | "local" | "openviking";
  sessionCommit: boolean; knowledgeImport: boolean; sharedSkills: boolean; mcpSharedContext: boolean;
}
export interface AgentFormPayload {
  mode?: string; name: string; description?: string; image?: string;
  modelConnections: { connectionId: number; isDefault: boolean }[];
  prompt: string;
  skills: SkillRefPayload[];
  subAgents: { agent: string; role?: string; delegations?: string[]; endpoint?: string }[];
  mcpServers: { connectorId?: number; builtin?: string }[];
  sandbox?: SandboxFormPayload | null;
  memory?: MemoryFormPayload | null;
  spec: string; replicas: number; publicEndpoint?: boolean;
  remoteAuth?: Record<string, string>;
  importPackageId?: number;
  adoptServiceId?: number;
}
// 沙箱配置总览条目（GET /console/workspaces/:ws/sandbox，只读）
export interface SandboxItem {
  serviceId: number; displayName: string; k8sName: string; status: string;
  enabled: boolean; source: "env" | "package" | "default";
  packageDeclared?: boolean | null; envExplicit: boolean;
  image?: string; timeoutMinutes?: number; memoryMb?: number; cpuCount?: number;
}
export interface EditFormView {
  name: string; k8sName: string; description: string; image: string;
  modelConnections: { connectionId: number; isDefault: boolean }[];
  prompt: string; skills: SkillRefPayload[];
  subAgents: { agent: string; role?: string; delegations?: string[]; endpoint?: string }[];
  mcpServers: { connectorId?: number; builtin?: string }[];
  sandbox?: SandboxFormPayload | null;
  memory?: MemoryFormPayload | null;
  spec: string; replicas: number; publicEndpoint: boolean; version: string; packageId: number;
}
export interface AuditItem { time: string; actor: string; action: string; object: string; detail: string; }

// ---- Skill 中心（2026-10-19，设计 §6.3/§8.4）----
export interface SkillRec {
  id: number; workspaceId: number; name: string; displayName?: string; description: string;
  tagsJson: string; source: "market" | "zip" | "markdown"; sourceName?: string;
  latestVersionId: number; enabled: boolean; status: string; createdAt: string; updatedAt: string;
  refAgentCount?: number;
  latestPublish?: { versionId: number; version: string; publishedAt?: string | null } | null;
}
export interface SkillVersionRec {
  id: number; skillId: number; version: string; status: string; changelog?: string;
  createdAt: string;
}
export interface SkillDetail {
  skill: SkillRec; versions: SkillVersionRec[];
  referencingAgents: { id: number; displayName: string; k8sName?: string; status: string; packageVersion?: string; lockedVersion?: string }[];
}
export interface MarketSourceRec { id: number; key: string; name: string; type: string; enabled: boolean; sort: number; items: number; }
export interface MarketItemRec {
  id: number; sourceId: number; key: string; displayName: string; description: string;
  tagsJson: string; downloads: number; enabled: boolean;
  sourceKey: string; installedSkillId?: number; installedVersion?: string;
}
// SkillRefPayload 表单 Skill 勾选：source=skill（技能资产，skillId 必填）| package（历史：OAF 包）| l4
export interface SkillRefPayload {
  name: string; source: "skill" | "package" | "l4";
  skillId?: number; version?: string; packageId?: number;
}
export interface SkillUsageRef {
  name: string; declared: boolean; declaredVersion?: string;
  matchedSkillId?: number; matchedVersion?: string; matchedSource?: string; matchedAssetName?: string;
}
export interface SkillUsageItem {
  agentId: number; agentName: string; k8sName: string; status: string;
  packageId: number; packageVersion: string; skillCount: number; skills: SkillUsageRef[];
  packageGeneratedAt?: string | null;
}
export interface SkillUsageDetailItem extends SkillUsageRef {
  packagePath: string; description: string; issues: string[];
}
export interface SkillUsageDetail { agent: SkillUsageItem; items: SkillUsageDetailItem[]; }

// ---- 跨集群导出（设计 §9；实际路由挂 /api/v1/console 前缀，契约 §4-D3）----
// 发布标记（export_package_marks 行视图；marker = {包版本}-e{序号}；后端另含 id/serviceId/createdBy，此处取展示子集）
export interface ExportMark { marker: string; checksum: string; packageVersion: string; fileCount: number; status: string; createdAt: string; }
// 包文件行（backend ExportPackageFileView：binary=true 时 content 缺省，引导走既有下载端点）
export interface ExportPackageFileInfo { path: string; size?: number; binary?: boolean; readOnly?: boolean; encoding?: string; content?: string; }
// 导出包编辑器数据（backend ExportPackageView：源包 + 草稿叠加后的有效文件视图；draft = 未冻结草稿标记）
export interface ExportPackagePreview {
  package: { packageId?: number; slug?: string; version?: string; checksum?: string };
  files: ExportPackageFileInfo[];
  draft?: ExportMark | null;
}
// 导出预填（backend service.ExportPreview，契约 §4.1：源包、现 env 掩码视图、空间默认值掩码、
// 镜像白名单、派生键预览、L1 锁定键）
// 注意：baseImageWhitelist 为 service.ImageOption（小写 image/label），与 legacy /images 端点的
// ImageOption（大写 Image/Label）字段名不同——同形异构，勿混用
export interface ExportPreview {
  service: { id: number; displayName?: string; k8sName?: string; shortName?: string; replicas?: number };
  package: { packageId?: number; slug?: string; version?: string; checksum?: string };
  marks: ExportMark[];
  // serviceEnv：现 env 掩码视图（仅 hasValue/sensitive，值永不回传）
  serviceEnv?: Record<string, { hasValue: boolean; sensitive: boolean }>;
  runtimeDefaults?: Record<string, RuntimeDefaultEntry>;
  baseImageWhitelist: { image: string; label?: string }[];
  derivedPreview?: { checkpointDB: string; redisPrefix: string; oafImageRef?: string };
  lockedKeys: string[];
}
// 导出单状态视图（values/manifest 明文永不回显，仅下载端点交付——契约 §4.3）
export interface ExportOrderView {
  id: number; status: string; oafImageRef?: string; oafImageDigest?: string;
  error?: string; itsmTicketId?: string; createdAt: string; updatedAt: string;
}
// 导出单列表行（backend ExportOrderListItem，issue #216 导出记录区；marker 自请求快照解析）
export interface ExportOrderListItem {
  id: number; orderNo: string; status: string; marker: string; baseImage?: string;
  oafImageRef?: string; oafImageDigest?: string; itsmTicketId?: string; error?: string;
  createdBy: string; createdAt: string; updatedAt: string;
}
// 运行时默认单条视图（backend RuntimeDefaultEntry：非敏感键回 value；敏感键 value 恒缺省，
// hasValue 标记是否已配置——三态保存与「已配置」占位以此为准）
export interface RuntimeDefaultEntry { value?: string; hasValue?: boolean; sensitive: boolean; category: string; }

export interface SkillSyncSourceView {
  id: number; name: string; proxyBaseUrl: string; namespace: string; username: string;
  passwordConfigured: boolean; proxyTimeout: string; sortOrder: number;
  targetServices: string[];
}
export interface SkillSyncSourceInput {
  id?: number; name: string; proxyBaseUrl: string; namespace: string; username: string;
  password: string; proxyTimeout: string; targetServices: string[];
}
export interface SkillSyncConfigView {
  configured: boolean; sources?: SkillSyncSourceView[];
  proxyBaseUrl: string; namespace: string; username: string;
  passwordConfigured: boolean; proxyTimeout: string; targetServices: string[]; version: number;
  updatedBy?: string; updatedAt?: string;
}
export interface SkillSyncConfigInput {
  sources?: SkillSyncSourceInput[]; targetServices: string[]; version: number;
  proxyBaseUrl?: string; namespace?: string; username?: string;
  password?: string; proxyTimeout?: string;
}
export type SkillSyncVerifyStatus =
  "ok" | "auth_failed" | "config_error" | "not_found" | "timeout" | "network_error" | "upstream_error";
export interface SkillSyncVerifyPayload {
  sourceId?: number; proxyBaseUrl: string; namespace: string;
  username: string; password: string; proxyTimeout: string;
}
export interface SkillSyncVerifyResult {
  ok: boolean; status: SkillSyncVerifyStatus; message: string; skillCount: number;
  durationMs: number; httpStatus: number; upstreamCode: string; checkedAt: string;
}
export interface SkillSyncTargetsView {
  schemaVersion: number; generatedAt: string;
  targets: { service: string; shortName: string; baseUrl: string; storageType: string; syncEnabled: boolean }[];
}
export interface SkillSyncCursorRow {
  source?: number; namespace: string; skillName: string; target: string; state: string;
  resolvedVersion: string; appliedVersion: string; appliedName: string; updatedAt: string;
}

export const api = {
  // 包
  listPackages: (keyword = "", slug = "") =>
    request<PackageRec[]>(`/packages?keyword=${encodeURIComponent(keyword)}&slug=${encodeURIComponent(slug)}`),
  getPackage: (id: number) => request<PackageDetail>(`/packages/${id}`),
  deletePackage: (id: number) => request(`/packages/${id}`, { method: "DELETE" }),
  uploadPackage: (file: File, workspaceId?: number) => {
    if (!workspaceId || workspaceId <= 0) return upload<PackageRec>(`/packages`, file);
    const fd = new FormData();
    fd.append("file", file);
    fd.append("workspaceId", String(workspaceId));
    return fetch(`${BASE}/packages`, { method: "POST", body: fd }).then(async (res) => {
      const body = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
      return body?.data as PackageRec;
    });
  },
  getPackageFile: (id: number, path: string) =>
    request<PackageFileContent>(`/packages/${id}/files?path=${encodeURIComponent(path)}`),
  downloadPackageFile: (id: number, path: string) =>
    `${BASE}/packages/${id}/files/download?path=${encodeURIComponent(path)}`,
  downloadPackage: (id: number) => `${BASE}/packages/${id}/download`,
  createPackageVersion: (id: number, body: { upserts?: VersionUpsert[]; deletes?: string[]; expectedBaseChecksum?: string }) =>
    request<CreateVersionResult>(`/packages/${id}/versions`, { method: "POST", body: JSON.stringify(body) }),
  setPackageTemplate: (id: number, isTemplate: boolean) =>
    request(`/packages/${id}/template`, { method: "PATCH", body: JSON.stringify({ isTemplate }) }),
  // 镜像
  listImages: () => request<ImageOption[]>(`/images`),
  // 服务
  listServices: (status = "", keyword = "", packageId = 0, workspaceId = 0) =>
    request<(ServiceRec & { pods?: PodInfo[] })[]>(`/services?status=${status}&keyword=${encodeURIComponent(keyword)}&packageId=${packageId}&workspaceId=${workspaceId}`),
  listServicesPage: (opts: { status?: string; keyword?: string; packageId?: number; workspaceId?: number; page?: number; pageSize?: number } = {}) => {
    const q = new URLSearchParams({
      status: opts.status ?? "",
      keyword: opts.keyword ?? "",
      packageId: String(opts.packageId ?? 0),
      workspaceId: String(opts.workspaceId ?? 0),
      page: String(opts.page ?? 1),
      pageSize: String(opts.pageSize ?? 20),
    });
    return request<{ items: (ServiceRec & { pods?: PodInfo[] })[]; total: number; page: number; pageSize: number }>(`/services?${q.toString()}`);
  },
  getService: (id: number) => request<ServiceDetail>(`/services/${id}`),
  publish: (body: { packageId: number; name?: string; image?: string; env?: Record<string, string>; secretKeys?: string[]; replicas?: number; workspaceId?: number }) =>
    request<ServiceRec>(`/services`, { method: "POST", body: JSON.stringify(body) }),
  updateEnv: (id: number, env: Record<string, string>, secretKeys?: string[]) =>
    request<ServiceRec>(`/services/${id}/env`, { method: "PATCH", body: JSON.stringify({ env, secretKeys }) }),
  // 平台默认配置
  getPlatformConfig: () => request<PlatformConfigView>(`/platform-config`),
  getPlatformDefaults: () => request<{ values: Record<string, string> }>(`/platform-config/defaults`),
  updatePlatformConfig: (values: Record<string, string>) =>
    request<PlatformConfigView>(`/platform-config`, { method: "PUT", body: JSON.stringify({ values }) }),
  republish: (id: number, opt: { packageId?: number } = {}) =>
    request<ServiceRec>(`/services/${id}/republish`, { method: "POST", body: JSON.stringify(opt) }),
  startAgain: (id: number) => request<ServiceRec>(`/services/${id}/publish`, { method: "POST" }),
  unpublish: (id: number) => request<ServiceRec>(`/services/${id}/unpublish`, { method: "POST" }),
  reregister: (id: number) => request<ServiceRec>(`/services/${id}/register`, { method: "POST" }),
  deleteService: (id: number) => request(`/services/${id}`, { method: "DELETE" }),

  // ---- 认证（M0）----
  auth: {
    login: (username: string, password: string) =>
      requestRaw<LoginResponse>(`/auth/login`, { method: "POST", body: JSON.stringify({ username, password }) }),
    logout: () => requestRaw(`/auth/logout`, { method: "POST" }),
    me: () => requestRaw<MeResponse>(`/auth/me`),
  },

  // ---- 用户侧 console（M2–M8；workspace 以 :ws 路径段指定）----
  console: {
    summary: (ws: number | string) => request<ConsoleSummary>(`/console/workspaces/${ws}/summary`),
    // 工具调用观测面板（工作空间范围；观测栈不可达 → 503，错误消息直接展示）
    toolCalls: (ws: number | string, range = "24h") =>
      request<ToolCallStatsView>(`/console/workspaces/${ws}/observability/tool-calls?range=${encodeURIComponent(range)}`),
    // 沙箱配置总览（只读；修改入口在 Agent 编辑页沙箱区块）
    sandbox: (ws: number | string, keyword = "") =>
      request<SandboxItem[]>(`/console/workspaces/${ws}/sandbox?keyword=${encodeURIComponent(keyword)}`),
    // 沙箱实例（只读，§6.2）：本工作空间各服务在 opensandbox 的沙箱实例（metadata.service 过滤）
    sandboxes: {
      list: (ws: number | string) => request<SandboxInstance[]>(`/console/workspaces/${ws}/sandboxes`),
    },
    agents: (ws: number | string, status = "", keyword = "") =>
      request<AgentListItem[]>(`/console/workspaces/${ws}/agents?status=${encodeURIComponent(status)}&keyword=${encodeURIComponent(keyword)}`),
    agentDetail: (ws: number | string, id: number) => request<ServiceDetail>(`/console/workspaces/${ws}/agents/${id}`),
    agentPods: (ws: number | string, id: number) => request<PodInfo[]>(`/console/workspaces/${ws}/agents/${id}`),
    agentAction: (ws: number | string, id: number, action: "publish" | "unpublish" | "republish" | "register", opt?: object) =>
      request<ServiceRec>(`/console/workspaces/${ws}/agents/${id}/${action}`,
        { method: "POST", body: opt ? JSON.stringify(opt) : undefined }),
    deleteAgent: (ws: number | string, id: number) => request(`/console/workspaces/${ws}/agents/${id}`, { method: "DELETE" }),
    agentVersions: (ws: number | string, id: number) =>
      request<(PackageRec & { current: boolean })[]>(`/console/workspaces/${ws}/agents/${id}/versions`),
    upgradeVersion: (ws: number | string, id: number, pkgId: number) =>
      request<ServiceRec>(`/console/workspaces/${ws}/agents/${id}/versions/${pkgId}/upgrade`, { method: "POST" }),
    templates: (ws: number | string) => request<PackageRec[]>(`/console/workspaces/${ws}/templates`),
    createAgent: (ws: number | string, form: AgentFormPayload) =>
      requestRaw<{ service: ServiceRec; package: PackageRec }>(`/console/workspaces/${ws}/agents`, { method: "POST", body: JSON.stringify(form) }),
    updateAgent: (ws: number | string, id: number, form: AgentFormPayload) =>
      requestRaw<{ service: ServiceRec; package: PackageRec }>(`/console/workspaces/${ws}/agents/${id}`, { method: "PUT", body: JSON.stringify(form) }),
    editForm: (ws: number | string, id: number) => request<EditFormView>(`/console/workspaces/${ws}/agents/${id}/edit-form`),
    previewAgentName: (ws: number | string, name: string) =>
      request<{ agentKey: string; slug: string; k8sName: string; conflict: boolean }>(`/console/workspaces/${ws}/agents/preview-name?name=${encodeURIComponent(name)}`),
    modelConnections: {
      list: (ws: number | string) => request<ModelConnectionView[]>(`/console/workspaces/${ws}/model-connections`),
      create: (ws: number | string, body: object) =>
        requestRaw<ModelConnectionView>(`/console/workspaces/${ws}/model-connections`, { method: "POST", body: JSON.stringify(body) }),
      patch: (ws: number | string, id: number, body: object) =>
        request<ModelConnectionView>(`/console/workspaces/${ws}/model-connections/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
      remove: (ws: number | string, id: number) => request(`/console/workspaces/${ws}/model-connections/${id}`, { method: "DELETE" }),
      test: (ws: number | string, id: number) =>
        request<{ ok: boolean; latencyMs: number; error?: string }>(`/console/workspaces/${ws}/model-connections/${id}/test`, { method: "POST" }),
      deliver: (ws: number | string, id: number, serviceId: number) =>
        requestRaw<unknown>(`/console/workspaces/${ws}/model-connections/${id}/deliver`, { method: "POST", body: JSON.stringify({ serviceId }) }),
      usage: (ws: number | string) => request<ModelConnUsageRow[]>(`/console/workspaces/${ws}/model-connections/usage`),
      agentModels: (ws: number | string, serviceId: number) =>
        request<{ default_model?: string; models: { id: string; name?: string; model_id?: string }[] }>(`/console/workspaces/${ws}/model-connections/models?serviceId=${serviceId}`),
    },
    tools: {
      list: (ws: number | string) => request<McpConnectorView[]>(`/console/workspaces/${ws}/tools`),
      builtinPlatform: (ws: number | string) =>
        request<BuiltinPlatformDecl>(`/console/workspaces/${ws}/tools/builtin-platform`),
      create: (ws: number | string, body: object) =>
        requestRaw<McpConnectorView>(`/console/workspaces/${ws}/tools`, { method: "POST", body: JSON.stringify(body) }),
      patch: (ws: number | string, id: number, body: object) =>
        request<McpConnectorView>(`/console/workspaces/${ws}/tools/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
      verify: (ws: number | string, id: number) =>
        request<{ ok: boolean; toolCount: number; tools: { name: string; description: string }[]; latencyMs: number; error?: string }>(`/console/workspaces/${ws}/tools/${id}/verify`, { method: "POST" }),
      remove: (ws: number | string, id: number) => request(`/console/workspaces/${ws}/tools/${id}`, { method: "DELETE" }),
    },
    integrations: {
      list: (ws: number | string) => request<{ relations: IntegrationView[]; candidates: IntegrationCandidate[] }>(`/console/workspaces/${ws}/integrations`),
      create: (ws: number | string, body: object) =>
        requestRaw<IntegrationView>(`/console/workspaces/${ws}/integrations`, { method: "POST", body: JSON.stringify(body) }),
      patch: (ws: number | string, id: number, body: object) =>
        request<IntegrationView>(`/console/workspaces/${ws}/integrations/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
      remove: (ws: number | string, id: number) => request(`/console/workspaces/${ws}/integrations/${id}`, { method: "DELETE" }),
    },
    apiKeys: {
      list: (ws: number | string, agentId = 0) =>
        request<ApiKeyView[]>(`/console/workspaces/${ws}/api-keys${agentId ? `?agentId=${agentId}` : ""}`),
      create: (ws: number | string, body: { name: string; agentId?: number; expiresInDays?: number }) =>
        requestRaw<{ id: number; name: string; keyPrefix: string; plaintext: string }>(`/console/workspaces/${ws}/api-keys`, { method: "POST", body: JSON.stringify(body) }),
      revoke: (ws: number | string, id: number) => request(`/console/workspaces/${ws}/api-keys/${id}`, { method: "DELETE" }),
    },
    // OpenViking 记忆访问凭证自助签发（userId 固定当前登录人，无法签发他人）
    issueMemoryKey: (ws: number | string, sid: number) =>
      request<{ userKey: string; openVikingUrl: string; userId: string }>(
        `/console/workspaces/${ws}/agents/${sid}/memory-keys`, { method: "POST" }),
    // 记忆供给聚合总览 + 记忆浏览只读代理（viking://~/ 本人空间）
    memorySupply: (ws: number | string, keyword = "") =>
      request<MemorySupplyItem[]>(`/console/workspaces/${ws}/memory-supply${keyword ? `?keyword=${encodeURIComponent(keyword)}` : ""}`),
    memoryFiles: (ws: number | string, sid: number, action: "list" | "read", uri: string) =>
      request<unknown>(`/console/workspaces/${ws}/agents/${sid}/memory-files?action=${action}&uri=${encodeURIComponent(uri)}`),
    members: {
      list: (ws: number | string) => request<MemberView[]>(`/console/workspaces/${ws}/members`),
      invite: (ws: number | string, userId: number, role: string) =>
        requestRaw<MemberView>(`/console/workspaces/${ws}/members`, { method: "POST", body: JSON.stringify({ userId, role }) }),
      patchRole: (ws: number | string, userId: number, role: string) =>
        request(`/console/workspaces/${ws}/members/${userId}`, { method: "PATCH", body: JSON.stringify({ role }) }),
      remove: (ws: number | string, userId: number) => request(`/console/workspaces/${ws}/members/${userId}`, { method: "DELETE" }),
      invitable: (ws: number | string) => request<UserView[]>(`/console/workspaces/${ws}/invitable-users`),
    },
    // 空间技能清单（OAF 包配置技能聚合：frontmatter skills 声明 + 包内 skills/ 目录）
    // issues：目录合规问题（issue #163，与包上传 warnings 同口径；缺省 = 合规）
    spaceSkills: (ws: number | string, keyword = "") =>
      request<{ name: string; description: string; packageId: number; packageSlug: string; packageVersion: string; workspaceId: number; declared: boolean; issues?: string[]; usedBy: string[] }[]>(
        `/console/workspaces/${ws}/skills?keyword=${encodeURIComponent(keyword)}`),
    // ---- Skill 中心（2026-10-19）：技能资产 CRUD + 版本管理 + 市场 + Agent 使用情况 ----
    skillCenter: {
      list: (ws: number | string, keyword = "") =>
        request<SkillRec[]>(`/console/workspaces/${ws}/skill-center?keyword=${encodeURIComponent(keyword)}`),
      createMarkdown: (ws: number | string, body: { name: string; displayName?: string; description: string; tags?: string[]; content: string; publishNow?: boolean }) =>
        requestRaw<SkillRec>(`/console/workspaces/${ws}/skill-center`, { method: "POST", body: JSON.stringify(body) }),
      uploadZip: (ws: number | string, file: File, meta?: { name?: string; displayName?: string; description?: string; tags?: string; publishNow?: boolean }) => {
        const fd = new FormData();
        fd.append("file", file);
        if (meta?.name) fd.append("name", meta.name);
        if (meta?.displayName) fd.append("displayName", meta.displayName);
        if (meta?.description) fd.append("description", meta.description);
        if (meta?.tags) fd.append("tags", meta.tags);
        fd.append("publishNow", String(meta?.publishNow ?? false));
        return fetch(`${BASE}/console/workspaces/${ws}/skill-center/upload`, { method: "POST", body: fd })
          .then(async (res) => {
            const body = await res.json().catch(() => ({}));
            if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
            return body?.data as { skill: SkillRec; warnings: string[] };
          });
      },
      detail: (ws: number | string, id: number) => request<SkillDetail>(`/console/workspaces/${ws}/skill-center/${id}`),
      patch: (ws: number | string, id: number, body: { displayName?: string; description?: string; tags?: string[]; content?: string }) =>
        request<SkillRec>(`/console/workspaces/${ws}/skill-center/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
      enable: (ws: number | string, id: number, on: boolean) =>
        request<SkillRec>(`/console/workspaces/${ws}/skill-center/${id}/${on ? "enable" : "disable"}`, { method: "POST" }),
      remove: (ws: number | string, id: number) => request(`/console/workspaces/${ws}/skill-center/${id}`, { method: "DELETE" }),
      versions: (ws: number | string, id: number) =>
        request<SkillVersionRec[]>(`/console/workspaces/${ws}/skill-center/${id}/versions`),
      createVersion: (ws: number | string, id: number, body: { baseVersionId: number; version?: string; changelog?: string }) =>
        requestRaw<SkillVersionRec>(`/console/workspaces/${ws}/skill-center/${id}/versions`, { method: "POST", body: JSON.stringify(body) }),
      versionAction: (ws: number | string, id: number, vid: number, action: "publish" | "offline" | "reline") =>
        request<SkillVersionRec>(`/console/workspaces/${ws}/skill-center/${id}/versions/${vid}/${action}`, { method: "POST" }),
      versionDownload: (ws: number | string, id: number, vid: number) =>
        `${BASE}/console/workspaces/${ws}/skill-center/${id}/versions/${vid}/download`,
      versionContent: (ws: number | string, id: number, vid: number) =>
        request<{ content: string }>(`/console/workspaces/${ws}/skill-center/${id}/versions/${vid}/content`),
      updateVersionContent: (ws: number | string, id: number, vid: number, body: { content: string; changelog?: string }) =>
        request<SkillVersionRec>(`/console/workspaces/${ws}/skill-center/${id}/versions/${vid}/content`, { method: "PUT", body: JSON.stringify(body) }),
      uploadVersionZip: (ws: number | string, id: number, vid: number, file: File, changelog?: string) => {
        const fd = new FormData();
        fd.append("file", file);
        if (changelog) fd.append("changelog", changelog);
        return fetch(`${BASE}/console/workspaces/${ws}/skill-center/${id}/versions/${vid}/upload`, { method: "POST", body: fd })
          .then(async (res) => {
            const body = await res.json().catch(() => ({}));
            if (!res.ok) throw new Error(body?.message || `HTTP ${res.status}`);
            return body?.data as { version: SkillVersionRec; warnings: string[] };
          });
      },
    },
    skillMarket: {
      sources: (ws: number | string) => request<MarketSourceRec[]>(`/console/workspaces/${ws}/skill-market/sources`),
      items: (ws: number | string, source = "", keyword = "") =>
        request<MarketItemRec[]>(`/console/workspaces/${ws}/skill-market?source=${encodeURIComponent(source)}&keyword=${encodeURIComponent(keyword)}`),
      install: (ws: number | string, source: string, key: string) =>
        requestRaw<SkillRec>(`/console/workspaces/${ws}/skill-market/${encodeURIComponent(source)}/${encodeURIComponent(key)}/install`, { method: "POST" }),
    },
    skillUsages: {
      list: (ws: number | string, keyword = "") =>
        request<SkillUsageItem[]>(`/console/workspaces/${ws}/skill-usages?keyword=${encodeURIComponent(keyword)}`),
      detail: (ws: number | string, agentId: number) =>
        request<SkillUsageDetail>(`/console/workspaces/${ws}/skill-usages/${agentId}`),
    },
    // 空间包（import 模式数据源：公共包 + 本空间包，决议 7）
    packages: (ws: number | string, keyword = "") =>
      request<PackageRec[]>(`/console/workspaces/${ws}/packages?keyword=${encodeURIComponent(keyword)}`),
    uploadPackage: (ws: number | string, file: File) => {
      const fd = new FormData();
      fd.append("file", file);
      return fetch(`${BASE}/console/workspaces/${ws}/packages`, { method: "POST", body: fd })
        .then(async (res) => {
          const body = await res.json().catch(() => ({}));
          if (!res.ok) {
            if (res.status === 401 && typeof window !== "undefined" && !window.location.pathname.startsWith("/login")) {
              window.location.href = "/login";
            }
            throw new Error(body?.message || `HTTP ${res.status}`);
          }
          return body?.data as PackageRec;
        });
    },
    // 镜像列表（console 用户不可调 legacy /images——AUTH_TOKEN 组；console 端点 JWT 可读）
    images: () => request<ImageOption[]>(`/console/images`),
  },

  // ---- 跨集群导出（2026-10，设计 §9；/console 前缀见契约 §4）----
  workspaceConfig: {
    // 运行时默认（敏感键掩码视图；PUT 三态：非空=设置、空串=删除、缺失=不变）
    runtimeDefaults: (ws: number | string) =>
      request<Record<string, RuntimeDefaultEntry>>(`/console/workspaces/${ws}/config/runtime-defaults`),
    updateRuntimeDefaults: (ws: number | string, values: Record<string, string>) =>
      request(`/console/workspaces/${ws}/config/runtime-defaults`, { method: "PUT", body: JSON.stringify({ values }) }),
  },
  exportOrders: {
    // 导出预填（锁定键/白名单/派生键/现 env 掩码）
    preview: (ws: number | string, id: number) =>
      request<ExportPreview>(`/console/workspaces/${ws}/agents/${id}/export/preview`),
    packageTree: (ws: number | string, id: number) =>
      request<ExportPackagePreview>(`/console/workspaces/${ws}/agents/${id}/export/package`),
    saveFile: (ws: number | string, id: number, body: { path: string; content: string }) =>
      request(`/console/workspaces/${ws}/agents/${id}/export/package/file`, { method: "PUT", body: JSON.stringify(body) }),
    mark: (ws: number | string, id: number) =>
      request<ExportMark>(`/console/workspaces/${ws}/agents/${id}/export/package/mark`, { method: "POST" }),
    marks: (ws: number | string, id: number) =>
      request<ExportMark[]>(`/console/workspaces/${ws}/agents/${id}/export/package/marks`),
    create: (ws: number | string, id: number, body: { marker: string; baseImage: string; chartVersion?: string; env?: Record<string, string>; secretKeys?: string[]; replicas?: number }) =>
      request<ExportOrderView>(`/console/workspaces/${ws}/agents/${id}/export`, { method: "POST", body: JSON.stringify(body) }),
    // 导出单列表（本服务全部导出单，id 倒序——导出记录区，issue #216）
    list: (ws: number | string, id: number) =>
      request<ExportOrderListItem[]>(`/console/workspaces/${ws}/agents/${id}/export/orders`),
    get: (orderId: number) => request<ExportOrderView>(`/console/exports/${orderId}`),
    // 下载走 <a href> 直链：JWT 经 httpOnly cookie oaf_session，与 downloadPackage 同模式
    downloadValues: (orderId: number) => `${BASE}/console/exports/${orderId}/values.yaml`,
    downloadManifest: (orderId: number) => `${BASE}/console/exports/${orderId}/manifest.json`,
    // 人工推进状态（v1：built→approving→approved→deploying→deployed + 非终态→failed/cancelled）
    advance: (orderId: number, body: { status: string; itsmTicketId?: string }) =>
      request(`/console/exports/${orderId}/status`, { method: "POST", body: JSON.stringify(body) }),
  },

  // ---- 运维侧 admin（M1；JWT-admin 或 AUTH_TOKEN）----
  admin: {
    listWorkspaces: () => request<WorkspaceAdminView[]>(`/admin/workspaces`),
    createWorkspace: (body: { name: string; description?: string; ownerUserId?: number; quota?: object }) =>
      requestRaw<WorkspaceAdminView>(`/admin/workspaces`, { method: "POST", body: JSON.stringify(body) }),
    patchWorkspace: (id: number, body: object) =>
      request<WorkspaceAdminView>(`/admin/workspaces/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
    deleteWorkspace: (id: number) => request(`/admin/workspaces/${id}`, { method: "DELETE" }),
    workspaceAgents: (id: number) => request<(ServiceRec & { pods?: PodInfo[] })[]>(`/admin/workspaces/${id}/agents`),
    bind: (id: number, serviceId: number) =>
      request<ServiceRec>(`/admin/workspaces/${id}/bind`, { method: "POST", body: JSON.stringify({ serviceId }) }),
    addMember: (id: number, userId: number, role: string) =>
      requestRaw(`/admin/workspaces/${id}/members`, { method: "POST", body: JSON.stringify({ userId, role }) }),
    listUsers: () => request<UserView[]>(`/admin/users`),
    createUser: (body: { username: string; password: string; displayName?: string; role?: string }) =>
      requestRaw<UserView>(`/admin/users`, { method: "POST", body: JSON.stringify(body) }),
    patchUser: (id: number, body: { role?: string; status?: string; password?: string }) =>
      request<UserView>(`/admin/users/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
    auditLogs: (page = 1, size = 50) =>
      request<{ items: AuditItem[]; total: number }>(`/admin/audit-logs?page=${page}&size=${size}`),
    // OpenViking 记忆访问凭证代签发（为任意平台用户；明文一次性返回）
    issueMemoryKey: (sid: number, userId: string) =>
      request<{ userKey: string }>(`/admin/services/${sid}/memory-keys`,
        { method: "POST", body: JSON.stringify({ userId }) }),
    // 记忆供给聚合总览（全平台）
    memorySupply: (keyword = "") =>
      request<MemorySupplyItem[]>(`/admin/memory-supply${keyword ? `?keyword=${encodeURIComponent(keyword)}` : ""}`),
    // 工具调用观测面板（全平台范围）
    toolCalls: (range = "24h") =>
      request<ToolCallStatsView>(`/admin/observability/tool-calls?range=${encodeURIComponent(range)}`),
    // ---- 沙箱管理面（§6.1；错误映射：未配置 503 / 501→503 / 401→502 / 429、5xx 透传）----
    sandboxes: {
      summary: () => request<SandboxSummary>(`/admin/sandboxes/summary`),
      listPools: () => request<{ items: SandboxPool[] }>(`/admin/sandboxes/pools`),
      createPool: (body: { name: string; image?: string; taskExecutorImage?: string; execdImage?: string;
        capacitySpec: SandboxCapacitySpec; skillsync?: SandboxPoolSkillsyncInput }) =>
        requestRaw<{ name: string }>(`/admin/sandboxes/pools`, { method: "POST", body: JSON.stringify(body) }),
      getPool: (name: string) => request<SandboxPool>(`/admin/sandboxes/pools/${encodeURIComponent(name)}`),
      updatePool: (name: string, body: { capacitySpec: SandboxCapacitySpec; template?: SandboxPoolTemplateInput }) =>
        request(`/admin/sandboxes/pools/${encodeURIComponent(name)}`, { method: "PUT", body: JSON.stringify(body) }),
      deletePool: (name: string) => request(`/admin/sandboxes/pools/${encodeURIComponent(name)}`, { method: "DELETE" }),
      listSandboxes: (state = "", page = 1, pageSize = 20) =>
        request<SandboxListPage>(`/admin/sandboxes?state=${encodeURIComponent(state)}&page=${page}&pageSize=${pageSize}`),
      deleteSandbox: (id: string) => request(`/admin/sandboxes/${encodeURIComponent(id)}`, { method: "DELETE" }),
    },
    skillSync: {
      getConfig: () => request<SkillSyncConfigView>(`/admin/skill-sync/config`),
      saveConfig: (body: SkillSyncConfigInput) =>
        request<SkillSyncConfigView>(`/admin/skill-sync/config`, { method: "PUT", body: JSON.stringify(body) }),
      verify: (body: SkillSyncVerifyPayload) =>
        request<SkillSyncVerifyResult>(`/admin/skill-sync/verify`, { method: "POST", body: JSON.stringify(body) }),
      targets: (includeDisabled = false) =>
        request<SkillSyncTargetsView>(`/admin/skill-sync/targets${includeDisabled ? "?includeDisabled=1" : ""}`),
      cursors: () => request<{ schemaVersion: number; rows: SkillSyncCursorRow[] }>(`/admin/skill-sync/cursor`),
    },
  },
};
