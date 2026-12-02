import assert from "node:assert/strict";
import { test } from "node:test";
import { readSseStream } from "./sse.ts";

const enc = new TextEncoder();

test("parses data frames across chunk boundaries and tracks the id cursor", async () => {
  const body = new ReadableStream({
    start(c) {
      c.enqueue(enc.encode("id: 1\ndata: {\"n\":1}\n\n: connected\n\nid: 2\nda"));
      c.enqueue(enc.encode("ta: {\"n\":2}\n\nid: 5\ndata: {\"n\":5}\n\n"));
      c.close();
    },
  });
  const frames = [];
  const result = await readSseStream(body, { onFrame: (data) => frames.push(data) });

  assert.deepEqual(frames, ["{\"n\":1}", "{\"n\":2}", "{\"n\":5}"], "comment 帧不回调，data 帧原样下发");
  assert.equal(result.lastSeq, 5, "游标取最大的 id");
  assert.equal(result.idleTimedOut, false, "正常关流不算空闲超时");
});

test("any chunk (comment heartbeat) counts as liveness", async () => {
  let emitted = 0;
  const body = new ReadableStream({
    async pull(c) {
      if (emitted >= 3) {
        c.close();
        return;
      }
      await new Promise((resolve) => setTimeout(resolve, 25));
      c.enqueue(enc.encode(": hb\n\n"));
      emitted++;
    },
  });

  const result = await readSseStream(body, { onFrame: () => {}, idleTimeoutMs: 60 });

  assert.equal(result.idleTimedOut, false, "心跳 comment 应持续刷新活性，不能按 data 帧计时");
});

test("a stalled stream is cancelled after the idle threshold", async () => {
  const body = new ReadableStream({
    start(c) {
      c.enqueue(enc.encode("id: 9\ndata: {\"n\":9}\n\n"));
    },
    pull() {
      return new Promise(() => {});
    },
  });

  const startedAt = Date.now();
  const result = await readSseStream(body, { onFrame: () => {}, idleTimeoutMs: 40 });

  assert.equal(result.idleTimedOut, true, "半开连接必须被主动收流，不能永久挂起");
  assert.equal(result.lastSeq, 9, "超时前解析到的游标仍要返回，供调用方续传");
  assert.ok(Date.now() - startedAt < 1000, "取消应立即生效");
});
