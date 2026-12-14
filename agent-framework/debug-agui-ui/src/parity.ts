import {
  fetchJson,
  randomId,
  stopTurn,
  streamAguiEvents,
  streamAguiRun,
  streamNativeChat,
  uploadFile,
} from "./api";

export interface ParityCheckResult {
  id: string;
  name: string;
  status: "pass" | "fail" | "running" | "pending";
  durationMs?: number;
  detail: string;
}

export const PARITY_CASES: Array<{ id: string; name: string }> = [
  { id: "P1", name: "基础流式对话对等（AG-UI vs /threads/chat）" },
  { id: "P2", name: "会话协议绑定（/history 互通 + /subscribe 409 拦截）" },
  { id: "P3", name: "断联续传（POST /agui/runs 中断 → GET /agui/threads/{id}/events）" },
  { id: "P4", name: "模型校验对等（非法 model 拒绝语义一致）" },
  { id: "P5", name: "附件上传与 forwardedProps.fileIds 注入" },
  { id: "P6", name: "Skills / Tools 白名单透传（forwardedProps）" },
  { id: "P7", name: "HITL resume[] 预检与错误语义（invalid_resume / confirm_not_found）" },
  { id: "P8", name: "单轮停止端点联动（POST /threads/{id}/stop）" },
];

export async function runParitySuite(
  base: string,
  userId: string,
  prompt: string,
  onUpdate: (results: ParityCheckResult[]) => void
): Promise<ParityCheckResult[]> {
  const results: ParityCheckResult[] = PARITY_CASES.map((c) => ({
    id: c.id,
    name: c.name,
    status: "pending",
    detail: "",
  }));

  const setResult = (index: number, patch: Partial<ParityCheckResult>) => {
    results[index] = { ...results[index], ...patch };
    onUpdate([...results]);
  };

  const runOne = async (index: number, fn: () => Promise<string>) => {
    setResult(index, { status: "running", detail: "执行中..." });
    const start = performance.now();
    try {
      const detail = await fn();
      setResult(index, {
        status: "pass",
        durationMs: Math.round(performance.now() - start),
        detail,
      });
    } catch (err) {
      setResult(index, {
        status: "fail",
        durationMs: Math.round(performance.now() - start),
        detail: err instanceof Error ? err.message : String(err),
      });
    }
  };

  let p1ThreadId = "";

  await runOne(0, async () => {
    p1ThreadId = randomId("agui-p1");
    const nativeSid = randomId("chat-p1");
    const aguiFrames = await streamAguiRun(
      base,
      {
        threadId: p1ThreadId,
        runId: randomId("run"),
        messages: [{ id: randomId("m"), role: "user", content: prompt }],
      },
      userId
    );
    const aguiTypes = aguiFrames.map((f) => String(f.data.type ?? ""));
    const aguiText = aguiFrames
      .filter((f) => f.data.type === "TEXT_MESSAGE_CONTENT")
      .map((f) => String(f.data.delta ?? ""))
      .join("");

    if (!aguiTypes.includes("RUN_STARTED") || !aguiTypes.includes("RUN_FINISHED")) {
      throw new Error(`AG-UI 帧不完整: ${aguiTypes.join(",")}`);
    }

    const nativeFrames = await streamNativeChat(
      base,
      { sessionId: nativeSid, message: prompt, userId },
      userId
    );
    const nativeTypes = nativeFrames.map((f) => String(f.data.type ?? ""));
    const nativeText = nativeFrames
      .filter((f) => f.data.type === "TEXT_BLOCK_DELTA")
      .map((f) => String(f.data.delta ?? ""))
      .join("");

    if (!nativeTypes.includes("AGENT_START") || !nativeTypes.includes("AGENT_END")) {
      throw new Error(`Chat 帧不完整: ${nativeTypes.join(",")}`);
    }
    if (!aguiText.trim() || !nativeText.trim()) {
      throw new Error(`文本输出为空 (agui=${aguiText.length}, chat=${nativeText.length})`);
    }
    return `AG-UI(${aguiFrames.length}帧, ${aguiText.length}字) ↔ Chat(${nativeFrames.length}帧, ${nativeText.length}字)`;
  });

  await runOne(1, async () => {
    if (!p1ThreadId) throw new Error("P1 未生成会话");
    const hist = await fetchJson<{ messages?: Array<{ role?: string; content?: string }> }>(
      `${base}/threads/${encodeURIComponent(p1ThreadId)}/history`,
      userId
    );
    const msgCount = hist.messages?.length ?? 0;
    if (msgCount < 2) {
      throw new Error(`history 缺少 AG-UI 轮次消息 (count=${msgCount})`);
    }
    const resp = await fetch(
      `${base}/threads/${encodeURIComponent(p1ThreadId)}/subscribe?afterSeq=0`,
      { headers: userId ? { "X-User-Id": userId } : {} }
    );
    const subText = await resp.text();
    if (resp.status !== 409 || !subText.includes("protocol_mismatch")) {
      throw new Error(`原生 /subscribe 应返回 409 protocol_mismatch，实际 HTTP ${resp.status}`);
    }
    return `history=${msgCount}条消息, /subscribe 按协议隔离返回 409 protocol_mismatch`;
  });

  await runOne(2, async () => {
    const sid = randomId("agui-p3");
    const ctrl = new AbortController();
    let firstSeq = 0;
    await streamAguiRun(
      base,
      {
        threadId: sid,
        runId: randomId("run"),
        messages: [{ id: randomId("m"), role: "user", content: prompt }],
      },
      userId,
      {
        signal: ctrl.signal,
        onFrame: (f) => {
          if (firstSeq === 0 && typeof f.seq === "number" && f.seq > 0) {
            firstSeq = f.seq;
            ctrl.abort();
          }
        },
      }
    );
    if (firstSeq === 0) throw new Error("未捕获到首帧 seq 游标");
    const replay = await streamAguiEvents(base, sid, firstSeq, userId);
    const types = replay.map((f) => String(f.data.type ?? ""));
    if (!types.includes("RUN_FINISHED")) {
      throw new Error(`续传未补齐 RUN_FINISHED: ${types.join(",")}`);
    }
    const invalidSeq = replay.find((f) => typeof f.seq === "number" && f.seq <= firstSeq);
    if (invalidSeq) {
      throw new Error(`续传游标未严格递增: afterSeq=${firstSeq}, got=${invalidSeq.seq}`);
    }
    return `afterSeq=${firstSeq} 续传补齐 ${replay.length} 帧并收到 RUN_FINISHED`;
  });

  await runOne(3, async () => {
    const badModel = "__non_existent_model__";
    const aguiFrames = await streamAguiRun(
      base,
      {
        threadId: randomId("agui-p4"),
        runId: randomId("run"),
        messages: [{ id: randomId("m"), role: "user", content: "hi" }],
        forwardedProps: { model: badModel },
      },
      userId
    );
    const aguiErr = aguiFrames.find((f) => f.data.type === "RUN_ERROR");
    const nativeFrames = await streamNativeChat(
      base,
      { sessionId: randomId("chat-p4"), message: "hi", userId, model: badModel },
      userId
    );
    const nativeErr = nativeFrames.find((f) => f.data.type === "error");
    if (!aguiErr || !nativeErr) {
      throw new Error(`拒绝语义不一致: aguiErr=${!!aguiErr}, chatErr=${!!nativeErr}`);
    }
    return `双面均拒绝非法模型: AG-UI="${String(aguiErr.data.message ?? "")}"`;
  });

  await runOne(4, async () => {
    const file = new File(["agui parity test content 42"], "agui-parity.txt", {
      type: "text/plain",
    });
    const uploaded = await uploadFile(base, file, userId);
    const sid = randomId("agui-p5");
    const frames = await streamAguiRun(
      base,
      {
        threadId: sid,
        runId: randomId("run"),
        messages: [{ id: randomId("m"), role: "user", content: "请确认已收到我上传的文件" }],
        forwardedProps: { fileIds: [uploaded.file_id] },
      },
      userId
    );
    const types = frames.map((f) => String(f.data.type ?? ""));
    if (!types.includes("RUN_FINISHED")) {
      throw new Error(`附件轮未正常结束: ${types.join(",")}`);
    }
    const hist = await fetchJson<Record<string, unknown>>(
      `${base}/threads/${encodeURIComponent(sid)}/history`,
      userId
    );
    if (!JSON.stringify(hist).includes(uploaded.file_id)) {
      throw new Error(`history 未记录上传文件 ${uploaded.file_id}`);
    }
    return `fileId=${uploaded.file_id} 成功注入并落库 history`;
  });

  await runOne(5, async () => {
    const sid = randomId("agui-p6");
    const frames = await streamAguiRun(
      base,
      {
        threadId: sid,
        runId: randomId("run"),
        messages: [{ id: randomId("m"), role: "user", content: "回复 OK" }],
        forwardedProps: { skills: [], tools: [] },
      },
      userId
    );
    const types = frames.map((f) => String(f.data.type ?? ""));
    if (!types.includes("RUN_FINISHED") || types.includes("RUN_ERROR")) {
      throw new Error(`白名单透传失败: ${types.join(",")}`);
    }
    return `forwardedProps.skills=[] & tools=[] 透传并完成 (${frames.length}帧)`;
  });

  await runOne(6, async () => {
    const bad = await streamAguiRun(
      base,
      {
        threadId: randomId("agui-p7a"),
        runId: randomId("run"),
        messages: [],
        resume: [{ interruptId: "no-colon", status: "resolved", payload: { approved: true } }],
      },
      userId
    );
    const badErr = bad.find((f) => f.data.type === "RUN_ERROR");
    if (!badErr || !String(badErr.data.message ?? "").includes("invalid_resume")) {
      throw new Error("非法 interruptId 未返回 invalid_resume");
    }
    const missing = await streamAguiRun(
      base,
      {
        threadId: randomId("agui-p7b"),
        runId: randomId("run"),
        messages: [],
        resume: [{ interruptId: "run-x:call-x", status: "resolved", payload: { approved: true } }],
      },
      userId
    );
    const missErr = missing.find((f) => f.data.type === "RUN_ERROR");
    if (!missErr || !String(missErr.data.message ?? "").includes("confirm")) {
      throw new Error("无挂起 resume 未返回 confirm 预检错误");
    }
    return `invalid_resume & confirm_not_found 预检均命中`;
  });

  await runOne(7, async () => {
    const sid = randomId("agui-p8");
    const stopResp = await stopTurn(base, sid, userId);
    if (stopResp.status === 503) {
      throw new Error("turn-stop 未启用 (503)");
    }
    return `POST /threads/{id}/stop 可达 (HTTP ${stopResp.status})`;
  });

  return results;
}
