import assert from "node:assert/strict";
import { test } from "node:test";
import { normalizeRuntimeSkills } from "./agent-skills.ts";

test("normalizeRuntimeSkills returns empty array for non-array input", () => {
  assert.deepEqual(normalizeRuntimeSkills(null), []);
  assert.deepEqual(normalizeRuntimeSkills(undefined), []);
  assert.deepEqual(normalizeRuntimeSkills("nope"), []);
  assert.deepEqual(normalizeRuntimeSkills(42), []);
  assert.deepEqual(normalizeRuntimeSkills({ skills: [{ name: "a" }] }), []);
});

test("normalizeRuntimeSkills skips non-object and nameless entries", () => {
  const out = normalizeRuntimeSkills([
    null,
    "x",
    7,
    [],
    { description: "no name" },
    { name: "" },
    { name: "  " },
    { name: 123 },
    { name: "keep-me" },
  ]);
  assert.deepEqual(out, [
    { name: "keep-me", description: "", displayName: "", version: "", source: "", enabled: true },
  ]);
});

test("normalizeRuntimeSkills fills defaults for missing fields", () => {
  const out = normalizeRuntimeSkills([{ name: "alpha" }]);
  assert.deepEqual(out, [
    { name: "alpha", description: "", displayName: "", version: "", source: "", enabled: true },
  ]);
});

test("normalizeRuntimeSkills ignores unknown fields and coerces non-string values to empty string", () => {
  const out = normalizeRuntimeSkills([
    {
      name: "beta",
      description: 12,
      displayName: null,
      version: { v: 1 },
      source: ["local"],
      required: true,
      dynamic: true,
      declaredButMissing: false,
    },
  ]);
  assert.deepEqual(out, [
    { name: "beta", description: "", displayName: "", version: "", source: "", enabled: true },
  ]);
  assert.deepEqual(Object.keys(out[0]).sort(), [
    "description",
    "displayName",
    "enabled",
    "name",
    "source",
    "version",
  ]);
});

test("normalizeRuntimeSkills maps full runtime payload entries", () => {
  const out = normalizeRuntimeSkills([
    {
      name: "teach-impeccable",
      description: "desc",
      displayName: "Display",
      version: "1.2.3",
      source: "local-dynamic",
      required: false,
      dynamic: true,
      declaredButMissing: false,
      enabled: true,
    },
    {
      name: "declared-skill",
      description: "d2",
      displayName: "",
      version: "",
      source: "local",
      required: true,
      dynamic: false,
      declaredButMissing: false,
      enabled: true,
    },
  ]);
  assert.deepEqual(out, [
    { name: "teach-impeccable", description: "desc", displayName: "Display", version: "1.2.3", source: "local-dynamic", enabled: true },
    { name: "declared-skill", description: "d2", displayName: "", version: "", source: "local", enabled: true },
  ]);
});

test("normalizeRuntimeSkills keeps enabled=false and defaults non-boolean enabled to true", () => {
  const out = normalizeRuntimeSkills([
    { name: "off", enabled: false, source: "local" },
    { name: "str-false", enabled: "false" },
    { name: "zero", enabled: 0 },
    { name: "null-enabled", enabled: null },
    { name: "missing-enabled" },
  ]);
  assert.deepEqual(out.map((s) => [s.name, s.enabled]), [
    ["off", false],
    ["str-false", true],
    ["zero", true],
    ["null-enabled", true],
    ["missing-enabled", true],
  ]);
});

test("normalizeRuntimeSkills preserves original order", () => {
  const out = normalizeRuntimeSkills([
    { name: "c" },
    { name: "a" },
    { name: "b", enabled: false },
    { name: "a" },
  ]);
  assert.deepEqual(out.map((s) => s.name), ["c", "a", "b", "a"]);
});

test("normalizeRuntimeSkills returns empty array for empty array input", () => {
  assert.deepEqual(normalizeRuntimeSkills([]), []);
});
