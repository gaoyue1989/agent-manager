import assert from "node:assert/strict";
import { test } from "node:test";
import {
  SKILL_SYNC_NAMESPACE_RE,
  buildConfigPayload,
  dedupeTargets,
  filterTargetServices,
  missingTargetServices,
  parseDurationSeconds,
  passwordPlaceholder,
  targetListGrew,
  toggleTargetService,
  validateSyncConfigForm,
} from "./skill-sync.ts";

const baseForm = {
  proxyBaseUrl: "http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080",
  namespace: "public",
  username: "reader-ro",
  password: "secret",
  proxyTimeout: "30s",
  targetServices: ["oaf-verify-agent"],
};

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

test("validateSyncConfigForm accepts a valid form", () => {
  assert.equal(validateSyncConfigForm(baseForm, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, namespace: "" }, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, proxyTimeout: "" }, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, proxyBaseUrl: `${baseForm.proxyBaseUrl}/` }, false), null);
});

test("validateSyncConfigForm rejects invalid baseUrl", () => {
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyBaseUrl: "" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyBaseUrl: "nacos-skill-proxy:18080" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyBaseUrl: "ftp://proxy.example" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyBaseUrl: "http://" }, false), null);
});

test("validateSyncConfigForm validates username and namespace", () => {
  assert.notEqual(validateSyncConfigForm({ ...baseForm, username: "   " }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, username: "a".repeat(129) }, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, username: "a".repeat(128) }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, namespace: "-bad" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, namespace: "bad space" }, false), null);
});

test("validateSyncConfigForm enforces password on first save and timeout > 20s", () => {
  assert.notEqual(validateSyncConfigForm({ ...baseForm, password: "" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, password: "   " }, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, password: "" }, true), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyTimeout: "20s" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyTimeout: "19s" }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, proxyTimeout: "abc" }, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, proxyTimeout: "21s" }, false), null);
});

test("validateSyncConfigForm requires between 1 and 20 target services", () => {
  assert.notEqual(validateSyncConfigForm({ ...baseForm, targetServices: [] }, false), null);
  assert.notEqual(validateSyncConfigForm({ ...baseForm, targetServices: ["  ", ""] }, false), null);
  assert.equal(validateSyncConfigForm({ ...baseForm, targetServices: ["svc-1"] }, false), null);
  assert.equal(
    validateSyncConfigForm({ ...baseForm, targetServices: Array.from({ length: 20 }, (_, i) => `svc-${i}`) }, false),
    null,
  );
  assert.notEqual(
    validateSyncConfigForm({ ...baseForm, targetServices: Array.from({ length: 21 }, (_, i) => `svc-${i}`) }, false),
    null,
  );
});

test("buildConfigPayload trims fields, keeps blank password empty and uses view version", () => {
  const payload = buildConfigPayload({
    proxyBaseUrl: "  http://proxy.example:18080  ",
    namespace: "  public ",
    username: " reader ",
    password: " keep-me ",
    proxyTimeout: " 30s ",
    targetServices: [" oaf-verify-agent "],
  }, { version: 7 });
  assert.deepEqual(payload, {
    proxyBaseUrl: "http://proxy.example:18080",
    namespace: "public",
    username: "reader",
    password: " keep-me ",
    proxyTimeout: "30s",
    targetServices: ["oaf-verify-agent"],
    version: 7,
  });
  const blank = buildConfigPayload({ ...baseForm, password: "" }, { version: 3 });
  assert.equal(blank.password, "");
  assert.equal(blank.version, 3);
});

test("buildConfigPayload dedupes target services while keeping selection order", () => {
  const payload = buildConfigPayload({ ...baseForm, targetServices: [" b ", "a", "b", ""] }, { version: 1 });
  assert.deepEqual(payload.targetServices, ["b", "a"]);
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

test("passwordPlaceholder reflects configured state", () => {
  assert.equal(passwordPlaceholder(true), "已配置，留空不修改");
  assert.equal(passwordPlaceholder(false), "未配置，首次保存必填");
});
