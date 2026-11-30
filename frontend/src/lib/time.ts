export const DISPLAY_TIME_ZONE = "Asia/Shanghai";

const DATE_TIME_FMT = new Intl.DateTimeFormat("sv-SE", {
  timeZone: DISPLAY_TIME_ZONE,
  year: "numeric",
  month: "2-digit",
  day: "2-digit",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
  hour12: false,
});

const DATE_FMT = new Intl.DateTimeFormat("sv-SE", {
  timeZone: DISPLAY_TIME_ZONE,
  year: "numeric",
  month: "2-digit",
  day: "2-digit",
});

const MONTH_DAY_FMT = new Intl.DateTimeFormat("zh-CN", {
  timeZone: DISPLAY_TIME_ZONE,
  month: "short",
  day: "numeric",
});

const TIME_FMT = new Intl.DateTimeFormat("sv-SE", {
  timeZone: DISPLAY_TIME_ZONE,
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
  hour12: false,
});

function parseDisplayDate(input: string | number | Date | null | undefined): Date | null {
  if (input == null || input === "") {
    return null;
  }
  if (input instanceof Date) {
    return Number.isNaN(input.getTime()) ? null : input;
  }
  if (typeof input === "number") {
    const d = new Date(input);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  const s = input.trim();
  if (!s) {
    return null;
  }
  let normalized = s;
  if (/^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}(:\d{2}(\.\d+)?)?$/.test(s)) {
    normalized = s.replace(" ", "T") + "+08:00";
  }
  const d = new Date(normalized);
  return Number.isNaN(d.getTime()) ? null : d;
}

export function formatDateTime(input: string | number | Date | null | undefined, fallback = ""): string {
  const d = parseDisplayDate(input);
  if (!d) {
    return typeof input === "string" && input.trim() ? input : fallback;
  }
  return DATE_TIME_FMT.format(d);
}

export function formatShortDateTime(input: string | number | Date | null | undefined, fallback = ""): string {
  const full = formatDateTime(input, "");
  return full ? full.slice(0, 16) : fallback;
}

export function formatDate(input: string | number | Date | null | undefined, fallback = ""): string {
  const d = parseDisplayDate(input);
  if (!d) {
    return typeof input === "string" && input.trim() ? input : fallback;
  }
  return DATE_FMT.format(d);
}

export function formatMonthDay(input: string | number | Date | null | undefined, fallback = ""): string {
  const d = parseDisplayDate(input);
  if (!d) {
    return fallback;
  }
  return MONTH_DAY_FMT.format(d);
}

export function formatTime(input: string | number | Date | null | undefined, fallback = ""): string {
  const d = parseDisplayDate(input);
  if (!d) {
    return fallback;
  }
  return TIME_FMT.format(d);
}
