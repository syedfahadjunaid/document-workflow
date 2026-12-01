import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { DirectoryOverview, Me, WorkflowDefinition } from "../api/types";
import { WorkflowDesignerPage } from "./WorkflowDesignerPage";

const alice: Me = { username: "alice", displayName: "Alice Admin", tenantId: "acme", tenantName: "Acme", roles: ["ADMIN"], groups: [] };
const directory: DirectoryOverview = { users: [], groups: ["finance", "legal"], roles: ["DIRECTOR"] };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

function renderDesigner(fetchMock: ReturnType<typeof vi.fn>, path = "/workflows/new") {
  vi.stubGlobal("fetch", fetchMock);
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/workflows/new" element={<WorkflowDesignerPage />} />
          <Route path="/workflows/:key/edit" element={<WorkflowDesignerPage />} />
          <Route path="/workflows" element={<p>All workflows</p>} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return queryClient;
}

/** A published version of the "contracts" workflow. */
const contracts = (version: number): WorkflowDefinition => ({
  id: version, key: "contracts", version, name: "Contracts", createdBy: "alice", createdAt: "2026-11-24T09:00:00Z",
  steps: [{ number: 1, name: "Legal", approvers: { type: "GROUP", value: "legal" }, mode: "ANY", quorum: null, dueIn: null, escalateTo: null }],
});

const names = () => screen.getAllByLabelText(/^Step \d+: name$/).map((input) => (input as HTMLInputElement).value);

describe("WorkflowDesignerPage", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("reorders steps, publishes them in that order, and shows the server's message at the step it is about", async () => {
    const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
      if (url === "/api/me") return json(alice);
      if (url === "/api/directory") return json(directory);
      if (url === "/api/workflow-definitions" && init?.method === "POST") {
        return json({ code: "invalid_input", detail: "Some fields need fixing.",
          errors: [{ field: "steps[1].approvers.value", message: "There is no group \"lgal\"." }] }, 422);
      }
      if (url === "/api/workflow-definitions") return json([]);
      return json({}, 404);
    });
    renderDesigner(fetchMock);
    const user = userEvent.setup();

    await screen.findByRole("heading", { name: "New workflow" });
    await user.type(screen.getByLabelText("Name"), "Contract approval");
    await user.type(screen.getByLabelText("Key (lowercase, used by the API)"), "contract-approval");
    await user.type(screen.getAllByLabelText("Group")[0]!, "lgal");
    await user.click(screen.getByRole("button", { name: "+ Add a step" }));
    const second = screen.getAllByLabelText(/^Step \d+: name$/)[1]!;
    await user.clear(second);
    await user.type(second, "Finance");
    await user.type(screen.getAllByLabelText("Group")[1]!, "finance");

    await user.click(screen.getByRole("button", { name: "Move step 2 up" }));
    expect(names()).toEqual(["Finance", "Step 1"]);
    expect(screen.getByRole("button", { name: "Move step 1 up" })).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Publish" }));

    const post = fetchMock.mock.calls.find(([, init]) => init?.method === "POST");
    expect(JSON.parse(post![1]!.body as string)).toMatchObject({
      key: "contract-approval",
      name: "Contract approval",
      steps: [{ name: "Finance", approvers: { type: "GROUP", value: "finance" } }, { name: "Step 1", approvers: { type: "GROUP", value: "lgal" } }],
    });
    expect(await screen.findByText("There is no group \"lgal\".")).toBeInTheDocument();
    // The message sits under step 2's approver field, not step 1's.
    expect(screen.getAllByLabelText("Group")[1]!.closest("div")).toHaveTextContent("There is no group \"lgal\".");
  });

  it("publishes the next version based on the one it loaded, and goes back once the list has the new one", async () => {
    let latest = 1;
    const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
      if (url === "/api/me") return json(alice);
      if (url === "/api/directory") return json(directory);
      if (url === "/api/workflow-definitions/contracts" && init?.method === "PUT") {
        latest = 2;
        return json(contracts(2));
      }
      if (url === "/api/workflow-definitions") return json([contracts(latest)]);
      return json({}, 404);
    });
    renderDesigner(fetchMock, "/workflows/contracts/edit");
    const user = userEvent.setup();

    await user.click(await screen.findByRole("button", { name: "Publish version 2" }));

    // Saving refetches the list (now at version 2); the editor must not reset, and must navigate.
    await waitFor(() => expect(screen.getByText("All workflows")).toBeInTheDocument());
    const put = fetchMock.mock.calls.find(([, init]) => init?.method === "PUT");
    expect(JSON.parse(put![1]!.body as string)).toMatchObject({ basedOnVersion: 1, name: "Contracts" });
  });

  it("keeps the version it started from when another admin publishes meanwhile: a 409, not an overwrite", async () => {
    let latest = 1;
    const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
      if (url === "/api/me") return json(alice);
      if (url === "/api/directory") return json(directory);
      if (init?.method === "PUT") return json({ code: "stale_version", detail: "Someone changed this workflow meanwhile." }, 409);
      if (url === "/api/workflow-definitions") return json([contracts(latest)]);
      return json({}, 404);
    });
    const queryClient = renderDesigner(fetchMock, "/workflows/contracts/edit");
    const user = userEvent.setup();
    await screen.findByRole("button", { name: "Publish version 2" });

    latest = 2; // someone else published version 2; the list refetches (e.g. on window focus)
    await act(() => queryClient.invalidateQueries());

    await user.click(screen.getByRole("button", { name: "Publish version 2" }));
    const put = fetchMock.mock.calls.find(([, init]) => init?.method === "PUT");
    expect(JSON.parse(put![1]!.body as string)).toMatchObject({ basedOnVersion: 1 });
    expect(await screen.findByText("Someone changed this workflow meanwhile.")).toBeInTheDocument();
  });

  it("warns about a name the directory doesn't know, without refusing it", async () => {
    renderDesigner(vi.fn(async (url: string) => {
      if (url === "/api/me") return json(alice);
      if (url === "/api/directory") return json(directory);
      return json([]);
    }));
    const user = userEvent.setup();
    await screen.findByRole("heading", { name: "New workflow" });
    const group = screen.getByLabelText("Group");

    await user.type(group, "lgal");
    expect(await screen.findByText(/Not in the directory/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Publish" })).toBeEnabled();

    await user.clear(group);
    await user.type(group, "legal");
    expect(screen.queryByText(/Not in the directory/)).not.toBeInTheDocument();
  });

  it("is for admins only", async () => {
    renderDesigner(vi.fn(async (url: string) => (url === "/api/me" ? json({ ...alice, roles: [] }) : json([]))));
    expect(await screen.findByText("Only admins design workflows.")).toBeInTheDocument();
  });

  it("goes back to the list once published", async () => {
    renderDesigner(vi.fn(async (url: string, init?: RequestInit) => {
      if (url === "/api/me") return json(alice);
      if (url === "/api/directory") return json(directory);
      if (init?.method === "POST") return json({ key: "x" }, 201);
      return json([]);
    }));
    const user = userEvent.setup();
    await screen.findByRole("heading", { name: "New workflow" });
    await user.type(screen.getByLabelText("Name"), "Quick check");
    await user.type(screen.getByLabelText("Key (lowercase, used by the API)"), "quick-check");
    await user.type(screen.getByLabelText("Group"), "legal");
    await user.click(screen.getByRole("button", { name: "Publish" }));
    await waitFor(() => expect(screen.getByText("All workflows")).toBeInTheDocument());
  });
});
