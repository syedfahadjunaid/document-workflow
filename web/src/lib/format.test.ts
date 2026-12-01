import { describe, expect, it } from "vitest";

import { canDo, formatBytes, humanize, shortHash } from "./format";
import { buildTree } from "./tree";

describe("format", () => {
  it("formats sizes in binary units", () => {
    expect(formatBytes(512)).toBe("512 B");
    expect(formatBytes(1536)).toBe("1.5 KB");
    expect(formatBytes(50 * 1024 * 1024)).toBe("50 MB");
  });

  it("turns codes into words", () => {
    expect(humanize("VERSION_ADDED")).toBe("Version added");
    expect(shortHash("ba7816bf8f01cfea414140de")).toBe("ba7816bf8f01");
  });

  it("orders permissions like the server", () => {
    expect(canDo("MANAGE", "EDIT")).toBe(true);
    expect(canDo("EDIT", "EDIT")).toBe(true);
    expect(canDo("VIEW", "EDIT")).toBe(false);
  });
});

describe("buildTree", () => {
  const folder = (id: number, parentId: number | null, name: string) =>
    ({ id, parentId, name, inheritAcl: true, permission: "VIEW" as const, version: 0 });

  it("nests folders under their parents and sorts siblings by name", () => {
    const tree = buildTree([folder(3, 1, "Signed"), folder(1, null, "Legal"), folder(2, null, "Finance"), folder(4, 1, "Drafts")]);
    expect(tree.map((n) => n.folder.name)).toEqual(["Finance", "Legal"]);
    expect(tree[1]?.children.map((n) => n.folder.name)).toEqual(["Drafts", "Signed"]);
  });

  it("puts a folder whose parent is invisible at the top", () => {
    const tree = buildTree([folder(9, null, "Shared with me")]);
    expect(tree).toHaveLength(1);
  });
});
