import { Link } from "react-router";

import type { DocumentSummary } from "../api/types";
import { formatBytes, formatDateTime } from "../lib/format";
import { StatusBadge } from "./StatusBadge";
import { TableWrap, tableClass, tdClass, tdNumClass, thClass, thNumClass } from "./ui";

export function DocumentTable({ documents }: { documents: DocumentSummary[] }) {
  return (
    <TableWrap>
      <table className={tableClass}>
        <thead>
          <tr>
            <th className={thClass}>Title</th>
            <th className={thClass}>Status</th>
            <th className={thNumClass}>Version</th>
            <th className={thClass}>File</th>
            <th className={thNumClass}>Size</th>
            <th className={thClass}>Changed</th>
          </tr>
        </thead>
        <tbody className="divide-y divide-slate-100">
          {documents.map((d) => (
            <tr key={d.id}>
              <td className={tdClass}>
                <Link to={`/documents/${d.id}`} className="font-medium text-indigo-700 hover:underline">{d.title}</Link>
              </td>
              <td className={tdClass}><StatusBadge status={d.status} /></td>
              <td className={tdNumClass}>v{d.currentVersion.number}</td>
              <td className={`${tdClass} max-w-48 truncate`} title={d.currentVersion.fileName}>{d.currentVersion.fileName}</td>
              <td className={tdNumClass}>{formatBytes(d.currentVersion.sizeBytes)}</td>
              <td className={tdClass}>{formatDateTime(d.updatedAt)} · {d.updatedBy}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </TableWrap>
  );
}
