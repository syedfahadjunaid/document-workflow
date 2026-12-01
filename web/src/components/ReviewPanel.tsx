import { useId, useState, type FormEvent } from "react";

import { useDocumentReviews, useSubmitReview, useTaskAction, useWithdrawReview } from "../api/hooks";
import type { DocumentReviews, Review, ReviewStep, StepState, TaskStatus } from "../api/types";
import { formatDateTime, humanize } from "../lib/format";
import { describeApprovers, describeDuration, describeMode } from "../lib/reviews";
import { SignedDecisions } from "./SignedDecisions";
import { Badge, Button, Card, ErrorText, inputClass, Spinner } from "./ui";

/** The review section of a document page: submit, decide, delegate, withdraw, and the history of reviews. */
export function ReviewPanel({ documentId, documentVersion }: { documentId: number; documentVersion: number }) {
  const reviews = useDocumentReviews(documentId);
  if (reviews.isPending) return <Card title="Review"><Spinner /></Card>;
  if (reviews.error) return <Card title="Review"><ErrorText error={reviews.error} /></Card>;
  return <ReviewPanelView reviews={reviews.data} documentId={documentId} documentVersion={documentVersion} />;
}

export function ReviewPanelView({ reviews, documentId, documentVersion }: {
  reviews: DocumentReviews;
  documentId: number;
  documentVersion: number;
}) {
  return (
    <Card title="Review">
      <div className="space-y-5">
        {reviews.current ? (
          <CurrentReview review={reviews.current} />
        ) : reviews.canSubmit ? (
          <SubmitForm reviews={reviews} documentId={documentId} documentVersion={documentVersion} />
        ) : (
          <p className="text-sm text-slate-500">No review in progress.</p>
        )}
        {reviews.past.length > 0 && (
          <div>
            <h3 className="mb-1 text-xs font-semibold uppercase tracking-wide text-slate-500">Earlier reviews</h3>
            <ul className="space-y-1">
              {reviews.past.map((review) => (
                <li key={review.id}>
                  <details className="rounded-md ring-1 ring-slate-200">
                    <summary className="cursor-pointer px-3 py-2 text-sm">
                      <OutcomeBadge review={review} /> version {review.versionNumber} · {review.workflowName}
                      {review.decidedBy && <> · by {review.decidedBy}</>}
                      {review.finishedAt && <span className="text-slate-500"> · {formatDateTime(review.finishedAt)}</span>}
                    </summary>
                    <div className="border-t border-slate-100 px-3 py-2">
                      {review.outcomeComment && <p className="mb-2 text-sm text-slate-700">“{review.outcomeComment}”</p>}
                      <Steps review={review} />
                      <SignedDecisions reviewId={review.id} />
                    </div>
                  </details>
                </li>
              ))}
            </ul>
          </div>
        )}
      </div>
    </Card>
  );
}

function SubmitForm({ reviews, documentId, documentVersion }: { reviews: DocumentReviews; documentId: number; documentVersion: number }) {
  const id = useId();
  const [workflowKey, setWorkflowKey] = useState(reviews.workflows[0]?.key ?? "");
  const [comment, setComment] = useState("");
  const submit = useSubmitReview(documentId);

  if (reviews.workflows.length === 0) {
    return <p className="text-sm text-slate-500">No workflow is set up for your company yet.</p>;
  }
  const onSubmit = (event: FormEvent) => {
    event.preventDefault();
    submit.mutate({ workflowKey, documentVersion, comment: comment.trim() || undefined });
  };
  return (
    <form onSubmit={onSubmit} className="space-y-3" aria-label="Submit for review">
      <div>
        <label htmlFor={`${id}-workflow`} className="block text-xs font-medium uppercase tracking-wide text-slate-500">Workflow</label>
        <select id={`${id}-workflow`} className={inputClass} value={workflowKey} onChange={(e) => setWorkflowKey(e.target.value)}>
          {reviews.workflows.map((w) => <option key={w.key} value={w.key}>{w.name} (v{w.version})</option>)}
        </select>
      </div>
      <div>
        <label htmlFor={`${id}-comment`} className="block text-xs font-medium uppercase tracking-wide text-slate-500">Note for the reviewers (optional)</label>
        <textarea id={`${id}-comment`} className={inputClass} rows={2} maxLength={2000} value={comment} onChange={(e) => setComment(e.target.value)} />
      </div>
      <ErrorText error={submit.error} />
      <Button type="submit" disabled={!workflowKey || submit.isPending}>Submit for review</Button>
    </form>
  );
}

function CurrentReview({ review }: { review: Review }) {
  const withdraw = useWithdrawReview();
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-sm text-slate-700">
          <OutcomeBadge review={review} /> {review.workflowName} (v{review.workflowVersion}) on version {review.versionNumber},
          submitted by {review.submittedBy} {formatDateTime(review.submittedAt)}
        </p>
        {review.canWithdraw && (
          <Button variant="secondary" disabled={withdraw.isPending} onClick={() => withdraw.mutate(review.id)}>Withdraw</Button>
        )}
      </div>
      {review.submitComment && <p className="text-sm italic text-slate-600">“{review.submitComment}”</p>}
      <ErrorText error={withdraw.error} />
      {review.myTaskId !== null && <DecisionForm taskId={review.myTaskId} />}
      <Steps review={review} />
    </div>
  );
}

/** The signed-in reviewer's decision: approve, reject (with a reason), or hand the task to someone else. */
export function DecisionForm({ taskId }: { taskId: number }) {
  const id = useId();
  const [comment, setComment] = useState("");
  const [delegateTo, setDelegateTo] = useState("");
  const action = useTaskAction();
  const decide = (kind: "approve" | "reject") => action.mutate({ taskId, action: kind, comment: comment.trim() || undefined });

  return (
    <div className="space-y-3 rounded-md bg-amber-50 p-3 ring-1 ring-amber-200">
      <p className="text-sm font-medium text-amber-900">Your decision is needed.</p>
      <div>
        <label htmlFor={`${id}-comment`} className="block text-xs font-medium uppercase tracking-wide text-slate-500">Comment (required to reject)</label>
        <textarea id={`${id}-comment`} className={inputClass} rows={2} maxLength={2000} value={comment} onChange={(e) => setComment(e.target.value)} />
      </div>
      <div className="flex flex-wrap gap-2">
        <Button disabled={action.isPending} onClick={() => decide("approve")}>Approve</Button>
        <Button variant="danger" disabled={action.isPending || !comment.trim()} onClick={() => decide("reject")}>Reject</Button>
      </div>
      <form
        className="flex flex-wrap items-end gap-2"
        aria-label="Delegate this task"
        onSubmit={(e) => {
          e.preventDefault();
          action.mutate({ taskId, action: "delegate", to: delegateTo.trim(), comment: comment.trim() || undefined });
        }}
      >
        <div>
          <label htmlFor={`${id}-to`} className="block text-xs font-medium uppercase tracking-wide text-slate-500">Or delegate to</label>
          <input id={`${id}-to`} className={`${inputClass} w-44`} placeholder="username" maxLength={100} value={delegateTo}
            onChange={(e) => setDelegateTo(e.target.value)} />
        </div>
        <Button type="submit" variant="secondary" disabled={action.isPending || !delegateTo.trim()}>Delegate</Button>
      </form>
      <ErrorText error={action.error} />
    </div>
  );
}

function Steps({ review }: { review: Review }) {
  return (
    <ol className="space-y-3">
      {review.steps.map((step) => <StepItem key={step.number} step={step} />)}
    </ol>
  );
}

function StepItem({ step }: { step: ReviewStep }) {
  const due = describeDuration(step.dueIn);
  return (
    <li className="rounded-md px-3 py-2 ring-1 ring-slate-200">
      <div className="flex flex-wrap items-center gap-2 text-sm">
        <span className="font-medium text-slate-800">{step.number}. {step.name}</span>
        <StepBadge state={step.state} />
        {step.escalated && <Badge className="bg-red-50 text-red-800 ring-red-200">Escalated</Badge>}
        <span className="text-slate-500">
          {describeApprovers(step.approvers)} · {describeMode(step.mode, step.quorum)}
          {due && <> · within {due}</>}
          {step.dueAt && <> · due {formatDateTime(step.dueAt)}</>}
        </span>
      </div>
      {step.tasks.length > 0 && (
        <ul className="mt-2 space-y-1 text-sm">
          {step.tasks.map((task) => (
            <li key={task.id} className="flex flex-wrap gap-x-2">
              <span className="font-medium text-slate-700">{task.assignee}</span>
              <TaskBadge status={task.status} />
              {task.kind !== "REGULAR" && <span className="text-xs text-slate-500">({task.kind.toLowerCase()})</span>}
              {task.delegatedTo && <span className="text-slate-500">→ {task.delegatedTo}</span>}
              {task.comment && <span className="text-slate-600">“{task.comment}”</span>}
              {task.decidedAt && <span className="text-slate-400">{formatDateTime(task.decidedAt)}</span>}
            </li>
          ))}
        </ul>
      )}
    </li>
  );
}

const STEP_LOOK: Record<StepState, string> = {
  WAITING: "bg-slate-50 text-slate-600 ring-slate-200",
  ACTIVE: "bg-amber-50 text-amber-800 ring-amber-300",
  APPROVED: "bg-emerald-50 text-emerald-800 ring-emerald-300",
  REJECTED: "bg-red-50 text-red-800 ring-red-300",
  SKIPPED: "bg-zinc-50 text-zinc-500 ring-zinc-200",
};

function StepBadge({ state }: { state: StepState }) {
  return <Badge className={STEP_LOOK[state]}>{humanize(state)}</Badge>;
}

const TASK_LOOK: Record<TaskStatus, string> = {
  PENDING: "bg-amber-50 text-amber-800 ring-amber-300",
  APPROVED: "bg-emerald-50 text-emerald-800 ring-emerald-300",
  REJECTED: "bg-red-50 text-red-800 ring-red-300",
  DELEGATED: "bg-indigo-50 text-indigo-800 ring-indigo-200",
  EXPIRED: "bg-zinc-100 text-zinc-600 ring-zinc-300",
  CLOSED: "bg-zinc-50 text-zinc-500 ring-zinc-200",
};

function TaskBadge({ status }: { status: TaskStatus }) {
  return <Badge className={TASK_LOOK[status]}>{humanize(status)}</Badge>;
}

function OutcomeBadge({ review }: { review: Review }) {
  const look = {
    IN_PROGRESS: { label: "In review", className: "bg-amber-50 text-amber-800 ring-amber-300" },
    APPROVED: { label: "Approved", className: "bg-emerald-50 text-emerald-800 ring-emerald-300" },
    REJECTED: { label: "Rejected", className: "bg-red-50 text-red-800 ring-red-300" },
    CANCELLED: { label: "Withdrawn", className: "bg-zinc-100 text-zinc-600 ring-zinc-300" },
  }[review.status];
  return <Badge className={look.className}>{look.label}</Badge>;
}
