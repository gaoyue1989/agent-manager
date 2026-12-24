export type RuntimeSkill = {
  name: string;
  description: string;
  displayName: string;
  version: string;
  source: string;
  enabled: boolean;
};

function asString(value: unknown): string {
  return typeof value === "string" ? value : "";
}

function asEnabled(value: unknown): boolean {
  return typeof value === "boolean" ? value : true;
}

export function normalizeRuntimeSkills(raw: unknown): RuntimeSkill[] {
  if (!Array.isArray(raw)) return [];
  const out: RuntimeSkill[] = [];
  for (const item of raw) {
    if (item === null || typeof item !== "object" || Array.isArray(item)) continue;
    const rec = item as Record<string, unknown>;
    const name = asString(rec.name);
    if (name.trim() === "") continue;
    out.push({
      name,
      description: asString(rec.description),
      displayName: asString(rec.displayName),
      version: asString(rec.version),
      source: asString(rec.source),
      enabled: asEnabled(rec.enabled),
    });
  }
  return out;
}

export const SKILLS_PAGE_SIZE_OPTIONS = [10, 20, 50] as const;
export const DEFAULT_SKILLS_PAGE_SIZE = 20;

export interface PagedSkills<T> {
  items: T[];
  page: number;
  pageSize: number;
  total: number;
  totalPages: number;
}

// 通用前端分页：页码与页大小做防御性收敛（非法/越界值回落到第 1 页或末页），
// 空列表下 totalPages 恒为 1，保证页脚「第 1 / 1 页」与禁用上一页/下一页。
export function paginateSkills<T>(items: readonly T[], page: number, pageSize: number): PagedSkills<T> {
  const safeSize = Number.isFinite(pageSize) && pageSize > 0 ? Math.floor(pageSize) : DEFAULT_SKILLS_PAGE_SIZE;
  const total = items.length;
  const totalPages = Math.max(1, Math.ceil(total / safeSize));
  const rawPage = Number.isFinite(page) ? Math.floor(page) : 1;
  const safePage = Math.min(Math.max(1, rawPage), totalPages);
  const start = (safePage - 1) * safeSize;
  return {
    items: items.slice(start, start + safeSize),
    page: safePage,
    pageSize: safeSize,
    total,
    totalPages,
  };
}

// 按技能名检索：关键词 trim + 小写后做包含匹配，同时兼容 name 与可选 displayName；
// 空关键词原样返回全部条目（不复制排序）。
export function filterSkillsByName<T extends { name: string; displayName?: string }>(
  items: readonly T[],
  keyword: string,
): T[] {
  const needle = keyword.trim().toLowerCase();
  if (needle === "") return items.slice();
  return items.filter((item) => {
    if (item.name.toLowerCase().includes(needle)) return true;
    const displayName = typeof item.displayName === "string" ? item.displayName : "";
    return displayName.toLowerCase().includes(needle);
  });
}
