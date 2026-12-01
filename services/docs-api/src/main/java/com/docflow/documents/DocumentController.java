package com.docflow.documents;

import com.docflow.audit.AuditTrail;
import com.docflow.shared.Actor;
import com.docflow.storage.BlobStorage;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Documents: listing, reading, renaming, archiving, downloading, history. Permissions depend on
 * the document's folder and are checked in {@link DocumentService}.
 */
@RestController
class DocumentController {

    private final DocumentService service;

    DocumentController(DocumentService service) {
        this.service = service;
    }

    @GetMapping("/api/folders/{folderId}/documents")
    List<DocumentDtos.DocumentSummary> inFolder(@PathVariable long folderId,
            @RequestParam(defaultValue = "false") boolean includeArchived, Actor actor) {
        return service.inFolder(actor, folderId, includeArchived);
    }

    /** Title search across every folder the caller can see; without {@code q}, the most recently changed. */
    @GetMapping("/api/documents")
    List<DocumentDtos.DocumentSummary> search(@RequestParam(required = false) String q,
            @RequestParam(defaultValue = "20") int limit, Actor actor) {
        return service.search(actor, q, limit);
    }

    @GetMapping("/api/documents/{id}")
    DocumentDtos.DocumentDetail detail(@PathVariable long id, Actor actor) {
        return service.detail(actor, id);
    }

    @PutMapping("/api/documents/{id}")
    DocumentDtos.DocumentDetail rename(@PathVariable long id, @Valid @RequestBody DocumentDtos.RenameDocument request,
            Actor actor) {
        return service.rename(actor, id, request);
    }

    /** {@code action}: "archive" or "restore". */
    @PostMapping("/api/documents/{id}/actions/{action}")
    DocumentDtos.DocumentDetail act(@PathVariable long id, @PathVariable String action,
            @Valid @RequestBody DocumentDtos.ActionRequest request, Actor actor) {
        return service.act(actor, id, action, request);
    }

    /**
     * For browsers (a plain link): redirects to a short-lived URL on the object store that delivers
     * the file as a download. The bytes never pass through the API.
     */
    @GetMapping("/api/documents/{id}/versions/{number}/download")
    ResponseEntity<Void> download(@PathVariable long id, @PathVariable int number, Actor actor) {
        BlobStorage.SignedRequest url = service.download(actor, id, number);
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(url.url())
                .cacheControl(CacheControl.noStore()) // a signed URL must not be cached and replayed
                .build();
    }

    /** For scripts and integrations: the same short-lived URL, as JSON. */
    @GetMapping("/api/documents/{id}/versions/{number}/download-url")
    ResponseEntity<DocumentDtos.DownloadUrl> downloadUrl(@PathVariable long id, @PathVariable int number, Actor actor) {
        BlobStorage.SignedRequest url = service.download(actor, id, number);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new DocumentDtos.DownloadUrl(url.url(), url.expiresAt()));
    }

    @GetMapping("/api/documents/{id}/history")
    List<AuditTrail.Event> history(@PathVariable long id, Actor actor) {
        return service.history(actor, id);
    }
}
