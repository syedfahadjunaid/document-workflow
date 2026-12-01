package com.docflow.search;

import com.docflow.documents.DocumentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** What the search endpoints return. */
final class SearchDtos {

    private SearchDtos() {}

    /** Part of a highlighted text: {@code match} = this part matched the search. Plain text, never HTML. */
    record Segment(String text, boolean match) {}

    /**
     * One search result.
     *
     * @param titleSegments the title, split into matching and non-matching parts
     * @param snippets      up to three passages from the file's text around the matches
     * @param textStatus    whether the file's text is searchable yet (PENDING: not read yet)
     */
    record Hit(long documentId, long folderId, String title, List<Segment> titleSegments, DocumentStatus status, String owner,
            Instant updatedAt, int versionNumber, String fileName, String mimeType, TextStatus textStatus,
            List<List<Segment>> snippets) {}

    /**
     * A page of search results.
     *
     * @param total          how many documents match (exact, and only ones the caller may see)
     * @param statusCounts   matches per status, before the status filter: the numbers on the filter chips
     * @param pendingChanges document changes not searchable yet (still queued for the index)
     */
    record SearchResults(String query, long total, int page, int size, Map<DocumentStatus, Long> statusCounts,
            long pendingChanges, List<Hit> hits) {}

    /**
     * Where a document's current version stands with search (for the document page).
     *
     * @param characters    how much text was extracted (DONE only)
     * @param truncated     the text was longer than the limit; only the beginning is searchable
     * @param failure       why the text couldn't be read (FAILED only)
     * @param indexPending  a change to the document isn't searchable yet
     */
    record DocumentSearchStatus(TextStatus textStatus, Integer characters, boolean truncated, String failure,
            boolean indexPending) {}

    /**
     * The tenant's index, for admins.
     *
     * @param index               the index the searches read (null: none yet)
     * @param documentsInIndex    documents in it (archived ones included)
     * @param documentsInDatabase documents in Postgres: once the queue is empty, the two numbers match
     * @param queued              documents waiting to be (re)indexed
     * @param failing             of those, how many failed at least once (OpenSearch refused or was down)
     * @param texts               files per text extraction status
     */
    record IndexStatus(String index, long documentsInIndex, long documentsInDatabase, long queued, long failing,
            Map<TextStatus, Long> texts) {}

    /**
     * @param index         the new index
     * @param previousIndex the one it replaced (deleted), or null
     * @param documents     how many documents went into the new index
     * @param tookMillis    how long the rebuild took
     */
    record RebuildResult(String index, String previousIndex, long documents, long tookMillis) {}
}
