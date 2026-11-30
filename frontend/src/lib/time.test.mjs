import assert from "node:assert/strict";
import test from "node:test";
import { formatDate, formatDateTime, formatShortDateTime, formatTime } from "./time.ts";

test("formats UTC ISO timestamps into Asia/Shanghai +08:00", () => {
  assert.equal(formatDateTime("2026-11-30T02:53:25Z"), "2026-11-30 10:53:25");
  assert.equal(formatShortDateTime("2026-11-07T15:10:00Z"), "2026-11-07 23:10");
  assert.equal(formatDate("2026-11-29T16:30:00Z"), "2026-11-30");
  assert.equal(formatTime("2026-11-30T02:53:25Z"), "10:53:25");
});

test("preserves explicit +08:00 and bare timestamps in Asia/Shanghai", () => {
  assert.equal(formatDateTime("2026-11-30T10:53:25+08:00"), "2026-11-30 10:53:25");
  assert.equal(formatDateTime("2026-11-30 10:53:25"), "2026-11-30 10:53:25");
  assert.equal(formatDateTime(null, "—"), "—");
  assert.equal(formatShortDateTime("", "—"), "—");
});
