import { useDeferredValue, useState } from "react";

import { useDocumentSearch } from "../api/hooks";
import { DocumentTable } from "../components/DocumentTable";
import { Card, EmptyState, ErrorText, inputClass, PageHeader, Spinner } from "../components/ui";

/** Recently changed documents across every folder the user can see, with a title search. */
export function HomePage() {
  const [text, setText] = useState("");
  const search = useDocumentSearch(useDeferredValue(text.trim()));

  return (
    <>
      <PageHeader title="Documents" subtitle="Everything you can see, most recently changed first. Pick a folder on the left to upload." />
      <Card>
        <label htmlFor="search" className="sr-only">Search titles</label>
        <input
          id="search"
          type="search"
          className={`${inputClass} mb-4 mt-0`}
          placeholder="Search titles…"
          value={text}
          onChange={(e) => setText(e.target.value)}
        />
        {search.isPending ? (
          <Spinner />
        ) : search.error ? (
          <ErrorText error={search.error} />
        ) : search.data.length === 0 ? (
          <EmptyState>{text.trim() ? "No document title matches." : "No documents yet."}</EmptyState>
        ) : (
          <DocumentTable documents={search.data} />
        )}
      </Card>
    </>
  );
}
