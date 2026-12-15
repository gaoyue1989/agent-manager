import test from "node:test";
import assert from "node:assert/strict";
import { HttpAgent } from "@ag-ui/client";
import {
  AGUI_CUSTOM_EVENT_NAMES,
  PlatformAguiAgent,
  buildForwardedProps,
  buildHitlResumePayload,
  replayAguiEvents,
  stopAguiTurn,
  uploadAguiFile,
} from "../dist/index.js";

test("AGUI_CUSTOM_EVENT_NAMES exposes all platform custom events", () => {
  assert.deepEqual(AGUI_CUSTOM_EVENT_NAMES, {
    TOKEN_USAGE: "token_usage",
    TOOL_CALL_SUMMARY: "tool_call_summary",
    TOOL_RESULT_PREVIEW: "tool_result_preview",
    FILE_READY: "file_ready",
    MCP_APP_UI: "mcp_app_ui",
    REMOTE_AGENT_EVENT: "remote_agent_event",
    PLATFORM_CONTROL: "platform.control",
    SUBAGENT_EXPOSED: "subagent_exposed",
    CONFIRM_ROUTED: "confirm_routed",
  });
});

test("buildForwardedProps merges options and preserves explicit default model reset", () => {
  const props = buildForwardedProps(
    {
      model: "gpt-4o",
      fileIds: ["f-1", "f-2"],
      skills: ["deploy"],
      tools: ["kubectl"],
      systemPrompt: "Be concise.",
    },
    { existing: true }
  );
  assert.deepEqual(props, {
    existing: true,
    model: "gpt-4o",
    fileIds: ["f-1", "f-2"],
    skills: ["deploy"],
    tools: ["kubectl"],
    systemPrompt: "Be concise.",
  });

  const withSystem = buildForwardedProps({
    model: "system",
    fileIds: [],
    systemPrompt: "   ",
  });
  assert.deepEqual(withSystem, { model: "system" });

  const withEmpty = buildForwardedProps({ model: "" });
  assert.deepEqual(withEmpty, { model: "" });
});

test("PlatformAguiAgent merges forwardedProps in run() and preserves getOptions in clone()", () => {
  const calls = [];
  const origRun = HttpAgent.prototype.run;
  HttpAgent.prototype.run = function mockRun(input) {
    calls.push(input);
    return { mocked: true, input };
  };
  try {
    const agent = new PlatformAguiAgent({
      url: "https://example.com/agent/demo/agui/runs",
      threadId: "t-1",
      headers: {
        "X-User-Id": "u-42",
        Authorization: "Bearer ak-test",
      },
      getOptions: () => ({
        model: "claude-3.7",
        fileIds: ["file-9"],
        skills: ["ops"],
        tools: [],
        systemPrompt: "Answer in Chinese.",
      }),
    });

    const cloned = agent.clone();
    assert.ok(cloned instanceof PlatformAguiAgent);
    cloned.run({
      threadId: "t-1",
      runId: "r-1",
      messages: [],
      tools: [],
      context: [],
      state: {},
      forwardedProps: { traceId: "tr-1" },
    });

    assert.equal(calls.length, 1);
    assert.deepEqual(calls[0].forwardedProps, {
      traceId: "tr-1",
      model: "claude-3.7",
      fileIds: ["file-9"],
      skills: ["ops"],
      tools: [],
      systemPrompt: "Answer in Chinese.",
    });
  } finally {
    HttpAgent.prototype.run = origRun;
  }
});

test("buildHitlResumePayload builds single and batch resume payloads", () => {
  const single = buildHitlResumePayload({
    interruptId: "run-1:tc-1",
    approved: true,
    editedArgs: { env: "staging" },
    reason: "verified",
    acceptRule: true,
  });
  assert.deepEqual(single, [
    {
      interruptId: "run-1:tc-1",
      status: "resolved",
      payload: {
        approved: true,
        editedArgs: { env: "staging" },
        reason: "verified",
        acceptRule: true,
      },
    },
  ]);

  const batch = buildHitlResumePayload([
    { interruptId: "run-1:tc-1", approved: false, status: "rejected", reason: "denied" },
  ]);
  assert.deepEqual(batch, [
    {
      interruptId: "run-1:tc-1",
      status: "rejected",
      payload: {
        approved: false,
        reason: "denied",
      },
    },
  ]);

  assert.throws(() => buildHitlResumePayload({ interruptId: "  ", approved: true }), /interruptId is required/);
});

test("replayAguiEvents parses chunked SSE frames, seq ids, and skips heartbeats", async () => {
  const encoder = new TextEncoder();
  const chunks = [
    ":hb\n\nid: 10\ndata: {\"type\":\"RUN_STARTED\",\"threadId\":\"t 1\"}\n\n",
    "id: 11\r\ndata: {\"type\":\"CUSTOM\",\"name\":\"file_ready\"",
    ",\"value\":{\"file_id\":\"f-1\"}}\r\n\r\n",
  ];
  let capturedUrl = "";
  let capturedHeaders = {};
  const mockFetch = async (url, init) => {
    capturedUrl = String(url);
    capturedHeaders = init?.headers ?? {};
    let idx = 0;
    const body = new ReadableStream({
      pull(controller) {
        if (idx < chunks.length) {
          controller.enqueue(encoder.encode(chunks[idx++]));
        } else {
          controller.close();
        }
      },
    });
    return new Response(body, { status: 200 });
  };

  const streamed = [];
  const frames = await replayAguiEvents("https://host/agent/demo/", "t 1", {
    afterSeq: 9,
    runId: "r-7",
    userId: "u-9",
    headers: { Authorization: "Bearer tok" },
    onFrame: (f) => streamed.push(f),
    fetchImpl: mockFetch,
  });

  assert.equal(capturedUrl, "https://host/agent/demo/agui/threads/t%201/events?afterSeq=9&runId=r-7");
  assert.equal(capturedHeaders["X-User-Id"], "u-9");
  assert.equal(capturedHeaders.Authorization, "Bearer tok");
  assert.equal(frames.length, 2);
  assert.deepEqual(streamed, frames);
  assert.equal(frames[0].seq, 10);
  assert.equal(frames[0].data.type, "RUN_STARTED");
  assert.equal(frames[1].seq, 11);
  assert.equal(frames[1].data.name, "file_ready");
});

test("stopAguiTurn posts to /threads/{threadId}/stop with headers", async () => {
  let capturedUrl = "";
  let capturedInit = null;
  const mockFetch = async (url, init) => {
    capturedUrl = String(url);
    capturedInit = init;
    return new Response(JSON.stringify({ status: "stopping" }), { status: 202 });
  };

  const res = await stopAguiTurn("https://host/agent/demo", "sid/1", {
    userId: "u-1",
    headers: { Authorization: "Bearer ak-1" },
    fetchImpl: mockFetch,
  });

  assert.equal(capturedUrl, "https://host/agent/demo/threads/sid%2F1/stop");
  assert.equal(capturedInit.method, "POST");
  assert.equal(capturedInit.headers["X-User-Id"], "u-1");
  assert.equal(capturedInit.headers.Authorization, "Bearer ak-1");
  assert.equal(res.status, 202);
  assert.equal(res.ok, true);
  assert.deepEqual(res.body, { status: "stopping" });
});

test("uploadAguiFile sends multipart FormData to /files/upload", async () => {
  let capturedUrl = "";
  let capturedBody = null;
  const mockFetch = async (url, init) => {
    capturedUrl = String(url);
    capturedBody = init.body;
    return new Response(
      JSON.stringify({ file_id: "f-99", file_name: "note.txt", size: 5 }),
      { status: 200 }
    );
  };

  const blob = new Blob(["hello"], { type: "text/plain" });
  const uploaded = await uploadAguiFile("https://host/agent/demo", blob, {
    userId: "u-5",
    sessionId: "s-5",
    fileName: "note.txt",
    fetchImpl: mockFetch,
  });

  assert.equal(capturedUrl, "https://host/agent/demo/files/upload");
  assert.ok(capturedBody instanceof FormData);
  assert.equal(capturedBody.get("userId"), "u-5");
  assert.equal(capturedBody.get("sessionId"), "s-5");
  assert.equal(uploaded.file_id, "f-99");
  assert.equal(uploaded.file_name, "note.txt");
});

test("replayAguiEvents resets seq per event, joins multiline data, and flushes utf8", async () => {
  const enc = new TextEncoder();
  const payload = 'id: 5\ndata: {"type":"TEXT_MESSAGE_CONTENT",\ndata: "delta":"你好世界"}\n\ndata: {"type":"RUN_FINISHED"}\n';
  const bytes = enc.encode(payload);
  const splitAt = bytes.length - 20;
  const stream = new ReadableStream({
    start(controller) {
      controller.enqueue(bytes.slice(0, splitAt));
      controller.enqueue(bytes.slice(splitAt));
      controller.close();
    },
  });
  const frames = await replayAguiEvents("https://example.com", "t-1", {
    fetchImpl: async () => new Response(stream, { status: 200 }),
  });
  assert.equal(frames.length, 2);
  assert.equal(frames[0].seq, 5);
  assert.equal(frames[0].data.delta, "你好世界");
  assert.equal(frames[1].seq, undefined);
  assert.equal(frames[1].data.type, "RUN_FINISHED");
});
