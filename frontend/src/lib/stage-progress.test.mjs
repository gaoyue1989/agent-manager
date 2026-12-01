import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { appendStageStep, groupRenderItems, resolveTimelineHeadline, sameToolsList, setTurnSummary } from "./stage-progress.ts";

describe("stage-progress", () => {
  it("appends deduplicated stage steps onto last assistant message", () => {
    const base = [
      { role: "user", content: "查服务" },
      { role: "assistant", content: "", pending: true },
    ];
    const s1 = appendStageStep(base, "正在查询平台服务列表");
    const s2 = appendStageStep(s1, "正在查询平台服务列表");
    const s3 = appendStageStep(s2, "正在核对默认配置");
    assert.deepEqual(s3[1].stages, ["正在查询平台服务列表", "正在核对默认配置"]);
  });

  it("sets turnSummary on last assistant message", () => {
    const base = [{ role: "assistant", content: "完成", stages: ["正在查询平台服务列表"] }];
    const next = setTurnSummary(base, "已查询平台已发布服务与默认配置");
    assert.equal(next[0].turnSummary, "已查询平台已发布服务与默认配置");
    assert.equal(resolveTimelineHeadline(next[0].stages, next[0].turnSummary), "已查询平台已发布服务与默认配置");
  });

  it("groups preceding tool messages into assistant when stages are present", () => {
    const msgs = [
      { role: "user", content: "查服务" },
      { role: "tool", content: "list_services" },
      { role: "tool", content: "get_platform_defaults" },
      { role: "assistant", content: "结果如下", stages: ["正在查询平台服务与默认配置"], turnSummary: "已查询平台服务与默认配置" },
    ];
    const grouped = groupRenderItems(msgs);
    assert.equal(grouped.length, 2);
    assert.equal(grouped[0].msg.role, "user");
    assert.equal(grouped[1].msg.role, "assistant");
    assert.equal(grouped[1].tools.length, 2);
  });

  it("keeps standalone tool steps when assistant has no stages", () => {
    const msgs = [
      { role: "user", content: "查服务" },
      { role: "tool", content: "list_services" },
      { role: "assistant", content: "结果如下" },
    ];
    const grouped = groupRenderItems(msgs);
    assert.equal(grouped.length, 3);
    assert.equal(grouped[1].msg.role, "tool");
  });
});

it("groupRenderItems keeps assistant key stable as tools splice before it (#869)", () => {
  const base = [
    { role: "user", content: "hi" },
    { role: "assistant", content: "", stages: ["step1"] },
  ];
  const with1 = [
    { role: "user", content: "hi" },
    { role: "tool", content: "t1" },
    { role: "assistant", content: "", stages: ["step1"] },
  ];
  const with2 = [
    { role: "user", content: "hi" },
    { role: "tool", content: "t1" },
    { role: "tool", content: "t2" },
    { role: "assistant", content: "", stages: ["step1", "step2"] },
  ];
  const k0 = groupRenderItems(base).find((x) => x.msg.role === "assistant").key;
  const k1 = groupRenderItems(with1).find((x) => x.msg.role === "assistant").key;
  const k2 = groupRenderItems(with2).find((x) => x.msg.role === "assistant").key;
  assert.equal(k0, k1);
  assert.equal(k1, k2);
});

it("appendStageStep and setTurnSummary skip confirm and quota placeholder bubbles (#859)", () => {
  const msgs = [
    { role: "user", content: "deploy" },
    { role: "assistant", content: "", stages: ["正在准备部署"] },
    { role: "assistant", content: "", confirm: { id: "c1" } },
  ];
  const afterStep = appendStageStep(msgs, "正在校验");
  assert.deepEqual(afterStep[1].stages, ["正在准备部署", "正在校验"]);
  assert.equal(afterStep[2].stages, undefined);
  const afterSum = setTurnSummary(afterStep, "已部署");
  assert.equal(afterSum[1].turnSummary, "已部署");
  assert.equal(afterSum[2].turnSummary, undefined);
});

it("groupRenderItems reuses empty tools ref and sameToolsList compares element references (#913)", () => {
  const u1 = { role: "user", content: "hi" };
  const t1 = { role: "tool", content: "list" };
  const a1 = { role: "assistant", content: "done", stages: ["step1"] };
  const u2 = { role: "user", content: "next" };
  const g1 = groupRenderItems([u1, t1, a1, u2]);
  const g2 = groupRenderItems([u1, t1, a1, u2, { role: "assistant", content: "streaming" }]);
  assert.equal(g1[0].tools, g2[0].tools);
  assert.equal(g1[2].tools, g2[2].tools);
  assert.equal(sameToolsList(g1[1].tools, g2[1].tools), true);
  assert.equal(sameToolsList(g1[1].tools, [{ role: "tool", content: "list" }]), false);
  assert.equal(sameToolsList(undefined, []), true);
});
