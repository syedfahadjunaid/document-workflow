import { useState, type FormEvent } from "react";
import { Link, useParams } from "react-router";

import { ApiError } from "../api/client";
import { useDocument, useDocumentAction, useDocumentHistory, useDocumentSearchStatus, useMe, useRenameDocument } from "../api/hooks";
import type { AuditEvent, DocumentDetail } from "../api/types";
import { DocumentRetentionCard } from "../components/RetentionCards";
import { ReviewPanel } from "../components/ReviewPanel";
import { ScanBadge } from "../components/ScanBadge";
import { PermissionBadge, StatusBadge } from "../components/StatusBadge";
import { UploadForm } from "../components/UploadForm";
import {
  Button,
  Card,
  Definition,
  DownloadLink,
  EmptyState,
  ErrorText,
  inputClass,
  PageHeader,
  Spinner,
  TableWrap,
  tableClass,
  tdClass,
  tdNumClass,
  thClass,
  thNumClass,
} from "../components/ui";
import { formatBytes, formatDateTime, hasRole, humanize, shortHash } from "../lib/format";
import { describeSearchStatus, describeTextStatus } from "../lib/search";

export function DocumentPage() {
  const id = Number(useParams().id);
  const document = useDocument(id);

  if (document.isPending) return <Spinner />;
  if (document.error) return <ErrorText error={document.error} />;
  return <DocumentView document={document.data} />;
}

/**
 * One document. Buttons come from what the server says this user may do now
 * ({@code allowedActions}, {@code canUploadVersion}): the UI re-derives no permission rules.
 */
export function DocumentView({ document }: { document: DocumentDetail }) {
  const act = useDocumentAction(document.id);
  const me = useMe();
  const isAdmin = me.data ? hasRole(me.data, "ADMIN") : false;
  const history = useDocumentHistory(document.id);
  const allowed = new Set(document.allowedActions);

  return (
    <>
      <PageHeader
        title={allowed.has("rename") ? <RenameTitle document={document} /> : document.title}
        subtitle={
          <span className="flex flex-wrap items-center gap-2">
            <Link to={`/folders/${document.folderId}`} className="text-indigo-700 hover:underline">← Folder</Link>
            <StatusBadge status={document.status} />
            <PermissionBadge permission={document.permission} />
          </span>
        }
        actions={
          <>
            {allowed.has("archive") && (
              <Button variant="secondary" disabled={act.isPending}
                onClick={() => act.mutate({ action: "archive", version: document.version })}>Archive</Button>
            )}
            {allowed.has("restore") && (
              <Button disabled={act.isPending}
                onClick={() => act.mutate({ action: "restore", version: document.version })}>Restore</Button>
            )}
          </>
        }
      />
      {act.error && <div className="mb-4"><ErrorText error={act.error} /></div>}

      <div className="grid gap-6 lg:grid-cols-[minmax(0,1fr)_20rem]">
        <div className="min-w-0 space-y-6">
          <Card title="Versions">
            <TableWrap>
              <table className={tableClass}>
                <thead>
                  <tr>
                    <th className={thNumClass}>#</th>
                    <th className={thClass}>File</th>
                    <th className={thNumClass}>Size</th>
                    <th className={thClass}>SHA-256</th>
                    <th className={thClass}>Uploaded</th>
                    <th className={thClass} />
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {document.versions.map((v) => (
                    <tr key={v.number} className={v.current ? "bg-indigo-50/40" : undefined}>
                      <td className={tdNumClass}>v{v.number}{v.current && <span className="sr-only"> (current)</span>}</td>
                      <td className={tdClass}>
                        <div className="max-w-56 truncate" title={v.fileName}>{v.fileName}</div>
                        {v.comment && <div className="text-xs text-slate-500">{v.comment}</div>}
                      </td>
                      <td className={tdNumClass}>{formatBytes(v.sizeBytes)}</td>
                      <td className={`${tdClass} font-mono text-xs`} title={v.sha256}>{shortHash(v.sha256)}…</td>
                      <td className={tdClass}>{formatDateTime(v.createdAt)} · {v.createdBy}</td>
                      <td className={tdClass}>
                        {v.deletedAt ? (
                          <span className="text-xs text-slate-500" title="Deleted by a retention policy; the record, hash and signatures remain">
                            File deleted {formatDateTime(v.deletedAt)}
                          </span>
                        ) : v.scan?.status === "INFECTED" ? (
                          /* Quarantined: the API refuses to serve it (409 file_quarantined). */
                          <ScanBadge scan={v.scan} />
                        ) : (
                          <div className="flex flex-col items-start gap-1">
                            {/* A plain link: the browser sends the session cookie, the API answers with a
                                redirect to a short-lived signed URL, and the file downloads from storage. */}
                            <DownloadLink href={`/api/documents/${document.id}/versions/${v.number}/download`} label={`Download version ${v.number}`}>
                              Download
                            </DownloadLink>
                            <ScanBadge scan={v.scan} />
                          </div>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </TableWrap>
          </Card>
          <ReviewPanel documentId={document.id} documentVersion={document.version} />
          <Card title="History">
            {history.isPending ? <Spinner /> : history.error ? <ErrorText error={history.error} /> : <History events={history.data} />}
          </Card>
        </div>
        <div className="space-y-6">
          <Card title="Details">
            <dl className="grid grid-cols-2 gap-3">
              <Definition term="Owner">{document.owner}</Definition>
              <Definition term="Current">v{document.currentVersionNumber}</Definition>
              <Definition term="Published">{document.publishedVersionNumber ? `v${document.publishedVersionNumber}` : "not yet"}</Definition>
              <Definition term="Created">{formatDateTime(document.createdAt)}</Definition>
              <Definition term="Changed">{formatDateTime(document.updatedAt)} · {document.updatedBy}</Definition>
              <SearchStatus documentId={document.id} />
            </dl>
          </Card>
          <DocumentRetentionCard documentId={document.id} isAdmin={isAdmin} />
          {document.canUploadVersion && (
            <Card title="New version">
              <UploadForm target={{ kind: "newVersion", documentId: document.id, basedOnVersion: document.currentVersionNumber }} />
            </Card>
          )}
        </div>
      </div>
    </>
  );
}

function RenameTitle({ document }: { document: DocumentDetail }) {
  const [editing, setEditing] = useState(false);
  const [title, setTitle] = useState(document.title);
  const rename = useRenameDocument(document.id);

  if (!editing) {
    return (
      <span className="flex items-center gap-2">
        {document.title}
        <button type="button" className="text-sm font-normal text-indigo-700 hover:underline" onClick={() => setEditing(true)}>
          Rename
        </button>
      </span>
    );
  }
  const submit = (event: FormEvent) => {
    event.preventDefault();
    rename.mutate({ title, version: document.version }, { onSuccess: () => setEditing(false) });
  };
  const fieldError = rename.error instanceof ApiError ? rename.error.messageFor("title") : undefined;
  return (
    <form onSubmit={submit} className="flex flex-wrap items-center gap-2" aria-label="Rename the document">
      <input aria-label="Title" className={`${inputClass} mt-0 w-80 text-base`} value={title} maxLength={200}
        onChange={(e) => setTitle(e.target.value)} autoFocus />
      <Button type="submit" disabled={!title.trim() || rename.isPending}>Save</Button>
      <Button variant="secondary" onClick={() => setEditing(false)}>Cancel</Button>
      {(fieldError || rename.error) && <div className="w-full text-sm font-normal"><ErrorText error={fieldError ? new Error(fieldError) : rename.error} /></div>}
    </form>
  );
}

function History({ events }: { events: AuditEvent[] }) {
  if (events.length === 0) return <EmptyState>Nothing recorded yet.</EmptyState>;
  return (
    <ol className="space-y-2 text-sm">
      {events.map((e) => (
        <li key={e.id} className="flex flex-wrap gap-x-2">
          <span className="text-slate-500">{formatDateTime(e.occurredAt)}</span>
          <span className="font-medium text-slate-800">{humanize(e.action)}</span>
          <span className="text-slate-600">by {e.actor}</span>
          {typeof e.details.number === "number" && <span className="text-slate-500">(v{e.details.number})</span>}
        </li>
      ))}
    </ol>
  );
}

/** Whether the current version's text is searchable yet (polls while it's being read or indexed). */
function SearchStatus({ documentId }: { documentId: number }) {
  const status = useDocumentSearchStatus(documentId);
  if (!status.data) return null;
  // Its own dt/dd (not <Definition>): a dl may group dt/dd in one div, not in two nested ones.
  return (
    <div className="col-span-2">
      <dt className="text-xs font-medium uppercase tracking-wide text-slate-500">Search</dt>
      <dd className="mt-0.5 text-sm text-slate-800" title={describeTextStatus(status.data.textStatus, status.data.failure)}>
        {describeSearchStatus(status.data)}
      </dd>
    </div>
  );
}
