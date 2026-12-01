import { useState } from "react";
import { Link } from "react-router";

import { useAudit } from "../api/hooks";
import type { AuditEvent } from "../api/types";
import { Button, Card, EmptyState, ErrorText, PageHeader, Spinner, TableWrap, tableClass, tdClass, thClass } from "../components/ui";
import { formatDateTime, humanize } from "../lib/format";

/** The tenant's audit trail, newest first, 50 at a time (auditors and admins; the server checks the role). */
export function AuditPage() {
  const [pages, setPages] = useState<(number | undefined)[]>([undefined]);
  return (
    <>
      <PageHeader title="Audit trail" subtitle="Every change, download and rejected upload in your company. Append-only: nobody can edit it." />
      <Card>
        <div className="space-y-4">
          {pages.map((beforeId, index) => (
            <AuditPageChunk
              key={beforeId ?? "first"}
              beforeId={beforeId}
              isLast={index === pages.length - 1}
              onMore={(nextBeforeId) => setPages([...pages, nextBeforeId])}
            />
          ))}
        </div>
      </Card>
    </>
  );
}

function AuditPageChunk({ beforeId, isLast, onMore }: { beforeId?: number; isLast: boolean; onMore: (beforeId: number) => void }) {
  const audit = useAudit(beforeId);
  if (audit.isPending) return <Spinner />;
  if (audit.error) return <ErrorText error={audit.error} />;
  if (audit.data.length === 0) return beforeId === undefined ? <EmptyState>Nothing recorded yet.</EmptyState> : null;
  const last = audit.data[audit.data.length - 1];
  return (
    <>
      <TableWrap>
        <table className={tableClass}>
          {beforeId === undefined && (
            <thead>
              <tr>
                <th className={thClass}>When</th>
                <th className={thClass}>Who</th>
                <th className={thClass}>What</th>
                <th className={thClass}>On</th>
                <th className={thClass}>Details</th>
              </tr>
            </thead>
          )}
          <tbody className="divide-y divide-slate-100">
            {audit.data.map((event) => <AuditRow key={event.id} event={event} />)}
          </tbody>
        </table>
      </TableWrap>
      {isLast && audit.data.length === 50 && last && (
        <Button variant="secondary" onClick={() => onMore(last.id)}>Older events</Button>
      )}
    </>
  );
}

function AuditRow({ event }: { event: AuditEvent }) {
  const target = event.documentId !== null
    ? <Link to={`/documents/${event.documentId}`} className="text-indigo-700 hover:underline">document {event.documentId}</Link>
    : event.entityType === "FOLDER"
      ? <Link to={`/folders/${event.entityId}`} className="text-indigo-700 hover:underline">folder {event.entityId}</Link>
      : `${event.entityType.toLowerCase()} ${event.entityId.slice(0, 8)}`;
  const details = Object.keys(event.details).length > 0 ? JSON.stringify(event.details) : "";
  return (
    <tr>
      <td className={`${tdClass} whitespace-nowrap`}>{formatDateTime(event.occurredAt)}</td>
      <td className={tdClass}>{event.actor}</td>
      <td className={tdClass}>{humanize(event.action)}</td>
      <td className={tdClass}>{target}</td>
      <td className={`${tdClass} max-w-md truncate font-mono text-xs text-slate-500`} title={details}>{details}</td>
    </tr>
  );
}
