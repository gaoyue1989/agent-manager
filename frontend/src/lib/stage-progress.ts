export interface StageAwareMsg {
  role: string;
  content: string;
  pending?: boolean;
  stages?: string[];
  turnSummary?: string;
  confirm?: unknown;
  quota?: unknown;
}

export interface GroupedRenderItem<T extends StageAwareMsg> {
  key: number;
  msg: T;
  tools: T[];
}

export function appendStageStep<T extends StageAwareMsg>(messages: T[], text: unknown): T[] {
  if (typeof text !== "string") return messages;
  const trimmed = text.trim();
  if (!trimmed) return messages;
  const next = [...messages];
  for (let i = next.length - 1; i >= 0; i--) {
    if (next[i].role === "assistant" && !next[i].confirm && !next[i].quota) {
      const prevStages = next[i].stages ?? [];
      if (prevStages.length > 0 && prevStages[prevStages.length - 1] === trimmed) {
        return messages;
      }
      next[i] = { ...next[i], stages: [...prevStages, trimmed] };
      return next;
    }
  }
  return messages;
}

export function setTurnSummary<T extends StageAwareMsg>(messages: T[], summary: unknown): T[] {
  if (typeof summary !== "string") return messages;
  const trimmed = summary.trim();
  if (!trimmed) return messages;
  const next = [...messages];
  for (let i = next.length - 1; i >= 0; i--) {
    if (next[i].role === "assistant" && !next[i].confirm && !next[i].quota) {
      next[i] = { ...next[i], turnSummary: trimmed };
      return next;
    }
  }
  return messages;
}

const EMPTY_TOOLS: never[] = [];

export function sameToolsList<T>(a?: readonly T[], b?: readonly T[]): boolean {
  if (a === b) return true;
  if (!a || !b) return (a?.length ?? 0) === 0 && (b?.length ?? 0) === 0;
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (!Object.is(a[i], b[i])) return false;
  }
  return true;
}

export function groupRenderItems<T extends StageAwareMsg>(messages: T[]): GroupedRenderItem<T>[] {
  const items: GroupedRenderItem<T>[] = [];
  let pendingTools: T[] = [];
  let nonToolIdx = 0;
  for (let i = 0; i < messages.length; i++) {
    const m = messages[i];
    if (m.role === "tool") {
      pendingTools.push(m);
      continue;
    }
    const stableKey = nonToolIdx++;
    if (m.role === "assistant" && (m.stages?.length || m.turnSummary)) {
      items.push({ key: stableKey, msg: m, tools: pendingTools.length > 0 ? pendingTools : EMPTY_TOOLS });
      pendingTools = [];
      continue;
    }
    for (let j = 0; j < pendingTools.length; j++) {
      items.push({ key: (stableKey + 1) * 10000 + j, msg: pendingTools[j], tools: EMPTY_TOOLS });
    }
    pendingTools = [];
    items.push({ key: stableKey, msg: m, tools: EMPTY_TOOLS });
  }
  for (let j = 0; j < pendingTools.length; j++) {
    items.push({ key: (nonToolIdx + 1) * 10000 + j, msg: pendingTools[j], tools: EMPTY_TOOLS });
  }
  return items;
}

export function resolveTimelineHeadline(stages: string[], turnSummary?: string): string {
  if (turnSummary && turnSummary.trim()) return turnSummary.trim();
  if (stages.length > 0) return stages[stages.length - 1];
  return "执行过程";
}
