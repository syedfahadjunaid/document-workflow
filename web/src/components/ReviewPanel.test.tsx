import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ReactNode } from "react";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { DocumentReviews, Review } from "../api/types";
import { describeApprovers, describeDuration, describeMode } from "../lib/reviews";
import { ReviewPanelView } from "./ReviewPanel";

function review(overrides: Partial<Review> = {}): Review {
  return {
    id: 5,
    documentId: 12,
    versionNumber: 2,
    workflowKey: "policy-review",
    workflowVersion: 1,
    workflowName: "Policy review",
    status: "IN_PROGRESS",
    currentStep: 1,
    submittedBy: "fred",
    submittedAt: "2026-11-24T09:00:00Z",
    submitComment: "Per diem raised",
    finishedAt: null,
    decidedBy: null,
    outcomeComment: null,
    steps: [
      {
        number: 1, name: "Legal review", approvers: { type: "GROUP", value: "legal" }, mode: "ANY", quorum: null, dueIn: null,
        state: "ACTIVE", dueAt: null, escalated: false,
        tasks: [
          { id: 31, assignee: "liam", kind: "REGULAR", status: "PENDING", delegatedTo: null, delegatedFrom: null, comment: null,
            createdAt: "2026-11-24T09:00:00Z", decidedAt: null },
          { id: 32, assignee: "lena", kind: "REGULAR", status: "PENDING", delegatedTo: null, delegatedFrom: null, comment: null,
            createdAt: "2026-11-24T09:00:00Z", decidedAt: null },
        ],
      },
      {
        number: 2, name: "Director sign-off", approvers: { type: "ROLE", value: "DIRECTOR" }, mode: "ALL", quorum: null,
        dueIn: "PT48H", state: "WAITING", dueAt: null, escalated: false, tasks: [],
      },
    ],
    myTaskId: null,
    canWithdraw: false,
    ...overrides,
  };
}

function renderPanel(reviews: DocumentReviews) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, enabled: false } } });
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return render(<ReviewPanelView reviews={reviews} documentId={12} documentVersion={7} />, { wrapper });
}

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

describe("ReviewPanelView", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("lets an approver decide, and a rejection needs a reason", async () => {
    const fetchMock = vi.fn().mockResolvedValue(json(200, review({ myTaskId: null })));
    vi.stubGlobal("fetch", fetchMock);
    renderPanel({ canSubmit: false, workflows: [], current: review({ myTaskId: 31 }), past: [] });

    expect(screen.getByText("Your decision is needed.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Reject" })).toBeDisabled();
    await userEvent.type(screen.getByLabelText("Comment (required to reject)"), "Clause 4 is unclear");
    expect(screen.getByRole("button", { name: "Reject" })).toBeEnabled();
    await userEvent.click(screen.getByRole("button", { name: "Reject" }));

    expect(fetchMock).toHaveBeenCalledWith("/api/tasks/31/reject",
      expect.objectContaining({ method: "POST", body: JSON.stringify({ comment: "Clause 4 is unclear" }) }));
  });

  it("shows no decision form to someone without a task, and the steps to everyone", () => {
    renderPanel({ canSubmit: false, workflows: [], current: review(), past: [] });

    expect(screen.queryByText("Your decision is needed.")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Withdraw" })).not.toBeInTheDocument();
    expect(screen.getByText("1. Legal review")).toBeInTheDocument();
    expect(screen.getByText(/group legal · any one decides/)).toBeInTheDocument();
    expect(screen.getByText(/role DIRECTOR · everyone approves · within 48 h/)).toBeInTheDocument();
    expect(screen.getByText("liam")).toBeInTheDocument();
  });

  it("offers withdrawing to those the server allows", () => {
    renderPanel({ canSubmit: false, workflows: [], current: review({ canWithdraw: true }), past: [] });
    expect(screen.getByRole("button", { name: "Withdraw" })).toBeInTheDocument();
  });

  it("submits with the chosen workflow and the document version the user saw", async () => {
    const fetchMock = vi.fn().mockResolvedValue(json(201, review()));
    vi.stubGlobal("fetch", fetchMock);
    renderPanel({ canSubmit: true, workflows: [{ key: "policy-review", version: 1, name: "Policy review" }], current: null, past: [] });

    await userEvent.click(screen.getByRole("button", { name: "Submit for review" }));

    expect(fetchMock).toHaveBeenCalledWith("/api/documents/12/reviews",
      expect.objectContaining({ method: "POST", body: JSON.stringify({ workflowKey: "policy-review", documentVersion: 7 }) }));
  });

  it("lists earlier reviews with their outcome", () => {
    renderPanel({
      canSubmit: false, workflows: [], current: null,
      past: [review({ status: "REJECTED", decidedBy: "dora", outcomeComment: "Too generous", finishedAt: "2026-11-24T10:00:00Z" })],
    });
    expect(screen.getByText("Rejected")).toBeInTheDocument();
    expect(screen.getByText("“Too generous”")).toBeInTheDocument();
  });
});

describe("review labels", () => {
  it("describes approvers, modes and deadlines", () => {
    expect(describeApprovers({ type: "OWNER_MANAGER", value: null })).toBe("the owner's manager");
    expect(describeApprovers({ type: "USER", value: "dora" })).toBe("dora");
    expect(describeMode("QUORUM", 2)).toBe("2 approvals");
    expect(describeDuration("PT48H")).toBe("48 h");
    expect(describeDuration("P2D")).toBe("2 d");
    expect(describeDuration("PT1H30M")).toBe("1 h 30 min");
    expect(describeDuration(null)).toBeNull();
  });
});
