import {
  closestCenter,
  DndContext,
  KeyboardSensor,
  PointerSensor,
  useSensor,
  useSensors,
  type DragEndEvent,
} from "@dnd-kit/core";
import { SortableContext, sortableKeyboardCoordinates, useSortable, verticalListSortingStrategy } from "@dnd-kit/sortable";
import { CSS } from "@dnd-kit/utilities";
import { useState, type FormEvent, type ReactNode } from "react";
import { Link, useNavigate, useParams } from "react-router";

import { ApiError } from "../api/client";
import { useCreateWorkflow, useDirectory, useMe, usePublishWorkflowVersion, useWorkflowDefinitions } from "../api/hooks";
import type { ApproverType, DirectoryOverview, StepMode, WorkflowDefinition } from "../api/types";
import { Button, Card, ErrorText, Field, inputClass, PageHeader, Spinner } from "../components/ui";
import { hasRole } from "../lib/format";
import {
  describeStep,
  DRAG_INSTRUCTIONS,
  dragAnnouncements,
  emptyDraft,
  fromDefinition,
  moveStep,
  newStep,
  stepError,
  toStepInputs,
  type StepDraft,
  type WorkflowDraft,
} from "../lib/designer";

/**
 * The workflow designer (admins): a new workflow, or the next version of an existing one. Steps
 * are dragged into order (or moved with the arrow buttons, or with the keyboard: Space on a handle,
 * the arrow keys, Space again). Saving publishes a version; reviews already running keep theirs.
 */
export function WorkflowDesignerPage() {
  const { key } = useParams();
  const me = useMe();
  const definitions = useWorkflowDefinitions();
  const isAdmin = me.data ? hasRole(me.data, "ADMIN") : false;

  if (me.isPending || definitions.isPending) return <Spinner />;
  if (!isAdmin) return <ErrorText error={new Error("Only admins design workflows.")} />;
  if (definitions.error) return <ErrorText error={definitions.error} />;
  const existing = key ? definitions.data.find((d) => d.key === key) : undefined;
  if (key && !existing) return <ErrorText error={new Error(`There is no workflow "${key}".`)} />;
  // Keyed by the workflow only: the list refetching (after a save, or in the background) must not
  // reset the editor. A new version published meanwhile by someone else shows as a 409 on save.
  return <Designer key={existing?.key ?? "new"} loaded={existing} />;
}

function Designer({ loaded }: { loaded: WorkflowDefinition | undefined }) {
  // The version this edit started from, fixed for the editor's lifetime: it's what "based on" means.
  const [existing] = useState(loaded);
  const [draft, setDraft] = useState<WorkflowDraft>(() => (existing ? fromDefinition(existing) : emptyDraft()));
  const directory = useDirectory(true);
  const create = useCreateWorkflow();
  const publish = usePublishWorkflowVersion(existing?.key ?? "");
  const navigate = useNavigate();
  const saving = create.isPending || publish.isPending;
  const error = create.error ?? publish.error;
  const fieldErrors = error instanceof ApiError ? error.fieldErrors : [];

  const save = (e: FormEvent) => {
    e.preventDefault();
    const steps = toStepInputs(draft.steps);
    const done = { onSuccess: () => void navigate("/workflows") };
    if (existing) {
      publish.mutate({ basedOnVersion: existing.version, name: draft.name.trim(), steps }, done);
    } else {
      create.mutate({ key: draft.key.trim(), name: draft.name.trim(), steps }, done);
    }
  };

  return (
    <>
      <PageHeader
        title={existing ? `Edit "${existing.name}"` : "New workflow"}
        subtitle={existing
          ? `Saving publishes version ${existing.version + 1}. Reviews already running keep version ${existing.version}.`
          : "Steps run in order. Saving publishes version 1."}
        actions={<Link to="/workflows" className="text-sm text-indigo-700 hover:underline">← All workflows</Link>}
      />
      <form onSubmit={save} className="grid gap-6 lg:grid-cols-[minmax(0,1fr)_20rem]">
        <div className="min-w-0 space-y-4">
          <Card title="Workflow">
            <div className="grid gap-3 sm:grid-cols-2">
              <Field id="wf-name" label="Name" error={error instanceof ApiError ? error.messageFor("name") : undefined}>
                <input id="wf-name" className={inputClass} required maxLength={120} value={draft.name}
                  onChange={(e) => setDraft({ ...draft, name: e.target.value })} />
              </Field>
              <Field id="wf-key" label="Key (lowercase, used by the API)" error={error instanceof ApiError ? error.messageFor("key") : undefined}>
                <input id="wf-key" className={inputClass} required pattern="[a-z][a-z0-9\-]{1,49}" disabled={!!existing}
                  value={draft.key} onChange={(e) => setDraft({ ...draft, key: e.target.value })} />
              </Field>
            </div>
          </Card>
          <StepList
            steps={draft.steps}
            onChange={(steps) => setDraft({ ...draft, steps })}
            directory={directory.data}
            errors={fieldErrors}
          />
          <div className="flex flex-wrap items-center gap-3">
            <Button variant="secondary" disabled={draft.steps.length >= 20}
              onClick={() => setDraft({ ...draft, steps: [...draft.steps, newStep(draft.steps.length + 1)] })}>
              + Add a step
            </Button>
            <Button type="submit" disabled={saving}>{saving ? "Publishing…" : existing ? `Publish version ${existing.version + 1}` : "Publish"}</Button>
          </div>
          {error && <ErrorText error={error} />}
        </div>
        <Card title="How it reads">
          <ol className="list-decimal space-y-2 pl-5 text-sm text-slate-700">
            {draft.steps.map((s) => <li key={s.id}><span className="font-medium">{s.name || "Untitled"}</span>: {describeStep(s)}</li>)}
          </ol>
          <p className="mt-3 text-xs text-slate-500">
            Nobody reviews their own document: the author and the submitter never get a task. A rejection at any step ends the review.
          </p>
        </Card>
      </form>
    </>
  );
}

/** The steps, in order: drag a handle (or use the arrows) to reorder. Exported for tests. */
export function StepList({ steps, onChange, directory, errors }: {
  steps: StepDraft[];
  onChange: (steps: StepDraft[]) => void;
  directory: DirectoryOverview | undefined;
  errors: { field: string; message: string }[];
}) {
  const sensors = useSensors(
    useSensor(PointerSensor, { activationConstraint: { distance: 4 } }),
    useSensor(KeyboardSensor, { coordinateGetter: sortableKeyboardCoordinates }),
  );
  const onDragEnd = ({ active, over }: DragEndEvent) => {
    if (!over || active.id === over.id) return;
    onChange(moveStep(steps, steps.findIndex((s) => s.id === active.id), steps.findIndex((s) => s.id === over.id)));
  };
  const update = (index: number, change: Partial<StepDraft>) =>
    onChange(steps.map((s, i) => (i === index ? { ...s, ...change } : s)));

  return (
    <DndContext
      sensors={sensors}
      collisionDetection={closestCenter}
      onDragEnd={onDragEnd}
      accessibility={{ announcements: dragAnnouncements(steps), screenReaderInstructions: { draggable: DRAG_INSTRUCTIONS } }}
    >
      <SortableContext items={steps.map((s) => s.id)} strategy={verticalListSortingStrategy}>
        <ol className="space-y-3" aria-label="Steps">
          {steps.map((step, index) => (
            <SortableStep key={step.id} id={step.id} label={`Step ${index + 1}`}>
              <StepEditor
                step={step}
                index={index}
                count={steps.length}
                directory={directory}
                errors={errors}
                onChange={(change) => update(index, change)}
                onMove={(to) => onChange(moveStep(steps, index, to))}
                onRemove={() => onChange(steps.filter((_, i) => i !== index))}
              />
            </SortableStep>
          ))}
        </ol>
      </SortableContext>
    </DndContext>
  );
}

function SortableStep({ id, label, children }: { id: string; label: string; children: ReactNode }) {
  const { attributes, listeners, setNodeRef, setActivatorNodeRef, transform, transition, isDragging } = useSortable({ id });
  return (
    <li
      ref={setNodeRef}
      // dnd-kit moves the dragged step with a CSS transform. The CSP (style-src 'self') blocks style
      // attributes written in HTML, not styles React sets from script through the CSSOM, like this one.
      style={{ transform: CSS.Transform.toString(transform), transition }}
      className={`flex gap-2 rounded-lg bg-white p-3 shadow-sm ring-1 ${isDragging ? "z-10 ring-indigo-400" : "ring-slate-200"}`}
    >
      <button
        type="button"
        ref={setActivatorNodeRef}
        {...attributes}
        {...listeners}
        aria-label={`Drag ${label} to reorder`}
        className="cursor-grab self-start rounded px-1 text-lg leading-none text-slate-400 hover:bg-slate-100 active:cursor-grabbing"
      >
        ⠿
      </button>
      <div className="min-w-0 flex-1">{children}</div>
    </li>
  );
}

const APPROVER_TYPES: { value: ApproverType; label: string }[] = [
  { value: "GROUP", label: "Group" },
  { value: "ROLE", label: "Role" },
  { value: "USER", label: "Person" },
  { value: "OWNER_MANAGER", label: "The owner's manager" },
];

function StepEditor({ step, index, count, directory, errors, onChange, onMove, onRemove }: {
  step: StepDraft;
  index: number;
  count: number;
  directory: DirectoryOverview | undefined;
  errors: { field: string; message: string }[];
  onChange: (change: Partial<StepDraft>) => void;
  onMove: (to: number) => void;
  onRemove: () => void;
}) {
  const id = (field: string) => `${step.id}-${field}`;
  const number = index + 1;
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-end gap-2">
        <div className="min-w-48 flex-1">
          <Field id={id("name")} label={`Step ${number}: name`} error={stepError(errors, index, "name")}>
            <input id={id("name")} className={inputClass} required maxLength={80} value={step.name}
              onChange={(e) => onChange({ name: e.target.value })} />
          </Field>
        </div>
        <Button variant="secondary" disabled={index === 0} onClick={() => onMove(index - 1)} aria-label={`Move step ${number} up`}>↑</Button>
        <Button variant="secondary" disabled={index === count - 1} onClick={() => onMove(index + 1)} aria-label={`Move step ${number} down`}>↓</Button>
        <Button variant="secondary" disabled={count === 1} onClick={onRemove} aria-label={`Remove step ${number}`}>Remove</Button>
      </div>
      <div className="grid gap-3 sm:grid-cols-3">
        <Field id={id("type")} label="Who decides">
          <select id={id("type")} className={inputClass} value={step.approverType}
            onChange={(e) => onChange({ approverType: e.target.value as ApproverType })}>
            {APPROVER_TYPES.map((t) => <option key={t.value} value={t.value}>{t.label}</option>)}
          </select>
        </Field>
        {step.approverType !== "OWNER_MANAGER" && (
          <Field id={id("value")} label={step.approverType === "USER" ? "Username" : step.approverType === "ROLE" ? "Role" : "Group"}
            error={stepError(errors, index, "approvers")}>
            <PickerInput id={id("value")} type={step.approverType} directory={directory} value={step.approverValue}
              onChange={(value) => onChange({ approverValue: value })} />
          </Field>
        )}
        <Field id={id("mode")} label="How they decide" error={stepError(errors, index, "quorum")}>
          <div className="flex gap-2">
            <select id={id("mode")} className={inputClass} value={step.mode} onChange={(e) => onChange({ mode: e.target.value as StepMode })}>
              <option value="ANY">Any one decides</option>
              <option value="ALL">Everyone approves</option>
              <option value="QUORUM">A number must approve</option>
            </select>
            {step.mode === "QUORUM" && (
              <input aria-label={`Step ${number}: approvals needed`} type="number" min={1} max={50} className={`${inputClass} w-20`}
                value={step.quorum} onChange={(e) => onChange({ quorum: e.target.value })} />
            )}
          </div>
        </Field>
      </div>
      <div className="grid gap-3 sm:grid-cols-3">
        <Field id={id("due")} label="Deadline (optional)" error={stepError(errors, index, "dueIn")}>
          <div className="flex gap-2">
            <input id={id("due")} type="number" min={1} className={`${inputClass} w-24`} placeholder="none" value={step.dueAmount}
              onChange={(e) => onChange({ dueAmount: e.target.value })} />
            <select aria-label={`Step ${number}: deadline unit`} className={inputClass} value={step.dueUnit}
              onChange={(e) => onChange({ dueUnit: e.target.value as StepDraft["dueUnit"] })}>
              <option value="hours">hours</option>
              <option value="days">days</option>
            </select>
          </div>
        </Field>
        {step.dueAmount.trim() !== "" && (
          <>
            <Field id={id("escalate")} label="Then decides">
              <select id={id("escalate")} className={inputClass} value={step.escalateType}
                onChange={(e) => onChange({ escalateType: e.target.value as StepDraft["escalateType"] })}>
                <option value="">The owner's manager (default)</option>
                {APPROVER_TYPES.filter((t) => t.value !== "OWNER_MANAGER").map((t) => <option key={t.value} value={t.value}>{t.label}</option>)}
              </select>
            </Field>
            {step.escalateType !== "" && step.escalateType !== "OWNER_MANAGER" && (
              <Field id={id("escalateValue")} label="Escalate to" error={stepError(errors, index, "escalateTo")}>
                <PickerInput id={id("escalateValue")} type={step.escalateType} directory={directory} value={step.escalateValue}
                  onChange={(value) => onChange({ escalateValue: value })} />
              </Field>
            )}
          </>
        )}
      </div>
    </div>
  );
}

/**
 * A text input with suggestions from the directory. A name the directory doesn't know gets a warning,
 * not a refusal: the group may be created in Keycloak later, and the server checks that every step
 * has approvers when a document is submitted.
 */
function PickerInput({ id, type, directory, value, onChange }: {
  id: string;
  type: ApproverType;
  directory: DirectoryOverview | undefined;
  value: string;
  onChange: (value: string) => void;
}) {
  const options = !directory ? [] : type === "GROUP" ? directory.groups : type === "ROLE" ? directory.roles
    : directory.users.map((u) => u.username);
  const unknown = directory !== undefined && value.trim() !== "" && !options.includes(value.trim());
  return (
    <>
      <input id={id} className={inputClass} required list={`${id}-options`} value={value} onChange={(e) => onChange(e.target.value)}
        aria-describedby={unknown ? `${id}-unknown` : undefined} />
      <datalist id={`${id}-options`}>
        {options.map((o) => <option key={o} value={o} />)}
      </datalist>
      {unknown && (
        <p id={`${id}-unknown`} className="mt-1 text-xs text-amber-800">
          Not in the directory: until it exists, nobody gets this step's tasks and submitting fails.
        </p>
      )}
    </>
  );
}
