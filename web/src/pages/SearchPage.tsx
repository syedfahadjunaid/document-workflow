import { useState, type FormEvent } from "react";
import { Link, useSearchParams } from "react-router";

import { useMe, useRebuildSearchIndex, useSearch, useSearchIndex } from "../api/hooks";
import type { DocumentStatus, SearchResults } from "../api/types";
import { Highlighted } from "../components/Highlighted";
import { StatusBadge } from "../components/StatusBadge";
import { Button, Card, Definition, EmptyState, ErrorText, inputClass, PageHeader, Spinner } from "../components/ui";
import { formatDateTime, hasRole } from "../lib/format";
import { describeTextStatus, resultRange } from "../lib/search";

const STATUSES: DocumentStatus[] = ["DRAFT", "IN_REVIEW", "PUBLISHED"];
const STATUS_LABEL: Record<DocumentStatus, string> = {
  DRAFT: "Draft",
  IN_REVIEW: "In review",
  PUBLISHED: "Published",
  ARCHIVED: "Archived",
};

/** Full-text search. The query lives in the URL (?q=…&status=…&page=…), so results can be linked and go "back". */
export function SearchPage() {
  const [params, setParams] = useSearchParams();
  const q = params.get("q") ?? "";
  const statusParam = params.get("status");
  const status = STATUSES.find((s) => s === statusParam);
  const page = Math.max(0, Number(params.get("page") ?? 0) || 0);
  const results = useSearch(q, status, page);
  const me = useMe();
  const isAdmin = me.data ? hasRole(me.data, "ADMIN") : false;

  const update = (changes: { q?: string; status?: DocumentStatus | null; page?: number }) => {
    const next = new URLSearchParams(params);
    if (changes.q !== undefined) {
      if (changes.q) next.set("q", changes.q);
      else next.delete("q");
    }
    if (changes.status !== undefined) {
      if (changes.status) next.set("status", changes.status);
      else next.delete("status");
    }
    if (changes.page) next.set("page", String(changes.page));
    else next.delete("page");
    setParams(next);
  };

  return (
    <>
      <PageHeader
        title="Search"
        subtitle="Titles, file names and the text inside PDF, Word, Excel and text files, in every folder you can see."
      />
      <div className="space-y-6">
        <Card>
          <SearchForm key={q} initial={q} onSearch={(text) => update({ q: text, page: 0 })} />
          {results.isPending ? (
            <Spinner />
          ) : results.error ? (
            <ErrorText error={results.error} />
          ) : (
            <SearchResultsView
              results={results.data}
              status={status}
              onStatus={(s) => update({ status: s, page: 0 })}
              onPage={(p) => update({ page: p })}
            />
          )}
        </Card>
        {isAdmin && <IndexCard />}
      </div>
    </>
  );
}

function SearchForm({ initial, onSearch }: { initial: string; onSearch: (text: string) => void }) {
  const [text, setText] = useState(initial);
  const submit = (e: FormEvent) => {
    e.preventDefault();
    onSearch(text.trim());
  };
  return (
    <form role="search" onSubmit={submit} className="mb-4 flex gap-2">
      <label htmlFor="search-text" className="sr-only">Search for</label>
      <input
        id="search-text"
        type="search"
        className={`${inputClass} mt-0`}
        placeholder='All words must match. "Exact phrase", -exclude, prefix*'
        maxLength={200}
        value={text}
        onChange={(e) => setText(e.target.value)}
      />
      <Button type="submit">Search</Button>
    </form>
  );
}

/** The results (exported for tests): status chips with counts, hits with highlights, paging. */
export function SearchResultsView({ results, status, onStatus, onPage }: {
  results: SearchResults;
  status: DocumentStatus | undefined;
  onStatus: (status: DocumentStatus | null) => void;
  onPage: (page: number) => void;
}) {
  const all = STATUSES.reduce((sum, s) => sum + (results.statusCounts[s] ?? 0), 0);
  const chip = (active: boolean) =>
    `rounded-full px-3 py-1 text-xs font-medium ring-1 ring-inset ${
      active ? "bg-indigo-700 text-white ring-indigo-700" : "bg-white text-slate-700 ring-slate-300 hover:bg-slate-50"
    }`;
  const lastPage = Math.max(0, Math.ceil(results.total / results.size) - 1);

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2" role="group" aria-label="Filter by status">
        <button type="button" className={chip(!status)} aria-pressed={!status} onClick={() => onStatus(null)}>
          All {all}
        </button>
        {STATUSES.map((s) => (
          <button key={s} type="button" className={chip(status === s)} aria-pressed={status === s} onClick={() => onStatus(s)}>
            {STATUS_LABEL[s]} {results.statusCounts[s] ?? 0}
          </button>
        ))}
        <span className="ml-auto text-xs text-slate-500">{resultRange(results.page, results.size, results.total)}</span>
      </div>
      {results.pendingChanges > 0 && (
        <p className="rounded-md bg-sky-50 px-3 py-2 text-xs text-sky-800" role="status">
          {results.pendingChanges === 1 ? "1 recent change isn't" : `${results.pendingChanges} recent changes aren't`} searchable
          yet; the index catches up within seconds.
        </p>
      )}
      {results.hits.length === 0 ? (
        <EmptyState>{results.query ? "Nothing matches, in the folders you can see." : "No documents yet."}</EmptyState>
      ) : (
        <ol className="divide-y divide-slate-100">
          {results.hits.map((hit) => (
            <li key={hit.documentId} className="py-3">
              <div className="flex flex-wrap items-center gap-2">
                <Link to={`/documents/${hit.documentId}`} className="font-medium text-indigo-700 hover:underline">
                  <Highlighted segments={hit.titleSegments} />
                </Link>
                <StatusBadge status={hit.status} />
              </div>
              <p className="mt-0.5 text-xs text-slate-500">
                {hit.fileName} · v{hit.versionNumber} · {hit.owner} · changed {formatDateTime(hit.updatedAt)}
              </p>
              {hit.snippets.map((snippet, i) => (
                <p key={i} className="mt-1.5 text-sm text-slate-700">
                  …<Highlighted segments={snippet} />…
                </p>
              ))}
              {hit.textStatus !== "DONE" && <p className="mt-1 text-xs italic text-slate-500">{describeTextStatus(hit.textStatus)}</p>}
            </li>
          ))}
        </ol>
      )}
      {results.total > results.size && (
        <nav className="flex items-center justify-between" aria-label="Pages">
          <Button variant="secondary" disabled={results.page === 0} onClick={() => onPage(results.page - 1)}>
            Previous
          </Button>
          <Button variant="secondary" disabled={results.page >= lastPage} onClick={() => onPage(results.page + 1)}>
            Next
          </Button>
        </nav>
      )}
    </div>
  );
}

/** Admins: the tenant's index, and rebuilding it from the database. */
function IndexCard() {
  const index = useSearchIndex(true);
  const rebuild = useRebuildSearchIndex();
  const start = () => {
    if (window.confirm("Rebuild the search index from the database? Searches keep working while it runs.")) {
      rebuild.mutate();
    }
  };
  return (
    <Card
      title="Search index"
      actions={
        <Button variant="secondary" onClick={start} disabled={rebuild.isPending}>
          {rebuild.isPending ? "Rebuilding…" : "Rebuild"}
        </Button>
      }
    >
      {index.isPending ? (
        <Spinner />
      ) : index.error ? (
        <ErrorText error={index.error} />
      ) : (
        <dl className="grid grid-cols-2 gap-3 sm:grid-cols-4">
          <Definition term="Index">
            <span className="break-all font-mono text-xs">{index.data.index ?? "none yet"}</span>
          </Definition>
          <Definition term="Documents">
            {index.data.documentsInIndex} indexed of {index.data.documentsInDatabase}
          </Definition>
          <Definition term="Queued">
            {index.data.queued}
            {index.data.failing > 0 && ` (${index.data.failing} failing)`}
          </Definition>
          <Definition term="Files read">
            {index.data.texts.DONE} with text, {index.data.texts.EMPTY} without, {index.data.texts.FAILED} unreadable,{" "}
            {index.data.texts.PENDING} waiting
          </Definition>
        </dl>
      )}
      {rebuild.error && <ErrorText error={rebuild.error} />}
      {rebuild.data && (
        <p className="mt-3 text-xs text-slate-600" role="status">
          Rebuilt: {rebuild.data.documents} documents in {rebuild.data.tookMillis} ms.
        </p>
      )}
    </Card>
  );
}
