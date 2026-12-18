"use client";

import { useEffect, useRef, useState } from "react";
import { chatApi, marketApi, streamAguiRun, type BuddyMessage, type BuddySession } from "@/lib/buddy-api";

interface ChatLine {
  role: string;
  text: string;
}

function contentText(content: any): string {
  if (content == null) return "";
  if (typeof content === "string") return content;
  if (Array.isArray(content)) {
    return content.map((b) => b?.text || b?.content || "").join("");
  }
  if (typeof content === "object") {
    if (typeof content.text === "string") return content.text;
    if (Array.isArray(content.content)) {
      return content.content.map((b: any) => b?.text || "").join("");
    }
    return JSON.stringify(content);
  }
  return String(content);
}

export default function BuddyChatPage() {
  const [buddyKey, setBuddyKey] = useState("ops-buddy");
  const [buddyOptions, setBuddyOptions] = useState<string[]>([]);
  const [sessions, setSessions] = useState<BuddySession[]>([]);
  const [current, setCurrent] = useState<BuddySession | null>(null);
  const [messages, setMessages] = useState<BuddyMessage[]>([]);
  const [chat, setChat] = useState<ChatLine[]>([]);
  const [input, setInput] = useState("");
  const [error, setError] = useState("");
  const [sending, setSending] = useState(false);
  const [eventsLog, setEventsLog] = useState<any[]>([]);
  const [interrupts, setInterrupts] = useState<any[]>([]);
  const [pendingFiles, setPendingFiles] = useState<{ fileKey: string; fileName: string }[]>([]);
  const abortRef = useRef<AbortController | null>(null);

  async function safe(action: () => Promise<void>) {
    setError("");
    try { await action(); } catch (e: any) { setError(e?.message || "操作失败"); }
  }

  async function loadSessions() {
    const page = await chatApi.listSessions("page=1&pageSize=50");
    setSessions(page?.items || []);
  }

  useEffect(() => {
    safe(async () => {
      const mine = await marketApi.myBuddies("page=1&pageSize=100");
      const keys = Array.from(new Set((mine?.items || []).map((b: any) => b.buddyKey))) as string[];
      setBuddyOptions(keys);
      if (keys.length && !keys.includes("ops-buddy")) setBuddyKey(keys[0]);
      await loadSessions();
    });
  }, []);

  async function selectSession(session: BuddySession) {
    setCurrent(session);
    setChat([]);
    setEventsLog([]);
    setInterrupts([]);
    setPendingFiles([]);
    setBuddyKey(session.buddyKey);
    await safe(async () => {
      const page = await chatApi.messages(session.sessionKey);
      setMessages(page?.items || []);
      const archived: ChatLine[] = (page?.items || []).map((m: BuddyMessage) => ({
        role: m.role || "ASSISTANT",
        text: contentText(m.content),
      }));
      setChat(archived);
    });
  }

  async function createSession() {
    await safe(async () => {
      const session = await chatApi.createSession(buddyKey);
      await loadSessions();
      await selectSession(session);
    });
  }

  async function sendMessage() {
    if (!current || !input.trim() || sending) return;
    const text = input.trim();
    if (current.status === "ARCHIVE_ONLY") {
      setError("该会话已归档，请基于此会话新建");
      return;
    }
    setInput("");
    setSending(true);
    setError("");
    setEventsLog([]);
    setChat((prev) => [...prev, { role: "USER", text }, { role: "ASSISTANT", text: "" }]);
    const controller = new AbortController();
    abortRef.current = controller;
    try {
      await streamAguiRun({
        threadId: current.sessionKey,
        runId: crypto.randomUUID(),
        messages: [{ id: crypto.randomUUID(), role: "user", content: text }],
        forwardedProps: { fileIds: pendingFiles.map((f) => f.fileKey) },
      }, current.buddyKey || buddyKey, (event) => {
        setEventsLog((prev) => [...prev.slice(-80), event]);
        const type = String(event?.type || "");
        if (type === "TEXT_MESSAGE_CONTENT" || type === "TEXT_MESSAGE_CHUNK" || type === "TEXT_BLOCK_DELTA") {
          const delta = event.delta ?? event.content ?? event.text ?? "";
          if (delta) {
            setChat((prev) => {
              const copy = [...prev];
              if (copy.length) copy[copy.length - 1] = { ...copy[copy.length - 1], text: copy[copy.length - 1].text + delta };
              return copy;
            });
          }
        } else if (type === "RUN_ERROR") {
          setError(String(event.message || event.error || "对话执行失败"));
        } else if (type === "RUN_FINISHED") {
          const list = event.interrupts || event.interrupt || [];
          if (Array.isArray(list) && list.length) setInterrupts(list);
        } else if (type === "CUSTOM" && event.name === "file_ready") {
          const value = event.value || event.payload;
          if (value?.file_id) setMessages((prev) => [...prev, { id: Date.now(), role: "FILE", content: value }]);
        }
      }, controller.signal);
      setPendingFiles([]);
      await loadSessions();
    } catch (e: any) {
      if (e?.name !== "AbortError") setError(e?.message || "请求失败");
    } finally {
      setSending(false);
      abortRef.current = null;
    }
  }

  async function sendResume(approved: boolean) {
    if (!current || !interrupts.length) return;
    setSending(true);
    setError("");
    try {
      await streamAguiRun({
        threadId: current.sessionKey,
        runId: crypto.randomUUID(),
        resume: interrupts.map((item) => ({
          interruptId: item.id || item.interruptId,
          status: "resolved",
          payload: { approved },
        })),
      }, current.buddyKey || buddyKey, (event) => {
        setEventsLog((prev) => [...prev.slice(-80), event]);
        if (event?.type === "TEXT_MESSAGE_CONTENT" || event?.type === "TEXT_MESSAGE_CHUNK") {
          const delta = event.delta ?? event.content ?? "";
          if (delta) {
            setChat((prev) => {
              const copy = [...prev];
              if (copy.length) copy[copy.length - 1] = { ...copy[copy.length - 1], text: copy[copy.length - 1].text + delta };
              return copy;
            });
          }
        }
        if (event?.type === "RUN_ERROR") setError(String(event.message || event.error || "恢复失败"));
      });
      setInterrupts([]);
    } catch (e: any) {
      setError(e?.message || "恢复失败");
    } finally {
      setSending(false);
    }
  }

  async function uploadFile(file: File) {
    if (!current) return;
    await safe(async () => {
      const uploaded = await chatApi.uploadFile(current.sessionKey, file);
      setPendingFiles((prev) => [...prev, { fileKey: uploaded.fileKey, fileName: uploaded.fileName }]);
    });
  }

  async function stop() {
    if (!current) return;
    abortRef.current?.abort();
    await safe(async () => { await chatApi.stopSession(current.sessionKey); });
  }

  async function renameSession(session: BuddySession) {
    const title = window.prompt("会话标题", session.title || "");
    if (title === null) return;
    await safe(async () => { await chatApi.renameSession(session.sessionKey, title); await loadSessions(); });
  }

  async function deleteSession(session: BuddySession) {
    if (!window.confirm("确认删除该会话？")) return;
    await safe(async () => {
      await chatApi.deleteSession(session.sessionKey);
      if (current?.sessionKey === session.sessionKey) { setCurrent(null); setChat([]); setMessages([]); }
      await loadSessions();
    });
  }

  async function deriveSession() {
    if (!current) return;
    await safe(async () => {
      const created = await chatApi.createSession(current.buddyKey, current.sessionKey);
      await loadSessions();
      await selectSession(created);
    });
  }

  return (
    <div className="flex h-[calc(100vh-52px)] gap-3 p-3">
      <aside className="flex w-64 flex-none flex-col gap-2 border-r pr-3">
        <div className="flex gap-1">
          <input list="buddy-keys" value={buddyKey} onChange={(e) => setBuddyKey(e.target.value)} placeholder="伙伴 key"
            className="min-w-0 flex-1 rounded border px-2 py-1 text-sm" />
          <datalist id="buddy-keys">{buddyOptions.map((k) => <option key={k} value={k} />)}</datalist>
          <button onClick={createSession} className="rounded bg-blue-600 px-2 py-1 text-sm text-white">新建</button>
        </div>
        <div className="flex-1 space-y-1 overflow-auto">
          {sessions.map((s) => (
            <div key={s.sessionKey} className={`rounded border p-2 text-sm ${current?.sessionKey === s.sessionKey ? "border-blue-500 bg-blue-50" : ""}`}>
              <button className="block w-full text-left font-medium" onClick={() => selectSession(s)}>
                {s.title || "未命名会话"} <span className="text-xs text-gray-400">{s.status}</span>
              </button>
              <div className="mt-1 flex gap-2 text-xs text-gray-500">
                <button onClick={() => renameSession(s)}>重命名</button>
                <button className="text-red-500" onClick={() => deleteSession(s)}>删除</button>
              </div>
            </div>
          ))}
        </div>
      </aside>
      <main className="flex min-w-0 flex-1 flex-col">
        {!current && <div className="m-auto text-sm text-gray-500">选择或新建一个伙伴会话开始对话</div>}
        {current && (
          <>
            <div className="flex flex-wrap items-center justify-between gap-2 border-b pb-2">
              <div className="text-sm">
                <span className="font-medium">{current.title || current.sessionKey}</span>
                <span className="ml-2 text-gray-500">伙伴 {current.buddyKey} · {current.status}</span>
              </div>
              <div className="flex gap-2 text-sm">
                {current.status === "ARCHIVE_ONLY" && <button className="text-blue-600" onClick={deriveSession}>基于此会话新建</button>}
                <button className="text-gray-600" onClick={stop}>停止</button>
              </div>
            </div>
            {current.status === "ARCHIVE_ONLY" && (
              <div className="mt-2 rounded bg-amber-50 p-2 text-sm text-amber-700">会话已归档只读，可查看历史消息或基于此会话新建继续</div>
            )}
            {error && <div className="mt-2 rounded bg-red-50 p-2 text-sm text-red-700">{error}</div>}
            <div className="my-2 flex-1 space-y-2 overflow-auto rounded border p-3">
              {chat.map((line, i) => (
                <div key={i} className={`max-w-[85%] whitespace-pre-wrap rounded p-2 text-sm ${line.role === "USER" ? "ml-auto bg-blue-600 text-white" : "bg-gray-100 text-gray-900"}`}>
                  {line.text || (sending && i === chat.length - 1 ? "…" : "")}
                </div>
              ))}
              {messages.filter((m) => m.role === "FILE").map((m) => (
                <div key={m.id} className="rounded border bg-white p-2 text-xs text-gray-600">文件交付：{JSON.stringify(m.content)}</div>
              ))}
              {interrupts.length > 0 && (
                <div className="rounded border border-amber-300 bg-amber-50 p-3 text-sm">
                  <div className="font-medium">需要人工确认</div>
                  {interrupts.map((item, idx) => (
                    <div key={idx} className="mt-1 text-xs">{item.message || item.reason || item.id || JSON.stringify(item)}</div>
                  ))}
                  <div className="mt-2 flex gap-2">
                    <button disabled={sending} onClick={() => sendResume(true)} className="rounded bg-green-600 px-3 py-1 text-white">批准</button>
                    <button disabled={sending} onClick={() => sendResume(false)} className="rounded bg-red-600 px-3 py-1 text-white">拒绝</button>
                  </div>
                </div>
              )}
            </div>
            {pendingFiles.length > 0 && (
              <div className="mb-1 flex flex-wrap gap-1 text-xs">
                {pendingFiles.map((f) => <span key={f.fileKey} className="rounded bg-blue-50 px-2 py-1">{f.fileName} ({f.fileKey})</span>)}
              </div>
            )}
            <div className="flex gap-2">
              <label className="cursor-pointer rounded border px-2 py-2 text-sm">
                附件
                <input type="file" className="hidden" onChange={(e) => {
                  const file = e.target.files?.[0];
                  e.target.value = "";
                  if (file) uploadFile(file);
                }} />
              </label>
              <textarea value={input} onChange={(e) => setInput(e.target.value)} placeholder={current.status === "ARCHIVE_ONLY" ? "归档会话只读" : "输入消息，Enter 发送，Shift+Enter 换行"}
                disabled={current.status === "ARCHIVE_ONLY" || sending}
                onKeyDown={(e) => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); sendMessage(); } }}
                className="h-16 flex-1 resize-none rounded border px-2 py-1 text-sm" />
              <button onClick={sendMessage} disabled={sending || current.status === "ARCHIVE_ONLY" || !input.trim()}
                className="rounded bg-blue-600 px-4 py-2 text-sm text-white disabled:opacity-50">发送</button>
            </div>
            {eventsLog.length > 0 && (
              <details className="mt-2 text-xs text-gray-500">
                <summary>事件日志（{eventsLog.length}）</summary>
                <pre className="mt-1 max-h-32 overflow-auto rounded bg-gray-50 p-2">{eventsLog.map((e) => JSON.stringify(e)).join("\n")}</pre>
              </details>
            )}
          </>
        )}
      </main>
    </div>
  );
}
