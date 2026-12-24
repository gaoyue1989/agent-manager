import assert from "node:assert/strict";
import { test } from "node:test";
import {
  SKILL_SYNC_NAMESPACE_RE,
  SKILL_SYNC_SOURCE_LIMIT,
  SKILL_SYNC_SOURCE_NAME_LIMIT,
  allSourceTargets,
  blankSource,
  buildConfigPayload,
  buildVerifyPayload,
  canVerifySource,
  dedupeTargets,
  filterSyncCursorsBySkillName,
  filterTargetServices,
  isNewSource,
  isS3SkillStorageEnv,
  migrateTargetSearchKey,
  missingTargetServices,
  nonS3SelectedTargets,
  normalizeBaseUrl,
  parseDurationSeconds,
  passwordPlaceholder,
  planSingleSourceSave,
  savedFormSourcesFromView,
  savedSourceFor,
  savedSourcesFromView,
  sourceDisplayName,
  sourceKey,
  sourceReferenceLabel,
  sourcesFromView,
  sourcesNameUniqueError,
  sourcesTargetsUniqueError,
  sourcesUniqueError,
  targetListGrew,
  targetOwnerSource,
  toggleTargetService,
  validateSingleSourceSave,
  validateSource,
  validateSourceName,
  validateSyncConfigForm,
  verifyBadge,
  verifyPrecheckError,
  verifyResultText,
  verifyStateText,
  verifyStateTone,
  verifyStatusLabel,
} from "./skill-sync.ts";

const savedSource = {
  id: 1,
  name: "",
  proxyBaseUrl: "http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080",
  namespace: "public",
  username: "reader-ro",
  password: "secret",
  passwordConfigured: true,
  proxyTimeout: "30s",
  targetServices: ["oaf-verify-agent"],
};

const freshSource = {
  name: "",
  proxyBaseUrl: "http://proxy-b.example:18080",
  namespace: "internal",
  username: "reader-b",
  password: "secret-b",
  passwordConfigured: false,
  proxyTimeout: "45s",
  targetServices: ["oaf-fresh-agent"],
};

const okResult = { ok: true, status: "ok", message: "连接成功", skillCount: 12, durationMs: 214 };

test("parseDurationSeconds supports go duration units and rejects malformed input", () => {
  assert.equal(parseDurationSeconds("30s"), 30);
  assert.equal(parseDurationSeconds("2m"), 120);
  assert.equal(parseDurationSeconds("1m30s"), 90);
  assert.equal(parseDurationSeconds("1.5m"), 90);
  assert.equal(parseDurationSeconds("1h"), 3600);
  assert.equal(parseDurationSeconds("250ms"), 0.25);
  assert.equal(parseDurationSeconds(""), null);
  assert.equal(parseDurationSeconds("abc"), null);
  assert.equal(parseDurationSeconds("30"), null);
  assert.equal(parseDurationSeconds("30x"), null);
  assert.equal(parseDurationSeconds("1m 30s"), null);
});

test("namespace regex mirrors backend pattern", () => {
  assert.equal(SKILL_SYNC_NAMESPACE_RE.test("public"), true);
  assert.equal(SKILL_SYNC_NAMESPACE_RE.test("team-b.v1:x_y"), true);
  assert.equal(SKILL_SYNC_NAMESPACE_RE.test(""), false);
  assert.equal(SKILL_SYNC_NAMESPACE_RE.test("-lead"), false);
  assert.equal(SKILL_SYNC_NAMESPACE_RE.test("has space"), false);
  assert.equal(SKILL_SYNC_NAMESPACE_RE.test("a".repeat(129)), false);
});

test("normalizeBaseUrl trims and drops trailing slashes", () => {
  assert.equal(normalizeBaseUrl("  http://proxy.example:18080///  "), "http://proxy.example:18080");
  assert.equal(normalizeBaseUrl("http://proxy.example"), "http://proxy.example");
  assert.equal(normalizeBaseUrl(""), "");
});

test("blankSource returns empty defaults with a unique local key", () => {
  const first = blankSource();
  const second = blankSource();
  assert.equal(first.name, "");
  assert.equal(first.proxyBaseUrl, "");
  assert.equal(first.namespace, "");
  assert.equal(first.username, "");
  assert.equal(first.password, "");
  assert.equal(first.passwordConfigured, false);
  assert.equal(first.proxyTimeout, "");
  assert.deepEqual(first.targetServices, []);
  assert.equal(first.id, undefined);
  assert.ok(first.localKey);
  assert.notEqual(first.localKey, second.localKey);
  assert.equal(blankSource("fixed").localKey, "fixed");
});

test("sourceKey prefers stored id, then local key, then positional fallback", () => {
  assert.equal(sourceKey({ ...savedSource }, 0), "id-1");
  assert.equal(sourceKey({ ...freshSource, localKey: "local-9" }, 3), "local-9");
  assert.equal(sourceKey({ ...freshSource }, 2), "new-2");
});

test("isNewSource only treats sources without id and without configured password as new", () => {
  assert.equal(isNewSource({ ...savedSource }), false);
  assert.equal(isNewSource({ ...freshSource }), true);
  assert.equal(isNewSource({ ...freshSource, id: 3, passwordConfigured: false }), false);
  assert.equal(isNewSource({ ...freshSource, passwordConfigured: true }), false);
});

test("sourcesFromView prefers view.sources and keeps order", () => {
  const view = {
    configured: true,
    version: 7,
    sources: [
      { id: 2, name: " 生产 Nacos ", proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a", passwordConfigured: true, proxyTimeout: "30s", sortOrder: 0, targetServices: ["svc-a", " svc-a ", "svc-b"] },
      { id: 5, name: "备源", proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", username: "u-b", passwordConfigured: false, proxyTimeout: "45s", sortOrder: 1, targetServices: ["svc-c"] },
    ],
    proxyBaseUrl: "http://proxy-a:18080",
    namespace: "public",
    username: "u-a",
    passwordConfigured: true,
    proxyTimeout: "30s",
    targetServices: ["svc-a", "svc-b", "svc-c"],
  };
  assert.deepEqual(sourcesFromView(view), [
    { id: 2, name: " 生产 Nacos ", proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a", password: "", passwordConfigured: true, proxyTimeout: "30s", targetServices: ["svc-a", "svc-b"] },
    { id: 5, name: "备源", proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", username: "u-b", password: "", passwordConfigured: false, proxyTimeout: "45s", targetServices: ["svc-c"] },
  ]);
});

test("sourcesFromView folds legacy top level targetServices into the first source when backend omits per source targets", () => {
  const legacyBackend = {
    configured: true,
    version: 8,
    sources: [
      { id: 2, proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a", passwordConfigured: true, proxyTimeout: "30s", sortOrder: 0 },
      { id: 5, proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", username: "u-b", passwordConfigured: false, proxyTimeout: "45s", sortOrder: 1 },
    ],
    targetServices: ["svc-b", "svc-a", "svc-b", " "],
  };
  assert.deepEqual(sourcesFromView(legacyBackend), [
    { id: 2, name: "", proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a", password: "", passwordConfigured: true, proxyTimeout: "30s", targetServices: ["svc-b", "svc-a"] },
    { id: 5, name: "", proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", username: "u-b", password: "", passwordConfigured: false, proxyTimeout: "45s", targetServices: [] },
  ]);
  const mixed = sourcesFromView({
    configured: true,
    version: 9,
    sources: [
      { id: 2, proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a", passwordConfigured: true, proxyTimeout: "30s", targetServices: [] },
      { id: 5, proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", username: "u-b", passwordConfigured: false, proxyTimeout: "45s" },
    ],
    targetServices: ["svc-a"],
  });
  assert.deepEqual(mixed[0].targetServices, []);
  assert.deepEqual(mixed[1].targetServices, []);
});

test("sourcesFromView falls back to legacy top level fields and blanks when unconfigured", () => {
  const legacy = {
    configured: true,
    version: 4,
    proxyBaseUrl: "http://proxy-legacy:18080",
    namespace: "public",
    username: "reader-ro",
    passwordConfigured: true,
    proxyTimeout: "30s",
    targetServices: ["svc-legacy", "svc-legacy"],
  };
  assert.deepEqual(sourcesFromView(legacy), [
    { name: "", proxyBaseUrl: "http://proxy-legacy:18080", namespace: "public", username: "reader-ro", password: "", passwordConfigured: true, proxyTimeout: "30s", targetServices: ["svc-legacy"] },
  ]);
  const empty = sourcesFromView({ configured: false, version: 0, proxyBaseUrl: "", namespace: "", username: "", passwordConfigured: false, proxyTimeout: "", sources: [] });
  assert.equal(empty.length, 1);
  assert.equal(empty[0].name, "");
  assert.equal(empty[0].proxyBaseUrl, "");
  assert.deepEqual(empty[0].targetServices, []);
  assert.equal(empty[0].id, undefined);
  const nothing = sourcesFromView(null);
  assert.equal(nothing.length, 1);
  assert.equal(nothing[0].username, "");
  assert.deepEqual(nothing[0].targetServices, []);
});

test("savedSourcesFromView and savedSourceFor locate stored snapshots", () => {
  const view = {
    configured: true,
    version: 7,
    sources: [
      { id: 1, proxyBaseUrl: "http://proxy-a:18080/", namespace: "public", username: "u-a", passwordConfigured: true, proxyTimeout: "30s" },
    ],
  };
  const snapshots = savedSourcesFromView(view);
  assert.deepEqual(snapshots, [{ id: 1, proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a" }]);
  assert.deepEqual(savedSourceFor({ ...savedSource, id: 1 }, snapshots), snapshots[0]);
  assert.equal(savedSourceFor({ ...savedSource, id: undefined }, snapshots), null);
  assert.equal(savedSourceFor({ ...savedSource, id: 9 }, snapshots), null);
  assert.deepEqual(savedSourcesFromView({ configured: false, version: 0 }), []);
  assert.deepEqual(savedSourcesFromView(null), []);
  assert.deepEqual(
    savedSourcesFromView({ configured: true, version: 2, proxyBaseUrl: "http://legacy:18080", namespace: "public", username: "ro", passwordConfigured: true, proxyTimeout: "30s" }),
    [{ id: 0, proxyBaseUrl: "http://legacy:18080", namespace: "public", username: "ro" }],
  );
});

test("validateSource accepts valid sources and optional namespace or timeout", () => {
  assert.equal(validateSource(savedSource, false), null);
  assert.equal(validateSource(freshSource, true), null);
  assert.equal(validateSource({ ...freshSource, namespace: "" }, true), null);
  assert.equal(validateSource({ ...freshSource, proxyTimeout: "" }, true), null);
  assert.equal(validateSource({ ...freshSource, proxyBaseUrl: `${freshSource.proxyBaseUrl}/` }, true), null);
  assert.equal(validateSource(savedSource), null);
  assert.equal(validateSource(freshSource), null);
  assert.notEqual(validateSource({ ...freshSource, password: "" }), null);
});

test("validateSource rejects malformed baseUrl", () => {
  assert.notEqual(validateSource({ ...freshSource, proxyBaseUrl: "" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, proxyBaseUrl: "nacos-skill-proxy:18080" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, proxyBaseUrl: "ftp://proxy.example" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, proxyBaseUrl: "http://" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, proxyBaseUrl: `http://proxy.example/${"a".repeat(500)}` }, true), null);
});

test("validateSource validates username and namespace", () => {
  assert.notEqual(validateSource({ ...freshSource, username: "   " }, true), null);
  assert.notEqual(validateSource({ ...freshSource, username: "a".repeat(129) }, true), null);
  assert.equal(validateSource({ ...freshSource, username: "a".repeat(128) }, true), null);
  assert.notEqual(validateSource({ ...freshSource, namespace: "-bad" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, namespace: "bad space" }, true), null);
});

test("validateSource enforces password for new sources and length limit for all", () => {
  assert.notEqual(validateSource({ ...freshSource, password: "" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, password: "   " }, true), null);
  assert.notEqual(validateSource({ ...freshSource, password: "" }), null);
  assert.equal(validateSource({ ...savedSource, password: "" }, false), null);
  assert.equal(validateSource({ ...freshSource, password: "" }, false), null);
  assert.notEqual(validateSource({ ...freshSource, password: "a".repeat(257) }, true), null);
  assert.equal(validateSource({ ...freshSource, password: "a".repeat(256) }, true), null);
});

test("validateSource requires proxyTimeout above 20s", () => {
  assert.notEqual(validateSource({ ...freshSource, proxyTimeout: "20s" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, proxyTimeout: "19s" }, true), null);
  assert.notEqual(validateSource({ ...freshSource, proxyTimeout: "abc" }, true), null);
  assert.equal(validateSource({ ...freshSource, proxyTimeout: "21s" }, true), null);
});

test("sourcesUniqueError reports duplicated baseUrl plus namespace with indices", () => {
  const duplicate = sourcesUniqueError([
    { ...savedSource, id: 1 },
    { ...savedSource, id: 2, proxyBaseUrl: `${savedSource.proxyBaseUrl}/` },
  ]);
  assert.ok(duplicate);
  assert.ok(duplicate.includes("#2"));
  assert.ok(duplicate.includes("#1"));
  assert.equal(sourcesUniqueError([{ ...savedSource, id: 1 }, { ...freshSource }]), null);
  assert.equal(sourcesUniqueError([{ ...savedSource, id: 1, namespace: "a" }, { ...savedSource, id: 2, namespace: "b" }]), null);
  const defaultNamespace = sourcesUniqueError([{ ...savedSource, id: 1, namespace: "" }, { ...savedSource, id: 2, namespace: "public" }]);
  assert.ok(defaultNamespace);
  assert.ok(defaultNamespace.includes("#2"));
  assert.equal(sourcesUniqueError([]), null);
});

test("validateSyncConfigForm enforces source count between 1 and the limit", () => {
  assert.equal(SKILL_SYNC_SOURCE_LIMIT, 10);
  assert.notEqual(validateSyncConfigForm({ sources: [] }, true), null);
  assert.equal(validateSyncConfigForm({ sources: [savedSource] }, true), null);
  const many = Array.from({ length: 10 }, (_, i) => ({ ...savedSource, id: i + 1, proxyBaseUrl: `http://proxy-${i}.example:18080`, targetServices: [`svc-${i}`] }));
  assert.equal(validateSyncConfigForm({ sources: many }, true), null);
  const tooMany = Array.from({ length: 11 }, (_, i) => ({ ...savedSource, id: i + 1, proxyBaseUrl: `http://proxy-${i}.example:18080`, targetServices: [`svc-${i}`] }));
  assert.notEqual(validateSyncConfigForm({ sources: tooMany }, true), null);
});

test("validateSyncConfigForm prefixes per source errors with the source ordinal", () => {
  const err = validateSyncConfigForm(
    { sources: [{ ...savedSource, id: 1 }, { ...freshSource, password: "" }] },
    true,
  );
  assert.ok(err);
  assert.ok(err.startsWith("同步源 #2："));
  const urlErr = validateSyncConfigForm(
    { sources: [{ ...savedSource, id: 1, proxyBaseUrl: "nope" }] },
    true,
  );
  assert.ok(urlErr);
  assert.ok(urlErr.startsWith("同步源 #1："));
  const dupErr = validateSyncConfigForm(
    { sources: [{ ...savedSource, id: 1 }, { ...savedSource, id: 2 }] },
    true,
  );
  assert.ok(dupErr);
  assert.ok(dupErr.includes("重复"));
});

test("validateSyncConfigForm requires between 1 and 20 target services per source", () => {
  const noTargets = validateSyncConfigForm({ sources: [{ ...savedSource, targetServices: [] }] }, true);
  assert.equal(noTargets, "同步源 #1：至少选择一个目标服务");
  const blankTargets = validateSyncConfigForm({ sources: [{ ...savedSource, targetServices: ["  ", ""] }] }, true);
  assert.equal(blankTargets, "同步源 #1：至少选择一个目标服务");
  assert.equal(validateSyncConfigForm({ sources: [{ ...savedSource, targetServices: ["svc-1"] }] }, true), null);
  assert.equal(
    validateSyncConfigForm({ sources: [{ ...savedSource, targetServices: Array.from({ length: 20 }, (_, i) => `svc-${i}`) }] }, true),
    null,
  );
  assert.equal(
    validateSyncConfigForm({ sources: [{ ...savedSource, targetServices: Array.from({ length: 21 }, (_, i) => `svc-${i}`) }] }, true),
    "同步源 #1：最多选择 20 个目标服务",
  );
  assert.equal(
    validateSyncConfigForm(
      { sources: [{ ...savedSource, id: 1, targetServices: ["svc-1", "svc-2"] }, { ...freshSource, targetServices: [] }] },
      true,
    ),
    "同步源 #2：至少选择一个目标服务",
  );
});

test("validateSyncConfigForm dedupes targets inside a source and rejects cross source duplicates", () => {
  assert.equal(
    validateSyncConfigForm({ sources: [{ ...savedSource, targetServices: ["svc-1", " svc-1 ", "svc-1"] }] }, true),
    null,
  );
  const duplicate = validateSyncConfigForm(
    {
      sources: [
        { ...savedSource, id: 1, targetServices: ["svc-1", "svc-shared"] },
        { ...freshSource, targetServices: ["svc-shared", "svc-2"] },
      ],
    },
    true,
  );
  assert.equal(duplicate, '目标服务 "svc-shared" 只能绑定一个同步源，已在同步源 #1 与同步源 #2 中选中');
});

test("validateSyncConfigForm requires password on a fresh unconfigured form", () => {
  const fresh = { ...freshSource, password: "", passwordConfigured: false };
  assert.notEqual(validateSyncConfigForm({ sources: [fresh] }, false), null);
  assert.equal(validateSyncConfigForm({ sources: [{ ...fresh, password: "pw" }] }, false), null);
  assert.equal(validateSyncConfigForm({ sources: [{ ...savedSource, password: "" }] }, true), null);
});

test("buildConfigPayload trims fields, keeps ids, keeps blank password empty and uses view version", () => {
  const payload = buildConfigPayload(
    {
      sources: [
        {
          id: 1,
          name: " 生产 Nacos ",
          proxyBaseUrl: "  http://proxy.example:18080  ",
          namespace: "  public ",
          username: " reader ",
          password: " keep-me ",
          passwordConfigured: true,
          proxyTimeout: " 30s ",
          targetServices: [" oaf-verify-agent ", "oaf-other", "oaf-verify-agent"],
        },
        {
          proxyBaseUrl: " http://proxy-b.example:18080 ",
          namespace: " internal ",
          username: " reader-b ",
          password: "",
          passwordConfigured: false,
          proxyTimeout: " 45s ",
          localKey: "local-1",
          targetServices: [],
        },
      ],
    },
    { version: 7 },
  );
  assert.deepEqual(payload, {
    version: 7,
    targetServices: ["oaf-verify-agent", "oaf-other"],
    sources: [
      {
        id: 1,
        name: "生产 Nacos",
        proxyBaseUrl: "http://proxy.example:18080",
        namespace: "public",
        username: "reader",
        password: " keep-me ",
        proxyTimeout: "30s",
        targetServices: ["oaf-verify-agent", "oaf-other"],
      },
      {
        name: "",
        proxyBaseUrl: "http://proxy-b.example:18080",
        namespace: "internal",
        username: "reader-b",
        password: "",
        proxyTimeout: "45s",
        targetServices: [],
      },
    ],
  });
  assert.equal("id" in payload.sources[1], false);
  assert.equal("localKey" in payload.sources[1], false);
});

test("buildConfigPayload dedupes target services while keeping selection order", () => {
  const payload = buildConfigPayload(
    {
      sources: [
        { ...savedSource, id: 1, targetServices: [" b ", "a", "b", ""] },
        { ...freshSource, targetServices: ["a", " c ", "b"] },
      ],
    },
    { version: 1 },
  );
  assert.deepEqual(payload.targetServices, ["b", "a", "c"]);
  assert.deepEqual(payload.sources[0].targetServices, ["b", "a"]);
  assert.deepEqual(payload.sources[1].targetServices, ["a", "c", "b"]);
});

test("buildVerifyPayload includes sourceId only for stored sources", () => {
  assert.deepEqual(buildVerifyPayload({ ...savedSource, proxyBaseUrl: " http://proxy.example:18080 ", password: "" }), {
    sourceId: 1,
    proxyBaseUrl: "http://proxy.example:18080",
    namespace: "public",
    username: "reader-ro",
    password: "",
    proxyTimeout: "30s",
  });
  const fresh = buildVerifyPayload(freshSource);
  assert.equal("sourceId" in fresh, false);
  assert.equal(fresh.password, "secret-b");
  assert.equal(buildVerifyPayload({ ...freshSource, password: "   " }).password, "");
});

test("canVerifySource requires password unless endpoint and username match a stored source", () => {
  const snapshot = { id: 1, proxyBaseUrl: savedSource.proxyBaseUrl, namespace: "public", username: "reader-ro" };
  assert.equal(canVerifySource({ ...savedSource, proxyBaseUrl: "http://other.example" }, snapshot), null);
  assert.equal(canVerifySource({ ...freshSource, password: "" }, null), "新同步源需先填写密码后再验证");
  assert.equal(canVerifySource({ ...savedSource, id: 1, password: "" }, snapshot), null);
  assert.equal(canVerifySource({ ...savedSource, id: 1, password: "", proxyBaseUrl: `${savedSource.proxyBaseUrl}/` }, snapshot), null);
  assert.notEqual(canVerifySource({ ...savedSource, id: 1, password: "", proxyBaseUrl: "http://other.example" }, snapshot), null);
  assert.notEqual(canVerifySource({ ...savedSource, id: 1, password: "", username: "other" }, snapshot), null);
  assert.notEqual(canVerifySource({ ...savedSource, id: 1, password: "" }, null), null);
});

test("verifyPrecheckError runs field validation before credential reuse checks", () => {
  const snapshot = { id: 1, proxyBaseUrl: "http://proxy.example:18080", namespace: "public", username: "reader-ro" };
  assert.equal(verifyPrecheckError({ ...savedSource, id: 1, password: "", proxyBaseUrl: "http://proxy.example:18080" }, snapshot), null);
  assert.equal(verifyPrecheckError({ ...freshSource, password: "" }, null), "新同步源需先填写密码后再验证");
  const urlErr = verifyPrecheckError({ ...savedSource, id: 1, password: "", proxyBaseUrl: "bad-url" }, snapshot);
  assert.ok(urlErr);
  assert.equal(urlErr, "proxyBaseUrl 必须以 http:// 或 https:// 开头");
});

test("verifyStatusLabel maps every status to chinese text with a fallback", () => {
  assert.equal(verifyStatusLabel("ok"), "通过");
  assert.equal(verifyStatusLabel("auth_failed"), "认证失败");
  assert.equal(verifyStatusLabel("config_error"), "配置错误");
  assert.equal(verifyStatusLabel("not_found"), "未找到");
  assert.equal(verifyStatusLabel("timeout"), "请求超时");
  assert.equal(verifyStatusLabel("network_error"), "网络错误");
  assert.equal(verifyStatusLabel("upstream_error"), "上游异常");
  assert.equal(verifyStatusLabel("unknown_state"), "验证失败");
});

test("verifyBadge maps results to ok or error tone", () => {
  assert.equal(verifyBadge(okResult), "ok");
  assert.equal(verifyBadge({ ok: true, status: "ok" }), "ok");
  assert.equal(verifyBadge({ ok: false, status: "auth_failed" }), "error");
  assert.equal(verifyBadge({ ok: false, status: "timeout" }), "error");
});

test("verifyResultText renders the success summary and merges chinese prefixes", () => {
  assert.equal(verifyResultText(okResult), "已验证 · 技能 12 个 · 214ms");
  assert.equal(verifyResultText({ ok: true, status: "ok" }), "已验证 · 技能 0 个 · 0ms");
  assert.equal(
    verifyResultText({ ok: false, status: "auth_failed", message: "认证失败：上游返回 code=403（用户名、密码或权限不匹配）" }),
    "认证失败：上游返回 code=403（用户名、密码或权限不匹配）",
  );
  assert.equal(verifyResultText({ ok: false, status: "timeout", message: "请求超时（>10s）" }), "请求超时（>10s）");
  assert.equal(verifyResultText({ ok: false, status: "network_error", message: "无法连接上游：连接被拒绝" }), "网络错误：无法连接上游：连接被拒绝");
  assert.equal(verifyResultText({ ok: false, status: "upstream_error", message: "上游返回 HTTP 502" }), "上游异常：上游返回 HTTP 502");
  assert.equal(verifyResultText({ ok: false, status: "not_found" }), "未找到");
  assert.equal(verifyResultText({ ok: false, status: "config_error", message: "  " }), "配置错误");
});

test("verifyStateText covers idle, verifying, done, dirty and stale states", () => {
  assert.equal(verifyStateText(undefined), "");
  assert.equal(verifyStateText(null), "");
  assert.equal(verifyStateText({ phase: "idle" }), "");
  assert.equal(verifyStateText({ phase: "idle", dirty: true }), "表单已修改，请重新验证");
  assert.equal(verifyStateText({ phase: "verifying" }), "验证中…");
  assert.equal(verifyStateText({ phase: "done" }), "");
  assert.equal(verifyStateText({ phase: "done", result: okResult }), "已验证 · 技能 12 个 · 214ms");
  assert.equal(verifyStateText({ phase: "done", result: okResult, stale: true }), "已验证 · 技能 12 个 · 214ms（表单已修改，结果已过期）");
  assert.equal(verifyStateText({ phase: "done", notice: "验证请求失败：HTTP 404" }), "验证请求失败：HTTP 404");
  assert.equal(
    verifyStateText({ phase: "done", result: { ok: false, status: "auth_failed", message: "认证失败" }, stale: true }),
    "认证失败（表单已修改，结果已过期）",
  );
});

test("verifyStateTone maps verify state to ok, error or pending", () => {
  assert.equal(verifyStateTone(undefined), "pending");
  assert.equal(verifyStateTone({ phase: "idle" }), "pending");
  assert.equal(verifyStateTone({ phase: "idle", dirty: true }), "pending");
  assert.equal(verifyStateTone({ phase: "verifying" }), "pending");
  assert.equal(verifyStateTone({ phase: "done" }), "pending");
  assert.equal(verifyStateTone({ phase: "done", result: okResult }), "ok");
  assert.equal(verifyStateTone({ phase: "done", result: { ok: false, status: "auth_failed" } }), "error");
  assert.equal(verifyStateTone({ phase: "done", notice: "验证请求失败：HTTP 404" }), "error");
});

test("dedupeTargets trims, drops blanks and keeps first occurrence order", () => {
  assert.deepEqual(dedupeTargets([" a ", "b", "a", "", "  ", "c"]), ["a", "b", "c"]);
  assert.deepEqual(dedupeTargets([]), []);
});

test("toggleTargetService adds at the end and removes when already selected", () => {
  assert.deepEqual(toggleTargetService(["a"], "b"), ["a", "b"]);
  assert.deepEqual(toggleTargetService(["a", "b"], "a"), ["b"]);
  assert.deepEqual(toggleTargetService(["a"], " a "), []);
  assert.deepEqual(toggleTargetService(["a"], "  "), ["a"]);
});

test("targetListGrew only reports newly added services", () => {
  assert.equal(targetListGrew(["a", "b"], ["a"]), false);
  assert.equal(targetListGrew(["a"], ["a", "b"]), true);
  assert.equal(targetListGrew(["a"], ["b"]), true);
  assert.equal(targetListGrew(["a", "b"], ["b", "a"]), false);
  assert.equal(targetListGrew([], []), false);
});

test("allSourceTargets unions per source targets in source then selection order without duplicates", () => {
  const sources = [
    { ...savedSource, targetServices: [" b ", "a", "b", ""] },
    { ...freshSource, targetServices: ["a", "c"] },
  ];
  assert.deepEqual(allSourceTargets(sources), ["b", "a", "c"]);
  assert.deepEqual(allSourceTargets([]), []);
  assert.deepEqual(allSourceTargets([{ ...savedSource, targetServices: [] }]), []);
  assert.equal(targetListGrew(["a"], allSourceTargets(sources)), true);
  assert.equal(targetListGrew(["b", "a", "c"], allSourceTargets(sources)), false);
});

test("targetOwnerSource finds the first other source binding a service and honors exceptIndex", () => {
  const sources = [
    { ...savedSource, targetServices: ["svc-a", "svc-b"] },
    { ...freshSource, targetServices: ["svc-b", "svc-c"] },
  ];
  assert.equal(targetOwnerSource(sources, "svc-b", 0), 1);
  assert.equal(targetOwnerSource(sources, "svc-b"), 0);
  assert.equal(targetOwnerSource(sources, "svc-b", 1), 0);
  assert.equal(targetOwnerSource(sources, "svc-c", 0), 1);
  assert.equal(targetOwnerSource(sources, "svc-c", 1), -1);
  assert.equal(targetOwnerSource(sources, "svc-a", 0), -1);
  assert.equal(targetOwnerSource(sources, "svc-a"), 0);
  assert.equal(targetOwnerSource(sources, "missing", 0), -1);
  assert.equal(targetOwnerSource(sources, "  ", 0), -1);
  assert.equal(targetOwnerSource([], "svc-a"), -1);
});

test("sourcesTargetsUniqueError reports the first cross source duplicate with ordinals", () => {
  const duplicate = sourcesTargetsUniqueError([
    { ...savedSource, targetServices: ["svc-a", "svc-shared"] },
    { ...freshSource, targetServices: ["svc-b", "svc-shared"] },
  ]);
  assert.equal(duplicate, '目标服务 "svc-shared" 只能绑定一个同步源，已在同步源 #1 与同步源 #2 中选中');
  assert.equal(
    sourcesTargetsUniqueError([
      { ...savedSource, targetServices: ["svc-a"] },
      { ...freshSource, targetServices: ["svc-a"] },
    ]),
    '目标服务 "svc-a" 只能绑定一个同步源，已在同步源 #1 与同步源 #2 中选中',
  );
  assert.equal(
    sourcesTargetsUniqueError([
      { ...savedSource, targetServices: ["svc-a", " svc-a "] },
      { ...freshSource, targetServices: [] },
    ]),
    null,
  );
  assert.equal(
    sourcesTargetsUniqueError([
      { ...savedSource, targetServices: ["svc-a"] },
      { ...freshSource, targetServices: ["svc-b"] },
    ]),
    null,
  );
  assert.equal(sourcesTargetsUniqueError([]), null);
});

test("missingTargetServices reports selected services absent from the known list", () => {
  assert.deepEqual(missingTargetServices(["a", "gone"], ["a", "b"]), ["gone"]);
  assert.deepEqual(missingTargetServices(["a"], ["a"]), []);
  assert.deepEqual(missingTargetServices([], ["a"]), []);
});

test("filterTargetServices matches k8sName and displayName and returns all on blank keyword", () => {
  const services = [
    { k8sName: "oaf-verify-agent", displayName: "验证 Agent", status: "Running" },
    { k8sName: "oaf-demo", displayName: "Demo", status: "Stopped" },
  ];
  assert.deepEqual(filterTargetServices(services, ""), services);
  assert.deepEqual(filterTargetServices(services, "   "), services);
  assert.deepEqual(filterTargetServices(services, "VERIFY"), [services[0]]);
  assert.deepEqual(filterTargetServices(services, "demo"), [services[1]]);
  assert.deepEqual(filterTargetServices(services, "验证"), [services[0]]);
  assert.deepEqual(filterTargetServices(services, "nope"), []);
});

test("passwordPlaceholder reflects configured state and new source hint", () => {
  assert.equal(passwordPlaceholder(true), "已配置，留空不修改");
  assert.equal(passwordPlaceholder(true, true), "已配置，留空不修改");
  assert.equal(passwordPlaceholder(false), "未配置，首次保存必填");
  assert.equal(passwordPlaceholder(false, true), "未配置，必填");
});

test("sourceDisplayName and sourceReferenceLabel prefer custom names and fall back to ordinal", () => {
  assert.equal(sourceDisplayName({ name: " 生产 Nacos " }, 0), "生产 Nacos");
  assert.equal(sourceDisplayName({ name: "" }, 1), "同步源 #2");
  assert.equal(sourceDisplayName({ name: "   " }, 2), "同步源 #3");
  assert.equal(sourceDisplayName({}, 4), "同步源 #5");
  assert.equal(sourceReferenceLabel({ name: " 生产 Nacos " }, 0), "同步源「生产 Nacos」");
  assert.equal(sourceReferenceLabel({ name: "" }, 1), "同步源 #2");
  assert.equal(sourceReferenceLabel({ name: "   " }, 2), "同步源 #3");
  assert.equal(sourceReferenceLabel({}, 4), "同步源 #5");
});

test("validateSourceName enforces the 64 rune limit", () => {
  assert.equal(SKILL_SYNC_SOURCE_NAME_LIMIT, 64);
  assert.equal(validateSourceName({ ...savedSource, name: "" }, 0), null);
  assert.equal(validateSourceName({ ...savedSource, name: "   " }, 0), null);
  assert.equal(validateSourceName({ ...savedSource, name: "名".repeat(64) }, 0), null);
  assert.equal(validateSourceName({ ...savedSource, name: "名".repeat(65) }, 0), "同步源 #1：名称不能超过 64 个字符");
  assert.equal(validateSourceName({ ...savedSource, name: "a".repeat(64) }, 0), null);
  assert.equal(validateSourceName({ ...savedSource, name: "a".repeat(65) }, 0), "同步源 #1：名称不能超过 64 个字符");
  assert.equal(validateSourceName({ ...savedSource, name: "名".repeat(65) }, 2), "同步源 #3：名称不能超过 64 个字符");
});

test("sourcesNameUniqueError ignores blank names and reports trimmed duplicates", () => {
  assert.equal(sourcesNameUniqueError([]), null);
  assert.equal(sourcesNameUniqueError([{ ...savedSource, name: "" }, { ...freshSource, name: "   " }]), null);
  assert.equal(
    sourcesNameUniqueError([{ ...savedSource, name: "生产" }, { ...freshSource, name: " 生产 " }]),
    '同步源 #2：名称 "生产" 与同步源 #1 重复',
  );
  assert.equal(
    sourcesNameUniqueError([
      { ...savedSource, name: "生产" },
      { ...freshSource, name: "备源" },
      { ...savedSource, id: 3, name: "生产" },
    ]),
    '同步源 #3：名称 "生产" 与同步源 #1 重复',
  );
  assert.equal(sourcesNameUniqueError([{ ...savedSource, name: "生产" }, { ...freshSource, name: "备源" }]), null);
});

test("validateSyncConfigForm validates per-source names and rejects duplicates", () => {
  assert.equal(
    validateSyncConfigForm(
      {
        sources: [
          { ...savedSource, id: 1, name: "生产 Nacos" },
          { ...freshSource, name: "备源", proxyBaseUrl: "http://proxy-c.example:18080", username: "reader-c", targetServices: ["oaf-other"] },
        ],
      },
      true,
    ),
    null,
  );
  assert.equal(
    validateSyncConfigForm(
      {
        sources: [
          { ...savedSource, id: 1, name: "生产" },
          { ...freshSource, name: " 生产 ", proxyBaseUrl: "http://proxy-c.example:18080", username: "reader-c", targetServices: ["oaf-other"] },
        ],
      },
      true,
    ),
    '同步源 #2：名称 "生产" 与同步源 #1 重复',
  );
  assert.equal(
    validateSyncConfigForm(
      {
        sources: [
          { ...savedSource, id: 1, name: "生产" },
          { ...freshSource, name: "名".repeat(65), proxyBaseUrl: "http://proxy-c.example:18080", username: "reader-c", targetServices: ["oaf-other"] },
        ],
      },
      true,
    ),
    "同步源 #2：名称不能超过 64 个字符",
  );
});

const savedViewForSingleSave = {
  configured: true,
  version: 10,
  sources: [
    { id: 1, name: "甲", proxyBaseUrl: "http://proxy-a:18080", namespace: "public", username: "u-a", passwordConfigured: true, proxyTimeout: "30s", sortOrder: 0, targetServices: ["svc-a"] },
    { id: 2, name: "乙", proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", username: "u-b", passwordConfigured: true, proxyTimeout: "30s", sortOrder: 1, targetServices: ["svc-b"] },
  ],
  proxyBaseUrl: "http://proxy-a:18080",
  namespace: "public",
  username: "u-a",
  passwordConfigured: true,
  proxyTimeout: "30s",
  targetServices: ["svc-a", "svc-b"],
};

test("savedFormSourcesFromView returns persisted sources only when configured", () => {
  assert.deepEqual(savedFormSourcesFromView(null), []);
  assert.deepEqual(savedFormSourcesFromView({ version: 1, configured: false }), []);
  const persisted = savedFormSourcesFromView(savedViewForSingleSave);
  assert.equal(persisted.length, 2);
  assert.equal(persisted[0].id, 1);
  assert.equal(persisted[1].id, 2);
  assert.deepEqual(persisted[0].targetServices, ["svc-a"]);
});

test("planSingleSourceSave replaces one persisted source and ignores other unsaved drafts", () => {
  const persisted = savedFormSourcesFromView(savedViewForSingleSave);
  const editedFirst = { ...persisted[0], name: "甲改", proxyTimeout: "45s", targetServices: ["svc-x"] };
  const draftSecond = { ...persisted[1], name: "乙草稿", targetServices: ["svc-draft"] };
  const plan = planSingleSourceSave([editedFirst, draftSecond], 0, persisted);
  assert.equal(plan.index, 0);
  assert.equal(plan.isNew, false);
  assert.equal(plan.sources.length, 2);
  assert.equal(plan.sources[0], editedFirst);
  assert.equal(plan.sources[1], persisted[1]);
  assert.deepEqual(plan.sources[1].targetServices, ["svc-b"]);
  assert.deepEqual(persisted[0].targetServices, ["svc-a"]);
});

test("planSingleSourceSave appends new or unknown-id sources", () => {
  const persisted = savedFormSourcesFromView(savedViewForSingleSave);
  const fresh = { ...blankSource("local-1"), name: "新源", proxyBaseUrl: "http://proxy-c:18080", namespace: "team", username: "u-c", password: "pw", proxyTimeout: "40s", targetServices: ["svc-c"] };
  const plan = planSingleSourceSave([fresh], 0, persisted);
  assert.equal(plan.index, 2);
  assert.equal(plan.isNew, true);
  assert.equal(plan.sources.length, 3);
  assert.equal(plan.sources[2], fresh);
  const orphan = { ...persisted[0], id: 99 };
  const orphanPlan = planSingleSourceSave([orphan], 0, persisted);
  assert.equal(orphanPlan.index, 2);
  assert.equal(orphanPlan.isNew, true);
});

test("validateSingleSourceSave validates only the target source in payload context", () => {
  const persisted = savedFormSourcesFromView(savedViewForSingleSave);
  const persistedWithEmptyTargets = persisted.map((item, index) => (index === 1 ? { ...item, targetServices: [] } : item));
  const editedFirst = { ...persisted[0], name: "甲改", targetServices: ["svc-x"] };
  const plan = planSingleSourceSave([editedFirst], 0, persistedWithEmptyTargets);
  assert.equal(validateSingleSourceSave(plan, true), null);

  const newMissingPassword = { ...blankSource("local-2"), name: "新源", proxyBaseUrl: "http://proxy-c:18080", namespace: "team", username: "u-c", password: "", proxyTimeout: "40s", targetServices: ["svc-c"] };
  const pwPlan = planSingleSourceSave([newMissingPassword], 0, persisted);
  assert.match(validateSingleSourceSave(pwPlan, true), /新同步源必须填写密码/);

  const emptyTargets = { ...persisted[0], targetServices: [] };
  assert.equal(validateSingleSourceSave(planSingleSourceSave([emptyTargets], 0, persisted), true), null);

  const dupName = { ...persisted[0], name: "乙", targetServices: ["svc-x"] };
  assert.match(validateSingleSourceSave(planSingleSourceSave([dupName], 0, persisted), true), /名称 "乙" 与同步源 #2 重复/);

  const dupAddr = { ...persisted[0], proxyBaseUrl: "http://proxy-b:18080", namespace: "internal", targetServices: ["svc-x"] };
  assert.match(validateSingleSourceSave(planSingleSourceSave([dupAddr], 0, persisted), true), /proxyBaseUrl 与 namespace 重复/);

  const dupTarget = { ...persisted[0], targetServices: ["svc-b"] };
  assert.match(validateSingleSourceSave(planSingleSourceSave([dupTarget], 0, persisted), true), /只能绑定一个同步源/);

  const full = Array.from({ length: SKILL_SYNC_SOURCE_LIMIT }, (_, i) => ({ ...persisted[0], id: i + 1, proxyBaseUrl: "http://p" + i + ":18080", targetServices: ["svc-" + i] }));
  const fresh = { ...blankSource("local-3"), proxyBaseUrl: "http://proxy-z:18080", namespace: "team", username: "u-z", password: "pw", proxyTimeout: "40s", targetServices: ["svc-z"] };
  assert.match(validateSingleSourceSave(planSingleSourceSave([fresh], 0, full), true), /最多配置 10 个同步源/);
});

test("validateSingleSourceSave allows empty targets for any source", () => {
  const persisted = savedFormSourcesFromView(savedViewForSingleSave);
  const newNoTargets = { ...blankSource("local-x"), name: "新源", proxyBaseUrl: "http://proxy-c:18080", namespace: "team", username: "u-c", password: "pw", proxyTimeout: "40s", targetServices: [] };
  assert.equal(validateSingleSourceSave(planSingleSourceSave([newNoTargets], 0, persisted), true), null);

  const onlyPlan = planSingleSourceSave([newNoTargets], 0, []);
  assert.equal(validateSingleSourceSave(onlyPlan, false), null);

  const persistedWithEmpty = persisted.map((item, index) => (index === 1 ? { ...item, targetServices: [] } : item));
  assert.equal(validateSingleSourceSave(planSingleSourceSave([persistedWithEmpty[1]], 0, persistedWithEmpty), true), null);

  const clearBoundPlan = planSingleSourceSave([{ ...persisted[0], targetServices: [] }], 0, persisted);
  assert.equal(validateSingleSourceSave(clearBoundPlan, true), null);

  const bothEmpty = persisted.map((item) => ({ ...item, targetServices: [] }));
  assert.equal(validateSingleSourceSave(planSingleSourceSave([bothEmpty[0]], 0, bothEmpty), true), null);
});

test("isS3SkillStorageEnv parses envJson safely", () => {
  assert.equal(isS3SkillStorageEnv('{"SKILL_STORAGE_TYPE":"s3"}'), true);
  assert.equal(isS3SkillStorageEnv('{"SKILL_STORAGE_TYPE":" S3 "}'), true);
  assert.equal(isS3SkillStorageEnv('{"SKILL_STORAGE_TYPE":"local"}'), false);
  assert.equal(isS3SkillStorageEnv('{"OTHER":"s3"}'), false);
  assert.equal(isS3SkillStorageEnv('{"SKILL_STORAGE_TYPE":true}'), false);
  assert.equal(isS3SkillStorageEnv(""), false);
  assert.equal(isS3SkillStorageEnv("   "), false);
  assert.equal(isS3SkillStorageEnv("not-json"), false);
  assert.equal(isS3SkillStorageEnv("[]"), false);
  assert.equal(isS3SkillStorageEnv(undefined), false);
});

test("nonS3SelectedTargets reports selected services without S3 skill storage and skips missing", () => {
  const services = [
    { k8sName: "oaf-agent", displayName: "agent", envJson: '{"SKILL_STORAGE_TYPE":"s3"}' },
    { k8sName: "oaf-skill-agent", displayName: "skill", envJson: '{"LLM_MODEL":"x"}' },
    { k8sName: "oaf-bad-env", displayName: "bad", envJson: "{broken" },
  ];
  assert.deepEqual(
    nonS3SelectedTargets(["oaf-agent", "oaf-skill-agent", "oaf-bad-env", "oaf-missing", "oaf-skill-agent"], services),
    ["oaf-skill-agent", "oaf-bad-env"],
  );
  assert.deepEqual(nonS3SelectedTargets([], services), []);
  assert.deepEqual(nonS3SelectedTargets(["oaf-missing"], services), []);
});

test("filterSyncCursorsBySkillName matches skill name case-insensitively and returns all for blank keyword", () => {
  const rows = [
    { skillName: "pptx", target: "oaf-agent", state: "applied" },
    { skillName: "docx-helper", target: "oaf-agent", state: "pushed" },
    { skillName: "PPTX-TEMPLATE", target: "oaf-verify-agent", state: "applied" },
  ];
  assert.deepEqual(filterSyncCursorsBySkillName(rows, "  pptx ").map((r) => r.skillName), ["pptx", "PPTX-TEMPLATE"]);
  assert.deepEqual(filterSyncCursorsBySkillName(rows, "DOCX").map((r) => r.skillName), ["docx-helper"]);
  assert.deepEqual(filterSyncCursorsBySkillName(rows, "missing"), []);
  const all = filterSyncCursorsBySkillName(rows, "   ");
  assert.notEqual(all, rows);
  assert.deepEqual(all.map((r) => r.skillName), rows.map((r) => r.skillName));
});

test("migrateTargetSearchKey moves the search text after a new source gets its id", () => {
  const searches = { "local-1": "oaf-a", "local-2": "oaf-b" };
  const next = migrateTargetSearchKey(searches, "local-1", "id-7");
  assert.equal(next["id-7"], "oaf-a");
  assert.equal("local-1" in next, false);
  assert.equal(next["local-2"], "oaf-b");
  assert.equal(searches["local-1"], "oaf-a");
});

test("migrateTargetSearchKey keeps empty keywords and no-ops on same or unknown key", () => {
  const searches = { "local-1": "" };
  const moved = migrateTargetSearchKey(searches, "local-1", "id-1");
  assert.equal(moved["id-1"], "");
  assert.equal("local-1" in moved, false);
  assert.equal(migrateTargetSearchKey(searches, "local-1", "local-1"), searches);
  assert.equal(migrateTargetSearchKey(searches, "missing", "id-2"), searches);
});
