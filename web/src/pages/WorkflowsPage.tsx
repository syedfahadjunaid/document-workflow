import { useState } from "react";
import { Link } from "react-router";

import { useMe, useWorkflowDefinitions, useWorkflowVersions } from "../api/hooks";
import type { WorkflowDefinition } from "../api/types";
import { Card, EmptyState, ErrorText, PageHeader, Spinner } from "../components/ui";
import { formatDateTime, hasRole } from "../lib/format";
import { describeApprovers, describeDuration, describeMode } from "../lib/reviews";

const linkButton = "inline-flex items-center rounded-md bg-white px-3 py-1.5 text-sm font-medium text-slate-800 shadow-sm ring-1 ring-slate-300 hover:bg-slate-50";

/**
 * The company's review workflows (latest version of each). Admins open the designer from here to
 * create a workflow or publish its next version; each version stays readable under "Earlier versions".
 */
export function WorkflowsPage() {
  const me = useMe();
  const definitions = useWorkflowDefinitions();
  const isAdmin = me.data ? hasRole(me.data, "ADMIN") : false;
  return (
    <>
      <PageHeader
        title="Review workflows"
        subtitle="Each review runs the steps of the workflow version it started with, even if the workflow changes later."
        actions={isAdmin && <Link to="/workflows/new" className={linkButton}>+ New workflow</Link>}
      />
      {definitions.isPending ? (
        <Spinner />
      ) : definitions.error ? (
        <ErrorText error={definitions.error} />
      ) : definitions.data.length === 0 ? (
        <EmptyState>No workflows yet.</EmptyState>
      ) : (
        <div className="space-y-4">
          {definitions.data.map((d) => (
            <Card
              key={d.key}
              title={<>{d.name} <span className="font-normal text-slate-500">· {d.key} · version {d.version}</span></>}
              actions={isAdmin && (
                <Link to={`/workflows/${encodeURIComponent(d.key)}/edit`} className={linkButton} aria-label={`Edit ${d.name}`}>Edit</Link>
              )}
            >
              <Steps definition={d} />
              <p className="mt-3 text-xs text-slate-500">Published by {d.createdBy}, {formatDateTime(d.createdAt)}</p>
              {d.version > 1 && <EarlierVersions workflowKey={d.key} latest={d.version} />}
            </Card>
          ))}
        </div>
      )}
    </>
  );
}

function Steps({ definition }: { definition: WorkflowDefinition }) {
  return (
    <ol className="space-y-2 text-sm">
      {definition.steps.map((s) => {
        const due = describeDuration(s.dueIn);
        return (
          <li key={s.number}>
            <span className="font-medium text-slate-800">{s.number}. {s.name}</span>
            <span className="text-slate-600"> — {describeApprovers(s.approvers)}, {describeMode(s.mode, s.quorum)}</span>
            {due && (
              <span className="text-slate-500">
                {" "}· within {due}, then {s.escalateTo ? describeApprovers(s.escalateTo) : "the owner's manager"} decides
              </span>
            )}
          </li>
        );
      })}
    </ol>
  );
}

/** Older versions, newest first, loaded only when opened. */
function EarlierVersions({ workflowKey, latest }: { workflowKey: string; latest: number }) {
  const [open, setOpen] = useState(false);
  const versions = useWorkflowVersions(workflowKey, open);
  return (
    <details className="mt-3" onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary className="cursor-pointer text-xs font-medium text-indigo-700">Earlier versions</summary>
      {versions.isPending && open ? <Spinner /> : versions.error ? <ErrorText error={versions.error} /> : (
        <div className="mt-2 space-y-3 border-l-2 border-slate-200 pl-3">
          {versions.data?.filter((v) => v.version < latest).sort((a, b) => b.version - a.version).map((v) => (
            <div key={v.version}>
              <p className="text-xs font-medium text-slate-600">
                Version {v.version}: {v.name} · published by {v.createdBy}, {formatDateTime(v.createdAt)}
              </p>
              <Steps definition={v} />
            </div>
          ))}
        </div>
      )}
    </details>
  );
}
