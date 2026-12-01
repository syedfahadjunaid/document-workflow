package com.docflow.retention;

import com.docflow.retention.RetentionDtos.DocumentRetention;
import com.docflow.retention.RetentionDtos.FolderRetention;
import com.docflow.retention.RetentionDtos.HoldView;
import com.docflow.retention.RetentionDtos.RunResult;
import com.docflow.shared.Actor;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Retention policies (per folder), legal holds, and running retention. Reading needs VIEW on the
 * folder or document; changing anything is for tenant admins (it decides what gets deleted).
 */
@RestController
class RetentionController {

    private final RetentionPolicies policies;
    private final LegalHolds holds;
    private final RetentionRun run;

    RetentionController(RetentionPolicies policies, LegalHolds holds, RetentionRun run) {
        this.policies = policies;
        this.holds = holds;
        this.run = run;
    }

    @GetMapping("/api/folders/{folderId}/retention")
    FolderRetention folder(@PathVariable long folderId, Actor actor) {
        return policies.ofFolder(actor, folderId);
    }

    @PutMapping("/api/folders/{folderId}/retention")
    @PreAuthorize("hasRole('ADMIN')")
    FolderRetention setPolicy(@PathVariable long folderId, @Valid @RequestBody RetentionDtos.SetPolicy request, Actor actor) {
        return policies.set(actor, folderId, request.keepReplacedDays());
    }

    @DeleteMapping("/api/folders/{folderId}/retention")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removePolicy(@PathVariable long folderId, Actor actor) {
        policies.remove(actor, folderId);
    }

    @GetMapping("/api/documents/{documentId}/retention")
    DocumentRetention document(@PathVariable long documentId, Actor actor) {
        return run.ofDocument(actor, documentId);
    }

    @GetMapping("/api/legal-holds")
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")
    List<HoldView> holds(@RequestParam(defaultValue = "false") boolean includeReleased, Actor actor) {
        return holds.all(actor.tenantId(), includeReleased);
    }

    @PostMapping("/api/legal-holds")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    HoldView placeHold(@Valid @RequestBody RetentionDtos.PlaceHold request, Actor actor) {
        return holds.place(actor, request);
    }

    @PostMapping("/api/legal-holds/{holdId}/release")
    @PreAuthorize("hasRole('ADMIN')")
    HoldView releaseHold(@PathVariable long holdId, @Valid @RequestBody RetentionDtos.ReleaseHold request, Actor actor) {
        return holds.release(actor, holdId, request.reason());
    }

    /** Runs retention for the caller's tenant now, instead of waiting for the hourly job. */
    @PostMapping("/api/retention/run")
    @PreAuthorize("hasRole('ADMIN')")
    RunResult runNow(Actor actor) {
        return run.run(actor.tenantId());
    }
}
