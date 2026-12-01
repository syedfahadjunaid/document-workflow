import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ReactNode } from "react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { DocumentDetail, Version } from "../api/types";
import { DocumentView } from "./DocumentPage";

function doc(overrides: Partial<DocumentDetail> = {}): DocumentDetail {
  return {
    id: 12,
    folderId: 3,
    title: "Travel policy",
    status: "DRAFT",
    owner: "fred",
    createdBy: "fred",
    createdAt: "2026-11-24T09:00:00Z",
    updatedBy: "fred",
    updatedAt: "2026-11-24T09:30:00Z",
    version: 4,
    permission: "EDIT",
    allowedActions: ["rename", "archive"],
    canUploadVersion: true,
    currentVersionNumber: 2,
    publishedVersionNumber: null,
    versions: [
      { number: 2, fileName: "travel-v2.pdf", mimeType: "application/pdf", sizeBytes: 2048, sha256: "b".repeat(64),
        comment: "Per diem updated", createdBy: "fred", createdAt: "2026-11-24T09:30:00Z", current: true, deletedAt: null,
        scan: { status: "CLEAN", signature: null, scannedAt: "2026-11-24T09:30:05Z" } },
      { number: 1, fileName: "travel.pdf", mimeType: "application/pdf", sizeBytes: 1024, sha256: "a".repeat(64),
        comment: null, createdBy: "fred", createdAt: "2026-11-24T09:00:00Z", current: false, deletedAt: null, scan: null },
    ],
    ...overrides,
  };
}

function renderView(document: DocumentDetail) {
  // The history query stays disabled: these tests are about what the page offers.
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, enabled: false } } });
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <MemoryRouter>{children}</MemoryRouter>
    </QueryClientProvider>
  );
  return render(<DocumentView document={document} />, { wrapper });
}

describe("DocumentView", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("offers exactly what the server allows this user", () => {
    renderView(doc());
    expect(screen.getByRole("button", { name: "Archive" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Rename" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Restore" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Upload as version 3" })).toBeInTheDocument();
  });

  it("is read-only for a viewer", () => {
    renderView(doc({ permission: "VIEW", allowedActions: [], canUploadVersion: false }));
    expect(screen.queryByRole("button", { name: /archive|rename|restore|upload/i })).not.toBeInTheDocument();
    // Viewers can still download every version.
    expect(screen.getByRole("link", { name: "Download version 1" })).toHaveAttribute("href", "/api/documents/12/versions/1/download");
    expect(screen.getByRole("link", { name: "Download version 2" })).toBeInTheDocument();
  });

  it("shows each version's file, size and hash prefix", () => {
    renderView(doc());
    expect(screen.getByText("travel-v2.pdf")).toBeInTheDocument();
    expect(screen.getByText("Per diem updated")).toBeInTheDocument();
    expect(screen.getByText("2.0 KB")).toBeInTheDocument();
    expect(screen.getByText(`${"b".repeat(12)}…`)).toBeInTheDocument();
  });

  it("shows a version whose file retention deleted, without a download", () => {
    const [current, replaced] = doc().versions as [Version, Version];
    renderView(doc({ versions: [current, { ...replaced, deletedAt: "2026-12-24T09:00:00Z" }] }));
    expect(screen.getByRole("link", { name: "Download version 2" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Download version 1" })).not.toBeInTheDocument();
    expect(screen.getByText(/File deleted/)).toBeInTheDocument();
  });

  it("shows what the virus scanner said, and offers no download of a quarantined file", () => {
    const [current, replaced] = doc().versions as [Version, Version];
    renderView(doc({ versions: [current, { ...replaced, scan: { status: "INFECTED", signature: "Eicar-Test-Signature", scannedAt: "2026-11-24T10:00:00Z" } }] }));
    expect(screen.getByText("✓ Scanned")).toBeInTheDocument();
    expect(screen.getByText("Quarantined: Eicar-Test-Signature")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Download version 2" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Download version 1" })).not.toBeInTheDocument();
  });

  it("says when a file stored before scanning has not been scanned yet", () => {
    renderView(doc());
    expect(screen.getByText("Not scanned yet")).toBeInTheDocument();
  });

  it("archives with the version the user is looking at", async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify(doc({ status: "ARCHIVED", allowedActions: ["restore"] })), {
      status: 200, headers: { "Content-Type": "application/json" },
    }));
    vi.stubGlobal("fetch", fetchMock);
    renderView(doc());

    await userEvent.click(screen.getByRole("button", { name: "Archive" }));

    expect(fetchMock).toHaveBeenCalledWith("/api/documents/12/actions/archive", expect.objectContaining({ method: "POST", body: '{"version":4}' }));
  });
});
