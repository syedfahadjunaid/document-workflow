import type { Me, Permission, Role } from "../api/types";

/** 1536 -> "1.5 KB" (binary units, like file managers). */
export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB"];
  let value = bytes / 1024;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${value < 10 ? value.toFixed(1) : Math.round(value)} ${units[unit]}`;
}

/** An ISO instant in the browser's time zone, e.g. "24 Nov 2026, 14:05". */
export function formatDateTime(iso: string): string {
  return new Date(iso).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" });
}

/** The first characters of a SHA-256, enough to tell versions apart at a glance. */
export function shortHash(sha256: string): string {
  return sha256.slice(0, 12);
}

export function hasRole(me: Me, ...roles: Role[]): boolean {
  return roles.some((role) => me.roles.includes(role));
}

const LEVEL: Record<Permission, number> = { VIEW: 1, EDIT: 2, MANAGE: 3 };

/** Mirrors Permission.includes on the server; used only to decide which buttons to show. */
export function canDo(have: Permission, need: Permission): boolean {
  return LEVEL[have] >= LEVEL[need];
}

/** "VERSION_ADDED" -> "Version added". */
export function humanize(code: string): string {
  const text = code.toLowerCase().replaceAll("_", " ");
  return text.charAt(0).toUpperCase() + text.slice(1);
}
