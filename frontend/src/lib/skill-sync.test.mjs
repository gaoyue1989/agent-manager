import assert from "node:assert/strict";
import { test } from "node:test";
import {
  SKILL_SYNC_NAMESPACE_RE,
  bindingsHaveApply,
  buildBindingsPayload,
  buildConfigPayload,
  emptyBindingRow,
  parseDurationSeconds,
  passwordPlaceholder,
  validateSyncConfigForm,
} from "./skill-sync.ts";

const baseForm = {
  proxyBaseUrl: "http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080",
  namespace: "public",
  username: "reader-ro",
  password: "secret",
  proxyTimeout: "30s",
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

test("buildConfigPayload trims fields, keeps blank password empty and uses view version", () => {
  const payload = buildConfigPayload({
    proxyBaseUrl: "  http://proxy.example:18080  ",
    namespace: "  public ",
    username: " reader ",
    password: " keep-me ",
    proxyTimeout: " 30s ",
  }, { version: 7 });
  assert.deepEqual(payload, {
    proxyBaseUrl: "http://proxy.example:18080",
    namespace: "public",
    username: "reader",
    password: " keep-me ",
    proxyTimeout: "30s",
    version: 7,
  });
  const blank = buildConfigPayload({ ...baseForm, password: "" }, { version: 3 });
  assert.equal(blank.password, "");
  assert.equal(blank.version, 3);
});

test("emptyBindingRow returns expected defaults", () => {
  assert.deepEqual(emptyBindingRow("oaf-demo"), {
    serviceK8sName: "oaf-demo",
    skillNamespace: "",
    skillName: "",
    versionPin: "",
    labelPin: "",
    mode: "dry-run",
    enabled: true,
    note: "",
  });
});

test("buildBindingsPayload strips ui fields and honors pin kind", () => {
  const rows = [
    { id: 9, serviceK8sName: "oaf-demo", skillNamespace: " public ", skillName: " alpha ", versionPin: " 1.0.0 ", labelPin: "ignored", mode: "", enabled: true, note: " note ", createdAt: "t", updatedAt: "t" },
    { id: 10, serviceK8sName: "oaf-demo", skillNamespace: "", skillName: "beta", versionPin: "ignored", labelPin: " latest ", mode: "apply", enabled: false, note: "", createdAt: "t", updatedAt: "t" },
  ];
  const payload = buildBindingsPayload(rows, ["version", "label"]);
  assert.deepEqual(payload, [
    { serviceK8sName: "oaf-demo", skillNamespace: "public", skillName: "alpha", versionPin: "1.0.0", labelPin: "", mode: "dry-run", enabled: true, note: "note" },
    { serviceK8sName: "oaf-demo", skillNamespace: "", skillName: "beta", versionPin: "", labelPin: "latest", mode: "apply", enabled: false, note: "" },
  ]);
  assert.equal("id" in payload[0], false);
  assert.equal("createdAt" in payload[0], false);
});

test("bindingsHaveApply detects enabled apply rows only", () => {
  assert.equal(bindingsHaveApply([{ mode: "dry-run", enabled: true }]), false);
  assert.equal(bindingsHaveApply([{ mode: "apply", enabled: false }]), false);
  assert.equal(bindingsHaveApply([{ mode: "dry-run", enabled: true }, { mode: "apply", enabled: true }]), true);
  assert.equal(bindingsHaveApply([]), false);
});

test("passwordPlaceholder reflects configured state", () => {
  assert.equal(passwordPlaceholder(true), "已配置，留空不修改");
  assert.equal(passwordPlaceholder(false), "未配置，首次保存必填");
});
