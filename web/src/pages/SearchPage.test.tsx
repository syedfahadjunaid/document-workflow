import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";

import type { SearchHit, SearchResults } from "../api/types";
import { SearchResultsView } from "./SearchPage";

function hit(overrides: Partial<SearchHit> = {}): SearchHit {
  return {
    documentId: 12,
    folderId: 3,
    title: "Travel policy",
    titleSegments: [{ text: "Travel ", match: false }, { text: "policy", match: true }],
    status: "PUBLISHED",
    owner: "fred",
    updatedAt: "2026-11-24T09:30:00Z",
    versionNumber: 3,
    fileName: "travel-policy.pdf",
    mimeType: "application/pdf",
    textStatus: "DONE",
    snippets: [[{ text: "The per diem ", match: false }, { text: "policy", match: true }, { text: " is 48 EUR.", match: false }]],
    ...overrides,
  };
}

function results(overrides: Partial<SearchResults> = {}): SearchResults {
  return {
    query: "policy",
    total: 1,
    page: 0,
    size: 20,
    statusCounts: { DRAFT: 2, IN_REVIEW: 0, PUBLISHED: 1 },
    pendingChanges: 0,
    hits: [hit()],
    ...overrides,
  };
}

function renderView(data: SearchResults, onStatus = vi.fn(), onPage = vi.fn()) {
  render(
    <MemoryRouter>
      <SearchResultsView results={data} status={undefined} onStatus={onStatus} onPage={onPage} />
    </MemoryRouter>,
  );
  return { onStatus, onPage };
}

describe("SearchResultsView", () => {
  it("marks the matching words and links to the document", () => {
    renderView(results());
    const link = screen.getByRole("link", { name: "Travel policy" });
    expect(link).toHaveAttribute("href", "/documents/12");
    const marks = document.querySelectorAll("mark");
    expect([...marks].map((m) => m.textContent)).toEqual(["policy", "policy"]);
    expect(screen.getByText(/is 48 EUR/)).toBeInTheDocument();
  });

  it("shows markup from inside a file as text, never as HTML", () => {
    renderView(results({
      hits: [hit({ snippets: [[{ text: "<img src=x onerror=alert(1)> and <b>bold</b> ", match: false }, { text: "policy", match: true }]] })],
    }));
    expect(screen.getByText(/<img src=x onerror=alert\(1\)> and <b>bold<\/b>/)).toBeInTheDocument();
    expect(document.querySelector("img")).toBeNull();
    expect(document.querySelector("b")).toBeNull();
  });

  it("counts per status on the chips, and filters when one is clicked", async () => {
    const { onStatus } = renderView(results());
    const chips = screen.getByRole("group", { name: "Filter by status" });
    expect(within(chips).getByRole("button", { name: "All 3" })).toHaveAttribute("aria-pressed", "true");
    await userEvent.click(within(chips).getByRole("button", { name: "Published 1" }));
    expect(onStatus).toHaveBeenCalledWith("PUBLISHED");
  });

  it("says when recent changes aren't searchable yet, and when a file has no text", () => {
    renderView(results({ pendingChanges: 2, hits: [hit({ textStatus: "EMPTY", snippets: [] })] }));
    expect(screen.getByRole("status")).toHaveTextContent("2 recent changes aren't searchable yet");
    expect(screen.getByText(/No text in this file/)).toBeInTheDocument();
  });

  it("pages through long result lists", async () => {
    const { onPage } = renderView(results({ total: 45, page: 1 }));
    expect(screen.getByText("21–40 of 45")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Next" }));
    expect(onPage).toHaveBeenCalledWith(2);
    await userEvent.click(screen.getByRole("button", { name: "Previous" }));
    expect(onPage).toHaveBeenCalledWith(0);
  });

  it("says so when nothing matches", () => {
    renderView(results({ total: 0, hits: [], statusCounts: {} }));
    expect(screen.getByText("Nothing matches, in the folders you can see.")).toBeInTheDocument();
    expect(screen.queryByRole("navigation", { name: "Pages" })).not.toBeInTheDocument();
  });
});
