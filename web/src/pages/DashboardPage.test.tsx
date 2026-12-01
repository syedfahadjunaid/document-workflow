import { render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import type { Dashboard } from "../api/types";
import { DashboardView } from "./DashboardPage";

const dashboard: Dashboard = {
  days: 30,
  since: "2026-10-25T10:00:00Z",
  generatedAt: "2026-11-24T10:00:00Z",
  totals: { openTasks: 5, overdueTasks: 2, reviewsInProgress: 3, reviewsFinished: 7, averageApprovalHours: 26.4 },
  openTasks: [
    { assignee: "liam", open: 3, overdue: 2, oldestAssignedAt: "2026-11-20T09:00:00Z" },
    { assignee: "dora", open: 2, overdue: 0, oldestAssignedAt: "2026-11-23T09:00:00Z" },
  ],
  approvers: [{ assignee: "dora", decided: 6, approved: 5, rejected: 1, averageHours: 3.5, medianHours: 2 }],
  workflows: [{ key: "policy-review", name: "Policy review", approved: 5, rejected: 1, withdrawn: 1, inProgress: 3,
    averageApprovalHours: 26.4, medianApprovalHours: 20 }],
  weeks: [{ weekStart: "2026-11-16T00:00:00Z", approved: 4, rejected: 1, withdrawn: 1 }],
};

describe("DashboardView", () => {
  it("shows the totals, who has what waiting, and how long decisions take", () => {
    render(<DashboardView dashboard={dashboard} />);
    expect(screen.getByText("Overdue tasks").nextSibling).toHaveTextContent("2");
    expect(screen.getByText("Average time to approval").nextSibling).toHaveTextContent("26.4 h");

    const liam = screen.getByRole("row", { name: /liam/ });
    expect(within(liam).getAllByRole("cell").map((c) => c.textContent)).toEqual(["liam", "3", "2", expect.any(String)]);
    const dora = screen.getAllByRole("row", { name: /dora/ }).at(-1)!;
    expect(dora).toHaveTextContent("3.5 h");
    expect(screen.getByRole("row", { name: /Policy review/ })).toHaveTextContent("20 h");
  });

  it("lists every week with its numbers as text", () => {
    render(<DashboardView dashboard={dashboard} />);
    const weeks = within(screen.getByRole("list", { name: "Reviews finished per week" })).getAllByRole("listitem");
    expect(weeks).toHaveLength(6); // 19 Oct to 23 Nov
    expect(weeks.find((w) => w.textContent?.includes("4 approved"))).toHaveTextContent("1 rejected · 1 withdrawn");
  });

  it("says so when nothing happened", () => {
    render(<DashboardView dashboard={{ ...dashboard, openTasks: [], approvers: [], workflows: [], weeks: [],
      totals: { openTasks: 0, overdueTasks: 0, reviewsInProgress: 0, reviewsFinished: 0, averageApprovalHours: null } }} />);
    expect(screen.getByText("Nobody has an open task.")).toBeInTheDocument();
    expect(screen.getByText("No review finished in this period.")).toBeInTheDocument();
    expect(screen.getByText("Average time to approval").nextSibling).toHaveTextContent("—");
  });
});
