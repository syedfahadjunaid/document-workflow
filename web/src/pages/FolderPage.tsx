import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router";

import { useFolder, useFolderDocuments, useMe } from "../api/hooks";
import { FolderRetentionCard } from "../components/RetentionCards";
import { DocumentTable } from "../components/DocumentTable";
import { NewFolderForm } from "../components/FolderTree";
import { PermissionBadge } from "../components/StatusBadge";
import { UploadForm } from "../components/UploadForm";
import { Card, EmptyState, ErrorText, PageHeader, Spinner } from "../components/ui";
import { canDo, hasRole } from "../lib/format";

export function FolderPage() {
  const id = Number(useParams().id);
  const folder = useFolder(id);
  const [includeArchived, setIncludeArchived] = useState(false);
  const documents = useFolderDocuments(id, includeArchived);
  const me = useMe();
  const isAdmin = me.data ? hasRole(me.data, "ADMIN") : false;
  const navigate = useNavigate();

  if (folder.isPending) return <Spinner />;
  if (folder.error) return <ErrorText error={folder.error} />;
  const { permission } = folder.data;

  return (
    <>
      <PageHeader
        title={folder.data.name}
        subtitle={
          <span className="flex flex-wrap items-center gap-2">
            {folder.data.parentId !== null && (
              <Link to={`/folders/${folder.data.parentId}`} className="text-indigo-700 hover:underline">↑ Parent folder</Link>
            )}
            <PermissionBadge permission={permission} />
          </span>
        }
        actions={canDo(permission, "MANAGE") && (
          <Link
            to={`/folders/${id}/permissions`}
            className="inline-flex items-center rounded-md bg-white px-3 py-1.5 text-sm font-medium text-slate-800 shadow-sm ring-1 ring-slate-300 hover:bg-slate-50"
          >
            Permissions
          </Link>
        )}
      />
      <div className="grid gap-6 lg:grid-cols-[minmax(0,1fr)_20rem]">
        <div className="min-w-0">
          <Card
            title="Documents"
            actions={
              <label className="flex items-center gap-2 text-sm text-slate-600">
                <input type="checkbox" checked={includeArchived} onChange={(e) => setIncludeArchived(e.target.checked)} />
                Show archived
              </label>
            }
          >
            {documents.isPending ? (
              <Spinner />
            ) : documents.error ? (
              <ErrorText error={documents.error} />
            ) : documents.data.length === 0 ? (
              <EmptyState>No documents in this folder yet.</EmptyState>
            ) : (
              <DocumentTable documents={documents.data} />
            )}
          </Card>
        </div>
        <div className="space-y-6">
          {canDo(permission, "EDIT") && (
            <Card title="Upload a document">
              <UploadForm target={{ kind: "newDocument", folderId: id }} onUploaded={(d) => void navigate(`/documents/${d.id}`)} />
            </Card>
          )}
          {canDo(permission, "MANAGE") && (
            <Card title="Subfolders">
              <NewFolderForm parentId={id} label="New subfolder" />
            </Card>
          )}
          <FolderRetentionCard folderId={id} isAdmin={isAdmin} />
        </div>
      </div>
    </>
  );
}
