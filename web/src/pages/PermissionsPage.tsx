import { useState, type FormEvent } from "react";
import { Link, useParams } from "react-router";

import { ApiError } from "../api/client";
import { useAcl, useSaveAcl } from "../api/hooks";
import type { Acl, AclEntry, Permission, PrincipalType } from "../api/types";
import {
  Button,
  Card,
  EmptyState,
  ErrorText,
  inputClass,
  PageHeader,
  Spinner,
  TableWrap,
  tableClass,
  tdClass,
  thClass,
} from "../components/ui";

const TYPES: PrincipalType[] = ["USER", "GROUP", "ROLE"];
const PERMISSIONS: Permission[] = ["VIEW", "EDIT", "MANAGE"];

export function PermissionsPage() {
  const id = Number(useParams().id);
  const acl = useAcl(id);

  if (acl.isPending) return <Spinner />;
  if (acl.error) return <ErrorText error={acl.error} />;
  // Keyed by version: after a save (or a reload) the editor starts over from the server's list.
  return <AclEditor key={acl.data.version} acl={acl.data} onReload={() => void acl.refetch()} />;
}

export function AclEditor({ acl, onReload }: { acl: Acl; onReload: () => void }) {
  const [inherit, setInherit] = useState(acl.inheritAcl);
  const [entries, setEntries] = useState<AclEntry[]>(acl.entries);
  const [draft, setDraft] = useState<AclEntry>({ principalType: "GROUP", principal: "", permission: "VIEW" });
  const save = useSaveAcl(acl.folderId);

  const add = (event: FormEvent) => {
    event.preventDefault();
    const principal = draft.principal.trim();
    if (!principal) return;
    setEntries([...entries.filter((e) => !(e.principalType === draft.principalType && e.principal === principal)),
      { ...draft, principal }]);
    setDraft({ ...draft, principal: "" });
  };
  const stale = save.error instanceof ApiError && save.error.code === "stale_version";

  return (
    <>
      <PageHeader
        title={`Permissions: ${acl.folderName}`}
        subtitle={<Link to={`/folders/${acl.folderId}`} className="text-indigo-700 hover:underline">← Back to the folder</Link>}
      />
      <div className="space-y-6">
        <Card title="This folder's entries">
          <label className="mb-4 flex items-start gap-2 text-sm text-slate-700">
            <input type="checkbox" className="mt-0.5" checked={inherit} onChange={(e) => setInherit(e.target.checked)} />
            <span>
              Inherit the parent folder's permissions.
              <span className="block text-slate-500">
                Off: only the entries below apply here and in the subfolders, whatever the parent says.
              </span>
            </span>
          </label>
          {entries.length === 0 ? (
            <EmptyState>No entries of its own.</EmptyState>
          ) : (
            <TableWrap>
              <table className={tableClass}>
                <thead>
                  <tr><th className={thClass}>Who</th><th className={thClass}>Type</th><th className={thClass}>Permission</th><th className={thClass} /></tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {entries.map((entry) => (
                    <tr key={`${entry.principalType}:${entry.principal}`}>
                      <td className={tdClass}>{entry.principal}</td>
                      <td className={tdClass}>{entry.principalType.toLowerCase()}</td>
                      <td className={tdClass}>
                        <select
                          aria-label={`Permission for ${entry.principal}`}
                          className={`${inputClass} mt-0`}
                          value={entry.permission}
                          onChange={(e) => setEntries(entries.map((x) => x === entry ? { ...x, permission: e.target.value as Permission } : x))}
                        >
                          {PERMISSIONS.map((p) => <option key={p} value={p}>{p.toLowerCase()}</option>)}
                        </select>
                      </td>
                      <td className={tdClass}>
                        <Button variant="secondary" onClick={() => setEntries(entries.filter((x) => x !== entry))}>
                          Remove
                        </Button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </TableWrap>
          )}

          <form onSubmit={add} className="mt-4 flex flex-wrap items-end gap-2" aria-label="Add an entry">
            <select aria-label="Type" className={`${inputClass} w-28`} value={draft.principalType}
              onChange={(e) => setDraft({ ...draft, principalType: e.target.value as PrincipalType })}>
              {TYPES.map((t) => <option key={t} value={t}>{t.toLowerCase()}</option>)}
            </select>
            <input aria-label="Username, group or role" className={`${inputClass} w-56`} value={draft.principal} maxLength={100}
              placeholder={draft.principalType === "USER" ? "username" : draft.principalType === "GROUP" ? "group, e.g. legal" : "role, e.g. DIRECTOR"}
              onChange={(e) => setDraft({ ...draft, principal: e.target.value })} />
            <select aria-label="Permission" className={`${inputClass} w-28`} value={draft.permission}
              onChange={(e) => setDraft({ ...draft, permission: e.target.value as Permission })}>
              {PERMISSIONS.map((p) => <option key={p} value={p}>{p.toLowerCase()}</option>)}
            </select>
            <Button type="submit" variant="secondary" disabled={!draft.principal.trim()}>Add</Button>
          </form>

          <div className="mt-6 space-y-2">
            {save.error && <ErrorText error={save.error} />}
            {stale && <Button variant="secondary" onClick={onReload}>Reload the current list</Button>}
            {save.isSuccess && <p role="status" className="text-sm text-emerald-700">Saved.</p>}
            <Button disabled={save.isPending} onClick={() => save.mutate({ inheritAcl: inherit, version: acl.version, entries })}>
              Save permissions
            </Button>
          </div>
        </Card>

        <Card title="Inherited from parent folders">
          {!acl.inheritAcl ? (
            <EmptyState>Inheritance is off for this folder.</EmptyState>
          ) : acl.inherited.length === 0 ? (
            <EmptyState>Nothing is inherited.</EmptyState>
          ) : (
            <ul className="space-y-1 text-sm text-slate-700">
              {acl.inherited.map((e) => (
                <li key={`${e.folderId}:${e.principalType}:${e.principal}`}>
                  <span className="font-medium">{e.principal}</span> ({e.principalType.toLowerCase()}): {e.permission.toLowerCase()}{" "}
                  <span className="text-slate-500">from <Link to={`/folders/${e.folderId}`} className="text-indigo-700 hover:underline">{e.folderName}</Link></span>
                </li>
              ))}
            </ul>
          )}
        </Card>
      </div>
    </>
  );
}
