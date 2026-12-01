import { useState, type FormEvent } from "react";
import { NavLink, Outlet, useNavigate } from "react-router";

import { useMyTasks } from "../api/hooks";
import type { Me } from "../api/types";
import { signOut } from "../auth/session";
import { hasRole } from "../lib/format";
import { FolderTreeNav } from "./FolderTree";

/** The frame around every page: header, folder tree on the left, the page on the right. */
export function Layout({ me }: { me: Me }) {
  const tasks = useMyTasks();
  const open = tasks.data?.length ?? 0;
  const link = ({ isActive }: { isActive: boolean }) =>
    `rounded-md px-3 py-1.5 text-sm font-medium ${isActive ? "bg-indigo-900 text-white" : "text-indigo-50 hover:bg-indigo-600"}`;
  return (
    <div className="min-h-screen">
      <header className="bg-indigo-700 text-white">
        <div className="mx-auto flex max-w-7xl flex-wrap items-center gap-x-6 gap-y-2 px-4 py-2">
          <span className="text-base font-semibold tracking-tight">
            DocFlow <span className="font-normal text-indigo-200">· {me.tenantName}</span>
          </span>
          <nav className="flex flex-wrap gap-1" aria-label="Main">
            <NavLink to="/" end className={link}>Documents</NavLink>
            <NavLink to="/tasks" className={link}>
              My tasks
              {open > 0 && (
                <span className="ml-1.5 rounded-full bg-amber-400 px-1.5 py-0.5 text-xs font-semibold text-amber-950">{open}</span>
              )}
            </NavLink>
            <NavLink to="/workflows" className={link}>Workflows</NavLink>
            {/* Cosmetic: the server checks the role on every audit call. */}
            {hasRole(me, "AUDITOR", "ADMIN") && <NavLink to="/dashboard" className={link}>Dashboard</NavLink>}
            {hasRole(me, "AUDITOR", "ADMIN") && <NavLink to="/audit" className={link}>Audit trail</NavLink>}
            {hasRole(me, "AUDITOR", "ADMIN") && <NavLink to="/compliance" className={link}>Compliance</NavLink>}
          </nav>
          <HeaderSearch />
          <div className="ml-auto flex items-center gap-3 text-sm">
            <span className="text-indigo-50">
              {me.displayName}{" "}
              <span className="text-indigo-200">
                ({[...me.roles.map((r) => r.toLowerCase()), ...me.groups].join(", ") || "member"})
              </span>
            </span>
            <button type="button" className="rounded-md px-2 py-1 hover:bg-indigo-600" onClick={() => void signOut()}>
              Sign out
            </button>
          </div>
        </div>
      </header>
      <div className="mx-auto grid max-w-7xl gap-6 px-4 py-6 md:grid-cols-[16rem_minmax(0,1fr)]">
        <aside aria-label="Folders">
          <FolderTreeNav />
        </aside>
        <main className="min-w-0">
          <Outlet />
        </main>
      </div>
    </div>
  );
}

/** The search box in the header: Enter opens the search page with the results. */
function HeaderSearch() {
  const [text, setText] = useState("");
  const navigate = useNavigate();
  const submit = (e: FormEvent) => {
    e.preventDefault();
    const q = text.trim();
    void navigate(q ? `/search?q=${encodeURIComponent(q)}` : "/search");
    setText("");
  };
  return (
    <form role="search" aria-label="Search documents" onSubmit={submit}>
      <label htmlFor="header-search" className="sr-only">Search documents</label>
      <input
        id="header-search"
        type="search"
        placeholder="Search documents…"
        maxLength={200}
        value={text}
        onChange={(e) => setText(e.target.value)}
        className="w-56 rounded-md border-0 bg-indigo-600 px-3 py-1.5 text-sm text-white placeholder:text-indigo-200 focus:bg-white focus:text-slate-900 focus:outline-none focus:ring-2 focus:ring-white"
      />
    </form>
  );
}
