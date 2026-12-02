/**
 * SSE 响应体读取（对话单次流与 /subscribe 续传共用）。
 *
 * 两个与"能否判断流还活着"直接相关的语义：
 * 1. **任何字节都算活性**：data 帧、`: connected` 就绪帧、`: hb` 心跳都是 chunk。
 *    只按 data 帧计时会把"已连上但本轮暂无增量"误判成断流。
 * 2. **空闲超时主动收流**：超过 idleTimeoutMs 没有任何 chunk 时取消读取并返回
 *    idleTimedOut=true，由调用方决定重连（durable SSE 回放保证按游标重连不丢事件）。
 *    没有这层保护时，半开连接上的 reader.read() 会永久挂起，UI 停在"执行中"。
 */
export interface SseStreamOptions {
  /** 每个 data 帧回调（已去掉 `data:` 前缀） */
  onFrame: (data: string) => void;
  /** 空闲阈值（毫秒）；任何 chunk（含 comment 心跳）都刷新；未设置/≤0 不启用 */
  idleTimeoutMs?: number;
}

export interface SseStreamResult {
  /** 最后一个 SSE `id:` 行（= 服务端事件 seq，作为续传游标）；没有时为 0 */
  lastSeq: number;
  /** 是否因空闲超时被主动取消（true = 连接疑似失效，调用方应按游标重连） */
  idleTimedOut: boolean;
}

export async function readSseStream(
  body: ReadableStream<Uint8Array>,
  opts: SseStreamOptions,
): Promise<SseStreamResult> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  const idleTimeoutMs = opts.idleTimeoutMs && opts.idleTimeoutMs > 0 ? opts.idleTimeoutMs : 0;

  let buf = "";
  let lastSeq = 0;
  let idleTimedOut = false;
  let lastByteAt = Date.now();

  const timer = idleTimeoutMs
    ? setInterval(() => {
        if (Date.now() - lastByteAt < idleTimeoutMs) return;
        idleTimedOut = true;
        void reader.cancel().catch(() => {});
      }, Math.min(idleTimeoutMs, 1000))
    : null;

  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      lastByteAt = Date.now();
      buf += decoder.decode(value, { stream: true });
      const frames = buf.split(/\r?\n\r?\n/);
      buf = frames.pop() ?? "";
      for (const frame of frames) {
        for (const line of frame.split(/\r?\n/)) {
          if (line.startsWith("id:")) {
            const seq = Number(line.slice(3).trim());
            if (Number.isFinite(seq) && seq > lastSeq) lastSeq = seq;
          } else if (line.startsWith("data:")) {
            opts.onFrame(line.slice(5).trimStart());
          }
        }
      }
    }
  } finally {
    if (timer) clearInterval(timer);
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }

  return { lastSeq, idleTimedOut };
}
