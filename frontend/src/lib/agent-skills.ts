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

export function paginateSkills<T>(items: readonly T[], page: number, pageSize: number): PagedSkills<T> {
  const safeSize = Number.isFinite(pageSize) && pageSize > 0 ? Math.floor(pageSize) : DEFAULT_SKILLS_PAGE_SIZE;
  const total = items.length;
  const totalPages = Math.max(1, Math.ceil(total / safeSize));
  const safePage = clampSkillsPage(page, total, safeSize);
  const start = (safePage - 1) * safeSize;
  return {
    items: items.slice(start, start + safeSize),
    page: safePage,
    pageSize: safeSize,
    total,
    totalPages,
  };
}

export function clampSkillsPage(page: number, total: number, pageSize: number): number {
  const safeSize = Number.isFinite(pageSize) && pageSize > 0 ? Math.floor(pageSize) : DEFAULT_SKILLS_PAGE_SIZE;
  const totalPages = Math.max(1, Math.ceil(total / safeSize));
  const rawPage = Number.isFinite(page) ? Math.floor(page) : 1;
  return Math.min(Math.max(1, rawPage), totalPages);
}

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
