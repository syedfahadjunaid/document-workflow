import type { DocumentStatus, Permission } from "../api/types";
import { Badge } from "./ui";

const STATUS_LOOK: Record<DocumentStatus, { label: string; className: string }> = {
  DRAFT: { label: "Draft", className: "bg-slate-50 text-slate-700 ring-slate-300" },
  IN_REVIEW: { label: "In review", className: "bg-amber-50 text-amber-800 ring-amber-300" },
  PUBLISHED: { label: "Published", className: "bg-emerald-50 text-emerald-800 ring-emerald-300" },
  ARCHIVED: { label: "Archived", className: "bg-zinc-100 text-zinc-600 ring-zinc-300" },
};

export function StatusBadge({ status }: { status: DocumentStatus }) {
  const look = STATUS_LOOK[status];
  return <Badge className={look.className}>{look.label}</Badge>;
}

const PERMISSION_LABEL: Record<Permission, string> = { VIEW: "Can view", EDIT: "Can edit", MANAGE: "Can manage" };

export function PermissionBadge({ permission }: { permission: Permission }) {
  return <Badge className="bg-indigo-50 text-indigo-800 ring-indigo-200">{PERMISSION_LABEL[permission]}</Badge>;
}
