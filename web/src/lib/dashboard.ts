import type { Dashboard } from "../api/types";

/** Pure helpers for the review dashboard (tested on their own). */

/** A duration in hours as people say it: "< 1 min", "45 min", "6.5 h", "3.2 days"; "—" when there's no data. */
export function formatHours(hours: number | null): string {
  if (hours === null) return "—";
  if (hours * 60 < 1) return "< 1 min";
  if (hours < 1) return `${Math.round(hours * 60)} min`;
  if (hours < 48) return `${trim(hours.toFixed(1))} h`;
  return `${trim((hours / 24).toFixed(1))} days`;
}

const trim = (n: string) => n.replace(/\.0$/, "");

export type WeekBar = { weekStart: string; approved: number; rejected: number; withdrawn: number; total: number };

/**
 * Every week of the period, oldest first, including weeks where nothing finished (the API only
 * returns weeks with data). Weeks start on Monday, UTC, like the API's.
 */
export function fillWeeks(dashboard: Pick<Dashboard, "since" | "generatedAt" | "weeks">): WeekBar[] {
  const byStart = new Map(dashboard.weeks.map((w) => [new Date(w.weekStart).getTime(), w]));
  const bars: WeekBar[] = [];
  const end = new Date(dashboard.generatedAt).getTime();
  for (let start = mondayOf(new Date(dashboard.since)); start <= end; start += WEEK) {
    const week = byStart.get(start);
    const approved = week?.approved ?? 0;
    const rejected = week?.rejected ?? 0;
    const withdrawn = week?.withdrawn ?? 0;
    bars.push({ weekStart: new Date(start).toISOString(), approved, rejected, withdrawn, total: approved + rejected + withdrawn });
  }
  return bars;
}

const DAY = 86_400_000;
const WEEK = 7 * DAY;

/** Midnight UTC of the Monday on or before the date, in milliseconds. */
function mondayOf(date: Date): number {
  const midnight = Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate());
  const sinceMonday = (date.getUTCDay() + 6) % 7; // Sunday is 0 in JavaScript, 6 days after Monday
  return midnight - sinceMonday * DAY;
}

/** A share of the largest value as a CSS width ("0%" .. "100%"). */
export function barWidth(value: number, max: number): string {
  return max <= 0 ? "0%" : `${Math.round((value / max) * 1000) / 10}%`;
}
