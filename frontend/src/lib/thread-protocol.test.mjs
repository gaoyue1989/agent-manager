import assert from "node:assert/strict";
import { test } from "node:test";
import {
  buildAguiClientSnippet,
  buildAguiRunsEndpoint,
  isAguiProtocol,
  normalizeThreadProtocol,
} from "./thread-protocol.ts";

test("normalizeThreadProtocol recognizes agui and defaults to native", () => {
  assert.equal(normalizeThreadProtocol("agui"), "agui");
  assert.equal(normalizeThreadProtocol("AGUI"), "agui");
  assert.equal(normalizeThreadProtocol(" agui "), "agui");
  assert.equal(normalizeThreadProtocol("native"), "native");
  assert.equal(normalizeThreadProtocol(""), "native");
  assert.equal(normalizeThreadProtocol(undefined), "native");
  assert.equal(isAguiProtocol("agui"), true);
  assert.equal(isAguiProtocol("native"), false);
});

test("buildAguiRunsEndpoint trims trailing slashes and falls back to shortName", () => {
  assert.equal(
    buildAguiRunsEndpoint("https://gw.example.com/agent/demo/", "demo"),
    "https://gw.example.com/agent/demo/agui/runs"
  );
  assert.equal(
    buildAguiRunsEndpoint("", "release-agent"),
    "http://{INGRESS_HOST}/agent/release-agent/agui/runs"
  );
});

test("buildAguiClientSnippet includes @oaf/agui-client and /agui/runs endpoint", () => {
  const snippet = buildAguiClientSnippet("https://gw.example.com/agent/demo", "demo", "ak-1234");
  assert.ok(snippet.includes("@oaf/agui-client"));
  assert.ok(snippet.includes("PlatformAguiAgent"));
  assert.ok(snippet.includes("https://gw.example.com/agent/demo/agui/runs"));
  assert.ok(snippet.includes("Bearer ak-1234..."));
});
