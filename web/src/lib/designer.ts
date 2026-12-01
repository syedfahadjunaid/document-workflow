import type { ApproverRule, ApproverType, StepMode, WorkflowDefinition } from "../api/types";

/**
 * The workflow designer's editable copy of a workflow, and its conversion to and from the API.
 * Pure functions (no React), so the rules are tested on their own.
 */

export type DurationUnit = "hours" | "days";

/** One step as the form holds it: everything as typed (strings), checked by the server on save. */
export type StepDraft = {
  /** Stable while dragging (the API's step numbers change when steps move) */
  id: string;
  name: string;
  approverType: ApproverType;
  approverValue: string;
  mode: StepMode;
  quorum: string;
  /** Empty: no deadline */
  dueAmount: string;
  dueUnit: DurationUnit;
  /** Who decides an overdue step; "" = the owner's manager (the server's default) */
  escalateType: ApproverType | "";
  escalateValue: string;
};

export type WorkflowDraft = { key: string; name: string; steps: StepDraft[] };

/** The body of POST /api/workflow-definitions (or, without key, of PUT .../{key} with basedOnVersion). */
export type StepInput = {
  name: string;
  approvers: ApproverRule;
  mode: StepMode;
  quorum: number | null;
  dueIn: string | null;
  escalateTo: ApproverRule | null;
};

let nextId = 0;
const newId = () => `step-${Date.now().toString(36)}-${nextId++}`;

export function newStep(number: number): StepDraft {
  return {
    id: newId(), name: `Step ${number}`, approverType: "GROUP", approverValue: "", mode: "ANY", quorum: "2",
    dueAmount: "", dueUnit: "days", escalateType: "", escalateValue: "",
  };
}

export function emptyDraft(): WorkflowDraft {
  return { key: "", name: "", steps: [newStep(1)] };
}

/** A published version, as a starting point for the next one. */
export function fromDefinition(definition: WorkflowDefinition): WorkflowDraft {
  return {
    key: definition.key,
    name: definition.name,
    steps: definition.steps.map((s) => {
      const due = parseDuration(s.dueIn);
      return {
        id: newId(),
        name: s.name,
        approverType: s.approvers.type,
        approverValue: s.approvers.value ?? "",
        mode: s.mode,
        quorum: s.quorum === null ? "2" : String(s.quorum),
        dueAmount: due ? String(due.amount) : "",
        dueUnit: due?.unit ?? "days",
        escalateType: s.escalateTo?.type ?? "",
        escalateValue: s.escalateTo?.value ?? "",
      };
    }),
  };
}

/** The steps as the API takes them. Leaves judging them to the server (it answers per field). */
export function toStepInputs(steps: StepDraft[]): StepInput[] {
  return steps.map((s) => ({
    name: s.name.trim(),
    approvers: rule(s.approverType, s.approverValue),
    mode: s.mode,
    quorum: s.mode === "QUORUM" ? Number(s.quorum) : null,
    dueIn: s.dueAmount.trim() ? isoDuration(Number(s.dueAmount), s.dueUnit) : null,
    escalateTo: s.dueAmount.trim() && s.escalateType ? rule(s.escalateType, s.escalateValue) : null,
  }));
}

function rule(type: ApproverType, value: string): ApproverRule {
  return { type, value: type === "OWNER_MANAGER" ? null : value.trim() };
}

/** 48 hours -> "PT48H", 2 days -> "P2D" (ISO-8601, as the API stores deadlines). */
export function isoDuration(amount: number, unit: DurationUnit): string {
  return unit === "days" ? `P${amount}D` : `PT${amount}H`;
}

/** What the API sends back ("PT48H", "P2D", "PT30M") as an amount and unit the form offers. */
export function parseDuration(iso: string | null): { amount: number; unit: DurationUnit } | null {
  if (!iso) return null;
  const match = /^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?)?$/.exec(iso);
  if (!match) return null;
  const minutes = Number(match[1] ?? 0) * 1440 + Number(match[2] ?? 0) * 60 + Number(match[3] ?? 0);
  if (minutes % 1440 === 0) return { amount: minutes / 1440, unit: "days" };
  return { amount: Math.max(1, Math.round(minutes / 60)), unit: "hours" };
}

/** The list with the step at {@code from} moved to {@code to} (both 0-based). */
export function moveStep<T>(steps: T[], from: number, to: number): T[] {
  if (to < 0 || to >= steps.length || from === to) return steps;
  const copy = [...steps];
  const [moved] = copy.splice(from, 1);
  copy.splice(to, 0, moved as T);
  return copy;
}

/** The server names fields like "steps[1].approvers.value": the message for one step's field, if any. */
export function stepError(errors: { field: string; message: string }[], index: number, field: string): string | undefined {
  const prefix = `steps[${index}].${field}`;
  return errors.find((e) => e.field === prefix || e.field.startsWith(`${prefix}.`))?.message;
}

/**
 * What a screen reader hears while a step is dragged (dnd-kit reads these into a live region). Its
 * defaults name items by their internal ids ("step-mwumr6pu-0"); these use the step's name and
 * position. Called with the list as it was before the drop, so "position" is where the step lands.
 */
export function dragAnnouncements(steps: StepDraft[]) {
  const position = (id: unknown) => steps.findIndex((s) => s.id === id) + 1;
  const name = (id: unknown) => {
    const step = steps.find((s) => s.id === id);
    return `Step "${step?.name.trim() || "Untitled"}"`;
  };
  type Event = { active: { id: unknown }; over: { id: unknown } | null };
  return {
    onDragStart: ({ active }: Pick<Event, "active">) =>
      `Picked up ${name(active.id)}, position ${position(active.id)} of ${steps.length}. Use the up and down arrow keys, then Space to drop or Escape to cancel.`,
    onDragOver: ({ active, over }: Event) =>
      over ? `${name(active.id)} would move to position ${position(over.id)} of ${steps.length}.` : `${name(active.id)} is outside the list.`,
    onDragEnd: ({ active, over }: Event) =>
      over ? `${name(active.id)} dropped at position ${position(over.id)} of ${steps.length}.` : `${name(active.id)} dropped where it was.`,
    onDragCancel: ({ active }: Pick<Event, "active">) => `Moving ${name(active.id)} was cancelled; it stays at position ${position(active.id)}.`,
  };
}

/** What a screen reader says about a drag handle when it gets focus. */
export const DRAG_INSTRUCTIONS =
  "To move this step, press Space, then the up and down arrow keys, then Space again to drop it, or Escape to cancel.";

/** One sentence per step for the preview, e.g. "Any one member of group legal decides, within 2 days". */
export function describeStep(step: StepDraft): string {
  const who = step.approverType === "OWNER_MANAGER" ? "the owner's manager"
    : `${step.approverType === "USER" ? "user" : step.approverType.toLowerCase()} ${step.approverValue.trim() || "?"}`;
  const how = step.mode === "ANY" ? `any one of ${who} decides` : step.mode === "ALL" ? `everyone in ${who} approves`
    : `${step.quorum || "?"} approvals from ${who}`;
  const due = step.dueAmount.trim() ? `, within ${step.dueAmount} ${step.dueUnit}, then ${
    step.escalateType === "" ? "the owner's manager" : step.escalateType === "OWNER_MANAGER" ? "the owner's manager"
      : `${step.escalateType.toLowerCase()} ${step.escalateValue.trim() || "?"}`
  } decides` : "";
  return how.charAt(0).toUpperCase() + how.slice(1) + due + ".";
}
