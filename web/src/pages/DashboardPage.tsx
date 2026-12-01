import { useState } from "react";

import { useDashboard, useMe } from "../api/hooks";
import type { Dashboard } from "../api/types";
import {
  Card,
  EmptyState,
  ErrorText,
  inputClass,
  Label,
  PageHeader,
  Spinner,
  TableWrap,
  tableClass,
  tdClass,
  tdNumClass,
  thClass,
  thNumClass,
} from "../components/ui";
import { barWidth, fillWeeks, formatHours } from "../lib/dashboard";
import { formatDateTime, hasRole } from "../lib/format";

const PERIODS = [7, 30, 90, 365];

/**
 * Numbers about reviews (admins and auditors): who has how much waiting, how long decisions take,
 * how each workflow's reviews end. Computed by the API on request; nothing here is cached server side.
 */
export function DashboardPage() {
  const me = useMe();
  const [days, setDays] = useState(30);
  const allowed = me.data ? hasRole(me.data, "ADMIN", "AUDITOR") : false;
  const dashboard = useDashboard(days, allowed);

  if (me.isPending) return <Spinner />;
  if (!allowed) return <ErrorText error={new Error("The dashboard is for admins and auditors.")} />;
  return (
    <>
      <PageHeader
        title="Review dashboard"
        subtitle="Approval time runs from submitting a review to its approval; a decision's time from the task being assigned to it being decided."
        actions={
          <div className="w-40">
            <Label htmlFor="period">Period</Label>
            <select id="period" className={inputClass} value={days} onChange={(e) => setDays(Number(e.target.value))}>
              {PERIODS.map((p) => <option key={p} value={p}>Last {p} days</option>)}
            </select>
          </div>
        }
      />
      {dashboard.isPending ? <Spinner /> : dashboard.error ? <ErrorText error={dashboard.error} /> : <DashboardView dashboard={dashboard.data} />}
    </>
  );
}

/** The numbers themselves. Exported for tests. */
export function DashboardView({ dashboard }: { dashboard: Dashboard }) {
  const { totals } = dashboard;
  return (
    <div className="space-y-6">
      <dl className="grid grid-cols-2 gap-3 md:grid-cols-5">
        <Stat term="Open tasks" value={totals.openTasks} />
        <Stat term="Overdue tasks" value={totals.overdueTasks} warn={totals.overdueTasks > 0} />
        <Stat term="Reviews running" value={totals.reviewsInProgress} />
        <Stat term={`Finished, ${dashboard.days} days`} value={totals.reviewsFinished} />
        <Stat term="Average time to approval" value={formatHours(totals.averageApprovalHours)} />
      </dl>

      <Card title="Waiting on (now)">
        {dashboard.openTasks.length === 0 ? <EmptyState>Nobody has an open task.</EmptyState> : (
          <TableWrap>
            <table className={tableClass}>
              <thead><tr>
                <th className={thClass}>Approver</th><th className={thNumClass}>Open</th><th className={thNumClass}>Overdue</th>
                <th className={thClass}>Waiting since</th>
              </tr></thead>
              <tbody className="divide-y divide-slate-100">
                {dashboard.openTasks.map((t) => (
                  <tr key={t.assignee}>
                    <td className={tdClass}>{t.assignee}</td>
                    <td className={tdNumClass}>{t.open}</td>
                    <td className={`${tdNumClass} ${t.overdue > 0 ? "font-semibold text-red-700" : ""}`}>{t.overdue}</td>
                    <td className={tdClass}>{formatDateTime(t.oldestAssignedAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </TableWrap>
        )}
      </Card>

      <Card title={`Decisions, last ${dashboard.days} days`}>
        {dashboard.approvers.length === 0 ? <EmptyState>No decisions in this period.</EmptyState> : (
          <TableWrap>
            <table className={tableClass}>
              <thead><tr>
                <th className={thClass}>Approver</th><th className={thNumClass}>Decided</th><th className={thNumClass}>Approved</th>
                <th className={thNumClass}>Rejected</th><th className={thNumClass}>Average time</th><th className={thNumClass}>Median time</th>
              </tr></thead>
              <tbody className="divide-y divide-slate-100">
                {dashboard.approvers.map((a) => (
                  <tr key={a.assignee}>
                    <td className={tdClass}>{a.assignee}</td>
                    <td className={tdNumClass}>{a.decided}</td>
                    <td className={tdNumClass}>{a.approved}</td>
                    <td className={tdNumClass}>{a.rejected}</td>
                    <td className={tdNumClass}>{formatHours(a.averageHours)}</td>
                    <td className={tdNumClass}>{formatHours(a.medianHours)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </TableWrap>
        )}
      </Card>

      <Card title="Workflows">
        {dashboard.workflows.length === 0 ? <EmptyState>No reviews in this period.</EmptyState> : (
          <TableWrap>
            <table className={tableClass}>
              <thead><tr>
                <th className={thClass}>Workflow</th><th className={thNumClass}>Approved</th><th className={thNumClass}>Rejected</th>
                <th className={thNumClass}>Withdrawn</th><th className={thNumClass}>Running</th>
                <th className={thNumClass}>Average to approval</th><th className={thNumClass}>Median to approval</th>
              </tr></thead>
              <tbody className="divide-y divide-slate-100">
                {dashboard.workflows.map((w) => (
                  <tr key={w.key}>
                    <td className={tdClass}>{w.name} <span className="text-xs text-slate-500">{w.key}</span></td>
                    <td className={tdNumClass}>{w.approved}</td>
                    <td className={tdNumClass}>{w.rejected}</td>
                    <td className={tdNumClass}>{w.withdrawn}</td>
                    <td className={tdNumClass}>{w.inProgress}</td>
                    <td className={tdNumClass}>{formatHours(w.averageApprovalHours)}</td>
                    <td className={tdNumClass}>{formatHours(w.medianApprovalHours)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </TableWrap>
        )}
      </Card>

      <Card title="Reviews finished per week">
        <WeekChart dashboard={dashboard} />
      </Card>
      <p className="text-xs text-slate-500">Computed {formatDateTime(dashboard.generatedAt)}.</p>
    </div>
  );
}

function Stat({ term, value, warn = false }: { term: string; value: number | string; warn?: boolean }) {
  return (
    <div className="rounded-lg bg-white p-3 shadow-sm ring-1 ring-slate-200">
      <dt className="text-xs font-medium uppercase tracking-wide text-slate-500">{term}</dt>
      <dd className={`mt-1 text-2xl font-semibold tabular-nums ${warn ? "text-red-700" : "text-slate-900"}`}>{value}</dd>
    </div>
  );
}

/**
 * One stacked bar per week, drawn with plain elements (no chart library). Every bar has its numbers
 * next to it as text, so nothing is shown only by colour or length.
 */
function WeekChart({ dashboard }: { dashboard: Dashboard }) {
  const weeks = fillWeeks(dashboard);
  const max = Math.max(0, ...weeks.map((w) => w.total));
  if (max === 0) return <EmptyState>No review finished in this period.</EmptyState>;
  return (
    <>
      <ul className="space-y-1.5" aria-label="Reviews finished per week">
        {weeks.map((w) => (
          <li key={w.weekStart} className="grid grid-cols-[6.5rem_minmax(0,1fr)_9rem] items-center gap-2 text-xs">
            <span className="text-slate-600">{weekLabel(w.weekStart)}</span>
            <span className="flex h-3 overflow-hidden rounded bg-slate-100">
              {/* Widths are set from script (CSSOM), which the CSP allows; see WorkflowDesignerPage. */}
              <span className="bg-emerald-500" style={{ width: barWidth(w.approved, max) }} />
              <span className="bg-red-500" style={{ width: barWidth(w.rejected, max) }} />
              <span className="bg-slate-400" style={{ width: barWidth(w.withdrawn, max) }} />
            </span>
            <span className="tabular-nums text-slate-600">{w.approved} approved · {w.rejected} rejected{w.withdrawn > 0 ? ` · ${w.withdrawn} withdrawn` : ""}</span>
          </li>
        ))}
      </ul>
      <p className="mt-3 flex flex-wrap gap-3 text-xs text-slate-600">
        <Legend className="bg-emerald-500">Approved</Legend>
        <Legend className="bg-red-500">Rejected</Legend>
        <Legend className="bg-slate-400">Withdrawn</Legend>
      </p>
    </>
  );
}

function Legend({ className, children }: { className: string; children: string }) {
  return <span className="inline-flex items-center gap-1"><span className={`inline-block h-2.5 w-2.5 rounded-sm ${className}`} />{children}</span>;
}

/** "Week of 3 Nov" (weeks start on Monday, UTC). */
function weekLabel(iso: string): string {
  return `Week of ${new Date(iso).toLocaleDateString(undefined, { day: "numeric", month: "short", timeZone: "UTC" })}`;
}
