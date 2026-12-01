import { useState, type FormEvent } from "react";

import {
  useDocumentRetention,
  useFolderRetention,
  usePlaceHold,
  useReleaseHold,
  useRemoveRetentionPolicy,
  useSetRetentionPolicy,
} from "../api/hooks";
import type { LegalHold } from "../api/types";
import { describeDeletion, describePolicy, holdTarget } from "../lib/compliance";
import { formatDateTime } from "../lib/format";
import { Button, Card, ErrorText, inputClass, Spinner } from "./ui";

/** A folder's retention policy and legal holds. Admins change them; everyone who sees the folder reads them. */
export function FolderRetentionCard({ folderId, isAdmin }: { folderId: number; isAdmin: boolean }) {
  const retention = useFolderRetention(folderId);
  return (
    <Card title="Retention and legal hold">
      {retention.isPending ? (
        <Spinner />
      ) : retention.error ? (
        <ErrorText error={retention.error} />
      ) : (
        <div className="space-y-3 text-sm">
          <p className="text-slate-700">{describePolicy(retention.data.effective, folderId)}</p>
          {isAdmin && <PolicyForm folderId={folderId} current={retention.data.own?.keepReplacedDays ?? null} />}
          <Holds holds={retention.data.holds} isAdmin={isAdmin} />
          {isAdmin && <PlaceHoldForm target={{ folderId }} label="Put this folder on legal hold" />}
        </div>
      )}
    </Card>
  );
}

/** When this document's replaced files go, and the holds that keep them. */
export function DocumentRetentionCard({ documentId, isAdmin }: { documentId: number; isAdmin: boolean }) {
  const retention = useDocumentRetention(documentId);
  return (
    <Card title="Retention">
      {retention.isPending ? (
        <Spinner />
      ) : retention.error ? (
        <ErrorText error={retention.error} />
      ) : (
        <div className="space-y-3 text-sm">
          <p className="text-slate-700">{describePolicy(retention.data.effective)}</p>
          {retention.data.scheduled.length > 0 && (
            <ul className="space-y-0.5 text-xs text-slate-600">
              {retention.data.scheduled.map((d) => <li key={d.versionNumber}>{describeDeletion(d, retention.data.holds)}</li>)}
            </ul>
          )}
          <p className="text-xs text-slate-500">The current and the published version are always kept.</p>
          <Holds holds={retention.data.holds} isAdmin={isAdmin} />
          {isAdmin && <PlaceHoldForm target={{ documentId }} label="Put this document on legal hold" />}
        </div>
      )}
    </Card>
  );
}

function PolicyForm({ folderId, current }: { folderId: number; current: number | null }) {
  const [days, setDays] = useState(current === null ? "" : String(current));
  const save = useSetRetentionPolicy(folderId);
  const remove = useRemoveRetentionPolicy(folderId);
  const submit = (e: FormEvent) => {
    e.preventDefault();
    save.mutate(Number(days));
  };
  return (
    <form onSubmit={submit} className="space-y-2">
      <label htmlFor={`keep-days-${folderId}`} className="block text-xs font-medium text-slate-600">
        Keep replaced versions for (days)
      </label>
      <div className="flex gap-2">
        <input id={`keep-days-${folderId}`} type="number" min={0} max={36500} required className={`${inputClass} mt-0`}
          value={days} onChange={(e) => setDays(e.target.value)} />
        <Button type="submit" disabled={save.isPending || days === ""}>Save</Button>
        {current !== null && (
          <Button variant="secondary" disabled={remove.isPending} onClick={() => remove.mutate()}>Remove</Button>
        )}
      </div>
      {save.error && <ErrorText error={save.error} />}
      {remove.error && <ErrorText error={remove.error} />}
    </form>
  );
}

function Holds({ holds, isAdmin }: { holds: LegalHold[]; isAdmin: boolean }) {
  if (holds.length === 0) return <p className="text-xs text-slate-500">No legal hold.</p>;
  return (
    <ul className="space-y-2">
      {holds.map((hold) => <HoldItem key={hold.id} hold={hold} isAdmin={isAdmin} />)}
    </ul>
  );
}

/** One hold: what it covers and why; admins can release an active one (with a reason). */
export function HoldItem({ hold, isAdmin }: { hold: LegalHold; isAdmin: boolean }) {
  const [reason, setReason] = useState("");
  const release = useReleaseHold();
  return (
    <li className="rounded-md bg-amber-50 px-3 py-2 text-xs text-amber-950 ring-1 ring-amber-200">
      <div className="font-medium">
        {hold.releasedAt ? "Released hold" : "Legal hold"} on {holdTarget(hold)}: “{hold.reason}”
      </div>
      <div>placed by {hold.placedBy}, {formatDateTime(hold.placedAt)}</div>
      {hold.releasedAt && (
        <div>released by {hold.releasedBy}, {formatDateTime(hold.releasedAt)}: “{hold.releaseReason}”</div>
      )}
      {isAdmin && !hold.releasedAt && (
        <form className="mt-1 flex gap-2" onSubmit={(e) => { e.preventDefault(); release.mutate({ holdId: hold.id, reason }); }}>
          <label htmlFor={`release-${hold.id}`} className="sr-only">Reason for releasing</label>
          <input id={`release-${hold.id}`} className={`${inputClass} mt-0`} placeholder="Reason for releasing" required maxLength={500}
            value={reason} onChange={(e) => setReason(e.target.value)} />
          <Button type="submit" variant="secondary" disabled={release.isPending || !reason.trim()}>Release</Button>
        </form>
      )}
      {release.error && <ErrorText error={release.error} />}
    </li>
  );
}

function PlaceHoldForm({ target, label }: { target: { folderId?: number; documentId?: number }; label: string }) {
  const [reason, setReason] = useState("");
  const place = usePlaceHold();
  const id = `hold-${target.folderId ?? "d" + target.documentId}`;
  const submit = (e: FormEvent) => {
    e.preventDefault();
    place.mutate({ ...target, reason: reason.trim() }, { onSuccess: () => setReason("") });
  };
  return (
    <form onSubmit={submit} className="space-y-1">
      <label htmlFor={id} className="block text-xs font-medium text-slate-600">{label}</label>
      <div className="flex gap-2">
        <input id={id} className={`${inputClass} mt-0`} placeholder="Reason, e.g. a case number" required maxLength={500}
          value={reason} onChange={(e) => setReason(e.target.value)} />
        <Button type="submit" variant="danger" disabled={place.isPending || !reason.trim()}>Hold</Button>
      </div>
      {place.error && <ErrorText error={place.error} />}
    </form>
  );
}
