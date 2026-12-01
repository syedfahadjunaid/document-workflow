package com.docflow.search;

import com.docflow.documents.DocumentStatus;
import com.docflow.search.SearchDtos.DocumentSearchStatus;
import com.docflow.search.SearchDtos.IndexStatus;
import com.docflow.search.SearchDtos.RebuildResult;
import com.docflow.search.SearchDtos.SearchResults;
import com.docflow.shared.Actor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Full-text search, a document's search status, and the index's status and rebuild (admins). */
@RestController
class SearchController {

    private final SearchService search;
    private final SearchIndexes indexes;

    SearchController(SearchService search, SearchIndexes indexes) {
        this.search = search;
        this.indexes = indexes;
    }

    /**
     * Searches titles, file names and the files' text, in every folder the caller may see.
     * {@code q}: all words must match; "quotes" for a phrase, -word to exclude, prefix*.
     */
    @GetMapping("/api/search")
    SearchResults search(@RequestParam(defaultValue = "") String q, @RequestParam(required = false) DocumentStatus status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size, Actor actor) {
        return search.search(actor, q, status, page, size);
    }

    @GetMapping("/api/documents/{documentId}/search-status")
    DocumentSearchStatus documentStatus(@PathVariable long documentId, Actor actor) {
        return search.documentStatus(actor, documentId);
    }

    @GetMapping("/api/search/index")
    @PreAuthorize("hasRole('ADMIN')")
    IndexStatus indexStatus(Actor actor) {
        return search.indexStatus(actor);
    }

    /** Rebuilds the tenant's index from Postgres; searches keep working meanwhile. Synchronous. */
    @PostMapping("/api/search/index/rebuild")
    @PreAuthorize("hasRole('ADMIN')")
    RebuildResult rebuild(Actor actor) {
        return indexes.rebuild(actor);
    }
}
