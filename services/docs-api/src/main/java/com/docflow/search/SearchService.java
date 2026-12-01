package com.docflow.search;

import com.docflow.documents.DocumentService;
import com.docflow.documents.DocumentSnapshots;
import com.docflow.documents.DocumentSnapshots.Snapshot;
import com.docflow.documents.DocumentStatus;
import com.docflow.folders.FolderAccess;
import com.docflow.search.SearchDtos.DocumentSearchStatus;
import com.docflow.search.SearchDtos.Hit;
import com.docflow.search.SearchDtos.IndexStatus;
import com.docflow.search.SearchDtos.SearchResults;
import com.docflow.search.SearchDtos.Segment;
import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Searching, and where things stand with the index. Deliberately not one transaction: the calls to
 * OpenSearch happen with no database connection held.
 */
@Service
class SearchService {

    private final FolderAccess access;
    private final OpenSearch openSearch;
    private final SearchIndexes indexes;
    private final SearchQueue queue;
    private final BlobTexts texts;
    private final DocumentService documents;
    private final DocumentSnapshots snapshots;

    SearchService(FolderAccess access, OpenSearch openSearch, SearchIndexes indexes, SearchQueue queue, BlobTexts texts,
            DocumentService documents, DocumentSnapshots snapshots) {
        this.access = access;
        this.openSearch = openSearch;
        this.indexes = indexes;
        this.queue = queue;
        this.texts = texts;
        this.documents = documents;
        this.snapshots = snapshots;
    }

    /**
     * Full-text search across every folder the caller may VIEW (archived documents excluded).
     *
     * @param text   blank: every document, most recently changed first
     * @param status only this status, or null
     * @param page   0-based
     */
    SearchResults search(Actor actor, String text, DocumentStatus status, int page, int size) {
        String query = text == null ? "" : text.strip();
        if (query.length() > SearchQuery.MAX_QUERY_LENGTH) {
            throw Errors.BusinessRuleException.forField("query_too_long", "q",
                    "Search for at most " + SearchQuery.MAX_QUERY_LENGTH + " characters.");
        }
        if (size < 1 || size > SearchQuery.MAX_PAGE_SIZE) {
            throw Errors.BusinessRuleException.forField("invalid_page_size", "size",
                    "A page holds 1 to " + SearchQuery.MAX_PAGE_SIZE + " results.");
        }
        if (page < 0 || (long) (page + 1) * size > SearchQuery.MAX_RESULT_WINDOW) {
            throw Errors.BusinessRuleException.forField("page_out_of_range", "page",
                    "Only the first " + SearchQuery.MAX_RESULT_WINDOW + " results can be paged through. Narrow the search.");
        }
        String tenant = actor.tenantId();
        Set<Long> folders = access.visibleFolders(actor).keySet();
        long pending = queue.size(tenant);
        if (folders.isEmpty()) {
            return new SearchResults(query, 0, page, size, emptyCounts(), pending, List.of());
        }
        JsonNode response;
        try {
            response = openSearch.search(OpenSearch.readAlias(tenant),
                    SearchQuery.build(tenant, folders, query, status, page * size, size));
        } catch (OpenSearch.IndexMissingException e) {
            // No index yet (a fresh installation): create it; the indexer fills it.
            indexes.forget(tenant);
            indexes.ensure(tenant);
            return new SearchResults(query, 0, page, size, emptyCounts(), queue.size(tenant), List.of());
        }
        return results(query, page, size, pending, response);
    }

    /** Where the document's current version stands with search (VIEW on the document). */
    @Transactional(readOnly = true)
    DocumentSearchStatus documentStatus(Actor actor, long documentId) {
        documents.visible(actor, documentId); // 404 if the caller may not see it
        Snapshot document = snapshots.of(actor.tenantId(), List.of(documentId)).getFirst();
        BlobTexts.Text text = texts.of(actor.tenantId(), List.of(document.blobSha256())).get(document.blobSha256());
        boolean pending = queue.contains(actor.tenantId(), documentId);
        if (text == null) {
            return new DocumentSearchStatus(TextStatus.PENDING, null, false, null, pending);
        }
        return new DocumentSearchStatus(text.status(), text.characters(), text.truncated(), text.failure(), pending);
    }

    /** The tenant's index at a glance (ADMIN): compare the two document counts once the queue is empty. */
    IndexStatus indexStatus(Actor actor) {
        String tenant = actor.tenantId();
        Optional<String> index = openSearch.indexBehind(OpenSearch.readAlias(tenant));
        long inIndex = index.isPresent() ? openSearch.count(OpenSearch.readAlias(tenant)) : 0;
        return new IndexStatus(index.orElse(null), inIndex, snapshots.count(tenant), queue.size(tenant), queue.failing(tenant),
                texts.counts(tenant));
    }

    private static SearchResults results(String query, int page, int size, long pending, JsonNode response) {
        List<Hit> hits = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            JsonNode source = hit.path("_source");
            JsonNode highlight = hit.path("highlight");
            String title = source.path("title").asString();
            List<Segment> titleSegments = highlight.path("title").isEmpty()
                    ? List.of(new Segment(title, false))
                    : Texts.segments(highlight.path("title").get(0).asString());
            List<List<Segment>> snippets = new ArrayList<>();
            for (JsonNode fragment : highlight.path("content")) {
                snippets.add(Texts.segments(fragment.asString()));
            }
            hits.add(new Hit(source.path("documentId").asLong(), source.path("folderId").asLong(), title, titleSegments,
                    DocumentStatus.valueOf(source.path("status").asString()), source.path("owner").asString(),
                    Instant.parse(source.path("updatedAt").asString()), source.path("versionNumber").asInt(),
                    source.path("fileName").asString(), source.path("mimeType").asString(),
                    TextStatus.valueOf(source.path("textStatus").asString()), snippets));
        }
        Map<DocumentStatus, Long> counts = emptyCounts();
        for (JsonNode bucket : response.path("aggregations").path("statuses").path("buckets")) {
            counts.computeIfPresent(DocumentStatus.valueOf(bucket.path("key").asString()), (s, n) -> bucket.path("doc_count").asLong());
        }
        long total = response.path("hits").path("total").path("value").asLong();
        return new SearchResults(query, total, page, size, counts, pending, hits);
    }

    /** Every searchable status with 0, in lifecycle order (archived documents aren't searched). */
    private static Map<DocumentStatus, Long> emptyCounts() {
        Map<DocumentStatus, Long> counts = new LinkedHashMap<>();
        for (DocumentStatus status : DocumentStatus.values()) {
            if (status != DocumentStatus.ARCHIVED) {
                counts.put(status, 0L);
            }
        }
        return counts;
    }
}
