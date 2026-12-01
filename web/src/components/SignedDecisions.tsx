import { useReviewSignatures } from "../api/hooks";
import type { SignatureView } from "../api/types";
import { describeProblem, signaturesSummary } from "../lib/compliance";
import { formatDateTime } from "../lib/format";
import { DownloadLink, ErrorText, Spinner } from "./ui";

/** A decided review's signed decisions, checked by the server, and its certificate (PDF). */
export function SignedDecisions({ reviewId }: { reviewId: number }) {
  const signatures = useReviewSignatures(reviewId);
  if (signatures.isPending) return <Spinner label="Checking signatures…" />;
  if (signatures.error) return <ErrorText error={signatures.error} />;
  return <SignedDecisionsView reviewId={reviewId} signatures={signatures.data} />;
}

export function SignedDecisionsView({ reviewId, signatures }: { reviewId: number; signatures: SignatureView[] }) {
  const allValid = signatures.length > 0 && signatures.every((s) => s.valid);
  return (
    <div className="mt-3 rounded-md bg-slate-50 px-3 py-2 text-sm">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className={allValid ? "text-emerald-800" : "font-medium text-red-700"} role="status">
          {allValid ? "✓ " : signatures.length > 0 ? "⚠ " : ""}{signaturesSummary(signatures)}
        </span>
        {/* A plain link: the browser sends the session cookie; the PDF downloads as an attachment. */}
        <DownloadLink href={`/api/reviews/${reviewId}/certificate`} label={`Download the certificate of review ${reviewId}`}>
          Certificate (PDF)
        </DownloadLink>
      </div>
      {signatures.length > 0 && (
        <ul className="mt-1 space-y-0.5 text-xs text-slate-600">
          {signatures.map((s) => (
            <li key={s.seq}>
              #{s.seq} · {s.signer} {s.decision.toLowerCase()} step {s.step} · {formatDateTime(s.signedAt)} ·{" "}
              <span className="font-mono" title={s.hash}>{s.hash.slice(0, 12)}…</span>
              {s.problem && <span className="ml-1 text-red-700">{describeProblem(s.problem)}</span>}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
