import type { Folder } from "../api/types";

export type TreeNode = { folder: Folder; children: TreeNode[] };

/**
 * Builds the nested tree from the flat list the API returns. A folder whose parent this user
 * can't see arrives with parentId null, so it simply becomes a top-level node.
 */
export function buildTree(folders: Folder[]): TreeNode[] {
  const nodes = new Map<number, TreeNode>(folders.map((f) => [f.id, { folder: f, children: [] }]));
  const roots: TreeNode[] = [];
  for (const node of nodes.values()) {
    const parent = node.folder.parentId === null ? undefined : nodes.get(node.folder.parentId);
    (parent ? parent.children : roots).push(node);
  }
  const byName = (a: TreeNode, b: TreeNode) => a.folder.name.localeCompare(b.folder.name);
  const sort = (list: TreeNode[]) => {
    list.sort(byName);
    list.forEach((n) => sort(n.children));
  };
  sort(roots);
  return roots;
}
