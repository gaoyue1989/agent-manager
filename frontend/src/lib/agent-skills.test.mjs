import assert from "node:assert/strict";
import { test } from "node:test";
import { DEFAULT_SKILLS_PAGE_SIZE, SKILLS_PAGE_SIZE_OPTIONS, clampSkillsPage, filterSkillsByName, normalizeRuntimeSkills, paginateSkills } from "./agent-skills.ts";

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

test("paginateSkills slices items by page and pageSize", () => {
  const items = ["a", "b", "c", "d", "e"];
  const first = paginateSkills(items, 1, 2);
  assert.deepEqual(first, { items: ["a", "b"], page: 1, pageSize: 2, total: 5, totalPages: 3 });
  const middle = paginateSkills(items, 2, 2);
  assert.deepEqual(middle.items, ["c", "d"]);
  const last = paginateSkills(items, 3, 2);
  assert.deepEqual(last.items, ["e"]);
  assert.equal(last.page, 3);
});

test("paginateSkills clamps out-of-range and invalid pages", () => {
  const items = Array.from({ length: 12 }, (_, i) => i);
  assert.equal(paginateSkills(items, 0, 5).page, 1);
  assert.equal(paginateSkills(items, -4, 5).page, 1);
  assert.equal(paginateSkills(items, 99, 5).page, 3);
  assert.equal(paginateSkills(items, Number.NaN, 5).page, 1);
  assert.deepEqual(paginateSkills(items, 99, 5).items, [10, 11]);
});

test("paginateSkills falls back to default page size and handles empty lists", () => {
  const items = Array.from({ length: 25 }, (_, i) => i);
  const fallback = paginateSkills(items, 1, 0);
  assert.equal(fallback.pageSize, DEFAULT_SKILLS_PAGE_SIZE);
  assert.equal(fallback.items.length, DEFAULT_SKILLS_PAGE_SIZE);
  assert.equal(paginateSkills(items, 1, Number.NaN).pageSize, DEFAULT_SKILLS_PAGE_SIZE);
  assert.equal(paginateSkills(items, 1, -10).pageSize, DEFAULT_SKILLS_PAGE_SIZE);
  assert.deepEqual(paginateSkills([], 3, 10), { items: [], page: 1, pageSize: 10, total: 0, totalPages: 1 });
});

test("SKILLS_PAGE_SIZE_OPTIONS exposes expected choices and includes default", () => {
  assert.deepEqual([...SKILLS_PAGE_SIZE_OPTIONS], [10, 20, 50]);
  assert.ok(SKILLS_PAGE_SIZE_OPTIONS.includes(DEFAULT_SKILLS_PAGE_SIZE));
});

test("filterSkillsByName trims keyword and matches name case-insensitively", () => {
  const items = [{ name: "teach-impeccable" }, { name: "pdf-tools" }, { name: "Alpha" }];
  assert.deepEqual(filterSkillsByName(items, "").map((s) => s.name), ["teach-impeccable", "pdf-tools", "Alpha"]);
  assert.deepEqual(filterSkillsByName(items, "   ").map((s) => s.name), ["teach-impeccable", "pdf-tools", "Alpha"]);
  assert.deepEqual(filterSkillsByName(items, " IMPECC ").map((s) => s.name), ["teach-impeccable"]);
  assert.deepEqual(filterSkillsByName(items, "alpha").map((s) => s.name), ["Alpha"]);
  assert.deepEqual(filterSkillsByName(items, "nope"), []);
});

test("filterSkillsByName also matches optional displayName and preserves item identity", () => {
  const items = [
    { name: "alpha", displayName: "阿尔法技能" },
    { name: "beta", displayName: "" },
    { name: "gamma" },
  ];
  assert.deepEqual(filterSkillsByName(items, "阿尔法").map((s) => s.name), ["alpha"]);
  assert.equal(filterSkillsByName(items, "alpha")[0], items[0]);
  assert.deepEqual(filterSkillsByName(items, "a").map((s) => s.name), ["alpha", "beta", "gamma"]);
});

test("clampSkillsPage caps the page after deleting the last row of the final page", () => {
  assert.equal(clampSkillsPage(3, 25, 10), 3);
  assert.equal(clampSkillsPage(3, 21, 10), 3);
  assert.equal(clampSkillsPage(3, 20, 10), 2);
  assert.equal(clampSkillsPage(3, 10, 10), 1);
  assert.equal(clampSkillsPage(3, 0, 10), 1);
  assert.equal(clampSkillsPage(0, 25, 10), 1);
  assert.equal(clampSkillsPage(-2, 25, 10), 1);
  assert.equal(clampSkillsPage(Number.NaN, 25, 10), 1);
  assert.equal(clampSkillsPage(2, 25, Number.NaN), 2);
  assert.equal(clampSkillsPage(2, 25, 0), 2);
});
