import { useState, type FormEvent } from "react";
import { NavLink, useNavigate } from "react-router";

import { ApiError } from "../api/client";
import { useCreateFolder, useFolderTree } from "../api/hooks";
import { buildTree, type TreeNode } from "../lib/tree";
import { Button, ErrorText, inputClass, Spinner } from "./ui";

export function FolderTreeNav() {
  const tree = useFolderTree();

  if (tree.isPending) return <Spinner />;
  if (tree.error) return <ErrorText error={tree.error} />;
  const roots = buildTree(tree.data.folders);
  return (
    <div className="space-y-3">
      <h2 className="text-xs font-semibold uppercase tracking-wide text-slate-500">Folders</h2>
      {roots.length === 0 ? (
        <p className="text-sm text-slate-500">No folders are shared with you yet.</p>
      ) : (
        <ul className="space-y-0.5">{roots.map((node) => <TreeItem key={node.folder.id} node={node} />)}</ul>
      )}
      {tree.data.canCreateRootFolders && <NewFolderForm parentId={null} label="New top-level folder" />}
    </div>
  );
}

function TreeItem({ node }: { node: TreeNode }) {
  const link = ({ isActive }: { isActive: boolean }) =>
    `block truncate rounded px-2 py-1 text-sm ${isActive ? "bg-indigo-100 font-medium text-indigo-900" : "text-slate-700 hover:bg-slate-100"}`;
  return (
    <li>
      <NavLink to={`/folders/${node.folder.id}`} end className={link} title={node.folder.name}>
        {node.folder.name}
      </NavLink>
      {node.children.length > 0 && (
        <ul className="ml-3 border-l border-slate-200 pl-1">
          {node.children.map((child) => <TreeItem key={child.folder.id} node={child} />)}
        </ul>
      )}
    </li>
  );
}

/** A one-field form; the server checks the name and the permission (ADMIN for top level, MANAGE for subfolders). */
export function NewFolderForm({ parentId, label }: { parentId: number | null; label: string }) {
  const [open, setOpen] = useState(false);
  const [name, setName] = useState("");
  const create = useCreateFolder();
  const navigate = useNavigate();

  if (!open) {
    return <Button variant="secondary" onClick={() => setOpen(true)}>{label}</Button>;
  }
  const submit = (event: FormEvent) => {
    event.preventDefault();
    create.mutate({ parentId, name }, {
      onSuccess: (folder) => {
        setOpen(false);
        setName("");
        void navigate(`/folders/${folder.id}`);
      },
    });
  };
  const fieldError = create.error instanceof ApiError ? create.error.messageFor("name") : undefined;
  return (
    <form onSubmit={submit} className="space-y-2" aria-label={label}>
      <input
        aria-label="Folder name"
        className={inputClass}
        value={name}
        onChange={(e) => setName(e.target.value)}
        placeholder="Folder name"
        maxLength={120}
        autoFocus
      />
      {fieldError ? <p className="text-xs text-red-700">{fieldError}</p> : <ErrorText error={create.error} />}
      <div className="flex gap-2">
        <Button type="submit" disabled={!name.trim() || create.isPending}>Create</Button>
        <Button variant="secondary" onClick={() => setOpen(false)}>Cancel</Button>
      </div>
    </form>
  );
}
