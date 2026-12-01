import { useState } from "react";
import { Link } from "react-router";

import { useChainCheck, useLegalHolds, useMe, useRunRetention, useScanSummary, useSigningKeys } from "../api/hooks";
import type { ChainReport, ScanStatus, ScanSummary } from "../api/types";
import { HoldItem } from "../components/RetentionCards";
import { Button, Card, EmptyState, ErrorText, PageHeader, Spinner } from "../components/ui";
import { describeProblem } from "../lib/compliance";
import { formatDateTime, hasRole } from "../lib/format";

/** For admins and auditors: the signature chain, the signing keys, legal holds, virus scanning, and running retention. */
export function CompliancePage() {
  const me = useMe();
  const isAdmin = me.data ? hasRole(me.data, "ADMIN") : false;
  return (
    <>
      <PageHeader title="Compliance" subtitle="Signed decisions, legal holds, virus scanning and retention for your company." />
      <div className="grid gap-6 lg:grid-cols-2">
        <ChainCard />
        <KeysCard />
        <HoldsCard isAdmin={isAdmin} />
        <ScanCard />
        {isAdmin && <RetentionRunCard />}
      </div>
    </>
  );
}

function ScanCard() {
  const summary = useScanSummary();
  return (
    <Card title="Virus scanning">
      <p className="mb-3 text-sm text-slate-600">
        Every upload is scanned (ClamAV) before it becomes a version; while the scanner is down, uploads are refused and
        can be finished once it's back. Files stored before scanning existed are scanned in the background. A flagged file
        is quarantined: nobody can download it.
      </p>
      {summary.isPending ? <Spinner /> : summary.error ? <ErrorText error={summary.error} /> : <ScanSummaryView summary={summary.data} />}
    </Card>
  );
}

/** Counts per scan status, and the quarantined files (exported for tests). */
export function ScanSummaryView({ summary }: { summary: ScanSummary }) {
  const count = (status: ScanStatus) => summary.files[status] ?? 0;
  return (
    <>
      <p className="text-sm text-slate-800" role="status">
        {count("CLEAN")} file(s) clean · {count("PENDING")} waiting for the background scan · {count("INFECTED")} quarantined
      </p>
      {summary.quarantined.length > 0 && (
        <ul className="mt-3 space-y-2 text-sm">
          {summary.quarantined.map((q) => (
            <li key={`${q.documentId}-${q.versionNumber}`} className="rounded-md bg-red-50 px-3 py-2 ring-1 ring-red-200">
              <Link to={`/documents/${q.documentId}`} className="font-medium text-red-900 hover:underline">{q.title}</Link>
              <span className="text-red-900"> · version {q.versionNumber} · {q.signature}</span>
              <div className="text-xs text-red-800">Flagged {formatDateTime(q.scannedAt)}</div>
            </li>
          ))}
        </ul>
      )}
    </>
  );
}

function ChainCard() {
  const check = useChainCheck();
  return (
    <Card
      title="Signature chain"
      actions={<Button onClick={() => void check.refetch()} disabled={check.isFetching}>{check.isFetching ? "Checking…" : "Verify now"}</Button>}
    >
      <p className="mb-3 text-sm text-slate-600">
        Every approval and rejection is signed and linked to the one before it. Verifying recomputes every link and
        signature; the first change, removal or insertion anywhere shows.
      </p>
      {check.error ? <ErrorText error={check.error} /> : check.data ? <ChainReportView report={check.data} /> : null}
    </Card>
  );
}

/** The outcome of a chain check (exported for tests). */
export function ChainReportView({ report }: { report: ChainReport }) {
  if (report.intact) {
    return (
      <div className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-900 ring-1 ring-emerald-200" role="status">
        <div className="font-medium">✓ Intact: all {report.entries} entries check out.</div>
        {report.headHash && (
          <div className="mt-1 text-xs">
            Latest entry #{report.headSeq}, hash <span className="break-all font-mono">{report.headHash}</span>. Note it down
            elsewhere: any later rewrite of history would no longer lead to it.
          </div>
        )}
        <div className="mt-1 text-xs text-emerald-800">Checked {formatDateTime(report.checkedAt)}</div>
      </div>
    );
  }
  return (
    <div className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-900 ring-1 ring-red-200" role="alert">
      <div className="font-medium">⚠ Broken at entry #{report.firstProblem?.seq}</div>
      {report.firstProblem && <div className="mt-1">{describeProblem(report.firstProblem)}</div>}
      <div className="mt-1 text-xs">{report.entries} entries before it check out. Checked {formatDateTime(report.checkedAt)}</div>
    </div>
  );
}

function KeysCard() {
  const keys = useSigningKeys();
  return (
    <Card title="Signing keys">
      {keys.isPending ? <Spinner /> : keys.error ? <ErrorText error={keys.error} /> : (
        <ul className="space-y-2 text-sm">
          {keys.data.map((key) => (
            <li key={key.keyId}>
              <span className="font-mono">{key.keyId}</span> · {key.algorithm} · created {formatDateTime(key.createdAt)}
              {key.current && <span className="ml-1 text-emerald-700">(current)</span>}
              <details className="mt-1">
                <summary className="cursor-pointer text-xs text-indigo-700">Public key (PEM), to check signatures elsewhere</summary>
                <pre className="mt-1 overflow-x-auto rounded bg-slate-50 p-2 text-xs">{key.publicKeyPem}</pre>
              </details>
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}

function HoldsCard({ isAdmin }: { isAdmin: boolean }) {
  const [includeReleased, setIncludeReleased] = useState(false);
  const holds = useLegalHolds(includeReleased);
  return (
    <Card
      title="Legal holds"
      actions={
        <label className="flex items-center gap-2 text-sm text-slate-600">
          <input type="checkbox" checked={includeReleased} onChange={(e) => setIncludeReleased(e.target.checked)} />
          Show released
        </label>
      }
    >
      {holds.isPending ? <Spinner /> : holds.error ? <ErrorText error={holds.error} /> : holds.data.length === 0 ? (
        <EmptyState>No legal holds. Place one from a folder's or a document's page.</EmptyState>
      ) : (
        <ul className="space-y-2">{holds.data.map((hold) => <HoldItem key={hold.id} hold={hold} isAdmin={isAdmin} />)}</ul>
      )}
    </Card>
  );
}

function RetentionRunCard() {
  const run = useRunRetention();
  return (
    <Card title="Retention" actions={<Button variant="secondary" onClick={() => run.mutate()} disabled={run.isPending}>Run now</Button>}>
      <p className="text-sm text-slate-600">
        Replaced versions past their folder's retention period lose their files every hour (records, hashes and signatures
        stay). Legal holds come first.
      </p>
      {run.error && <ErrorText error={run.error} />}
      {run.data && (
        <p className="mt-2 text-sm text-slate-800" role="status">
          {run.data.versionsDeleted} replaced version(s) deleted, {run.data.filesRemoved} file(s) removed from storage.
        </p>
      )}
    </Card>
  );
}
