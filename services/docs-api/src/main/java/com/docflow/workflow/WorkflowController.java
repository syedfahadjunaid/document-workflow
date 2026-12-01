package com.docflow.workflow;

import com.docflow.shared.Actor;
import com.docflow.signatures.SignatureDtos.SignatureView;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Workflow definitions, reviews and tasks. Who may do what depends on the document (folder
 * permission) and the task (only its assignee decides), so most checks are in the services.
 */
@RestController
class WorkflowController {

    private final DefinitionService definitions;
    private final ReviewService reviews;
    private final ReviewCertificates certificates;
    private final ReviewDashboard dashboard;

    WorkflowController(DefinitionService definitions, ReviewService reviews, ReviewCertificates certificates,
            ReviewDashboard dashboard) {
        this.definitions = definitions;
        this.reviews = reviews;
        this.certificates = certificates;
        this.dashboard = dashboard;
    }

    /** Review numbers for the last {@code days} days (admins, auditors). */
    @GetMapping("/api/dashboard")
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")
    ReviewDashboard.Dashboard dashboard(@RequestParam(defaultValue = "30") int days, Actor actor) {
        return dashboard.of(actor, days);
    }

    // ---- definitions ----------------------------------------------------------------------------------

    @GetMapping("/api/workflow-definitions")
    List<WorkflowDtos.DefinitionView> definitions(Actor actor) {
        return definitions.latest(actor);
    }

    @GetMapping("/api/workflow-definitions/{key}/versions")
    List<WorkflowDtos.DefinitionView> versions(@PathVariable String key, Actor actor) {
        return definitions.versions(actor, key);
    }

    @PostMapping("/api/workflow-definitions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    WorkflowDtos.DefinitionView create(@Valid @RequestBody WorkflowDtos.CreateDefinition request, Actor actor) {
        return definitions.create(actor, request);
    }

    @PutMapping("/api/workflow-definitions/{key}")
    @PreAuthorize("hasRole('ADMIN')")
    WorkflowDtos.DefinitionView newVersion(@PathVariable String key, @Valid @RequestBody WorkflowDtos.NewVersion request,
            Actor actor) {
        return definitions.newVersion(actor, key, request);
    }

    // ---- reviews ----------------------------------------------------------------------------------------

    @GetMapping("/api/documents/{documentId}/reviews")
    WorkflowDtos.DocumentReviews reviewsOf(@PathVariable long documentId, Actor actor) {
        return reviews.reviewsOf(actor, documentId);
    }

    @PostMapping("/api/documents/{documentId}/reviews")
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowDtos.ReviewView submit(@PathVariable long documentId, @Valid @RequestBody WorkflowDtos.SubmitReview request,
            Actor actor) {
        return reviews.submit(actor, documentId, request);
    }

    @PostMapping("/api/reviews/{reviewId}/withdraw")
    WorkflowDtos.ReviewView withdraw(@PathVariable long reviewId, Actor actor) {
        return reviews.withdraw(actor, reviewId);
    }

    /** The review's signed decisions, each checked against its content, the server's key and the chain. */
    @GetMapping("/api/reviews/{reviewId}/signatures")
    List<SignatureView> signatures(@PathVariable long reviewId, Actor actor) {
        return certificates.signaturesOf(actor, reviewId);
    }

    /** The certificate of a decided review: a PDF, downloaded as an attachment. */
    @GetMapping("/api/reviews/{reviewId}/certificate")
    ResponseEntity<byte[]> certificate(@PathVariable long reviewId, Actor actor) {
        byte[] pdf = certificates.issue(actor, reviewId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("review-" + reviewId + "-certificate.pdf").build().toString())
                .body(pdf);
    }

    // ---- tasks ------------------------------------------------------------------------------------------

    @GetMapping("/api/tasks")
    List<WorkflowDtos.MyTask> myTasks(Actor actor) {
        return reviews.myTasks(actor);
    }

    /** The body ({@code {"comment": "..."}}) is optional for an approval. */
    @PostMapping("/api/tasks/{taskId}/approve")
    WorkflowDtos.ReviewView approve(@PathVariable long taskId,
            @Valid @RequestBody(required = false) WorkflowDtos.Decision decision, Actor actor) {
        return reviews.decide(actor, taskId, true, decision == null ? null : decision.comment());
    }

    /** A rejection needs a comment: the author has to know what to change. */
    @PostMapping("/api/tasks/{taskId}/reject")
    WorkflowDtos.ReviewView reject(@PathVariable long taskId,
            @Valid @RequestBody(required = false) WorkflowDtos.Decision decision, Actor actor) {
        return reviews.decide(actor, taskId, false, decision == null ? null : decision.comment());
    }

    @PostMapping("/api/tasks/{taskId}/delegate")
    WorkflowDtos.ReviewView delegate(@PathVariable long taskId, @Valid @RequestBody WorkflowDtos.Delegation delegation,
            Actor actor) {
        return reviews.delegate(actor, taskId, delegation);
    }
}
