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
